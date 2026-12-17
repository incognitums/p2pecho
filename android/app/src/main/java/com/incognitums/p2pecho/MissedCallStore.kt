package com.incognitums.p2pecho

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

data class MissedCallEntry(
    val id: String,
    val peerFingerprint: String,
    val callerName: String,
    val ts: Long,
    val seen: Boolean,
)

/**
 * Persists missed incoming calls locally inside `p2pecho_prefs` so the Contacts banner,
 * contact card badges, and 1:1 Direct Chat timeline stay synced with notifications.
 */
object MissedCallStore {
    private const val PREFS_NAME = "p2pecho_prefs"
    private const val KEY_MISSED_CALLS = "missed_calls_v1"
    private const val MAX_ENTRIES = 50
    private val lock = Any()

    fun recordMissedCall(
        context: Context,
        peerFingerprint: String,
        callerName: String,
        tsSeconds: Long = System.currentTimeMillis() / 1000L,
        profileId: String = ProfileStore.getActiveProfileId(context),
    ) {
        val cleanFp = peerFingerprint.trim().lowercase(Locale.US)
        val cleanName = callerName.trim()
        if (cleanFp.isEmpty() && cleanName.isEmpty()) return

        synchronized(lock) {
            val entries = loadInternal(context, profileId).toMutableList()
            val last = entries.lastOrNull()
            if (last != null) {
                val samePeer = if (cleanFp.isNotEmpty() && last.peerFingerprint.isNotEmpty()) {
                    last.peerFingerprint.equals(cleanFp, ignoreCase = true)
                } else {
                    last.callerName.equals(cleanName, ignoreCase = true)
                }
                if (samePeer && abs(last.ts - tsSeconds) <= 2L) {
                    return
                }
            }

            entries.add(
                MissedCallEntry(
                    id = "mc_${tsSeconds}_${System.nanoTime()}",
                    peerFingerprint = cleanFp,
                    callerName = cleanName,
                    ts = tsSeconds,
                    seen = false,
                )
            )
            while (entries.size > MAX_ENTRIES) {
                entries.removeAt(0)
            }
            saveInternal(context, entries, profileId)
        }
    }

    fun listAll(context: Context): List<MissedCallEntry> = synchronized(lock) {
        loadInternal(context).sortedBy { it.ts }
    }

    fun listUnseen(context: Context): List<MissedCallEntry> = synchronized(lock) {
        loadInternal(context)
            .filter { !it.seen }
            .sortedByDescending { it.ts }
    }

    fun listForPeer(context: Context, peerFingerprint: String): List<MissedCallEntry> {
        val fp = peerFingerprint.trim().lowercase(Locale.US)
        if (fp.isEmpty()) return emptyList()
        return synchronized(lock) {
            loadInternal(context)
                .filter { it.peerFingerprint.equals(fp, ignoreCase = true) }
                .sortedBy { it.ts }
        }
    }

    fun getUnseenCount(context: Context, peerFingerprint: String): Int {
        val fp = peerFingerprint.trim().lowercase(Locale.US)
        if (fp.isEmpty()) return 0
        return synchronized(lock) {
            loadInternal(context).count {
                !it.seen && it.peerFingerprint.equals(fp, ignoreCase = true)
            }
        }
    }

    fun getTotalUnseenCount(
        context: Context,
        profileId: String = ProfileStore.getActiveProfileId(context),
    ): Int = synchronized(lock) {
        loadInternal(context, profileId).count { !it.seen }
    }

    fun getLatestUnseenTs(context: Context, peerFingerprint: String): Long? {
        val fp = peerFingerprint.trim().lowercase(Locale.US)
        if (fp.isEmpty()) return null
        return synchronized(lock) {
            loadInternal(context)
                .filter { !it.seen && it.peerFingerprint.equals(fp, ignoreCase = true) }
                .maxOfOrNull { it.ts }
        }
    }

    fun markSeenForPeer(context: Context, peerFingerprint: String): Boolean {
        val fp = peerFingerprint.trim().lowercase(Locale.US)
        if (fp.isEmpty()) return false
        return synchronized(lock) {
            val entries = loadInternal(context)
            var changed = false
            val updated = entries.map { entry ->
                if (!entry.seen && entry.peerFingerprint.equals(fp, ignoreCase = true)) {
                    changed = true
                    entry.copy(seen = true)
                } else {
                    entry
                }
            }
            if (changed) {
                saveInternal(context, updated)
            }
            changed
        }
    }

    fun markAllSeen(context: Context): Boolean = synchronized(lock) {
        val entries = loadInternal(context)
        var changed = false
        val updated = entries.map { entry ->
            if (!entry.seen) {
                changed = true
                entry.copy(seen = true)
            } else {
                entry
            }
        }
        if (changed) {
            saveInternal(context, updated)
        }
        changed
    }

    fun clearForPeer(context: Context, peerFingerprint: String): Int {
        val fp = peerFingerprint.trim().lowercase(Locale.US)
        if (fp.isEmpty()) return 0
        return synchronized(lock) {
            val entries = loadInternal(context)
            val kept = entries.filterNot { it.peerFingerprint.equals(fp, ignoreCase = true) }
            val removed = entries.size - kept.size
            if (removed > 0) {
                saveInternal(context, kept)
            }
            removed
        }
    }

    fun pruneForPeer(
        context: Context,
        peerFingerprint: String,
        maxAgeSecs: Long,
        nowSecs: Long = System.currentTimeMillis() / 1000L,
    ): Int {
        if (maxAgeSecs <= 0L) return 0
        val fp = peerFingerprint.trim().lowercase(Locale.US)
        if (fp.isEmpty()) return 0
        return synchronized(lock) {
            val entries = loadInternal(context)
            val kept = entries.filterNot { entry ->
                entry.peerFingerprint.equals(fp, ignoreCase = true) &&
                    (nowSecs - entry.ts).coerceAtLeast(0L) > maxAgeSecs
            }
            val pruned = entries.size - kept.size
            if (pruned > 0) {
                saveInternal(context, kept)
            }
            pruned
        }
    }

    fun clearAll(context: Context) {
        synchronized(lock) {
            ProfileStore.getActiveProfilePrefs(context)
                .edit()
                .remove(KEY_MISSED_CALLS)
                .apply()
        }
    }

    private fun loadInternal(
        context: Context,
        profileId: String = ProfileStore.getActiveProfileId(context),
    ): List<MissedCallEntry> {
        val raw = ProfileStore.getProfilePrefs(context, profileId)
            .getString(KEY_MISSED_CALLS, null)
            ?.trim()
            .orEmpty()
        if (raw.isEmpty()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<MissedCallEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val fp = obj.optString("peerFingerprint", "").trim().lowercase(Locale.US)
                val name = obj.optString("callerName", "").trim()
                val ts = obj.optLong("ts", 0L)
                val seen = obj.optBoolean("seen", false)
                if (id.isNotEmpty() && ts > 0L) {
                    list.add(MissedCallEntry(id, fp, name, ts, seen))
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveInternal(
        context: Context,
        entries: List<MissedCallEntry>,
        profileId: String = ProfileStore.getActiveProfileId(context),
    ) {
        val arr = JSONArray()
        for (entry in entries) {
            arr.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("peerFingerprint", entry.peerFingerprint)
                    put("callerName", entry.callerName)
                    put("ts", entry.ts)
                    put("seen", entry.seen)
                }
            )
        }
        ProfileStore.getProfilePrefs(context, profileId)
            .edit()
            .putString(KEY_MISSED_CALLS, arr.toString())
            .apply()
    }
}
