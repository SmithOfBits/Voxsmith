package com.smithofbits.voxsmith.voice

import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.FileDescriptor
import kotlin.math.roundToInt

private const val TARGET_SAMPLE_RATE = 16_000
private const val MIN_SOURCE_SAMPLE_RATE = 8_000
private const val MAX_SOURCE_SAMPLE_RATE = 48_000
private const val MAX_REFERENCE_SECONDS = 180L
private const val READ_BUFFER_BYTES = 16 * 1024
private const val MAX_CHUNKS = 1_024

internal interface PlaybackReferenceReader {
    val size: Long
    fun readAt(offset: Long, buffer: ByteArray, byteOffset: Int, byteCount: Int): Int
}

/**
 * Decodes a synthesized reply's anonymous memfd WAV into a bounded 16 kHz mono PCM reference
 * for interruption monitoring. Uses explicit-offset [Os.pread] reads (the owner descriptor is
 * never closed or repositioned) and a small fixed scratch buffer; only the mono output is
 * allocated for the whole utterance. Returns null for unsupported or malformed WAV data.
 */
internal fun readPlaybackReference(source: ParcelFileDescriptor): ShortArray? {
    return try {
        val fd = source.fileDescriptor
        if (!fd.valid()) {
            null
        } else {
            val size = Os.fstat(fd).st_size
            if (size < 0) null else decodePlaybackReference(PreadReferenceReader(fd, size))
        }
    } catch (_: Exception) {
        null
    }
}

private class PreadReferenceReader(
    private val fd: FileDescriptor,
    override val size: Long,
) : PlaybackReferenceReader {
    override fun readAt(offset: Long, buffer: ByteArray, byteOffset: Int, byteCount: Int): Int =
        try {
            Os.pread(fd, buffer, byteOffset, byteCount, offset)
        } catch (_: Exception) {
            -1
        }
}

internal fun decodePlaybackReference(reader: PlaybackReferenceReader): ShortArray? {
    val size = reader.size
    if (size < 12 || size > ReplyPlayback.MAX_AUDIO_BYTES) return null
    val header = ByteArray(12)
    if (!readFully(reader, 0L, header, 0, header.size)) return null
    if (!matches(header, 0, "RIFF") || !matches(header, 8, "WAVE")) return null
    val riffSize = u32(header, 4)
    if (riffSize < 4) return null
    val riffEnd = riffSize + 8
    if (riffEnd < 12 || riffEnd > size) return null

    var format: WavFormat? = null
    var dataOffset = -1L
    var dataSize = -1L
    var offset = 12L
    var chunks = 0
    val chunkHeader = ByteArray(8)
    while (offset + 8 <= riffEnd) {
        if (++chunks > MAX_CHUNKS) return null
        if (!readFully(reader, offset, chunkHeader, 0, chunkHeader.size)) return null
        val chunkSize = u32(chunkHeader, 4)
        val bodyStart = offset + 8
        if (chunkSize > riffEnd - bodyStart) return null
        val bodyEnd = bodyStart + chunkSize
        when {
            matches(chunkHeader, 0, "fmt ") -> {
                if (format != null || chunkSize < 16) return null
                val fmtBytes = ByteArray(16)
                if (!readFully(reader, bodyStart, fmtBytes, 0, fmtBytes.size)) return null
                format = parseFormat(fmtBytes) ?: return null
            }
            matches(chunkHeader, 0, "data") -> {
                if (format == null || dataOffset >= 0) return null
                dataOffset = bodyStart
                dataSize = chunkSize
            }
        }
        var next = bodyEnd
        if ((chunkSize and 1L) != 0L && next < riffEnd) next += 1
        offset = next
    }
    if (offset != riffEnd || dataOffset < 0 || dataSize <= 0) return null

    val wav = format ?: return null
    if (dataSize % wav.blockAlign != 0L) return null
    val totalFrames = dataSize / wav.blockAlign
    if (totalFrames <= 0L) return null
    if (totalFrames > MAX_REFERENCE_SECONDS * wav.sampleRate) return null
    val outSamples = (totalFrames * TARGET_SAMPLE_RATE + wav.sampleRate - 1) / wav.sampleRate
    if (outSamples <= 0L || outSamples > MAX_REFERENCE_SECONDS * TARGET_SAMPLE_RATE) return null

    val output = ShortArray(outSamples.toInt())
    val frames = FrameReader(reader, dataOffset, totalFrames, wav)
    var completed = false
    try {
        val lastFrame = totalFrames - 1
        for (i in output.indices) {
            val numerator = i.toLong() * wav.sampleRate
            val sourceIndex = numerator / TARGET_SAMPLE_RATE
            val remainder = (numerator % TARGET_SAMPLE_RATE).toInt()
            val sample = when {
                sourceIndex >= lastFrame -> frames.at(lastFrame)
                remainder == 0 -> frames.at(sourceIndex)
                else -> {
                    val a = frames.at(sourceIndex)
                    val b = frames.at(sourceIndex + 1)
                    val value = a + ((b - a).toDouble() * remainder / TARGET_SAMPLE_RATE).roundToInt()
                    value.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                }
            }
            output[i] = sample.toShort()
        }
        if (frames.failed) return null
        completed = true
        return output
    } finally {
        frames.wipe()
        if (!completed) output.fill(0)
    }
}

private data class WavFormat(
    val sampleRate: Int,
    val channels: Int,
    val blockAlign: Int,
)

private fun parseFormat(bytes: ByteArray): WavFormat? {
    val audioFormat = u16(bytes, 0)
    val channels = u16(bytes, 2)
    val sampleRate = u32(bytes, 4)
    val byteRate = u32(bytes, 8)
    val blockAlign = u16(bytes, 12)
    val bitsPerSample = u16(bytes, 14)
    if (audioFormat != 1) return null
    if (channels != 1 && channels != 2) return null
    if (bitsPerSample != 16) return null
    if (sampleRate !in MIN_SOURCE_SAMPLE_RATE.toLong()..MAX_SOURCE_SAMPLE_RATE.toLong()) return null
    val expectedBlockAlign = channels * 2
    if (blockAlign != expectedBlockAlign) return null
    if (byteRate != sampleRate * expectedBlockAlign) return null
    return WavFormat(sampleRate.toInt(), channels, expectedBlockAlign)
}

private class FrameReader(
    private val reader: PlaybackReferenceReader,
    private val dataOffset: Long,
    private val totalFrames: Long,
    private val format: WavFormat,
) {
    private val chunkFrames = (READ_BUFFER_BYTES / format.blockAlign).coerceAtLeast(1)
    private val byteBuffer = ByteArray(chunkFrames * format.blockAlign)
    private val monoFrames = IntArray(chunkFrames)
    private var loadedStart = 0L
    private var loadedCount = 0
    var failed = false
        private set

    fun wipe() {
        byteBuffer.fill(0)
        monoFrames.fill(0)
    }

    fun at(frameIndex: Long): Int {
        if (failed || frameIndex < 0 || frameIndex >= totalFrames) return 0
        if (frameIndex < loadedStart || frameIndex >= loadedStart + loadedCount) {
            if (!load(frameIndex)) {
                failed = true
                return 0
            }
        }
        return monoFrames[(frameIndex - loadedStart).toInt()]
    }

    private fun load(frameIndex: Long): Boolean {
        val chunkStart = (frameIndex / chunkFrames) * chunkFrames
        val framesToRead = minOf(chunkFrames.toLong(), totalFrames - chunkStart).toInt()
        if (framesToRead <= 0) return false
        val byteCount = framesToRead * format.blockAlign
        val offset = dataOffset + chunkStart * format.blockAlign
        if (!readFully(reader, offset, byteBuffer, 0, byteCount)) return false
        for (i in 0 until framesToRead) {
            val base = i * format.blockAlign
            val left = s16(byteBuffer, base)
            monoFrames[i] = if (format.channels == 2) {
                (left + s16(byteBuffer, base + 2)) / 2
            } else {
                left
            }
        }
        loadedStart = chunkStart
        loadedCount = framesToRead
        return true
    }
}

private fun readFully(
    reader: PlaybackReferenceReader,
    offset: Long,
    buffer: ByteArray,
    byteOffset: Int,
    count: Int,
): Boolean {
    if (offset < 0 || count < 0 || byteOffset < 0 || byteOffset + count > buffer.size) return false
    var done = 0
    while (done < count) {
        val read = reader.readAt(offset + done, buffer, byteOffset + done, count - done)
        if (read <= 0 || read > count - done) return false
        done += read
    }
    return true
}

private fun matches(bytes: ByteArray, offset: Int, text: String): Boolean {
    if (offset < 0 || offset + text.length > bytes.size) return false
    for (i in text.indices) {
        if (bytes[offset + i].toInt() != text[i].code) return false
    }
    return true
}

private fun u16(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun s16(bytes: ByteArray, offset: Int): Int {
    val value = u16(bytes, offset)
    return if (value >= 0x8000) value - 0x10000 else value
}

private fun u32(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFFL) or
        ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFFL) shl 24)
