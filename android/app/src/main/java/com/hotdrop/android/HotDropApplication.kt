package com.hotdrop.android

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import java.util.Locale

class HotDropApplication : Application() {

    companion object {
        private const val PREFS_NAME = "hotdrop_prefs"
        private const val KEY_LANG = "app_lang"

        fun getSavedLanguage(context: Context): String {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LANG, null)
                ?: if (Locale.getDefault().language == "ar") "ar" else "en"
        }

        fun saveLanguage(context: Context, lang: String) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LANG, lang)
                .apply()
        }

        fun wrapLocaleContext(base: Context): Context {
            val lang = getSavedLanguage(base)
            val locale = Locale.forLanguageTag(lang)
            Locale.setDefault(locale)
            val config = Configuration(base.resources.configuration)
            config.setLocale(locale)
            config.setLayoutDirection(locale)
            return base.createConfigurationContext(config)
        }
    }
}
