package com.mobilerun.portal.skydive

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed AES-256-GCM encrypted storage for Skydive local memory.
 * Stored under noBackupFilesDir so Android/Samsung cloud backup never copies it.
 */
internal object SkydiveVault {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "mobilerun_skydive_memory_key_v1"
    private const val FILE_NAME = "skydive_memory_vault.enc"
    private const val MAGIC: Byte = 1
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    // Passphrase export format: [magic=2][16B salt][12B iv][ciphertext+tag]
    private const val EXPORT_MAGIC: Byte = 2
    private const val SALT_BYTES = 16
    private const val PBKDF2_ITERS = 120_000

    private fun vaultFile(context: Context): File =
        File(context.applicationContext.noBackupFilesDir, FILE_NAME)

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    }

    fun read(context: Context): String? {
        val file = vaultFile(context)
        if (!file.exists()) return null
        return runCatching {
            val raw = file.readBytes()
            if (raw.size <= 1 + IV_BYTES || raw[0] != MAGIC) return null
            val iv = raw.copyOfRange(1, 1 + IV_BYTES)
            val ct = raw.copyOfRange(1 + IV_BYTES, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    fun write(context: Context, plaintext: String): Boolean {
        val file = vaultFile(context)
        val tmp = File(file.parentFile, "$FILE_NAME.tmp")
        return runCatching {
            file.parentFile?.mkdirs()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val out = ByteArray(1 + iv.size + ct.size)
            out[0] = MAGIC
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
            tmp.writeBytes(out)
            if (!tmp.renameTo(file)) {
                file.writeBytes(out)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    fun wipe(context: Context) {
        runCatching {
            val file = vaultFile(context)
            if (file.exists()) file.delete()
            File(file.parentFile, "$FILE_NAME.tmp").delete()
        }
    }

    fun isPresent(context: Context): Boolean = vaultFile(context).exists()

    /** Encrypts an exported backup string with a user-chosen passphrase (PBKDF2 + AES-256-GCM). */
    fun encryptWithPassphrase(plaintext: String, passphrase: CharArray): ByteArray {
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(rng::nextBytes)
        val iv = ByteArray(IV_BYTES).also(rng::nextBytes)
        val spec = PBEKeySpec(passphrase, salt, PBKDF2_ITERS, 256)
        val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val key = SecretKeySpec(keyBytes, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val out = ByteArray(1 + SALT_BYTES + IV_BYTES + ct.size)
        out[0] = EXPORT_MAGIC
        System.arraycopy(salt, 0, out, 1, SALT_BYTES)
        System.arraycopy(iv, 0, out, 1 + SALT_BYTES, IV_BYTES)
        System.arraycopy(ct, 0, out, 1 + SALT_BYTES + IV_BYTES, ct.size)
        spec.clearPassword()
        keyBytes.fill(0)
        return out
    }
}
