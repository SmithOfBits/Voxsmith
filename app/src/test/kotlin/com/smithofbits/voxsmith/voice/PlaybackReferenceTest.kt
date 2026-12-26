package com.smithofbits.voxsmith.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PlaybackReferenceTest {
    private class MemoryReader(
        private val bytes: ByteArray,
        private val maxRead: Int = Int.MAX_VALUE,
        private val errorAt: Long? = null,
    ) : PlaybackReferenceReader {
        override val size: Long = bytes.size.toLong()

        override fun readAt(offset: Long, buffer: ByteArray, byteOffset: Int, byteCount: Int): Int {
            if (offset < 0 || offset >= size) return 0
            if (errorAt != null && offset + byteCount > errorAt) return -1
            val start = offset.toInt()
            val available = minOf(byteCount, maxRead, bytes.size - start)
            if (available <= 0) return 0
            System.arraycopy(bytes, start, buffer, byteOffset, available)
            return available
        }
    }

    private class SparseReader(
        private val prefix: ByteArray,
        override val size: Long,
    ) : PlaybackReferenceReader {
        override fun readAt(offset: Long, buffer: ByteArray, byteOffset: Int, byteCount: Int): Int {
            if (offset < 0 || offset >= size) return 0
            val count = minOf(byteCount.toLong(), size - offset).toInt()
            if (count <= 0) return 0
            for (i in 0 until count) {
                val position = offset + i
                buffer[byteOffset + i] =
                    if (position < prefix.size) prefix[position.toInt()] else 0.toByte()
            }
            return count
        }
    }

    private class SizedReader(override val size: Long) : PlaybackReferenceReader {
        override fun readAt(offset: Long, buffer: ByteArray, byteOffset: Int, byteCount: Int): Int = 0
    }

    private class RetainingReader(
        private val bytes: ByteArray,
        private val errorAt: Long? = null,
        private val throwAt: Long? = null,
    ) : PlaybackReferenceReader {
        override val size: Long = bytes.size.toLong()
        val scratch = ArrayList<ByteArray>()

        override fun readAt(offset: Long, buffer: ByteArray, byteOffset: Int, byteCount: Int): Int {
            if (buffer.size > 64 && scratch.none { it === buffer }) scratch.add(buffer)
            if (throwAt != null && offset + byteCount > throwAt) {
                throw IllegalStateException("read failure")
            }
            if (offset < 0 || offset >= size) return 0
            if (errorAt != null && offset + byteCount > errorAt) return -1
            val start = offset.toInt()
            val available = minOf(byteCount, bytes.size - start)
            if (available <= 0) return 0
            System.arraycopy(bytes, start, buffer, byteOffset, available)
            return available
        }
    }

    @Test
    fun mono16kPcmPassesThroughExactlyEvenWithShortReads() {
        val samples = shorts(0, 1, -1, 1234, -1234, 32767, -32768)
        val bytes = wavFile(pcm16(samples))
        val decoded = requireNotNull(decodePlaybackReference(MemoryReader(bytes)))
        assertArrayEquals(samples, decoded)
        val chunked = requireNotNull(decodePlaybackReference(MemoryReader(bytes, maxRead = 5)))
        assertArrayEquals(samples, chunked)
    }

    @Test
    fun stereoPcmIsMixedToMono() {
        val pcm = pcm16Interleaved(
            listOf(
                1000 to 3000,
                -1000 to -3000,
                32767 to 32767,
                -32768 to -32768,
            )
        )
        val decoded = requireNotNull(
            decodePlaybackReference(MemoryReader(wavFile(pcm, channels = 2)))
        )
        assertArrayEquals(shorts(2000, -2000, 32767, -32768), decoded)
    }

    @Test
    fun eightKilohertzMonoIsLinearlyUpsampledTo16k() {
        val decoded = requireNotNull(
            decodePlaybackReference(
                MemoryReader(wavFile(pcm16(shorts(0, 3000, 6000)), sampleRate = 8_000))
            )
        )
        assertArrayEquals(shorts(0, 1500, 3000, 4500, 6000, 6000), decoded)
    }

    @Test
    fun fortyEightKilohertzStereoIsMixedAndDownsampledTo16k() {
        val pcm = pcm16Interleaved(
            listOf(
                0 to 0,
                1000 to 1000,
                2000 to 2000,
                3000 to 3000,
                4000 to 4000,
                5000 to 5000,
            )
        )
        val decoded = requireNotNull(
            decodePlaybackReference(
                MemoryReader(wavFile(pcm, sampleRate = 48_000, channels = 2))
            )
        )
        assertArrayEquals(shorts(0, 3000), decoded)
    }

    @Test
    fun skipsUnknownEvenAndPaddedChunks() {
        val pcm = pcm16(shorts(10, 20))
        val bytes = wavFile(
            pcm,
            extraChunks = listOf(
                "LIST" to byteArrayOf(1, 2, 3),
                "JUNK" to byteArrayOf(4, 5, 6, 7),
            ),
        )
        val decoded = requireNotNull(decodePlaybackReference(MemoryReader(bytes)))
        assertArrayEquals(shorts(10, 20), decoded)
    }

    @Test
    fun rejectsMalformedOrUnsupportedWav() {
        val pcm = pcm16(shorts(1, 2, 3, 4))
        val valid = wavFile(pcm)
        val cases = listOf(
            "short header" to ByteArray(8),
            "bad riff" to mutate(valid, 0, 'X'.code.toByte()),
            "bad wave" to mutate(valid, 8, 'X'.code.toByte()),
            "small riff size" to mutateInt(valid, 4, 10),
            "float format" to wavFile(pcm, audioFormat = 3),
            "8-bit" to wavFile(pcm, bitsPerSample = 8, blockAlign = 1, byteRate = 16_000),
            "24-bit" to wavFile(pcm, bitsPerSample = 24, blockAlign = 3, byteRate = 48_000),
            "3 channels" to wavFile(pcm, channels = 3, blockAlign = 6, byteRate = 96_000),
            "low rate" to wavFile(pcm, sampleRate = 7_999, byteRate = 15_998),
            "high rate" to wavFile(pcm, sampleRate = 48_001, byteRate = 96_002),
            "bad block align" to wavFile(pcm, blockAlign = 4, byteRate = 64_000),
            "bad byte rate" to wavFile(pcm, byteRate = 12_345),
            "unaligned data" to wavFile(byteArrayOf(1, 2, 3)),
            "empty data" to wavFile(ByteArray(0)),
            "truncated data" to valid.copyOf(valid.size - 2),
            "missing fmt" to wavFile(pcm, includeFmt = false),
            "missing data" to wavFile(pcm, includeData = false),
            "data before fmt" to wavFile(pcm, dataFirst = true),
            "huge chunk size" to mutateInt(valid, 40, 0x00FF_FFFF),
        )
        for ((name, bytes) in cases) {
            assertNull(name, decodePlaybackReference(MemoryReader(bytes)))
        }
    }

    @Test
    fun returnsNullOnReadFailure() {
        val bytes = wavFile(pcm16(shorts(1, 2, 3, 4)))
        assertNull(decodePlaybackReference(MemoryReader(bytes, errorAt = 40L)))
        assertNull(decodePlaybackReference(MemoryReader(bytes, errorAt = 48L)))
    }

    @Test
    fun wipesFrameReaderScratchAfterSuccessfulDecodeWithoutAlteringOutput() {
        val samples = shorts(1000, -2000, 3000, -4000)
        val reader = RetainingReader(wavFile(pcm16(samples)))
        val decoded = requireNotNull(decodePlaybackReference(reader))
        assertArrayEquals(samples, decoded)
        assertScratchCleared(reader)
    }

    @Test
    fun wipesFrameReaderScratchAfterFailedRead() {
        val reader = RetainingReader(
            wavFile(pcm16(ShortArray(8_193) { 1 })),
            errorAt = 44L + 16_384L,
        )
        assertNull(decodePlaybackReference(reader))
        assertScratchCleared(reader)
    }

    @Test
    fun wipesFrameReaderScratchWhenReadThrows() {
        val reader = RetainingReader(
            wavFile(pcm16(ShortArray(8_193) { 1 })),
            throwAt = 44L + 16_384L,
        )
        try {
            decodePlaybackReference(reader)
            fail("expected read exception")
        } catch (_: IllegalStateException) {
        }
        assertScratchCleared(reader)
    }

    private fun assertScratchCleared(reader: RetainingReader) {
        assertEquals(1, reader.scratch.size)
        assertTrue(reader.scratch.single().all { it.toInt() == 0 })
    }

    @Test
    fun enforcesMaximumReferenceDurationAndSize() {
        val maxFrames = 180L * 8_000
        val valid = requireNotNull(
            decodePlaybackReference(sparseWav(8_000, 1, maxFrames))
        )
        assertEquals(180 * 16_000, valid.size)
        assertTrue(valid.all { it.toInt() == 0 })
        assertNull(decodePlaybackReference(sparseWav(8_000, 1, maxFrames + 1)))
        assertNull(decodePlaybackReference(SizedReader(ReplyPlayback.MAX_AUDIO_BYTES + 1)))
    }

    private fun wavFile(
        pcm: ByteArray,
        sampleRate: Int = 16_000,
        channels: Int = 1,
        bitsPerSample: Int = 16,
        audioFormat: Int = 1,
        blockAlign: Int = channels * (bitsPerSample / 8),
        byteRate: Int = sampleRate * blockAlign,
        extraChunks: List<Pair<String, ByteArray>> = emptyList(),
        includeFmt: Boolean = true,
        includeData: Boolean = true,
        dataFirst: Boolean = false,
    ): ByteArray {
        val fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(audioFormat.toShort())
            .putShort(channels.toShort())
            .putInt(sampleRate)
            .putInt(byteRate)
            .putShort(blockAlign.toShort())
            .putShort(bitsPerSample.toShort())
            .array()
        val chunks = ArrayList<Pair<String, ByteArray>>()
        if (dataFirst) {
            if (includeData) chunks.add("data" to pcm)
            if (includeFmt) chunks.add("fmt " to fmt)
        } else {
            if (includeFmt) chunks.add("fmt " to fmt)
            chunks.addAll(extraChunks)
            if (includeData) chunks.add("data" to pcm)
        }
        val bodySize = chunks.sumOf { 8 + it.second.size + (it.second.size and 1) }
        val out = ByteBuffer.allocate(12 + bodySize).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray())
        out.putInt(4 + bodySize)
        out.put("WAVE".toByteArray())
        for ((id, body) in chunks) {
            out.put(id.toByteArray())
            out.putInt(body.size)
            out.put(body)
            if ((body.size and 1) == 1) out.put(0.toByte())
        }
        return out.array()
    }

    private fun pcm16(samples: ShortArray): ByteArray {
        val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) buffer.putShort(sample)
        return buffer.array()
    }

    private fun pcm16Interleaved(frames: List<Pair<Int, Int>>): ByteArray {
        val buffer = ByteBuffer.allocate(frames.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for ((left, right) in frames) {
            buffer.putShort(left.toShort())
            buffer.putShort(right.toShort())
        }
        return buffer.array()
    }

    private fun shorts(vararg values: Int): ShortArray =
        ShortArray(values.size) { values[it].toShort() }

    private fun sparseWav(rate: Int, channels: Int, frames: Long): SparseReader {
        val blockAlign = channels * 2
        val dataBytes = frames * blockAlign
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt((36 + dataBytes).toInt()).put("WAVE".toByteArray())
            .put("fmt ".toByteArray()).putInt(16)
            .putShort(1.toShort()).putShort(channels.toShort())
            .putInt(rate).putInt(rate * blockAlign)
            .putShort(blockAlign.toShort()).putShort(16.toShort())
            .put("data".toByteArray()).putInt(dataBytes.toInt()).array()
        return SparseReader(header, 44L + dataBytes)
    }

    private fun mutate(bytes: ByteArray, index: Int, value: Byte): ByteArray =
        bytes.copyOf().also { it[index] = value }

    private fun mutateInt(bytes: ByteArray, offset: Int, value: Int): ByteArray =
        bytes.copyOf().also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
        }
}
