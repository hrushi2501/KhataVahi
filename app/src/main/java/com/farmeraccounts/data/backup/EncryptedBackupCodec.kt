package com.farmeraccounts.data.backup

import java.io.*
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Versioned portable encryption. Header is authenticated; parameters are bounded before key derivation. */
object EncryptedBackupCodec {
    private val magic = "KVBACK01".toByteArray(Charsets.US_ASCII)
    private const val ITERATIONS = 600_000
    const val MAX_ENCRYPTED_BYTES = 256L * 1024 * 1024

    fun encrypt(output: OutputStream, password: CharArray, writePayload: (OutputStream) -> Unit) {
        validatePassword(password)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val header = ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use {
            it.write(magic); it.writeInt(1); it.writeInt(ITERATIONS); it.write(salt); it.write(nonce)
        }}.toByteArray()
        output.write(header)
        val cipher = cipher(Cipher.ENCRYPT_MODE,password,salt,nonce,ITERATIONS,header)
        CipherOutputStream(output,cipher).use(writePayload)
    }

    /** Caller must not trust or parse destination until this returns: GCM verifies at end of stream. */
    fun decrypt(input: InputStream, output: OutputStream, password: CharArray) {
        validatePassword(password)
        // Bound ciphertext bytes before decryption, not only the emitted plaintext.
        val limited = object : FilterInputStream(input) {
            var consumed = 0L
            override fun read(): Int {
                val value = super.read()
                if (value >= 0) { consumed++; require(consumed <= MAX_ENCRYPTED_BYTES) { "Backup is too large" } }
                return value
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                val count = `in`.read(bytes, offset, length)
                if (count > 0) { consumed += count; require(consumed <= MAX_ENCRYPTED_BYTES) { "Backup is too large" } }
                return count
            }
        }
        val header = ByteArray(44)
        DataInputStream(limited).readFully(header)
        val data = DataInputStream(ByteArrayInputStream(header))
        val found = ByteArray(8).also(data::readFully)
        require(found.contentEquals(magic) && data.readInt() == 1) { "Unsupported backup format" }
        val iterations = data.readInt()
        require(iterations in ITERATIONS..2_000_000) { "Unsupported recovery work factor" }
        val salt = ByteArray(16).also(data::readFully)
        val nonce = ByteArray(12).also(data::readFully)
        val cipher = cipher(Cipher.DECRYPT_MODE,password,salt,nonce,iterations,header)
        var total = 44L
        CipherInputStream(limited,cipher).use { encrypted ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = encrypted.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_ENCRYPTED_BYTES) { "Backup is too large" }
                output.write(buffer,0,count)
            }
        }
        output.flush()
    }

    private fun validatePassword(password: CharArray) {
        require(Character.codePointCount(password,0,password.size) in 12..128) { "Use a recovery password of 12–128 characters" }
    }

    private fun cipher(mode: Int, password: CharArray, salt: ByteArray, nonce: ByteArray, iterations: Int, header: ByteArray): Cipher {
        val spec = PBEKeySpec(password,salt,iterations,256)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode,SecretKeySpec(key,"AES"),GCMParameterSpec(128,nonce))
                updateAAD(header)
            }
        } finally { key.fill(0) }
    }
}
