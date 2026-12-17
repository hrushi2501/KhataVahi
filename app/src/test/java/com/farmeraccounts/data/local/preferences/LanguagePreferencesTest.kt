package com.farmeraccounts.data.local.preferences

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LanguagePreferencesTest {

    private lateinit var preferences: LanguagePreferences

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = Files.createTempDirectory("language-prefs-test").toFile()
        val store = PreferenceDataStoreFactory.create { File(dir, "language.preferences_pb") }
        preferences = LanguagePreferences(context, store)
    }

    @Test
    fun `default language is gu`() = runBlocking {
        assertEquals("gu", preferences.getLanguage())
        assertEquals("gu", preferences.languageFlow.first())
    }

    @Test
    fun `setLanguage persists en and gu`() = runBlocking {
        preferences.setLanguage("en")
        assertEquals("en", preferences.getLanguage())
        assertEquals("en", preferences.languageFlow.first())

        preferences.setLanguage("gu")
        assertEquals("gu", preferences.getLanguage())
        assertEquals("gu", preferences.languageFlow.first())
    }

    @Test
    fun `setLanguage normalizes unknown tags to gu`() = runBlocking {
        preferences.setLanguage("en")
        assertEquals("en", preferences.getLanguage())

        preferences.setLanguage("hi")
        assertEquals("gu", preferences.getLanguage())

        preferences.setLanguage("")
        assertEquals("gu", preferences.getLanguage())
    }
}
