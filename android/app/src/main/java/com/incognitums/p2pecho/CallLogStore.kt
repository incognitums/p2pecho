package com.incognitums.p2pecho

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

data class CallLogEntry(
    val id: String,
    val peerFingerprint: String,
    val peerName: String,
    val direction: String, // "in" | "out"
    val startedTs: Long,
    val durationSec: Long,
    val codec: String,
    val route: String,
)

/**
 * Persists completed 1:1 call history locally inside `p2pecho_prefs` so the Direct Chat
 * timeline displays completed incoming and outgoing calls alongside messages and missed calls.
 */
object CallLogStore {
    private const val PREFS_NAME = "p2pecho_prefs"
    private const val KEY_CALL_LOGS = "call_logs_v1"
    private const val MAX_ENTRIES = 100
    private val lock = Any()

    fun recordCall(
        context: Context,
        peerFingerprint: String,
        peerName: String,
        direction: String,
        startedTs: Long,
        durationSec: Long,
        codec: String = "",
        route: String = "",
    ) {
        val cleanFp = peerFingerprint.trim().lowercase(Locale.US)
        val cleanName = peerName.trim()
        if (cleanFp.isEmpty() && cleanName.isEmpty()) return

        val cleanDirection = if (direction.equals("out", ignoreCase = true)) "out" else "in"
        val cleanStartedTs = if (startedTs > 0L) startedTs else (System.currentTimeMillis() / 1000L)
        val cleanDurationSec = durationSec.coerceAtLeast(0L)
        val cleanCodec = codec.trim()
        val cleanRoute = route.trim()

        synchronized(lock) {
            val entries = loadInternal(context).toMutableList()
            val duplicate = entries.any { existing ->
                val samePeer = if (cleanFp.isNotEmpty() && existing.peerFingerprint.isNotEmpty()) {
                    existing.peerFingerprint.equals(cleanFp, ignoreCase = true)
                } else {
                    existing.peerName.equals(cleanName, ignoreCase = true)
                }
                samePeer && abs(existing.startedTs - cleanStartedTs) <= 2L
            }
            if (duplicate) {
                return
            }

            entries.add(
                CallLogEntry(
                    id = "cl_${cleanStartedTs}_${System.nanoTime()}",
                    peerFingerprint = cleanFp,
                    peerName = cleanName,
                    direction = cleanDirection,
                    startedTs = cleanStartedTs,
                    durationSec = cleanDurationSec,
                    codec = cleanCodec,
                    route = cleanRoute,
                )
            )
            while (entries.size > MAX_ENTRIES) {
                entries.removeAt(0)
            }
            saveInternal(context, entries)
        }
    }

    fun listForPeer(context: Context, peerFingerprint: String): List<CallLogEntry> {
        val fp = peerFingerprint.trim().lowercase(Locale.US)
        if (fp.isEmpty()) return emptyList()
        return synchronized(lock) {
            loadInternal(context)
                .filter { it.peerFingerprint.equals(fp, ignoreCase = true) }
                .sortedBy { it.startedTs }
        }
    }

    fun pruneForPeer(
        context: Context,
        peerFingerprint: String,
        ttlSeconds: Long,
        nowSecs: Long = System.currentTimeMillis() / 1000L,
    ): Int {
        if (ttlSeconds <= 0L) return 0
        val fp = peerFingerprint.trim().lowercase(Locale.US)
        if (fp.isEmpty()) return 0
        return synchronized(lock) {
            val entries = loadInternal(context)
            val kept = entries.filterNot { entry ->
                entry.peerFingerprint.equals(fp, ignoreCase = true) &&
                    (nowSecs - entry.startedTs).coerceAtLeast(0L) > ttlSeconds
            }
            val pruned = entries.size - kept.size
            if (pruned > 0) {
                saveInternal(context, kept)
            }
            pruned
        }
    }

    fun clearForPeer(context: Context, peerFingerprint: String): Boolean {
        val fp = peerFingerprint.trim().lowercase(Locale.US)
        if (fp.isEmpty()) return false
        return synchronized(lock) {
            val entries = loadInternal(context)
            val kept = entries.filterNot { it.peerFingerprint.equals(fp, ignoreCase = true) }
            val removed = entries.size - kept.size
            if (removed > 0) {
                saveInternal(context, kept)
            }
            removed > 0
        }
    }

    fun clearAll(context: Context) {
        synchronized(lock) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_CALL_LOGS)
                .apply()
        }
    }

    fun formatDuration(durationSec: Long): String {
        val total = durationSec.coerceAtLeast(0L)
        val hours = total / 3600L
        val mins = (total % 3600L) / 60L
        val secs = total % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    private fun loadInternal(context: Context): List<CallLogEntry> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CALL_LOGS, null)
            ?.trim()
            .orEmpty()
        if (raw.isEmpty()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<CallLogEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val fp = obj.optString("peerFingerprint", "").trim().lowercase(Locale.US)
                val name = obj.optString("peerName", "").trim()
                val dir = if (obj.optString("direction", "in").equals("out", ignoreCase = true)) {
                    "out"
                } else {
                    "in"
                }
                val startedTs = obj.optLong("startedTs", 0L)
                val durationSec = obj.optLong("durationSec", 0L).coerceAtLeast(0L)
                val codec = obj.optString("codec", "").trim()
                val route = obj.optString("route", "").trim()
                if (id.isNotEmpty() && startedTs > 0L) {
                    list.add(
                        CallLogEntry(
                            id = id,
                            peerFingerprint = fp,
                            peerName = name,
                            direction = dir,
                            startedTs = startedTs,
                            durationSec = durationSec,
                            codec = codec,
                            route = route,
                        )
                    )
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveInternal(context: Context, entries: List<CallLogEntry>) {
        val arr = JSONArray()
        for (entry in entries) {
            arr.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("peerFingerprint", entry.peerFingerprint)
                    put("peerName", entry.peerName)
                    put("direction", entry.direction)
                    put("startedTs", entry.startedTs)
                    put("durationSec", entry.durationSec)
                    put("codec", entry.codec)
                    put("route", entry.route)
                }
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CALL_LOGS, arr.toString())
            .apply()
    }
}
