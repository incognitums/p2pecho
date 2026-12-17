package com.incognitums.p2pecho

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.SecureRandom
import java.util.Locale

data class ProfileMeta(
    val id: String,
    val label: String,
    val icon: String,
    val createdAtSec: Long,
)

/**
 * Manages isolated private profiles ("Virtual Crypto SIMs") on disk and in SharedPreferences.
 *
 * The default profile ("default") always maps to `filesDir/p2pecho-state` and `"p2pecho_prefs"`
 * to preserve existing v0.3.0 user data without migration. Additional profiles live under
 * `filesDir/p2pecho-profiles/<id>` with `"p2pecho_profile_<id>"` preferences.
 */
object ProfileStore {
    const val DEFAULT_PROFILE_ID = "default"
    const val MAX_PROFILES = 8

    private const val PREFS_GLOBAL = "p2pecho_prefs"
    private const val KEY_PROFILES = "profiles_v1"
    private const val KEY_ACTIVE_PROFILE_ID = "active_profile_id_v1"
    private const val DEFAULT_ICON = "🪪"

    private const val IDENTITY_FILE_NAME = "identity.enc"
    private const val IDENTITY_MIN_LEN = 49L
    private const val IDENTITY_MODE_PASSPHRASE: Byte = 0x01
    private val IDENTITY_MAGIC: ByteArray = "P2PECHO_ID\u0001".toByteArray(Charsets.UTF_8)

    private val PROFILE_ID_REGEX = Regex("^[a-z0-9_-]{2,32}$")
    private val secureRandom = SecureRandom()
    private val lock = Any()

    fun isValidProfileId(id: String): Boolean {
        val clean = id.trim()
        return clean == DEFAULT_PROFILE_ID || PROFILE_ID_REGEX.matches(clean)
    }

    fun getStateDir(context: Context, profileId: String): File {
        val appCtx = context.applicationContext
        val clean = profileId.trim()
        require(isValidProfileId(clean)) { "Invalid profileId: $profileId" }
        return if (clean == DEFAULT_PROFILE_ID) {
            File(appCtx.filesDir, "p2pecho-state")
        } else {
            File(File(appCtx.filesDir, "p2pecho-profiles"), clean)
        }
    }

    fun getActiveStateDir(context: Context): File =
        getStateDir(context, getActiveProfileId(context))

    fun getScopedPrefsName(profileId: String): String {
        val clean = profileId.trim()
        require(isValidProfileId(clean)) { "Invalid profileId: $profileId" }
        return if (clean == DEFAULT_PROFILE_ID) {
            PREFS_GLOBAL
        } else {
            "p2pecho_profile_$clean"
        }
    }

    fun getActiveProfilePrefs(context: Context): SharedPreferences =
        getProfilePrefs(context, getActiveProfileId(context))

    fun getProfilePrefs(context: Context, profileId: String): SharedPreferences {
        val appCtx = context.applicationContext
        val name = getScopedPrefsName(profileId)
        return appCtx.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    fun isIdentityPassphraseProtected(stateDir: File): Boolean {
        val idFile = File(stateDir, IDENTITY_FILE_NAME)
        if (!idFile.isFile || idFile.length() < IDENTITY_MIN_LEN) return false
        return try {
            val header = ByteArray(12)
            FileInputStream(idFile).use { fis ->
                var readTotal = 0
                while (readTotal < header.size) {
                    val n = fis.read(header, readTotal, header.size - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                if (readTotal < header.size) return false
            }
            for (i in IDENTITY_MAGIC.indices) {
                if (header[i] != IDENTITY_MAGIC[i]) return false
            }
            header[11] == IDENTITY_MODE_PASSPHRASE
        } catch (_: Exception) {
            false
        }
    }

    fun isActiveProfilePassphraseProtected(context: Context): Boolean =
        isIdentityPassphraseProtected(getActiveStateDir(context))

    fun hasExistingIdentity(
        context: Context,
        profileId: String = getActiveProfileId(context),
    ): Boolean {
        return try {
            File(getStateDir(context, profileId), IDENTITY_FILE_NAME).isFile
        } catch (_: Exception) {
            false
        }
    }

    fun displayLabel(meta: ProfileMeta): String {
        return if (meta.id == DEFAULT_PROFILE_ID && meta.label.isBlank()) {
            AppLang.tr("ซิมหลัก", "Default")
        } else {
            meta.label.ifBlank { AppLang.tr("โปรไฟล์", "Profile") }
        }
    }

    fun listProfiles(context: Context): List<ProfileMeta> = synchronized(lock) {
        loadProfilesLocked(context)
    }

    fun getActiveProfileId(context: Context): String = synchronized(lock) {
        val appCtx = context.applicationContext
        val raw = appCtx.getSharedPreferences(PREFS_GLOBAL, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_PROFILE_ID, DEFAULT_PROFILE_ID)
            ?.trim()
            .orEmpty()
        if (!isValidProfileId(raw)) {
            return@synchronized DEFAULT_PROFILE_ID
        }
        val profiles = loadProfilesLocked(appCtx)
        if (profiles.any { it.id == raw }) raw else DEFAULT_PROFILE_ID
    }

    fun getActiveProfile(context: Context): ProfileMeta = synchronized(lock) {
        val activeId = getActiveProfileId(context)
        val profiles = loadProfilesLocked(context)
        profiles.firstOrNull { it.id == activeId } ?: defaultMeta()
    }

    fun setActiveProfileId(context: Context, profileId: String) {
        val clean = profileId.trim()
        require(isValidProfileId(clean)) { "Invalid profileId: $profileId" }
        synchronized(lock) {
            val appCtx = context.applicationContext
            val profiles = loadProfilesLocked(appCtx)
            if (profiles.none { it.id == clean }) {
                throw IllegalArgumentException("Profile not found: $clean")
            }
            appCtx.getSharedPreferences(PREFS_GLOBAL, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ACTIVE_PROFILE_ID, clean)
                .apply()
        }
    }

    fun createProfileMeta(context: Context, label: String, icon: String): ProfileMeta =
        synchronized(lock) {
            val appCtx = context.applicationContext
            val profiles = loadProfilesLocked(appCtx).toMutableList()
            check(profiles.size < MAX_PROFILES) { "Maximum profile limit reached ($MAX_PROFILES)" }

            var newId: String
            do {
                val bytes = ByteArray(4)
                secureRandom.nextBytes(bytes)
                val hex = bytes.joinToString("") { String.format(Locale.US, "%02x", it) }
                newId = "p_$hex"
            } while (profiles.any { it.id == newId })

            val cleanLabel = label.trim().take(32)
            val cleanIcon = icon.trim().ifBlank { DEFAULT_ICON }
            val meta = ProfileMeta(
                id = newId,
                label = cleanLabel,
                icon = cleanIcon,
                createdAtSec = System.currentTimeMillis() / 1000L,
            )
            profiles.add(meta)
            saveProfilesLocked(appCtx, profiles)
            meta
        }

    fun renameProfileMeta(
        context: Context,
        profileId: String,
        newLabel: String,
        newIcon: String,
    ): Boolean = synchronized(lock) {
        val cleanId = profileId.trim()
        if (!isValidProfileId(cleanId)) return@synchronized false
        val appCtx = context.applicationContext
        val profiles = loadProfilesLocked(appCtx)
        var changed = false
        val updated = profiles.map { meta ->
            if (meta.id == cleanId) {
                changed = true
                meta.copy(
                    label = newLabel.trim().take(32),
                    icon = newIcon.trim().ifBlank { meta.icon.ifBlank { DEFAULT_ICON } },
                )
            } else {
                meta
            }
        }
        if (changed) {
            saveProfilesLocked(appCtx, updated)
        }
        changed
    }

    fun deleteProfileData(context: Context, profileId: String): Boolean = synchronized(lock) {
        val cleanId = profileId.trim()
        if (cleanId == DEFAULT_PROFILE_ID || !isValidProfileId(cleanId)) {
            return@synchronized false
        }
        val appCtx = context.applicationContext
        val profiles = loadProfilesLocked(appCtx)
        val remaining = profiles.filterNot { it.id == cleanId }
        val existedInMeta = remaining.size != profiles.size
        if (existedInMeta) {
            saveProfilesLocked(appCtx, remaining)
        }

        val globalPrefs = appCtx.getSharedPreferences(PREFS_GLOBAL, Context.MODE_PRIVATE)
        if (globalPrefs.getString(KEY_ACTIVE_PROFILE_ID, DEFAULT_PROFILE_ID) == cleanId) {
            globalPrefs.edit().putString(KEY_ACTIVE_PROFILE_ID, DEFAULT_PROFILE_ID).apply()
        }

        val prefsName = getScopedPrefsName(cleanId)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                appCtx.deleteSharedPreferences(prefsName)
            } else {
                appCtx.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                    .edit()
                    .clear()
                    .apply()
            }
        } catch (_: Exception) {
        }

        try {
            val profilesRoot = File(appCtx.filesDir, "p2pecho-profiles").canonicalFile
            val targetDir = File(profilesRoot, cleanId).canonicalFile
            if (targetDir.parentFile == profilesRoot && targetDir.exists()) {
                targetDir.deleteRecursively()
            }
        } catch (_: Exception) {
        }

        existedInMeta
    }

    private fun defaultMeta(): ProfileMeta = ProfileMeta(
        id = DEFAULT_PROFILE_ID,
        label = "",
        icon = DEFAULT_ICON,
        createdAtSec = 0L,
    )

    private fun loadProfilesLocked(context: Context): List<ProfileMeta> {
        val appCtx = context.applicationContext
        val raw = appCtx.getSharedPreferences(PREFS_GLOBAL, Context.MODE_PRIVATE)
            .getString(KEY_PROFILES, null)
            ?.trim()
            .orEmpty()
        val parsed = ArrayList<ProfileMeta>()
        if (raw.isNotEmpty()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    if (!isValidProfileId(id)) continue
                    if (parsed.any { it.id == id }) continue
                    val label = obj.optString("label", "").trim()
                    val icon = obj.optString("icon", DEFAULT_ICON).trim().ifBlank { DEFAULT_ICON }
                    val createdAt = obj.optLong("createdAtSec", 0L).coerceAtLeast(0L)
                    parsed.add(ProfileMeta(id, label, icon, createdAt))
                }
            } catch (_: Exception) {
            }
        }
        if (parsed.none { it.id == DEFAULT_PROFILE_ID }) {
            parsed.add(0, defaultMeta())
            saveProfilesLocked(appCtx, parsed)
        }
        return parsed
    }

    private fun saveProfilesLocked(context: Context, profiles: List<ProfileMeta>) {
        val arr = JSONArray()
        for (meta in profiles) {
            arr.put(
                JSONObject().apply {
                    put("id", meta.id)
                    put("label", meta.label)
                    put("icon", meta.icon)
                    put("createdAtSec", meta.createdAtSec)
                }
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS_GLOBAL, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PROFILES, arr.toString())
            .apply()
    }
}
