package com.farmeraccounts.data.backup

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class EncryptedBackupCodecTest {
    private val password = "ગુજરાતી  password".toCharArray()
    private fun encode(content: String): ByteArray = ByteArrayOutputStream().also { out ->
        EncryptedBackupCodec.encrypt(out,password.copyOf()) { it.write(content.toByteArray(Charsets.UTF_8)) }
    }.toByteArray()

    @Test fun `round trip with Unicode preserves data and randomizes ciphertext`() {
        val one = encode("ગણતરી ₹100")
        val two = encode("ગણતરી ₹100")
        assertFalse(one.contentEquals(two))
        val output = ByteArrayOutputStream()
        EncryptedBackupCodec.decrypt(ByteArrayInputStream(one),output,password.copyOf())
        assertEquals("ગણતરી ₹100",output.toString("UTF-8"))
    }

    @Test fun `wrong password tampering and truncation fail authentication`() {
        val encrypted = encode("important ledger")
        for ((data, key) in listOf(
            encrypted to "wrong password value".toCharArray(),
            encrypted.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() } to password.copyOf(),
            encrypted.copyOf(encrypted.size - 3) to password.copyOf()
        )) {
            try {
                EncryptedBackupCodec.decrypt(ByteArrayInputStream(data),ByteArrayOutputStream(),key)
                fail("Unauthenticated archive was accepted")
            } catch (_: Exception) { }
        }
    }
}
