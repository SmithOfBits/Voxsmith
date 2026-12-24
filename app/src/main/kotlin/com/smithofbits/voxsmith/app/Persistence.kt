package com.smithofbits.voxsmith.app

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * App-private, no-backup encrypted settings storage. The whole settings payload (origin,
 * account, preferences, selected session id, and the credential slot) is sealed with the
 * Android Keystore AES-GCM [SecretCipher] before touching disk. All methods do disk/Keystore
 * I/O and must be called off the main thread. No method logs configuration or secrets.
 */
internal class AppConfigStorage(
    private val directory: File,
    private val cipher: SecretCipher,
) {
    constructor(context: Context, cipher: SecretCipher) : this(
        File((context.applicationContext ?: context).noBackupFilesDir, DIR_NAME),
        cipher,
    )

    private val configFile: File
        get() = File(directory, FILE_NAME)

    private val tempFile: File
        get() = File(directory, TEMP_FILE_NAME)

    fun load(): ConfigLoad {
        return try {
            if (!configFile.exists()) {
                ConfigLoad.Missing
            } else {
                val encrypted = configFile.readBytes()
                val plaintext = cipher.decrypt(encrypted, SettingsEnvelope.aad())
                if (plaintext == null) {
                    ConfigLoad.Corrupt
                } else {
                    val config = ConfigCodec.decode(plaintext)
                    if (config == null) ConfigLoad.Corrupt else ConfigLoad.Loaded(config)
                }
            }
        } catch (_: Exception) {
            ConfigLoad.Corrupt
        }
    }

    fun write(config: StoredConfig): Boolean {
        return try {
            if (!directory.exists() && !directory.mkdirs()) return false
            if (!directory.isDirectory) return false
            val plaintext = ConfigCodec.encode(config)
            val encrypted = cipher.encrypt(plaintext, SettingsEnvelope.aad()) ?: return false
            FileOutputStream(tempFile).use { stream ->
                stream.write(encrypted)
                stream.flush()
                stream.fd.sync()
            }
            if (!replaceConfigFile()) {
                runCatching { tempFile.delete() }
                return false
            }
            true
        } catch (_: Exception) {
            runCatching { tempFile.delete() }
            false
        }
    }

    /** Replaces the previous config without ever deleting it before the new file is in place. */
    private fun replaceConfigFile(): Boolean {
        if (tempFile.renameTo(configFile)) return true
        return try {
            Files.move(
                tempFile.toPath(),
                configFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (_: Exception) {
            try {
                Files.move(
                    tempFile.toPath(),
                    configFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun delete(): Boolean {
        return try {
            var cleaned = true
            if (tempFile.exists() && !tempFile.delete()) cleaned = false
            if (configFile.exists() && !configFile.delete()) cleaned = false
            cleaned
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        const val DIR_NAME = "voxsmith"
        const val FILE_NAME = "settings.bin"
        const val TEMP_FILE_NAME = "settings.bin.tmp"
    }
}
