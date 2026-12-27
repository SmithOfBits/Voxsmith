package com.smithofbits.voxsmith.voice

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.smithofbits.voxsmith.core.VoiceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
    private val beforePlayback: suspend () -> Unit = {},
    private val onBluetoothRecovered: () -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var sink: ParcelFileDescriptor? = null
    private var player: MediaPlayer? = null
    private var onCompleted: (() -> Unit)? = null
    private var onFailed: ((VoiceFailure) -> Unit)? = null
    private var started = false
    private var playbackStarted = false
    private var pausedForInterruption = false
    private var gateAction: GateAction? = null
    private var bluetoothRecoveryUsed = false
    private var released = false

    private enum class GateAction { START, RESUME, RECOVER_BLUETOOTH }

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
     * [beforePlayback] runs on a main-immediate coroutine immediately before `MediaPlayer.start()`
     * for route checks; a delayed confirmation is cancelled by [release], and [onStarted] runs
     * after `MediaPlayer.start()` succeeds.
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
     * actually started, after completion or release, while a route gate is pending (so a new
     * pause cannot race a resume or recovery), or when the player refuses to pause. Repeated
     * pauses while already paused are idempotent successes.
     */
    fun pauseForInterruption(): Boolean {
        if (released || !playbackStarted) return false
        if (gateAction != null) return false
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
     * released audio and never invokes [onStarted] again. [beforePlayback] runs first on a
     * main-immediate coroutine so an idle communication mode/route is reasserted, and the
     * current player is rechecked before resuming. Returns true for immediate success or when a
     * delayed route confirmation was accepted; duplicate calls while waiting return true without
     * starting another request. A real failure is delivered once through `onFailed` and closes
     * the player and sink. If the player cannot resume, it fails visibly instead of leaving
     * playback waiting indefinitely.
     */
    fun resumeAfterInterruption(): Boolean {
        if (released || !playbackStarted || !pausedForInterruption) return false
        if (gateAction == GateAction.RESUME) return true
        if (gateAction != null) return false
        val current = player
        if (current == null) {
            pausedForInterruption = false
            fail(VoiceFailure(PLAYBACK_ERROR))
            return false
        }
        launchGuardedPlayback(current, GateAction.RESUME, beforePlayback)
        return !released
    }

    /**
     * Handles one explicit Bluetooth route fallback for this active playback: pauses the real
     * player immediately, runs [confirm] inline on the main-immediate gate (never the normal
     * [beforePlayback] check), and resumes the same player once if confirmation succeeds. A
     * repeated attempt, unsafe state, failed pause, or confirmation failure releases playback
     * with a route-specific failure. Returns false only when there is no active playback.
     */
    fun recoverBluetoothPlayback(
        allowRecovery: Boolean = true,
        confirm: suspend () -> Unit,
    ): Boolean {
        if (released || !playbackStarted) return false
        if (!allowRecovery || bluetoothRecoveryUsed || gateAction != null || pausedForInterruption) {
            return failRouteRecovery()
        }
        val current = player ?: return failRouteRecovery()
        val paused = try {
            if (!current.isPlaying) {
                false
            } else {
                current.pause()
                true
            }
        } catch (_: Exception) {
            false
        }
        if (!paused) return failRouteRecovery()
        bluetoothRecoveryUsed = true
        pausedForInterruption = true
        launchGuardedPlayback(current, GateAction.RECOVER_BLUETOOTH, confirm)
        return true
    }

    private fun failRouteRecovery(): Boolean {
        fail(gateFailure(GateAction.RECOVER_BLUETOOTH))
        return true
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
        gateAction = null
        pausedForInterruption = false
        onCompleted = null
        onFailed = null
        scope.cancel()
        player?.let { runCatching { it.release() } }
        player = null
        sink?.let { runCatching { it.close() } }
        sink = null
    }

    private fun handlePrepared(mp: MediaPlayer) {
        val currentPlayer = player
        if (released || playbackStarted || gateAction != null || currentPlayer == null || currentPlayer !== mp) return
        launchGuardedPlayback(currentPlayer, GateAction.START, beforePlayback)
    }

    private fun launchGuardedPlayback(
        current: MediaPlayer,
        action: GateAction,
        gate: suspend () -> Unit,
    ) {
        gateAction = action
        // UNDISPATCHED starts inline on main even inside an active Main.immediate event loop,
        // so immediate success/failure is observable synchronously; later resumption stays Main.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                gate()
            } catch (_: CancellationException) {
                gateAction = null
                if (!released && isActive) {
                    if (action != GateAction.START) pausedForInterruption = false
                    fail(gateFailure(action))
                }
                return@launch
            } catch (e: Exception) {
                gateAction = null
                if (action != GateAction.START) pausedForInterruption = false
                fail(e as? VoiceFailure ?: gateFailure(action))
                return@launch
            }
            gateAction = null
            if (released) return@launch
            when (action) {
                GateAction.START ->
                    if (playbackStarted || player !== current) return@launch
                GateAction.RESUME, GateAction.RECOVER_BLUETOOTH ->
                    if (!playbackStarted || !pausedForInterruption || player !== current) {
                        pausedForInterruption = false
                        fail(gateFailure(action))
                        return@launch
                    }
            }
            try {
                current.start()
                when (action) {
                    GateAction.START -> {
                        playbackStarted = true
                        onStarted()
                    }
                    GateAction.RESUME -> pausedForInterruption = false
                    GateAction.RECOVER_BLUETOOTH -> {
                        pausedForInterruption = false
                        runCatching { onBluetoothRecovered() }
                    }
                }
            } catch (e: Exception) {
                if (action != GateAction.START) pausedForInterruption = false
                fail(e as? VoiceFailure ?: gateFailure(action))
            }
        }
    }

    private fun gateFailure(action: GateAction): VoiceFailure = when (action) {
        GateAction.START -> VoiceFailure(PLAYBACK_START_ERROR)
        GateAction.RESUME -> VoiceFailure(PLAYBACK_ERROR)
        GateAction.RECOVER_BLUETOOTH -> VoiceFailure(SELECTED_ROUTE_UNAVAILABLE_ERROR)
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
