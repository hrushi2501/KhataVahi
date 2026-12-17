package com.farmeraccounts.data.local.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.languageStore by preferencesDataStore(name = "language_preferences")

class LanguagePreferences(
    context: Context,
    private val store: DataStore<Preferences> = context.applicationContext.languageStore
) {
    private val languageKey = stringPreferencesKey("app_language_tag")

    val languageFlow: Flow<String> = store.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { prefs -> normalizeLanguage(prefs[languageKey]) }

    suspend fun getLanguage(): String = languageFlow.first()

    suspend fun setLanguage(languageTag: String) {
        val normalized = normalizeLanguage(languageTag)
        store.edit { it[languageKey] = normalized }
    }

    private fun normalizeLanguage(tag: String?): String =
        if (tag == LANGUAGE_ENGLISH) LANGUAGE_ENGLISH else LANGUAGE_GUJARATI

    companion object {
        const val LANGUAGE_GUJARATI = "gu"
        const val LANGUAGE_ENGLISH = "en"
    }
}
