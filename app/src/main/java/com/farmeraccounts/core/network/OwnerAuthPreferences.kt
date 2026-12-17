package com.farmeraccounts.core.network

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.IOException

private val Context.ownerAuthStore by preferencesDataStore(name = "owner_auth_preferences")

/** Identity is useful offline; it is deliberately not proof of cloud authorization. */
class OwnerAuthPreferences(
    context: Context,
    private val store: DataStore<Preferences> = context.applicationContext.ownerAuthStore
) {
    private val ownerKey = stringPreferencesKey("supabase_owner_user_id")
    private val emailKey = stringPreferencesKey("supabase_owner_email")
    private val enabledKey = booleanPreferencesKey("cloud_authorization_enabled")
    private val generationKey = longPreferencesKey("authorization_generation")
    private val migratedKey = booleanPreferencesKey("secure_session_migrated")
    private val onboardingCompletedKey = booleanPreferencesKey("onboarding_completed")

    suspend fun identity(): Pair<String?, String?> = store.data.first().let { it[ownerKey] to it[emailKey] }
    suspend fun generation(): Long = store.data.first()[generationKey] ?: 0L
    suspend fun revoke() {
        store.edit {
            it[enabledKey] = false
            it[generationKey] = Math.addExact(it[generationKey] ?: 0L, 1L)
        }
    }
    suspend fun enableIfCurrent(generation: Long): Boolean {
        var accepted = false
        store.edit {
            if ((it[generationKey] ?: 0L) == generation) { it[enabledKey] = true; accepted = true }
        }
        return accepted
    }
    suspend fun enabled(): Boolean = store.data.first()[enabledKey] ?: true
    suspend fun setEnabled(enabled: Boolean) { store.edit { it[enabledKey] = enabled } }
    suspend fun migrated(): Boolean = store.data.first()[migratedKey] ?: false
    suspend fun markMigrated() { store.edit { it[migratedKey] = true } }
    suspend fun rememberIdentity(owner: String, email: String) {
        store.edit { it[ownerKey] = owner; it[emailKey] = email }
    }

    fun isOnboardingCompleted(): Boolean = runBlocking(Dispatchers.IO) {
        val prefs = store.data
            .catch { exception ->
                if (exception is IOException) emit(emptyPreferences()) else throw exception
            }
            .first()
        (prefs[onboardingCompletedKey] == true) || (prefs[ownerKey] != null)
    }

    suspend fun markOnboardingCompleted() {
        store.edit { it[onboardingCompletedKey] = true }
    }
}
