package com.smithofbits.voxsmith.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface SecretCipher {
    fun encrypt(plaintext: String, aad: ByteArray): ByteArray?
    fun decrypt(blob: ByteArray, aad: ByteArray): String?
    /** Removes the key and returns true only when the alias is verified absent afterwards. */
    fun deleteKey(): Boolean
}

/**
 * AES-256-GCM protection using a non-exportable Android Keystore key for both the encrypted
 * settings envelope and the inner credential slot. A random IV is generated for every
 * encryption; failures return null and never log secrets.
 */
internal class AndroidKeystoreCipher(
    private val alias: String = DEFAULT_ALIAS,
) : SecretCipher {

    @Synchronized
    override fun encrypt(plaintext: String, aad: ByteArray): ByteArray? {
        val key = getOrCreateKey() ?: return null
        var plaintextBytes: ByteArray? = null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad)
            plaintextBytes = plaintext.toByteArray(Charsets.UTF_8)
            val ciphertext = cipher.doFinal(plaintextBytes)
            CredentialBlob.encode(cipher.iv, ciphertext)
        } catch (_: Exception) {
            null
        } finally {
            plaintextBytes?.fill(0)
        }
    }

    @Synchronized
    override fun decrypt(blob: ByteArray, aad: ByteArray): String? {
        val parts = CredentialBlob.decode(blob) ?: return null
        val key = getOrCreateKey() ?: return null
        var plaintextBytes: ByteArray? = null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, parts.iv))
            cipher.updateAAD(aad)
            val decrypted = cipher.doFinal(parts.ciphertext)
            plaintextBytes = decrypted
            String(decrypted, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        } finally {
            plaintextBytes?.fill(0)
        }
    }

    @Synchronized
    override fun deleteKey(): Boolean {
        return try {
            val keyStore = loadKeyStore() ?: return false
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
            val verified = loadKeyStore() ?: return false
            !verified.containsAlias(alias)
        } catch (_: Exception) {
            false
        }
    }

    private fun loadKeyStore(): KeyStore? {
        return try {
            KeyStore.getInstance(PROVIDER).apply { load(null) }
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrCreateKey(): SecretKey? {
        val keyStore = loadKeyStore() ?: return null
        return try {
            val existing = keyStore.getKey(alias, null)
            if (existing is SecretKey) return existing
            if (existing != null) return null
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            generator.init(spec)
            generator.generateKey()
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val DEFAULT_ALIAS = "voxsmith.credentials.v1"
        private const val PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
    }
}
