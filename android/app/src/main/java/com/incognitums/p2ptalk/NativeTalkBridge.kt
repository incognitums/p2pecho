package com.incognitums.p2ptalk

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Thin JNI wrapper bound 1:1 to the 25 `Java_com_incognitums_p2ptalk_NativeTalkBridge_*`
 * symbols exported by `libp2ptalk.so` (`src/android_jni.rs`).
 */
object NativeTalkBridge {
    init {
        System.loadLibrary("p2ptalk")
    }

    @JvmStatic
    external fun nativeInitAndroidContext(appContext: Context): String

    @JvmStatic
    external fun nativeCreateEngine(stateDir: String): Long

    @JvmStatic
    external fun nativeDestroyEngine(handle: Long)

    @JvmStatic
    external fun nativeInitIdentity(
        handle: Long,
        displayName: String,
        passphrase: String?,
    ): String

    @JvmStatic
    external fun nativeUnlockIdentity(handle: Long, passphrase: String?): String

    @JvmStatic
    external fun nativeWhoamiJson(handle: Long): String

    @JvmStatic
    external fun nativePairAdd(
        handle: Long,
        talk1Code: String,
        aliasOverride: String?,
    ): String

    @JvmStatic
    external fun nativeListContactsJson(handle: Long): String

    @JvmStatic
    external fun nativeRemoveContact(handle: Long, nameOrFp: String): String

    @JvmStatic
    external fun nativeStartListen(handle: Long): String

    @JvmStatic
    external fun nativeStopListen(handle: Long): String

    @JvmStatic
    external fun nativeDialContact(handle: Long, contactName: String): String

    @JvmStatic
    external fun nativeAcceptIncoming(handle: Long): String

    @JvmStatic
    external fun nativeRejectIncoming(handle: Long, reason: String?): String

    @JvmStatic
    external fun nativeSendChat(handle: Long, text: String): String

    @JvmStatic
    external fun nativeSendDirectText(handle: Long, contactName: String, text: String): String

    @JvmStatic
    external fun nativeSendDirectFile(handle: Long, contactName: String, filePath: String): String

    @JvmStatic
    external fun nativeGetChatHistoryJson(handle: Long, peerFingerprint: String, limit: Int): String

    @JvmStatic
    external fun nativeFlushOutbox(handle: Long, contactName: String): String

    @JvmStatic
    external fun nativeSendVoiceFrame(handle: Long, frame: ByteArray): Int

    @JvmStatic
    external fun nativePopVoiceFrame(handle: Long): ByteArray?

    @JvmStatic
    external fun nativeTriggerRekey(handle: Long): String

    @JvmStatic
    external fun nativeSetMuted(handle: Long, muted: Boolean): String

    @JvmStatic
    external fun nativeHangup(handle: Long): String

    @JvmStatic
    external fun nativePollEventsJson(handle: Long): String

    sealed class JniResult<out T> {
        data class Ok<T>(val data: T) : JniResult<T>()
        data class Err(val error: String) : JniResult<Nothing>()
    }

    fun parseObjectEnvelope(rawJson: String): JniResult<JSONObject> {
        return try {
            val root = JSONObject(rawJson)
            if (root.optBoolean("ok", false)) {
                val obj = root.optJSONObject("data") ?: JSONObject()
                JniResult.Ok(obj)
            } else {
                JniResult.Err(root.optString("error", "Unknown native error"))
            }
        } catch (e: Exception) {
            JniResult.Err("Malformed JNI JSON response: ${e.message}")
        }
    }

    fun parseArrayEnvelope(rawJson: String): JniResult<JSONArray> {
        return try {
            val root = JSONObject(rawJson)
            if (root.optBoolean("ok", false)) {
                val arr = root.optJSONArray("data") ?: JSONArray()
                JniResult.Ok(arr)
            } else {
                JniResult.Err(root.optString("error", "Unknown native error"))
            }
        } catch (e: Exception) {
            JniResult.Err("Malformed JNI JSON array response: ${e.message}")
        }
    }
}

data class IdentitySummary(
    val displayName: String,
    val fingerprint: String,
    val endpointId: String,
    val talk1: String,
) {
    companion object {
        fun fromJson(obj: JSONObject): IdentitySummary = IdentitySummary(
            displayName = obj.optString("displayName", "Unknown"),
            fingerprint = obj.optString("fingerprint", ""),
            endpointId = obj.optString("endpointId", ""),
            talk1 = obj.optString("talk1", ""),
        )
    }
}

data class ContactSummary(
    val name: String,
    val alias: String?,
    val peerFingerprint: String,
    val endpointId: String,
    val directAddr: String?,
    val addedAt: Long,
) {
    val effectiveName: String
        get() = alias?.takeIf { it.isNotBlank() } ?: name

    companion object {
        fun fromJson(obj: JSONObject): ContactSummary = ContactSummary(
            name = obj.optString("name", ""),
            alias = if (obj.isNull("alias")) null else obj.optString("alias", ""),
            peerFingerprint = obj.optString("peerFingerprint", ""),
            endpointId = obj.optString("endpointId", ""),
            directAddr = if (obj.isNull("directAddr")) null else obj.optString("directAddr", ""),
            addedAt = obj.optLong("addedAt", 0L),
        )
    }
}

data class ChatRecordItem(
    val id: String,
    val peerFingerprint: String,
    val direction: String,
    val kind: String,
    val text: String?,
    val fileName: String?,
    val filePath: String?,
    val fileSize: Long?,
    val sha256: String?,
    val ts: Long,
    val status: String,
) {
    val isMine: Boolean
        get() = direction == "out"

    val isFile: Boolean
        get() = kind == "file"

    companion object {
        fun fromJson(obj: JSONObject): ChatRecordItem = ChatRecordItem(
            id = obj.optString("id", ""),
            peerFingerprint = obj.optString("peerFingerprint", ""),
            direction = obj.optString("direction", "in"),
            kind = obj.optString("kind", "text"),
            text = if (obj.isNull("text")) null else obj.optString("text", ""),
            fileName = if (obj.isNull("fileName")) null else obj.optString("fileName", ""),
            filePath = if (obj.isNull("filePath")) null else obj.optString("filePath", ""),
            fileSize = if (obj.isNull("fileSize")) null else obj.optLong("fileSize", 0L),
            sha256 = if (obj.isNull("sha256")) null else obj.optString("sha256", ""),
            ts = obj.optLong("ts", 0L),
            status = obj.optString("status", "sent"),
        )
    }
}

/**
 * Process-wide coordinator for the native `TalkEngine` handle, `VoiceAudioEngine`,
 * and active call state so `MainActivity` and `CallForegroundService` stay synchronized.
 */
object TalkEngineManager {
    private val lock = Any()

    @Volatile
    var engineHandle: Long = 0L
        private set

    @Volatile
    var isListening: Boolean = false

    @Volatile
    var inCall: Boolean = false

    @Volatile
    var activePeerName: String? = null

    @Volatile
    var isMuted: Boolean = false

    @Volatile
    var onExternalHangupCallback: (() -> Unit)? = null

    private var audioEngine: VoiceAudioEngine? = null

    fun ensureInitialized(context: Context): Result<IdentitySummary> {
        val appCtx = context.applicationContext
        synchronized(lock) {
            // Mandatory: initialize ndk-context BEFORE creating TalkEngine / iroh endpoint.
            val ctxRes = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeInitAndroidContext(appCtx)
            )
            if (ctxRes is NativeTalkBridge.JniResult.Err) {
                return Result.failure(IllegalStateException("Context init failed: ${ctxRes.error}"))
            }

            val stateDir = File(appCtx.filesDir, "p2ptalk-state").apply { mkdirs() }
            if (engineHandle == 0L) {
                val handle = NativeTalkBridge.nativeCreateEngine(stateDir.absolutePath)
                if (handle == 0L) {
                    return Result.failure(IllegalStateException("nativeCreateEngine returned null handle"))
                }
                engineHandle = handle
            }

            if (audioEngine == null) {
                audioEngine = VoiceAudioEngine(appCtx)
            }

            // If already unlocked in memory, return current identity.
            val whoami = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeWhoamiJson(engineHandle)
            )
            if (whoami is NativeTalkBridge.JniResult.Ok) {
                return Result.success(IdentitySummary.fromJson(whoami.data))
            }

            // Attempt unlock if identity.enc exists; otherwise initialize a new identity.
            val idFile = File(stateDir, "identity.enc")
            if (idFile.isFile) {
                val unlocked = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeUnlockIdentity(engineHandle, null)
                )
                if (unlocked is NativeTalkBridge.JniResult.Ok) {
                    return Result.success(IdentitySummary.fromJson(unlocked.data))
                }
            }

            val defaultName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android-Peer"
            val created = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeInitIdentity(engineHandle, defaultName, null)
            )
            return when (created) {
                is NativeTalkBridge.JniResult.Ok -> Result.success(IdentitySummary.fromJson(created.data))
                is NativeTalkBridge.JniResult.Err -> Result.failure(IllegalStateException(created.error))
            }
        }
    }

    fun startCallMedia(context: Context, peerName: String) {
        val appCtx = context.applicationContext
        val handle = engineHandle
        if (handle == 0L) return
        inCall = true
        activePeerName = peerName
        isMuted = false
        val engine = synchronized(lock) {
            audioEngine ?: VoiceAudioEngine(appCtx).also { audioEngine = it }
        }
        engine.setMuted(false)
        engine.start(handle)
        CallForegroundService.startCall(appCtx, peerName, "🔒 X25519+ML-KEM-768 · Active Call")
    }

    fun stopCallMedia(context: Context) {
        val appCtx = context.applicationContext
        inCall = false
        activePeerName = null
        isMuted = false
        audioEngine?.stop()
        CallForegroundService.stopCall(appCtx)
    }

    fun setMuted(muted: Boolean): NativeTalkBridge.JniResult<JSONObject> {
        val handle = engineHandle
        if (handle == 0L) return NativeTalkBridge.JniResult.Err("Engine not initialized")
        isMuted = muted
        audioEngine?.setMuted(muted)
        return NativeTalkBridge.parseObjectEnvelope(NativeTalkBridge.nativeSetMuted(handle, muted))
    }

    fun setSpeakerphone(enabled: Boolean) {
        audioEngine?.setSpeakerphone(enabled)
    }

    fun isSpeakerphoneOn(): Boolean = audioEngine?.isSpeakerphoneOn() ?: false

    fun hangupActiveCall(context: Context) {
        val handle = engineHandle
        if (handle != 0L) {
            try {
                NativeTalkBridge.nativeHangup(handle)
            } catch (_: Exception) {
            }
        }
        stopCallMedia(context)
        onExternalHangupCallback?.invoke()
    }
}
