package com.farmeraccounts.core.network

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OwnerAuthPreferencesTest {

    private lateinit var context: Context
    private lateinit var preferences: OwnerAuthPreferences

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        val dir = Files.createTempDirectory("owner-auth-prefs-test").toFile()
        val store = PreferenceDataStoreFactory.create { File(dir, "owner_auth.preferences_pb") }
        preferences = OwnerAuthPreferences(context, store)
    }

    @Test
    fun `fresh install returns false for isOnboardingCompleted`() {
        assertFalse(preferences.isOnboardingCompleted())
    }

    @Test
    fun `markOnboardingCompleted persists true`() = runBlocking {
        assertFalse(preferences.isOnboardingCompleted())
        preferences.markOnboardingCompleted()
        assertTrue(preferences.isOnboardingCompleted())
    }

    @Test
    fun `rememberIdentity returns true for isOnboardingCompleted for existing owner upgrade compatibility`() = runBlocking {
        assertFalse(preferences.isOnboardingCompleted())
        preferences.rememberIdentity("owner-123", "farmer@example.com")
        assertNotNull(preferences.identity().first)
        assertTrue(preferences.isOnboardingCompleted())
    }

    @Test
    fun `revoke preserves onboarding completed and owner identity`() = runBlocking {
        preferences.rememberIdentity("owner-123", "farmer@example.com")
        preferences.markOnboardingCompleted()

        preferences.revoke()

        assertFalse(preferences.enabled())
        assertEquals("owner-123", preferences.identity().first)
        assertTrue(preferences.isOnboardingCompleted())
    }

    @Test
    fun `concurrent markOnboardingCompleted rememberIdentity and revoke remain consistent`() = runBlocking {
        val jobs = (1..20).map { index ->
            async {
                when (index % 3) {
                    0 -> preferences.markOnboardingCompleted()
                    1 -> preferences.rememberIdentity("owner-123", "farmer@example.com")
                    else -> preferences.revoke()
                }
            }
        }
        jobs.awaitAll()

        assertTrue(preferences.isOnboardingCompleted())
        assertEquals("owner-123", preferences.identity().first)
    }
}
