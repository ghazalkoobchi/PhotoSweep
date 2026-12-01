package com.duplioclean.app

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** Applies the user's locally selected language to app contexts. */
object AppLocale {
    private const val PREFERENCES = "duplio_settings"
    private const val LANGUAGE_KEY = "language"

    fun language(context: Context): String =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getString(LANGUAGE_KEY, "en") ?: "en"

    fun saveLanguage(context: Context, language: String) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(LANGUAGE_KEY, language)
            .apply()
    }

    fun wrap(context: Context): Context {
        val locale = Locale.forLanguageTag(language(context))
        val configuration = Configuration(context.resources.configuration).apply {
            setLocale(locale)
            setLayoutDirection(locale)
        }
        return context.createConfigurationContext(configuration)
    }
}
