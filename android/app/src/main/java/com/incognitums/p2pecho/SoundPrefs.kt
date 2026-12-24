package com.incognitums.p2pecho

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/**
 * Unified ringtone, default ringback, and E2EE remote caller-tune preferences
 * supporting both global defaults (`__global__`) and per-profile overrides.
 */
object SoundPrefs {
    const val PREFS_NAME = "p2pecho_prefs"
    const val GLOBAL_SCOPE = "__global__"

    const val RINGTONE_SYSTEM = "system"
    const val RINGTONE_SYSTEM_PICKER = "system_picker"
    const val RINGTONE_BUILTIN_ECHO = "builtin_echo"
    const val RINGTONE_BUILTIN_CLASSIC = "builtin_classic"
    const val RINGTONE_BUILTIN_PULSE = "builtin_pulse"
    const val RINGTONE_CUSTOM_FILE = "custom_file"
    const val RINGTONE_SILENT = "silent"

    const val RINGBACK_CLASSIC = "classic"
    const val RINGBACK_ECHO_SOFT = "echo_soft"
    const val RINGBACK_PULSE = "pulse"
    const val RINGBACK_SILENT = "silent"

    data class RingtoneConfig(
        val mode: String,
        val value: String,
        val label: String,
        val vibrateEnabled: Boolean,
    )

    data class CallerTuneConfig(
        val enabled: Boolean,
        val label: String,
        val pcmPath: String,
        val durationSec: Int,
    )

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Sanitizes a scope identifier (`__global__` or profileId) for safe preference keys and filenames. */
    fun sanitizeScopeKey(scope: String?): String {
        val raw = scope?.trim().orEmpty()
        if (raw.isEmpty() || raw == GLOBAL_SCOPE) return GLOBAL_SCOPE
        val filtered = raw.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return filtered.ifEmpty { GLOBAL_SCOPE }
    }

    private fun key(scopeKey: String, field: String): String =
        "sound_${scopeKey}_$field"

    fun soundsDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "sounds")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun hasProfileOverride(context: Context, profileId: String?): Boolean {
        val sk = sanitizeScopeKey(profileId)
        if (sk == GLOBAL_SCOPE) return false
        return prefs(context).getBoolean(key(sk, "override"), false)
    }

    fun setProfileOverride(context: Context, profileId: String?, enabled: Boolean) {
        val sk = sanitizeScopeKey(profileId)
        if (sk == GLOBAL_SCOPE) return
        prefs(context).edit().putBoolean(key(sk, "override"), enabled).apply()
    }

    fun effectiveScopeKey(context: Context, profileId: String?): String {
        val sk = sanitizeScopeKey(profileId)
        return if (sk != GLOBAL_SCOPE && hasProfileOverride(context, sk)) sk else GLOBAL_SCOPE
    }

    fun getRingtoneConfig(context: Context, scope: String): RingtoneConfig {
        val sk = sanitizeScopeKey(scope)
        val p = prefs(context)
        return RingtoneConfig(
            mode = p.getString(key(sk, "rt_mode"), RINGTONE_SYSTEM) ?: RINGTONE_SYSTEM,
            value = p.getString(key(sk, "rt_value"), "") ?: "",
            label = p.getString(key(sk, "rt_label"), "") ?: "",
            vibrateEnabled = p.getBoolean(key(sk, "rt_vibrate"), true),
        )
    }

    fun getEffectiveRingtoneConfig(context: Context, profileId: String?): RingtoneConfig =
        getRingtoneConfig(context, effectiveScopeKey(context, profileId))

    fun setRingtoneConfig(
        context: Context,
        scope: String,
        mode: String,
        value: String = "",
        label: String = "",
    ) {
        val sk = sanitizeScopeKey(scope)
        prefs(context).edit()
            .putString(key(sk, "rt_mode"), mode)
            .putString(key(sk, "rt_value"), value)
            .putString(key(sk, "rt_label"), label)
            .apply()
    }

    fun setVibrateEnabled(context: Context, scope: String, enabled: Boolean) {
        val sk = sanitizeScopeKey(scope)
        prefs(context).edit().putBoolean(key(sk, "rt_vibrate"), enabled).apply()
    }

    fun getRingbackMode(context: Context, scope: String): String {
        val sk = sanitizeScopeKey(scope)
        return prefs(context).getString(key(sk, "rb_mode"), RINGBACK_CLASSIC) ?: RINGBACK_CLASSIC
    }

    fun getEffectiveRingbackMode(context: Context, profileId: String?): String =
        getRingbackMode(context, effectiveScopeKey(context, profileId))

    fun setRingbackMode(context: Context, scope: String, mode: String) {
        val sk = sanitizeScopeKey(scope)
        prefs(context).edit().putString(key(sk, "rb_mode"), mode).apply()
    }

    fun isPlayRemoteCallerTuneEnabled(context: Context, profileId: String? = null): Boolean {
        val sk = effectiveScopeKey(context, profileId)
        return prefs(context).getBoolean(key(sk, "play_remote_ct"), true)
    }

    fun isPlayRemoteCallerTuneEnabledForScope(context: Context, scope: String): Boolean {
        val sk = sanitizeScopeKey(scope)
        return prefs(context).getBoolean(key(sk, "play_remote_ct"), true)
    }

    fun setPlayRemoteCallerTuneEnabled(context: Context, scope: String, enabled: Boolean) {
        val sk = sanitizeScopeKey(scope)
        prefs(context).edit().putBoolean(key(sk, "play_remote_ct"), enabled).apply()
    }

    fun getCallerTuneConfig(context: Context, scope: String): CallerTuneConfig {
        val sk = sanitizeScopeKey(scope)
        val p = prefs(context)
        return CallerTuneConfig(
            enabled = p.getBoolean(key(sk, "ct_enabled"), false),
            label = p.getString(key(sk, "ct_label"), "") ?: "",
            pcmPath = p.getString(key(sk, "ct_pcm_path"), "") ?: "",
            durationSec = p.getInt(key(sk, "ct_duration_sec"), 0),
        )
    }

    fun setCallerTuneConfig(
        context: Context,
        scope: String,
        enabled: Boolean,
        label: String,
        pcmPath: String,
        durationSec: Int,
    ) {
        val sk = sanitizeScopeKey(scope)
        prefs(context).edit()
            .putBoolean(key(sk, "ct_enabled"), enabled)
            .putString(key(sk, "ct_label"), label)
            .putString(key(sk, "ct_pcm_path"), pcmPath)
            .putInt(key(sk, "ct_duration_sec"), durationSec)
            .apply()
    }

    fun clearCallerTune(context: Context, scope: String) {
        val sk = sanitizeScopeKey(scope)
        val existing = getCallerTuneConfig(context, sk)
        if (existing.pcmPath.isNotBlank()) {
            try {
                File(existing.pcmPath).delete()
            } catch (_: Exception) {
            }
        }
        prefs(context).edit()
            .putBoolean(key(sk, "ct_enabled"), false)
            .putString(key(sk, "ct_label"), "")
            .putString(key(sk, "ct_pcm_path"), "")
            .putInt(key(sk, "ct_duration_sec"), 0)
            .apply()
    }

    fun getEffectiveCallerTunePcmPath(context: Context, profileId: String?): String? {
        val sk = effectiveScopeKey(context, profileId)
        val cfg = getCallerTuneConfig(context, sk)
        if (!cfg.enabled || cfg.pcmPath.isBlank()) return null
        val f = File(cfg.pcmPath)
        if (!f.isFile || f.length() < 640L) return null
        return f.absolutePath
    }

    fun cleanupProfileSounds(context: Context, profileId: String) {
        val sk = sanitizeScopeKey(profileId)
        if (sk == GLOBAL_SCOPE) return
        val dir = soundsDir(context)
        try {
            dir.listFiles()?.forEach { file ->
                if (file.name.startsWith("ringtone_${sk}.") ||
                    file.name.startsWith("caller_tune_${sk}.")
                ) {
                    file.delete()
                }
            }
        } catch (_: Exception) {
        }
        val fields = listOf(
            "override",
            "rt_mode",
            "rt_value",
            "rt_label",
            "rt_vibrate",
            "rb_mode",
            "play_remote_ct",
            "ct_enabled",
            "ct_label",
            "ct_pcm_path",
            "ct_duration_sec",
        )
        val ed = prefs(context).edit()
        for (f in fields) {
            ed.remove(key(sk, f))
        }
        ed.apply()
    }
}
