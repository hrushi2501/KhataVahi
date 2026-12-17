package com.farmeraccounts

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.farmeraccounts.core.di.AppContainer
import com.farmeraccounts.core.di.DefaultAppContainer
import com.farmeraccounts.core.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * Application class for Farmer Accounts.
 * Configures manual dependency injection and guarantees Light Mode default on first launch.
 */
class FarmerAccountsApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()

        // Initialize Manual DI container
        container = DefaultAppContainer(this)

        // AppCompat restores the saved language during activity attachment.

        // Schedule periodic background synchronization via WorkManager and start auto-sync
        try {
            com.farmeraccounts.data.sync.SyncWorker.schedulePeriodic(this)
        } catch (_: Exception) {
            // Safe fallback if WorkManager initialization deferred
        }

        // Start the durable outbox/auth observers for every process entry point,
        // including background startup before any Activity requests the lazy service.
        container.syncManager

        // Apply saved theme preference synchronously before any Activity inflates,
        // defaulting to Light mode on first launch.
        val savedTheme = runCatching {
            runBlocking(Dispatchers.IO) {
                container.themePreferencesRepository.themeModeFlow.first()
            }
        }.getOrDefault(ThemeMode.DEFAULT)
        AppCompatDelegate.setDefaultNightMode(savedTheme.nightMode)
    }
}

