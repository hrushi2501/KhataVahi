package com.farmeraccounts.core.network

import android.content.Context
import android.util.AtomicFile
import com.farmeraccounts.domain.repository.AuthFailure
import androidx.test.core.app.ApplicationProvider
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EncryptedSessionManagerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var preferences: OwnerAuthPreferences
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val session = UserSession("access-secret-value", "refresh-secret-value", expiresIn = 3600,
        tokenType = "bearer", user = UserInfo(aud = "authenticated", id = "owner-a"))
    private lateinit var file: File

    @Before fun setup() = runBlocking {
        file = Files.createTempDirectory("session-test").resolve("session.bin").toFile()
        preferences = OwnerAuthPreferences(context, PreferenceDataStoreFactory.create { File(file.parentFile, "auth.preferences_pb") })
        preferences.setEnabled(true)
    }

    private fun manager(legacy: MemorySessionManager = MemorySessionManager(), owner: String? = null) =
        EncryptedSessionManager(AtomicFile(file), { key }, { legacy }, preferences) { owner }

    @Test fun encryptedRoundTripDoesNotContainTokensAndUsesRandomNonce() = runBlocking {
        val storage = manager()
        storage.saveSession(session)
        val first = file.readBytes()
        assertFalse(first.toString(Charsets.UTF_8).contains(session.accessToken))
        assertFalse(first.toString(Charsets.UTF_8).contains(session.refreshToken))
        assertEquals(session, storage.loadSession())
        storage.saveSession(session)
        assertFalse(first.contentEquals(file.readBytes()))
    }

    @Test fun tamperingClosesAuthorizationWithoutReturningSession() = runBlocking {
        val storage = manager()
        storage.saveSession(session)
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertNull(storage.loadSession())
        assertFalse(preferences.enabled())
        assertTrue(storage.storageUnavailable)
    }

    @Test fun deleteStopsLaterRefreshPersistence() = runBlocking {
        val storage = manager()
        storage.saveSession(session)
        storage.deleteSession()
        assertNull(storage.loadSession())
        assertFalse(file.exists())
        try { storage.saveSession(session); fail("Disabled authorization accepted refreshed credentials") }
        catch (_: IllegalStateException) { }
    }

    @Test fun mismatchingBoundOwnerCannotPersistSession() = runBlocking {
        try { manager(owner = "owner-b").saveSession(session); fail("Wrong owner persisted") }
        catch (_: AuthFailure) { }
        assertFalse(file.exists())
    }

    @Test fun legacyMigrationDeletesOldSessionOnlyAfterEncryptedCommit() = runBlocking {
        val legacy = MemorySessionManager(session)
        val storage = manager(legacy)
        assertEquals(session, storage.loadSession())
        assertTrue(file.exists())
        assertTrue(preferences.migrated())
        assertNull(legacy.loadSession())
        assertEquals(session, storage.loadSession())
    }

    @Test fun failedMigrationRetainsLegacySessionAndDisablesCloud() = runBlocking {
        val legacy = MemorySessionManager(session)
        val storage = EncryptedSessionManager(AtomicFile(file), { error("Keystore unavailable") },
            { legacy }, preferences) { null }
        assertNull(storage.loadSession())
        assertEquals(session, legacy.loadSession())
        assertFalse(preferences.migrated())
        assertFalse(preferences.enabled())
        assertTrue(storage.storageUnavailable)
    }

    @Test fun migratedMissingFileCannotResurrectLegacyCredentials() = runBlocking {
        val legacy = MemorySessionManager(session)
        preferences.markMigrated()
        assertNull(manager(legacy).loadSession())
    }

    @Test fun concurrentSignOutGenerationPreventsLoginReenablingAuthorization() = runBlocking {
        val generation = preferences.generation()
        preferences.revoke()
        assertFalse(preferences.enableIfCurrent(generation))
        assertFalse(preferences.enabled())
    }
}
