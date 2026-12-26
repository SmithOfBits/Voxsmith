package com.smithofbits.voxsmith.voice

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Process

/**
 * Shared fail-closed Android microphone authorization checks used by both the call view model
 * and the ordinary recognition adapter. Every check treats missing services or thrown errors as
 * denied/muted.
 */
internal object MicrophoneAccess {
    fun hasRecordAudioPermission(context: Context): Boolean =
        runCatching {
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    fun hasRecordAudioAppOp(context: Context): Boolean {
        val ops = runCatching { context.getSystemService(AppOpsManager::class.java) }.getOrNull()
            ?: return false
        val mode = runCatching {
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_RECORD_AUDIO,
                Process.myUid(),
                context.packageName,
            )
        }.getOrNull() ?: return false
        return mode == AppOpsManager.MODE_ALLOWED ||
            mode == AppOpsManager.MODE_FOREGROUND ||
            mode == AppOpsManager.MODE_DEFAULT
    }

    fun isMicrophoneGloballyMuted(context: Context): Boolean {
        val manager = runCatching { context.getSystemService(AudioManager::class.java) }
            .getOrNull() ?: return true
        return runCatching { manager.isMicrophoneMute }.getOrDefault(true)
    }
}
