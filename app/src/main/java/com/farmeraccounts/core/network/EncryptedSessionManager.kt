package com.farmeraccounts.core.network

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.farmeraccounts.domain.repository.AuthFailure
import com.farmeraccounts.domain.repository.AuthFailureCode
import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.SettingsSessionManager
import io.github.jan.supabase.auth.user.UserSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** SDK session storage. No token, key material or provider error is written to logs. */
internal class EncryptedSessionManager(
    private val file: AtomicFile,
    private val key: () -> SecretKey,
    private val legacy: () -> SessionManager,
    private val preferences: OwnerAuthPreferences,
    private val boundOwner: suspend () -> String?
) : SessionManager {
    private val mutex = Mutex()
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    @Volatile var storageUnavailable: Boolean = false
        private set

    override suspend fun loadSession(): UserSession? = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                if (!preferences.enabled()) return@withLock null
                val session = if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
                    val bytes = file.openRead().use { input ->
                        val bytes = input.readBytesBounded(MAX_BYTES)
                        require(bytes.size > HEADER.size + IV_BYTES + TAG_BYTES) { "Invalid secure session" }
                        bytes
                    }
                    require(bytes.copyOfRange(0, HEADER.size).contentEquals(HEADER)) { "Invalid secure session" }
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(HEADER.size, HEADER.size + IV_BYTES)))
                    cipher.updateAAD(HEADER)
                    json.decodeFromString<UserSession>(cipher.doFinal(bytes, HEADER.size + IV_BYTES, bytes.size - HEADER.size - IV_BYTES).toString(Charsets.UTF_8))
                } else if (!preferences.migrated()) {
                    val prior = legacy().loadSession() ?: return@withLock null
                    validateOwner(prior)
                    saveEncrypted(prior) // Never remove the legacy copy before this succeeds.
                    preferences.markMigrated()
                    legacy().deleteSession()
                    prior
                } else return@withLock null
                validateOwner(session)
                storageUnavailable = false
                session
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Loading must terminate SDK initialization even when Keystore is unavailable.
                // Keep legacy data on failed migration, but never fall back to it after migration.
                storageUnavailable = true
                preferences.setEnabled(false)
                null
            }
        }
    }

    override suspend fun saveSession(session: UserSession) = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(preferences.enabled()) { "Cloud authorization is disabled" }
            validateOwner(session)
            saveEncrypted(session)
            preferences.markMigrated()
            legacy().deleteSession()
            storageUnavailable = false
            Unit
        }
    }

    override suspend fun deleteSession(): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Attempt every cleanup stage even if preferences or one storage backend fails.
            var failure: Exception? = null
            try { preferences.setEnabled(false) } catch (error: Exception) { failure = error }
            try {
                file.delete()
                check(!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) { "Session removal failed" }
            } catch (error: Exception) { failure = failure ?: error }
            // Prevent legacy reimport even when removing its copy fails.
            try { preferences.markMigrated() } catch (error: Exception) { failure = failure ?: error }
            try { legacy().deleteSession() } catch (error: Exception) { failure = failure ?: error }
            storageUnavailable = failure != null
            failure?.let { throw it }
            Unit
        }
    }

    private suspend fun validateOwner(session: UserSession) {
        val owner = session.user?.id ?: error("Session has no owner")
        val binding = boundOwner()
        if (binding != null && binding != owner) throw AuthFailure(AuthFailureCode.OWNER_MISMATCH)
    }

    private fun saveEncrypted(session: UserSession) {
        val plaintext = json.encodeToString(session).toByteArray(Charsets.UTF_8)
        require(plaintext.size <= MAX_BYTES - 64) { "Session too large" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        require(cipher.iv.size == IV_BYTES)
        cipher.updateAAD(HEADER)
        val ciphertext = cipher.doFinal(plaintext)
        plaintext.fill(0)
        file.baseFile.parentFile?.mkdirs()
        val output = file.startWrite()
        try {
            output.write(HEADER); output.write(cipher.iv); output.write(ciphertext)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    companion object {
        private val HEADER = byteArrayOf(0x4b, 0x56, 0x53, 0x01)
        private const val IV_BYTES = 12
        private const val TAG_BYTES = 16
        private const val MAX_BYTES = 128 * 1024
        private const val KEY_ALIAS = "khatavahi_supabase_session_v1"

        fun create(context: Context, url: String, boundOwner: suspend () -> String?): EncryptedSessionManager {
            val app = context.applicationContext
            // This is the exact default storage key used by the pinned Supabase SDK 3.1.0.
            val legacyKey = "sb-${url.removeSuffix("/").replace('/', '-').replace('.', '-')}-session"
            return EncryptedSessionManager(
                AtomicFile(File(app.noBackupFilesDir, "supabase_session_v1.bin")),
                key = {
                    val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    (keys.getKey(KEY_ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                        init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256).build())
                        generateKey()
                    }
                },
                legacy = { SettingsSessionManager(key = legacyKey) },
                preferences = OwnerAuthPreferences(app), boundOwner = boundOwner
            )
        }
    }
}

private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    while (true) {
        val count = read(buffer)
        if (count == -1) break
        require(output.size() + count <= limit) { "Session too large" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}
