package com.incognitums.p2pecho

import android.content.Context
import java.util.Locale

/**
 * SharedPreferences-backed per-peer Mute (silent notifications) and Block states.
 */
object PeerPrefs {
    private const val PREFS_NAME = "p2pecho_prefs"
    private const val KEY_MUTED_PREFIX = "peer_muted_"
    private const val KEY_BLOCKED_PREFIX = "peer_blocked_"

    private fun normalizeFp(peerFingerprint: String): String =
        peerFingerprint.trim().lowercase(Locale.US)

    fun isPeerMuted(context: Context, peerFingerprint: String): Boolean {
        val key = normalizeFp(peerFingerprint)
        if (key.isEmpty()) return false
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MUTED_PREFIX + key, false)
    }

    fun setPeerMuted(context: Context, peerFingerprint: String, muted: Boolean) {
        val key = normalizeFp(peerFingerprint)
        if (key.isEmpty()) return
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (muted) {
            prefs.edit().putBoolean(KEY_MUTED_PREFIX + key, true).apply()
        } else {
            prefs.edit().remove(KEY_MUTED_PREFIX + key).apply()
        }
    }

    fun isPeerBlocked(context: Context, peerFingerprint: String): Boolean {
        val key = normalizeFp(peerFingerprint)
        if (key.isEmpty()) return false
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_BLOCKED_PREFIX + key, false)
    }

    fun setPeerBlocked(context: Context, peerFingerprint: String, blocked: Boolean) {
        val key = normalizeFp(peerFingerprint)
        if (key.isEmpty()) return
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (blocked) {
            prefs.edit().putBoolean(KEY_BLOCKED_PREFIX + key, true).apply()
        } else {
            prefs.edit().remove(KEY_BLOCKED_PREFIX + key).apply()
        }
    }

    fun clearForPeer(context: Context, peerFingerprint: String) {
        val key = normalizeFp(peerFingerprint)
        if (key.isEmpty()) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_MUTED_PREFIX + key)
            .remove(KEY_BLOCKED_PREFIX + key)
            .apply()
    }

    fun clearAll(context: Context) {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        for (k in prefs.all.keys) {
            if (k.startsWith(KEY_MUTED_PREFIX) || k.startsWith(KEY_BLOCKED_PREFIX)) {
                editor.remove(k)
            }
        }
        editor.apply()
    }
}
