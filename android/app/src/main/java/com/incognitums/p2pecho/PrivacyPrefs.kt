package com.incognitums.p2pecho

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.view.WindowManager
import java.util.Locale

/**
 * SharedPreferences-backed on-device privacy settings and in-memory App Lock session state.
 */
object PrivacyPrefs {
    private const val PREFS_NAME = "p2pecho_prefs"
    private const val KEY_SCREEN_SECURITY = "screen_security_v1"
    private const val KEY_APP_LOCK_ENABLED = "app_lock_enabled_v1"
    private const val KEY_APP_LOCK_TIMEOUT_SEC = "app_lock_timeout_sec_v1"
    private const val KEY_DISAPPEAR_PREFIX = "disappear_ttl_"
    private const val KEY_STRIP_IMAGE_EXIF = "strip_image_exif_v1"

    @Volatile
    var isUnlockedSession: Boolean = false
        private set

    @Volatile
    var lastBackgroundElapsedMs: Long = 0L
        private set

    fun markUnlocked() {
        isUnlockedSession = true
        lastBackgroundElapsedMs = 0L
    }

    fun lockNow() {
        isUnlockedSession = false
        lastBackgroundElapsedMs = SystemClock.elapsedRealtime()
    }

    fun recordBackgrounded() {
        if (lastBackgroundElapsedMs == 0L) {
            lastBackgroundElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    fun shouldRequireUnlock(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (!isAppLockEnabled(appCtx)) {
            return false
        }
        if (!isUnlockedSession) {
            return true
        }
        val timeoutSec = getAppLockTimeoutSeconds(appCtx)
        val bgAt = lastBackgroundElapsedMs
        if (timeoutSec == 0) {
            if (bgAt > 0L) {
                isUnlockedSession = false
                return true
            }
            return false
        }
        if (bgAt > 0L) {
            val elapsedMs = (SystemClock.elapsedRealtime() - bgAt).coerceAtLeast(0L)
            if (elapsedMs >= timeoutSec * 1000L) {
                isUnlockedSession = false
                return true
            }
            // Returned within grace period; reset background timestamp until next onStop()
            lastBackgroundElapsedMs = 0L
        }
        return false
    }

    fun isScreenSecurityEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SCREEN_SECURITY, false)

    fun setScreenSecurityEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SCREEN_SECURITY, enabled)
            .apply()
    }

    fun applyScreenSecurity(activity: Activity) {
        if (isScreenSecurityEnabled(activity)) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun isStripImageExifEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_STRIP_IMAGE_EXIF, true)

    fun setStripImageExifEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_STRIP_IMAGE_EXIF, enabled)
            .apply()
    }

    fun isAppLockEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_APP_LOCK_ENABLED, false)

    fun setAppLockEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_APP_LOCK_ENABLED, enabled)
            .apply()
        if (enabled) {
            markUnlocked()
        } else {
            isUnlockedSession = false
            lastBackgroundElapsedMs = 0L
        }
    }

    fun getAppLockTimeoutSeconds(context: Context): Int =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_APP_LOCK_TIMEOUT_SEC, 0)

    fun setAppLockTimeoutSeconds(context: Context, seconds: Int) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_APP_LOCK_TIMEOUT_SEC, seconds.coerceAtLeast(0))
            .apply()
    }

    fun appLockTimeoutLabel(seconds: Int): String = when (seconds) {
        0 -> AppLang.tr("ทันที", "Immediate")
        30 -> AppLang.tr("30 วินาที", "30s")
        60 -> AppLang.tr("1 นาที", "1m")
        300 -> AppLang.tr("5 นาที", "5m")
        else -> AppLang.tr("${seconds} วินาที", "${seconds}s")
    }

    fun getDisappearTtlSeconds(context: Context, peerFingerprint: String): Long {
        val key = peerFingerprint.trim().lowercase(Locale.US)
        if (key.isEmpty()) return 0L
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_DISAPPEAR_PREFIX + key, 0L)
            .coerceAtLeast(0L)
    }

    fun setDisappearTtlSeconds(context: Context, peerFingerprint: String, ttlSeconds: Long) {
        val key = peerFingerprint.trim().lowercase(Locale.US)
        if (key.isEmpty()) return
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cleanTtl = ttlSeconds.coerceAtLeast(0L)
        if (cleanTtl == 0L) {
            prefs.edit().remove(KEY_DISAPPEAR_PREFIX + key).apply()
        } else {
            prefs.edit().putLong(KEY_DISAPPEAR_PREFIX + key, cleanTtl).apply()
        }
    }

    fun ttlLabel(ttlSec: Long): String = when (ttlSec) {
        0L -> AppLang.tr("ปิด", "Off")
        3600L -> AppLang.tr("1 ชั่วโมง", "1 hour")
        86400L -> AppLang.tr("24 ชั่วโมง", "24 hours")
        604800L -> AppLang.tr("7 วัน", "7 days")
        2592000L -> AppLang.tr("30 วัน", "30 days")
        else -> AppLang.tr("${ttlSec} วินาที", "${ttlSec}s")
    }
}
