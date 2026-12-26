package com.smithofbits.voxsmith.voice

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.smithofbits.voxsmith.core.VoiceFailure

/**
 * App-owned playback for one synthesized offline reply.
 *
 * System TTS playback belongs to the TTS service UID; on Android 17 that assignment can have
 * its voice-communication route marked inactive about six seconds after a device selection.
 * Synthesizing into an anonymous memfd (volatile RAM only, never a disk file) and playing the
 * result with our own MediaPlayer keeps playback under Voxsmith's UID and AudioAttributes.
 *
 * Main-thread confined. One instance handles one reply: [openSink] creates the RAM sink,
 * [start] validates its size and starts asynchronous MediaPlayer playback, and [release]
 * releases the player and closes the sink descriptor exactly once. Callbacks are delivered on
 * the main thread and dropped after [release].
 */
internal class ReplyPlayback(
    private val attributes: AudioAttributes,
    private val onStarted: () -> Unit = {},
    private val beforePlayback: () -> Unit = {},
) {
    private var sink: ParcelFileDescriptor? = null
    private var player: MediaPlayer? = null
    private var onCompleted: (() -> Unit)? = null
    private var onFailed: ((VoiceFailure) -> Unit)? = null
    private var started = false
    private var playbackStarted = false
    private var pausedForInterruption = false
    private var released = false

    /**
     * Creates this reply's anonymous RAM-backed sink. The raw memfd descriptor is closed in
     * the finally block; the returned descriptor owns a duplicate and is closed by [release].
     */
    fun openSink(): ParcelFileDescriptor? {
        if (released || sink != null) return null
        val created = createAnonymousSink() ?: return null
        sink = created
        return created
    }

    /**
     * Starts playback from the sink after TTS synthesis completes. Exactly one completion or
     * failure callback is delivered on the main thread unless [release] supersedes it first.
     * [beforePlayback] runs immediately before `MediaPlayer.start()` for route checks, and
     * [onStarted] runs after `MediaPlayer.start()` succeeds.
     */
    fun start(onCompleted: () -> Unit, onFailed: (VoiceFailure) -> Unit) {
        if (released || started) return
        started = true
        this.onCompleted = onCompleted
        this.onFailed = onFailed

        val currentSink = sink
        if (currentSink == null) {
            fail(VoiceFailure(PLAYBACK_START_ERROR))
            return
        }
        val size = runCatching { currentSink.statSize }.getOrDefault(-1L)
        if (size !in 1L..MAX_AUDIO_BYTES) {
            fail(VoiceFailure(PLAYBACK_START_ERROR))
            return
        }
        try {
            val created = MediaPlayer()
            player = created
            created.setAudioAttributes(attributes)
            created.setOnPreparedListener { mp -> handlePrepared(mp) }
            created.setOnCompletionListener { mp -> handleCompletion(mp) }
            created.setOnErrorListener { mp, _, _ ->
                handlePlayerError(mp)
                true
            }
            created.setDataSource(currentSink.fileDescriptor, 0L, size)
            created.prepareAsync()
        } catch (e: Exception) {
            fail(e as? VoiceFailure ?: VoiceFailure(PLAYBACK_START_ERROR))
        }
    }

    /**
     * Pauses the real player for interruption monitoring. Returns false before playback has
     * actually started, after completion or release, or when the player refuses to pause.
     * Repeated pauses while already paused are idempotent successes.
     */
    fun pauseForInterruption(): Boolean {
        if (released || !playbackStarted) return false
        if (pausedForInterruption) return true
        val current = player ?: return false
        return try {
            if (!current.isPlaying) return false
            current.pause()
            pausedForInterruption = true
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Resumes the same paused player after an interruption. Never restarts completed or
     * released audio and never invokes [onStarted] again. [beforePlayback] runs first so an
     * idle communication mode/route is reasserted, and the current player is rechecked before
     * resuming. If the player cannot resume, it fails visibly instead of leaving playback
     * waiting indefinitely.
     */
    fun resumeAfterInterruption(): Boolean {
        if (released || !playbackStarted || !pausedForInterruption) return false
        val current = player
        if (current == null) {
            pausedForInterruption = false
            fail(VoiceFailure(PLAYBACK_ERROR))
            return false
        }
        return try {
            beforePlayback()
            if (released) return false
            if (!pausedForInterruption || player !== current) {
                pausedForInterruption = false
                fail(VoiceFailure(PLAYBACK_ERROR))
                return false
            }
            current.start()
            pausedForInterruption = false
            true
        } catch (e: Exception) {
            pausedForInterruption = false
            fail(e as? VoiceFailure ?: VoiceFailure(PLAYBACK_ERROR))
            false
        }
    }

    /** Real player position in ms after playback started; null when unavailable or released. */
    fun positionMs(): Int? {
        if (released || !playbackStarted) return null
        val current = player ?: return null
        return try {
            current.currentPosition.coerceAtLeast(0)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Returns a duplicate of the synthesized RAM sink for reference extraction once playback
     * has actually started. Callers must close it; reads should use explicit offsets (pread)
     * so the shared file offset is not disturbed.
     */
    fun referenceSource(): ParcelFileDescriptor? {
        if (released || !playbackStarted) return null
        val currentSink = sink ?: return null
        return try {
            val fd = currentSink.fileDescriptor
            if (!fd.valid()) return null
            ParcelFileDescriptor.dup(fd)
        } catch (_: Exception) {
            null
        }
    }

    /** Releases the player and closes the sink; safe to call repeatedly. */
    fun release() {
        if (released) return
        released = true
        pausedForInterruption = false
        onCompleted = null
        onFailed = null
        player?.let { runCatching { it.release() } }
        player = null
        sink?.let { runCatching { it.close() } }
        sink = null
    }

    private fun handlePrepared(mp: MediaPlayer) {
        val currentPlayer = player
        if (released || playbackStarted || currentPlayer == null || currentPlayer !== mp) return
        try {
            beforePlayback()
            if (released || playbackStarted || player !== currentPlayer) return
            currentPlayer.start()
            playbackStarted = true
            onStarted()
        } catch (e: Exception) {
            fail(e as? VoiceFailure ?: VoiceFailure(PLAYBACK_START_ERROR))
        }
    }

    private fun handleCompletion(mp: MediaPlayer) {
        if (released || player !== mp) return
        val callback = onCompleted
        release()
        callback?.invoke()
    }

    private fun handlePlayerError(mp: MediaPlayer) {
        if (released || player !== mp) return
        fail(VoiceFailure(PLAYBACK_ERROR))
    }

    private fun fail(failure: VoiceFailure) {
        if (released) return
        val callback = onFailed
        release()
        callback?.invoke(failure)
    }

    private fun createAnonymousSink(): ParcelFileDescriptor? {
        val raw = try {
            Os.memfd_create(MEMFD_NAME, OsConstants.MFD_CLOEXEC)
        } catch (_: Exception) {
            return null
        }
        return try {
            ParcelFileDescriptor.dup(raw)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { Os.close(raw) }
        }
    }

    companion object {
        private const val PLAYBACK_START_ERROR = "Speech playback couldn't start. Try again."
        private const val PLAYBACK_ERROR = "Speech playback failed. Try again."
        // Bounds accepted audio; the 180 s timeout worst case at 48 kHz stereo 16-bit is ~34 MiB.
        internal const val MAX_AUDIO_BYTES = 64L * 1024 * 1024
        private const val MEMFD_NAME = "voxsmith-reply"
    }
}
