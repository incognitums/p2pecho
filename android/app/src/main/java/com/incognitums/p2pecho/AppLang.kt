package com.incognitums.p2pecho

import android.content.Context
import java.util.Locale

object AppLang {
    private const val PREFS_NAME = "p2pecho_prefs"
    private const val KEY_LANG = "app_language_v1"

    const val MODE_AUTO = "auto"
    const val MODE_TH = "th"
    const val MODE_EN = "en"

    @Volatile
    private var cachedMode: String? = null

    private fun normalizeMode(raw: String?): String = when (raw?.trim()?.lowercase(Locale.US)) {
        MODE_TH -> MODE_TH
        MODE_EN -> MODE_EN
        else -> MODE_AUTO
    }

    fun init(context: Context) {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANG, MODE_AUTO)
        cachedMode = normalizeMode(raw)
    }

    fun getMode(context: Context): String {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANG, MODE_AUTO)
        val normalized = normalizeMode(raw)
        cachedMode = normalized
        return normalized
    }

    fun setMode(context: Context, mode: String) {
        val normalized = normalizeMode(mode)
        cachedMode = normalized
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANG, normalized)
            .apply()
    }

    fun isThai(context: Context? = null): Boolean {
        val mode = if (context != null && cachedMode == null) {
            getMode(context)
        } else {
            cachedMode ?: MODE_AUTO
        }
        return when (mode) {
            MODE_TH -> true
            MODE_EN -> false
            else -> Locale.getDefault().language.equals("th", ignoreCase = true)
        }
    }

    fun tr(th: String, en: String): String = if (isThai()) th else en

    fun shortBadge(): String = if (isThai()) "TH" else "EN"

    fun modeDisplayLabel(context: Context): String = when (getMode(context)) {
        MODE_TH -> "ไทย (TH)"
        MODE_EN -> "English (EN)"
        else -> if (Locale.getDefault().language.equals("th", ignoreCase = true)) {
            "Auto (ไทย)"
        } else {
            "Auto (EN)"
        }
    }
}
