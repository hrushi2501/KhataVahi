package com.farmeraccounts.core.util

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import java.util.Locale

/** Selects app-owned display text; never transforms stored user content. */
object DisplayLanguage {
    fun workType(value: String): String {
        val type = com.farmeraccounts.domain.model.WorkType.entries.firstOrNull {
            value == it.name || value == it.english || value == it.gujarati || value == "${it.gujarati} (${it.english})"
        }
        return type?.let { text(it.gujarati, it.english) } ?: value
    }

    @JvmOverloads
    fun text(gujarati: String, english: String, context: Context? = null): String {
        val appLocale = runCatching { AppCompatDelegate.getApplicationLocales() }
            .getOrNull()
            ?.takeIf { !it.isEmpty }
            ?.get(0)
        val contextLocale = context?.resources?.configuration?.locales
            ?.takeIf { !it.isEmpty }
            ?.get(0)
        val activeLocale = appLocale ?: contextLocale ?: Locale.getDefault()
        // Only values-en/ overrides the default Gujarati resources; all other locales (e.g. gu, hi-IN) render Gujarati.
        return if (activeLocale.language == "en") english else gujarati
    }
}
