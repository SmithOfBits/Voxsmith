package com.smithofbits.voxsmith.core

interface InterruptionListener {
    val language: String

    fun onStatus(status: InterruptionStatus)

    fun onRecognized(
        text: String,
        detectionMs: Long,
        pauseMs: Long,
        recognitionMs: Long,
    ): Boolean
}

enum class InterruptionStage {
    IDLE,
    STARTING,
    MONITORING,
    VERIFYING,
    QUEUED,
    MUTED,
    UNAVAILABLE,
}

enum class InterruptionRoute { EARPIECE, SPEAKER, OTHER, BLUETOOTH_SCO, BLUETOOTH_LE }

enum class InterruptionFallback {
    UNSUPPORTED,
    ROUTE,
    REFERENCE,
    CAPTURE,
    SILENCED,
    RECOGNIZER,
    AUDIO_NOT_READ,
    ECHO,
    TIMEOUT,
}

data class InterruptionStatus(
    val stage: InterruptionStage = InterruptionStage.IDLE,
    val route: InterruptionRoute? = null,
    val aecAvailable: Boolean? = null,
    val aecActive: Boolean? = null,
    val fallback: InterruptionFallback? = null,
    val cpuMs: Long? = null,
    val monitoredMs: Long? = null,
)

data class InterruptionDiagnostics(
    val enabled: Boolean = false,
    val status: InterruptionStatus = InterruptionStatus(),
    val count: Int = 0,
    val detectionMs: Long? = null,
    val pauseMs: Long? = null,
    val recognitionMs: Long? = null,
    val cancellationMs: Long? = null,
)
