package com.incognitums.p2pecho

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Thin JNI wrapper bound 1:1 to the 44 `Java_com_incognitums_p2pecho_NativeTalkBridge_*`
 * symbols exported by `libp2pecho.so` (`src/android_jni.rs`).
 */
object NativeTalkBridge {
    init {
        System.loadLibrary("p2pecho")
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
        echo1Code: String,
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
    external fun nativeNetworkChange(handle: Long): String

    @JvmStatic
    external fun nativeGetNetworkStatusJson(handle: Long): String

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

    @JvmStatic
    external fun nativeExportBackup(
        handle: Long,
        outPath: String,
        passphrase: String,
        includeChats: Boolean,
    ): String

    @JvmStatic
    external fun nativeImportBackup(
        handle: Long,
        inPath: String,
        passphrase: String,
    ): String

    @JvmStatic
    external fun nativeClearChatHistory(
        handle: Long,
        peerFingerprint: String,
    ): String

    @JvmStatic
    external fun nativePruneChatHistory(
        handle: Long,
        peerFingerprint: String,
        maxAgeSecs: Long,
    ): String

    @JvmStatic
    external fun nativeSetCustomRelayUrl(handle: Long, urlOrNull: String?): String

    @JvmStatic
    external fun nativeGetCustomRelayUrl(handle: Long): String

    @JvmStatic
    external fun nativeSendDirectTextReply(
        handle: Long,
        contactName: String,
        text: String,
        replyToId: String?,
        replyToPreview: String?,
    ): String

    @JvmStatic
    external fun nativeDeleteChatMessage(
        handle: Long,
        peerFingerprint: String,
        messageId: String,
    ): String

    @JvmStatic
    external fun nativeRenameContact(
        handle: Long,
        peerFpOrName: String,
        newAlias: String?,
    ): String

    @JvmStatic
    external fun nativeStartIncomingCallerTune(
        handle: Long,
        pcmPath: String,
    ): String

    @JvmStatic
    external fun nativePopEarlyMediaFrame(handle: Long): ByteArray?

    @JvmStatic
    external fun nativeSetPairRequestMode(
        handle: Long,
        mode: String,
        durationSecs: Long,
    ): String

    @JvmStatic
    external fun nativeGetPairRequestStatusJson(handle: Long): String

    @JvmStatic
    external fun nativeSendPairRequest(
        handle: Long,
        peerEcho1: String,
        alias: String?,
        note: String?,
    ): String

    @JvmStatic
    external fun nativeListPairRequestsJson(handle: Long): String

    @JvmStatic
    external fun nativeAcceptPairRequest(
        handle: Long,
        peerFingerprint: String,
        alias: String?,
    ): String

    @JvmStatic
    external fun nativeRejectPairRequest(
        handle: Long,
        peerFingerprint: String,
    ): Boolean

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

data class PendingPairRequestItem(
    val peerFingerprint: String,
    val peerName: String,
    val echo1: String,
    val note: String,
    val sas: String,
    val createdAt: Long,
    val expiresAt: Long,
) {
    companion object {
        fun fromJson(obj: JSONObject): PendingPairRequestItem = PendingPairRequestItem(
            peerFingerprint = obj.optString("peerFingerprint", ""),
            peerName = obj.optString("peerName", ""),
            echo1 = obj.optString("echo1", ""),
            note = obj.optString("note", ""),
            sas = obj.optString("sas", ""),
            createdAt = obj.optLong("createdAt", 0L),
            expiresAt = obj.optLong("expiresAt", 0L),
        )
    }
}

data class PairRequestStatus(
    val mode: String,
    val expiresAt: Long?,
    val remainingSecs: Long,
    val pendingCount: Int,
) {
    companion object {
        val OFF = PairRequestStatus(mode = "off", expiresAt = null, remainingSecs = 0L, pendingCount = 0)

        fun fromJson(obj: JSONObject): PairRequestStatus = PairRequestStatus(
            mode = obj.optString("mode", "off"),
            expiresAt = if (obj.isNull("expiresAt")) null else obj.optLong("expiresAt", 0L),
            remainingSecs = obj.optLong("remainingSecs", 0L),
            pendingCount = obj.optInt("pendingCount", 0),
        )
    }
}

data class IdentitySummary(
    val displayName: String,
    val fingerprint: String,
    val endpointId: String,
    val echo1: String,
) {
    companion object {
        fun fromJson(obj: JSONObject): IdentitySummary = IdentitySummary(
            displayName = obj.optString("displayName", "Unknown"),
            fingerprint = obj.optString("fingerprint", ""),
            endpointId = obj.optString("endpointId", ""),
            echo1 = obj.optString("echo1", ""),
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
    val replyToId: String? = null,
    val replyToPreview: String? = null,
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
            replyToId = if (obj.isNull("replyToId")) null else obj.optString("replyToId", "").takeIf { it.isNotBlank() },
            replyToPreview = if (obj.isNull("replyToPreview")) null else obj.optString("replyToPreview", "").takeIf { it.isNotBlank() },
        )
    }
}

/**
 * Process-wide coordinator for the native `TalkEngine` handle, `VoiceAudioEngine`,
 * and active call state so `MainActivity` and `CallForegroundService` stay synchronized.
 */
object TalkEngineManager {
    private const val PREFS_NICKNAMES = "p2pecho_contact_nicknames"
    private const val MAX_QUEUED_UI_EVENTS = 256

    private val lock = Any()
    private val pollLock = Any()
    private val uiQueueLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    sealed class ProfileInitResult {
        data class Unlocked(val summary: IdentitySummary, val profileId: String) : ProfileInitResult()
        data class PassphraseRequired(val profileId: String) : ProfileInitResult()
        data class Error(val message: String) : ProfileInitResult()
    }

    @Volatile
    var engineHandle: Long = 0L
        private set

    @Volatile
    var activeProfileId: String = ProfileStore.DEFAULT_PROFILE_ID
        private set

    @Volatile
    var standbyEngineHandle: Long = 0L
        private set

    @Volatile
    var standbyProfileId: String? = null
        private set

    @Volatile
    var standbyPendingIncomingCaller: String? = null

    @Volatile
    var standbyPendingIncomingFingerprint: String? = null

    @Volatile
    private var localStandbyRejectInProgress: Boolean = false

    private val standbyUnreadCountsByPeer = ConcurrentHashMap<String, Int>()

    @Volatile
    var onStandbyStateChangedCallback: (() -> Unit)? = null

    @Volatile
    var onStandbyIncomingCallCallback: ((profileId: String, callerName: String, fingerprint: String) -> Unit)? = null

    @Volatile
    var onStandbyIncomingEndedCallback: (() -> Unit)? = null

    @Volatile
    var onStandbyProfileSwappedCallback: ((newActiveProfileId: String, autoAcceptedCall: Boolean) -> Unit)? = null

    @Volatile
    var isProfileLockedByPassphrase: Boolean = false
        private set

    @Volatile
    var isListening: Boolean = false

    fun hasAnyActiveListener(): Boolean = isListening || standbyEngineHandle != 0L

    @Volatile
    var inCall: Boolean = false

    @Volatile
    var activePeerName: String? = null

    @Volatile
    var isMuted: Boolean = false

    @Volatile
    var isDialing: Boolean = false

    @Volatile
    var isAudioFocusInterrupted: Boolean = false

    @Volatile
    var activePeerFingerprint: String? = null

    @Volatile
    var activeCallDirection: String? = null

    @Volatile
    var activeCallStartedEpochSec: Long = 0L

    @Volatile
    var activeCallStartedElapsedMs: Long = 0L

    @Volatile
    var activeCallCodec: String = ""

    @Volatile
    var activeCallRoute: String = ""

    @Volatile
    var isActivityForeground: Boolean = false

    @Volatile
    var pendingIncomingCaller: String? = null

    @Volatile
    var pendingIncomingFingerprint: String? = null

    @Volatile
    var pendingCallWaitingCaller: String? = null

    @Volatile
    var pendingCallWaitingFingerprint: String? = null

    @Volatile
    private var localRejectInProgress: Boolean = false

    @Volatile
    var onExternalHangupCallback: (() -> Unit)? = null

    @Volatile
    var onAudioFocusInterruptedCallback: ((Boolean) -> Unit)? = null

    @Volatile
    var onMissedCallRecordedCallback: (() -> Unit)? = null

    @Volatile
    var onCallLogRecordedCallback: (() -> Unit)? = null

    @Volatile
    var onDialRingingCallback: ((peerName: String, remoteEarlyMedia: Boolean) -> Unit)? = null

    @Volatile
    var onPairRequestReceivedCallback: ((peerFingerprint: String, peerName: String, note: String, sas: String) -> Unit)? = null

    @Volatile
    var onPairRequestAcceptedCallback: ((peerFingerprint: String, peerName: String) -> Unit)? = null

    private val callerTuneExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "p2pecho-caller-tune").apply { isDaemon = true }
    }

    private fun maybeStartIncomingCallerTune(
        appCtx: Context,
        targetHandle: Long,
        profileId: String,
    ) {
        if (targetHandle == 0L) return
        val pcmPath = SoundPrefs.getEffectiveCallerTunePcmPath(appCtx, profileId) ?: return
        try {
            callerTuneExecutor.execute {
                try {
                    NativeTalkBridge.nativeStartIncomingCallerTune(targetHandle, pcmPath)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    fun startEarlyMediaPlayback() {
        val h = engineHandle
        if (h == 0L) return
        audioEngine?.startEarlyMediaPlayback(h)
    }

    fun stopEarlyMediaPlayback() {
        audioEngine?.stopEarlyMediaPlayback()
    }

    fun notifyMissedCallRecorded() {
        onMissedCallRecordedCallback?.let { cb ->
            mainHandler.post { cb.invoke() }
        }
    }

    fun notifyCallLogRecorded() {
        onCallLogRecordedCallback?.let { cb ->
            mainHandler.post { cb.invoke() }
        }
    }

    fun markOutgoingCallContext(peerFingerprint: String, peerName: String) {
        val cleanFp = peerFingerprint.trim().lowercase(Locale.US)
        if (cleanFp.isNotEmpty()) {
            activePeerFingerprint = cleanFp
        }
        if (peerName.isNotBlank()) {
            activePeerName = peerName
        }
        activeCallDirection = "out"
        activeCallStartedEpochSec = 0L
        activeCallStartedElapsedMs = 0L
        activeCallCodec = ""
        activeCallRoute = ""
    }

    fun recordConnectedCallContext(
        peerFingerprint: String?,
        peerName: String?,
        direction: String?,
        codec: String?,
        route: String?,
    ) {
        val resolvedFp = peerFingerprint?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            ?: pendingIncomingFingerprint?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            ?: pendingCallWaitingFingerprint?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            ?: activePeerFingerprint.orEmpty()
        if (resolvedFp.isNotEmpty()) {
            activePeerFingerprint = resolvedFp
        }
        if (!peerName.isNullOrBlank()) {
            activePeerName = peerName
        }
        val resolvedDir = direction?.takeIf { it == "in" || it == "out" }
            ?: activeCallDirection
            ?: if (!pendingIncomingFingerprint.isNullOrBlank() ||
                !pendingIncomingCaller.isNullOrBlank() ||
                !pendingCallWaitingFingerprint.isNullOrBlank() ||
                !pendingCallWaitingCaller.isNullOrBlank()
            ) {
                "in"
            } else {
                "out"
            }
        activeCallDirection = resolvedDir
        if (!codec.isNullOrBlank()) {
            activeCallCodec = codec
        }
        if (!route.isNullOrBlank()) {
            activeCallRoute = route
        }
        if (activeCallStartedElapsedMs == 0L) {
            activeCallStartedElapsedMs = SystemClock.elapsedRealtime()
            activeCallStartedEpochSec = System.currentTimeMillis() / 1000L
        }
    }

    fun finalizeActiveCallLog(context: Context) {
        val appCtx = context.applicationContext
        val startedElapsed = activeCallStartedElapsedMs
        val startedEpoch = activeCallStartedEpochSec
        val fp = activePeerFingerprint.orEmpty()
        val name = activePeerName.orEmpty()
        val dir = activeCallDirection ?: "out"
        val codec = activeCallCodec
        val route = activeCallRoute

        activePeerFingerprint = null
        activeCallDirection = null
        activeCallStartedEpochSec = 0L
        activeCallStartedElapsedMs = 0L
        activeCallCodec = ""
        activeCallRoute = ""

        if (startedElapsed > 0L && (fp.isNotEmpty() || name.isNotEmpty())) {
            val durationSec = ((SystemClock.elapsedRealtime() - startedElapsed) / 1000L).coerceAtLeast(0L)
            val ts = if (startedEpoch > 0L) startedEpoch else (System.currentTimeMillis() / 1000L) - durationSec
            CallLogStore.recordCall(
                context = appCtx,
                peerFingerprint = fp,
                peerName = name,
                direction = dir,
                startedTs = ts,
                durationSec = durationSec,
                codec = codec,
                route = route,
            )
            notifyCallLogRecorded()
        }
    }

    @Volatile
    var onUiEventListener: ((JSONObject) -> Unit)? = null

    @Volatile
    var activeLockScreenCallListener: ((JSONObject) -> Unit)? = null

    private val pendingUiEvents = ArrayDeque<JSONObject>()
    private val unreadCountsByPeer = ConcurrentHashMap<String, Int>()

    private var audioEngine: VoiceAudioEngine? = null

    fun isForegroundUnlocked(context: Context): Boolean {
        if (!isActivityForeground) return false
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return false
        val km = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && km.isKeyguardLocked) return false
        return true
    }

    fun incrementUnread(peerFingerprint: String): Int {
        val key = peerFingerprint.trim().lowercase(Locale.US)
        if (key.isEmpty()) return 0
        val next = (unreadCountsByPeer[key] ?: 0) + 1
        unreadCountsByPeer[key] = next
        return next
    }

    fun getUnreadCount(peerFingerprint: String): Int {
        val key = peerFingerprint.trim().lowercase(Locale.US)
        if (key.isEmpty()) return 0
        return unreadCountsByPeer[key] ?: 0
    }

    fun clearUnread(peerFingerprint: String): Boolean {
        val key = peerFingerprint.trim().lowercase(Locale.US)
        if (key.isEmpty()) return false
        return unreadCountsByPeer.remove(key) != null
    }

    fun resolvePeerDisplayName(
        context: Context,
        fallbackName: String,
        fingerprint: String,
        handle: Long = engineHandle,
        profileId: String = activeProfileId,
    ): String {
        val appCtx = context.applicationContext
        val fpKey = fingerprint.trim().lowercase(Locale.US)
        if (fpKey.isNotEmpty()) {
            val scoped = ProfileStore.getProfilePrefs(appCtx, profileId)
            scoped.getString("contact_nick_$fpKey", null)?.takeIf { it.isNotBlank() }?.let { return it }
            if (profileId == ProfileStore.DEFAULT_PROFILE_ID) {
                val legacy = appCtx.getSharedPreferences(
                    PREFS_NICKNAMES,
                    Context.MODE_PRIVATE,
                )
                legacy.getString(fpKey, null)?.takeIf { it.isNotBlank() }?.let { return it }
            }

            if (handle != 0L) {
                val res = NativeTalkBridge.parseArrayEnvelope(
                    NativeTalkBridge.nativeListContactsJson(handle)
                )
                if (res is NativeTalkBridge.JniResult.Ok) {
                    val arr = res.data
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val c = ContactSummary.fromJson(obj)
                        if (c.peerFingerprint.equals(fpKey, ignoreCase = true)) {
                            return c.effectiveName
                        }
                    }
                }
            }
        }
        return fallbackName.ifBlank { AppLang.tr("คู่สาย", "Peer") }
    }

    fun attachUiEventListener(listener: (JSONObject) -> Unit) {
        val drained: List<JSONObject>
        synchronized(uiQueueLock) {
            onUiEventListener = listener
            drained = pendingUiEvents.toList()
            pendingUiEvents.clear()
        }
        if (drained.isNotEmpty()) {
            mainHandler.post {
                val activeListener = onUiEventListener ?: return@post
                for (ev in drained) {
                    activeListener.invoke(ev)
                }
            }
        }
    }

    fun detachUiEventListener(listener: (JSONObject) -> Unit) {
        synchronized(uiQueueLock) {
            if (onUiEventListener === listener) {
                onUiEventListener = null
            }
        }
    }

    fun attachLockScreenCallListener(listener: (JSONObject) -> Unit) {
        activeLockScreenCallListener = listener
    }

    fun detachLockScreenCallListener(listener: (JSONObject) -> Unit) {
        if (activeLockScreenCallListener === listener) {
            activeLockScreenCallListener = null
        }
    }

    fun notifyLockScreenCallEnded() {
        val listener = activeLockScreenCallListener ?: return
        val ev = JSONObject().put("type", "Hangup")
        mainHandler.post { listener.invoke(ev) }
    }

    private fun enqueueUiEvent(ev: JSONObject) {
        synchronized(uiQueueLock) {
            if (pendingUiEvents.size >= MAX_QUEUED_UI_EVENTS) {
                pendingUiEvents.removeFirst()
            }
            pendingUiEvents.addLast(ev)
        }
    }

    /**
     * Single entry point for polling native engine events. Synchronized so duplicate
     * polling across ForegroundService and Activity can never occur.
     */
    fun pollAndDispatchEvents(context: Context) {
        if (engineHandle == 0L && standbyEngineHandle == 0L) return
        val appCtx = context.applicationContext

        synchronized(pollLock) {
            val handle = engineHandle
            if (handle != 0L) {
                val raw = NativeTalkBridge.nativePollEventsJson(handle)
                val parsed = NativeTalkBridge.parseArrayEnvelope(raw)
                if (parsed is NativeTalkBridge.JniResult.Ok) {
                    val events: JSONArray = parsed.data
                    if (events.length() > 0) {
                        val foregroundUnlocked = isForegroundUnlocked(appCtx)
                        val activeListener = onUiEventListener

                        for (i in 0 until events.length()) {
                            val ev = events.optJSONObject(i) ?: continue
                            val evType = ev.optString("type", "")
                            if (evType == "DialRinging") {
                                val peerName = ev.optString("peerName", "")
                                val remoteEarly = ev.optBoolean("remoteEarlyMedia", false)
                                onDialRingingCallback?.let { cb ->
                                    mainHandler.post { cb.invoke(peerName, remoteEarly) }
                                }
                                continue
                            }
                            if (evType == "PairRequestReceived") {
                                val fp = ev.optString("peerFingerprint", "")
                                val pName = ev.optString("peerName", "")
                                val note = ev.optString("note", "")
                                val sas = ev.optString("sas", "")
                                if (!PeerPrefs.isPeerBlocked(appCtx, fp)) {
                                    CallForegroundService.showPairRequestNotification(appCtx, pName, fp, sas, note)
                                    onPairRequestReceivedCallback?.let { cb ->
                                        mainHandler.post { cb.invoke(fp, pName, note, sas) }
                                    }
                                }
                                continue
                            }
                            if (evType == "PairRequestAccepted") {
                                val fp = ev.optString("peerFingerprint", "")
                                val pName = ev.optString("peerName", "")
                                CallForegroundService.showPairAcceptedNotification(appCtx, pName, fp)
                                onPairRequestAcceptedCallback?.let { cb ->
                                    mainHandler.post { cb.invoke(fp, pName) }
                                }
                                continue
                            }
                            if (evType == "IncomingCall" || evType == "CallWaiting") {
                                val fp = ev.optString("fingerprint", "")
                                if (PeerPrefs.isPeerBlocked(appCtx, fp)) {
                                    silentlyRejectBlockedCall(fp)
                                    continue
                                }
                                if (evType == "IncomingCall" && !inCall) {
                                    maybeStartIncomingCallerTune(appCtx, handle, activeProfileId)
                                }
                            }
                            logEngineEventMetadata(ev)
                            if (evType == "Diagnostic") continue
                            if (foregroundUnlocked && activeListener != null) {
                                mainHandler.post {
                                    val currentListener = onUiEventListener
                                    if (currentListener != null) {
                                        currentListener.invoke(ev)
                                    } else {
                                        enqueueUiEvent(ev)
                                    }
                                }
                            } else {
                                handleBackgroundOrLockedEvent(appCtx, ev)
                                if (evType == "Connected" || evType == "Rekeyed" || evType == "Hangup" || evType == "Error") {
                                    val lsListener = activeLockScreenCallListener
                                    if (lsListener != null) {
                                        mainHandler.post { lsListener.invoke(ev) }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Read standby handle & profileId strictly inside pollLock to avoid UAF
            val sHandle = standbyEngineHandle
            val sProfileId = standbyProfileId
            if (sHandle != 0L && sProfileId != null) {
                val sRaw = NativeTalkBridge.nativePollEventsJson(sHandle)
                val sParsed = NativeTalkBridge.parseArrayEnvelope(sRaw)
                if (sParsed is NativeTalkBridge.JniResult.Ok) {
                    val sEvents: JSONArray = sParsed.data
                    for (i in 0 until sEvents.length()) {
                        val ev = sEvents.optJSONObject(i) ?: continue
                        handleStandbyEvent(appCtx, sHandle, sProfileId, ev)
                    }
                }
            }
        }
    }

    private fun handleStandbyEvent(
        appCtx: Context,
        sHandle: Long,
        sProfileId: String,
        ev: JSONObject,
    ) {
        when (ev.optString("type", "")) {
            "IncomingCall" -> {
                val rawCaller = ev.optString("callerName", "Unknown")
                val fp = ev.optString("fingerprint", "")
                if (PeerPrefs.isPeerBlocked(appCtx, fp, sProfileId)) {
                    localStandbyRejectInProgress = true
                    DebugLogStore.log("STBY", "Silently rejected call from blocked peer (${fp.take(8)})")
                    try {
                        silentRejectExecutor.execute {
                            synchronized(pollLock) {
                                val h = if (standbyEngineHandle == sHandle) standbyEngineHandle else 0L
                                if (h != 0L) {
                                    try {
                                        NativeTalkBridge.nativeRejectIncoming(h, "blocked")
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                    return
                }
                val displayName = resolvePeerDisplayName(appCtx, rawCaller, fp, sHandle, sProfileId)
                val activeBusy = inCall ||
                    !pendingIncomingCaller.isNullOrBlank() ||
                    !pendingIncomingFingerprint.isNullOrBlank()
                if (activeBusy) {
                    localStandbyRejectInProgress = true
                    DebugLogStore.log("STBY", "Active busy — auto-rejecting standby incoming call")
                    try {
                        silentRejectExecutor.execute {
                            synchronized(pollLock) {
                                val h = if (standbyEngineHandle == sHandle) standbyEngineHandle else 0L
                                if (h != 0L) {
                                    try {
                                        NativeTalkBridge.nativeRejectIncoming(h, "busy")
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                    MissedCallStore.recordMissedCall(appCtx, fp, displayName, profileId = sProfileId)
                    CallForegroundService.showStandbyMissedCallNotification(appCtx, sProfileId, displayName, fp)
                    return
                }
                localStandbyRejectInProgress = false
                standbyPendingIncomingCaller = displayName
                standbyPendingIncomingFingerprint = fp
                maybeStartIncomingCallerTune(appCtx, sHandle, sProfileId)
                DebugLogStore.log("STBY", "IncomingCall on standby profile=$sProfileId")
                CallForegroundService.handleStandbyIncomingCall(appCtx, sProfileId, displayName, fp)
                onStandbyIncomingCallCallback?.let { cb ->
                    mainHandler.post { cb.invoke(sProfileId, displayName, fp) }
                }
            }
            "Hangup" -> {
                val hadPending = !standbyPendingIncomingCaller.isNullOrBlank() ||
                    !standbyPendingIncomingFingerprint.isNullOrBlank()
                val missedRaw = standbyPendingIncomingCaller.orEmpty()
                val missedFp = standbyPendingIncomingFingerprint.orEmpty()
                standbyPendingIncomingCaller = null
                standbyPendingIncomingFingerprint = null
                CallForegroundService.dismissStandbyIncomingCallAlert(appCtx)
                onStandbyIncomingEndedCallback?.let { cb ->
                    mainHandler.post { cb.invoke() }
                }
                if (hadPending && !localStandbyRejectInProgress) {
                    val missedName = resolvePeerDisplayName(appCtx, missedRaw, missedFp, sHandle, sProfileId)
                    MissedCallStore.recordMissedCall(appCtx, missedFp, missedName, profileId = sProfileId)
                    CallForegroundService.showStandbyMissedCallNotification(appCtx, sProfileId, missedName, missedFp)
                }
                localStandbyRejectInProgress = false
                DebugLogStore.log("STBY", "Hangup on standby profile=$sProfileId")
            }
            "DirectMessage" -> {
                val peerFp = ev.optString("peerFingerprint", "")
                if (PeerPrefs.isPeerBlocked(appCtx, peerFp, sProfileId)) return
                val rawName = ev.optString("peerName", AppLang.tr("เพื่อน", "Friend"))
                val text = ev.optString("text", "")
                val displayPeer = resolvePeerDisplayName(appCtx, rawName, peerFp, sHandle, sProfileId)
                val key = peerFp.trim().lowercase(Locale.US)
                if (key.isNotEmpty()) {
                    standbyUnreadCountsByPeer[key] = (standbyUnreadCountsByPeer[key] ?: 0) + 1
                }
                DebugLogStore.log("STBY", "DirectMessage on standby profile=$sProfileId")
                if (!PeerPrefs.isPeerMuted(appCtx, peerFp, sProfileId)) {
                    val preview = text.ifBlank { AppLang.tr("ข้อความใหม่", "New message") }
                    CallForegroundService.handleStandbyDirectMessage(appCtx, sProfileId, peerFp, displayPeer, preview)
                }
            }
            "DirectFileReceived" -> {
                val peerFp = ev.optString("peerFingerprint", "")
                if (PeerPrefs.isPeerBlocked(appCtx, peerFp, sProfileId)) return
                val rawName = ev.optString("peerName", AppLang.tr("เพื่อน", "Friend"))
                val fileName = ev.optString("fileName", "file.bin")
                val fileSize = ev.optLong("fileSize", 0L)
                val displayPeer = resolvePeerDisplayName(appCtx, rawName, peerFp, sHandle, sProfileId)
                val key = peerFp.trim().lowercase(Locale.US)
                if (key.isNotEmpty()) {
                    standbyUnreadCountsByPeer[key] = (standbyUnreadCountsByPeer[key] ?: 0) + 1
                }
                DebugLogStore.log("STBY", "DirectFileReceived size=${fileSize}B on standby profile=$sProfileId")
                if (!PeerPrefs.isPeerMuted(appCtx, peerFp, sProfileId)) {
                    val sizeLabel = formatFileSizeCompact(fileSize)
                    val preview = AppLang.tr(
                        "📎 ส่งไฟล์: $fileName ($sizeLabel)",
                        "📎 Sent file: $fileName ($sizeLabel)",
                    )
                    CallForegroundService.handleStandbyDirectMessage(appCtx, sProfileId, peerFp, displayPeer, preview)
                }
            }
            "Diagnostic" -> if (DebugLogStore.enabled) {
                DebugLogStore.log("STBY-${ev.optString("tag", "DBG")}", ev.optString("message", ""))
            }
        }
    }

    private fun logEngineEventMetadata(ev: JSONObject) {
        if (!DebugLogStore.enabled) return
        when (ev.optString("type", "")) {
            "IncomingCall" -> DebugLogStore.log("EVT", "IncomingCall from ${ev.optString("callerName", "?")}")
            "CallWaiting" -> DebugLogStore.log("EVT", "CallWaiting from ${ev.optString("callerName", "?")}")
            "CallWaitingEnded" -> DebugLogStore.log("EVT", "CallWaitingEnded (${ev.optString("reason", "")})")
            "Connected" -> DebugLogStore.log(
                "EVT",
                "Connected codec=${ev.optString("codec", "")} route=${ev.optString("route", "")} rtt=${ev.optInt("rttMs", -1)}ms",
            )
            "Hangup" -> DebugLogStore.log("EVT", "Hangup (${ev.optString("reason", "")})")
            "DirectMessage" -> DebugLogStore.log("EVT", "DirectMessage received (${ev.optString("id", "")})")
            "DirectFileReceived" -> DebugLogStore.log(
                "EVT",
                "DirectFileReceived size=${ev.optLong("fileSize", 0L)}B",
            )
            "Error" -> DebugLogStore.log("ERR", ev.optString("message", "unknown error"))
            "Diagnostic" -> DebugLogStore.log(ev.optString("tag", "DBG"), ev.optString("message", ""))
        }
    }

    fun markLocalRejectInitiated() {
        localRejectInProgress = true
    }

    fun clearLocalRejectInitiated() {
        localRejectInProgress = false
    }

    fun consumeLocalRejectInitiated(): Boolean {
        val prev = localRejectInProgress
        localRejectInProgress = false
        return prev
    }

    private val silentRejectExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "p2pecho-block-reject").apply { isDaemon = true }
    }

    private fun silentlyRejectBlockedCall(fingerprint: String) {
        val handle = engineHandle
        if (handle == 0L) return
        markLocalRejectInitiated()
        DebugLogStore.log("BLK", "Silently rejected call from blocked peer (${fingerprint.take(8)})")
        try {
            silentRejectExecutor.execute {
                val h = engineHandle
                if (h != 0L) {
                    try {
                        NativeTalkBridge.nativeRejectIncoming(h, "blocked")
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun handleBackgroundOrLockedEvent(appCtx: Context, ev: JSONObject) {
        when (ev.optString("type", "")) {
            "IncomingCall" -> {
                val rawCaller = ev.optString("callerName", "Unknown")
                val fp = ev.optString("fingerprint", "")
                if (PeerPrefs.isPeerBlocked(appCtx, fp)) {
                    silentlyRejectBlockedCall(fp)
                    return
                }
                localRejectInProgress = false
                val displayName = resolvePeerDisplayName(appCtx, rawCaller, fp)
                pendingIncomingCaller = displayName
                pendingIncomingFingerprint = fp
                CallForegroundService.handleBackgroundIncomingCall(appCtx, displayName, fp)
            }
            "CallWaiting" -> {
                val rawCaller = ev.optString("callerName", "Unknown")
                val fp = ev.optString("fingerprint", "")
                if (PeerPrefs.isPeerBlocked(appCtx, fp)) {
                    silentlyRejectBlockedCall(fp)
                    return
                }
                localRejectInProgress = false
                val displayName = resolvePeerDisplayName(appCtx, rawCaller, fp)
                pendingCallWaitingCaller = displayName
                pendingCallWaitingFingerprint = fp
                CallForegroundService.handleBackgroundCallWaiting(appCtx, displayName, fp)
                val activeListener = onUiEventListener
                if (activeListener != null) {
                    mainHandler.post { activeListener.invoke(ev) }
                } else {
                    enqueueUiEvent(ev)
                }
            }
            "CallWaitingEnded" -> {
                val reason = ev.optString("reason", "")
                val waitingCaller = pendingCallWaitingCaller
                val waitingFp = pendingCallWaitingFingerprint.orEmpty()
                pendingCallWaitingCaller = null
                pendingCallWaitingFingerprint = null
                CallForegroundService.dismissCallWaitingAlert(appCtx)
                if (reason == "caller cancelled" && !localRejectInProgress) {
                    val missedName = resolvePeerDisplayName(appCtx, waitingCaller.orEmpty(), waitingFp)
                    CallForegroundService.showMissedCallNotification(appCtx, missedName, waitingFp)
                }
                localRejectInProgress = false
                val activeListener = onUiEventListener
                if (activeListener != null) {
                    mainHandler.post { activeListener.invoke(ev) }
                } else {
                    enqueueUiEvent(ev)
                }
            }
            "DirectMessage" -> {
                val peerFp = ev.optString("peerFingerprint", "")
                if (PeerPrefs.isPeerBlocked(appCtx, peerFp)) {
                    return
                }
                val rawName = ev.optString("peerName", AppLang.tr("เพื่อน", "Friend"))
                val text = ev.optString("text", "")
                val displayPeer = resolvePeerDisplayName(appCtx, rawName, peerFp)
                incrementUnread(peerFp)
                if (PeerPrefs.isPeerMuted(appCtx, peerFp)) {
                    return
                }
                val preview = text.ifBlank { AppLang.tr("ข้อความใหม่", "New message") }
                CallForegroundService.handleBackgroundDirectMessage(
                    appCtx,
                    peerFp,
                    displayPeer,
                    preview,
                )
            }
            "DirectFileReceived" -> {
                val peerFp = ev.optString("peerFingerprint", "")
                if (PeerPrefs.isPeerBlocked(appCtx, peerFp)) {
                    return
                }
                val rawName = ev.optString("peerName", AppLang.tr("เพื่อน", "Friend"))
                val fileName = ev.optString("fileName", "file.bin")
                val fileSize = ev.optLong("fileSize", 0L)
                val displayPeer = resolvePeerDisplayName(appCtx, rawName, peerFp)
                incrementUnread(peerFp)
                if (PeerPrefs.isPeerMuted(appCtx, peerFp)) {
                    return
                }
                val sizeLabel = formatFileSizeCompact(fileSize)
                val preview = AppLang.tr(
                    "📎 ส่งไฟล์: $fileName ($sizeLabel)",
                    "📎 Sent file: $fileName ($sizeLabel)",
                )
                CallForegroundService.handleBackgroundDirectMessage(
                    appCtx,
                    peerFp,
                    displayPeer,
                    preview,
                )
            }
            "Hangup" -> {
                isDialing = false
                val hadPendingIncoming =
                    !pendingIncomingCaller.isNullOrBlank() || !pendingIncomingFingerprint.isNullOrBlank()
                val missedRawCaller = pendingIncomingCaller.orEmpty()
                val missedFp = pendingIncomingFingerprint.orEmpty()
                pendingIncomingCaller = null
                pendingIncomingFingerprint = null
                CallForegroundService.dismissIncomingCallAlert(appCtx)
                CallForegroundService.dismissCallWaitingAlert(appCtx)
                if (!inCall && hadPendingIncoming && !localRejectInProgress) {
                    val missedName = resolvePeerDisplayName(appCtx, missedRawCaller, missedFp)
                    CallForegroundService.showMissedCallNotification(appCtx, missedName, missedFp)
                }
                localRejectInProgress = false
                if (inCall) {
                    stopCallMedia(appCtx)
                }
                val activeListener = onUiEventListener
                if (activeListener != null) {
                    mainHandler.post { activeListener.invoke(ev) }
                } else {
                    enqueueUiEvent(ev)
                }
            }
            "Connected" -> {
                isDialing = false
                localRejectInProgress = false
                val evFp = ev.optString("fingerprint", "")
                    .ifBlank { pendingIncomingFingerprint ?: pendingCallWaitingFingerprint ?: activePeerFingerprint.orEmpty() }
                val evDir = if (!pendingIncomingFingerprint.isNullOrBlank() ||
                    !pendingIncomingCaller.isNullOrBlank() ||
                    !pendingCallWaitingFingerprint.isNullOrBlank() ||
                    !pendingCallWaitingCaller.isNullOrBlank()
                ) {
                    "in"
                } else {
                    activeCallDirection
                }
                val evCodec = ev.optString("codec", "")
                val evRoute = ev.optString("route", "")
                val rawPeerName = ev.optString("peerName", AppLang.tr("คู่สาย", "Peer"))
                val peerName = resolvePeerDisplayName(appCtx, rawPeerName, evFp)
                recordConnectedCallContext(evFp, peerName, evDir, evCodec, evRoute)
                pendingIncomingCaller = null
                pendingIncomingFingerprint = null
                pendingCallWaitingCaller = null
                pendingCallWaitingFingerprint = null
                CallForegroundService.dismissIncomingCallAlert(appCtx)
                if (!inCall) {
                    startCallMedia(appCtx, peerName)
                }
                enqueueUiEvent(ev)
            }
            "Diagnostic" -> Unit
            "Error" -> {
                if (inCall) {
                    enqueueUiEvent(ev)
                }
            }
            else -> {
                enqueueUiEvent(ev)
            }
        }
    }

    private fun formatFileSizeCompact(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0))
            b >= 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    fun ensureInitialized(
        context: Context,
        passphrase: String? = null,
    ): Result<IdentitySummary> {
        val targetId = ProfileStore.getActiveProfileId(context)
        return when (val res = ensureProfileInitialized(context, targetId, passphrase)) {
            is ProfileInitResult.Unlocked -> Result.success(res.summary)
            is ProfileInitResult.PassphraseRequired -> Result.failure(
                IllegalStateException("Passphrase required to unlock profile '${res.profileId}'")
            )
            is ProfileInitResult.Error -> Result.failure(IllegalStateException(res.message))
        }
    }

    private fun isPassphraseError(error: String): Boolean {
        val lower = error.lowercase(Locale.US)
        return lower.contains("passphrase") || lower.contains("decrypt") || lower.contains("wrong")
    }

    private fun teardownActiveEngineLocked() {
        val oldHandle = engineHandle
        engineHandle = 0L
        isListening = false
        unreadCountsByPeer.clear()
        pendingIncomingCaller = null
        pendingIncomingFingerprint = null
        pendingCallWaitingCaller = null
        pendingCallWaitingFingerprint = null
        activePeerName = null
        activePeerFingerprint = null
        activeCallDirection = null
        activeCallStartedEpochSec = 0L
        activeCallStartedElapsedMs = 0L
        activeCallCodec = ""
        activeCallRoute = ""
        synchronized(uiQueueLock) {
            pendingUiEvents.clear()
        }
        if (oldHandle != 0L) {
            try {
                NativeTalkBridge.nativeStopListen(oldHandle)
            } catch (_: Exception) {
            }
            try {
                NativeTalkBridge.nativeDestroyEngine(oldHandle)
            } catch (_: Exception) {
            }
        }
    }

    fun ensureProfileInitialized(
        context: Context,
        profileId: String = ProfileStore.getActiveProfileId(context),
        passphrase: String? = null,
    ): ProfileInitResult {
        val appCtx = context.applicationContext
        AppLang.init(appCtx)
        DebugLogStore.init(appCtx)
        if (!ProfileStore.isValidProfileId(profileId)) {
            return ProfileInitResult.Error("Invalid profile id")
        }
        synchronized(lock) {
            // Mandatory: initialize ndk-context BEFORE creating TalkEngine / iroh endpoint.
            val ctxRes = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeInitAndroidContext(appCtx)
            )
            if (ctxRes is NativeTalkBridge.JniResult.Err) {
                return ProfileInitResult.Error("Context init failed: ${ctxRes.error}")
            }

            if (engineHandle != 0L && activeProfileId != profileId) {
                if (inCall) {
                    return ProfileInitResult.Error("Cannot switch profile during an active call")
                }
                synchronized(pollLock) {
                    teardownActiveEngineLocked()
                }
            }

            val stateDir = ProfileStore.getStateDir(appCtx, profileId).apply { mkdirs() }
            if (engineHandle == 0L) {
                val handle = NativeTalkBridge.nativeCreateEngine(stateDir.absolutePath)
                if (handle == 0L) {
                    return ProfileInitResult.Error("nativeCreateEngine returned null handle")
                }
                engineHandle = handle
                activeProfileId = profileId
            }

            if (audioEngine == null) {
                audioEngine = VoiceAudioEngine(appCtx).also { attachAudioEngineListeners(it) }
            }

            // If already unlocked in memory, return current identity.
            val whoami = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeWhoamiJson(engineHandle)
            )
            if (whoami is NativeTalkBridge.JniResult.Ok) {
                isProfileLockedByPassphrase = false
                return ProfileInitResult.Unlocked(IdentitySummary.fromJson(whoami.data), profileId)
            }

            // CRITICAL: Never overwrite an existing identity.enc!
            val idFile = File(stateDir, "identity.enc")
            if (idFile.isFile) {
                val needsPassphrase = ProfileStore.isIdentityPassphraseProtected(stateDir)
                if (needsPassphrase && passphrase.isNullOrEmpty()) {
                    isProfileLockedByPassphrase = true
                    return ProfileInitResult.PassphraseRequired(profileId)
                }
                val unlocked = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeUnlockIdentity(engineHandle, passphrase?.ifEmpty { null })
                )
                return when (unlocked) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        isProfileLockedByPassphrase = false
                        ProfileInitResult.Unlocked(IdentitySummary.fromJson(unlocked.data), profileId)
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        if (needsPassphrase || isPassphraseError(unlocked.error)) {
                            isProfileLockedByPassphrase = true
                            ProfileInitResult.PassphraseRequired(profileId)
                        } else {
                            ProfileInitResult.Error(unlocked.error)
                        }
                    }
                }
            }

            val defaultName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android-Peer"
            val created = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeInitIdentity(engineHandle, defaultName, passphrase?.ifEmpty { null })
            )
            return when (created) {
                is NativeTalkBridge.JniResult.Ok -> {
                    isProfileLockedByPassphrase = false
                    ProfileInitResult.Unlocked(IdentitySummary.fromJson(created.data), profileId)
                }
                is NativeTalkBridge.JniResult.Err -> ProfileInitResult.Error(created.error)
            }
        }
    }

    fun switchProfile(
        context: Context,
        targetProfileId: String,
        passphrase: String? = null,
    ): ProfileInitResult {
        val appCtx = context.applicationContext
        AppLang.init(appCtx)
        DebugLogStore.init(appCtx)
        if (!ProfileStore.isValidProfileId(targetProfileId)) {
            return ProfileInitResult.Error("Invalid profile id")
        }
        if (inCall) {
            return ProfileInitResult.Error("Cannot switch profile during an active call")
        }

        val stateDir = ProfileStore.getStateDir(appCtx, targetProfileId).apply { mkdirs() }
        val idFile = File(stateDir, "identity.enc")
        val needsPassphrase = idFile.isFile && ProfileStore.isIdentityPassphraseProtected(stateDir)
        val alreadyInStandby = standbyEngineHandle != 0L && targetProfileId == standbyProfileId
        if (needsPassphrase && passphrase.isNullOrEmpty() && !alreadyInStandby) {
            return ProfileInitResult.PassphraseRequired(targetProfileId)
        }

        synchronized(lock) {
            if (inCall) {
                return ProfileInitResult.Error("Cannot switch profile during an active call")
            }
            if (engineHandle != 0L && activeProfileId == targetProfileId) {
                val whoami = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeWhoamiJson(engineHandle)
                )
                if (whoami is NativeTalkBridge.JniResult.Ok) {
                    isProfileLockedByPassphrase = false
                    return ProfileInitResult.Unlocked(IdentitySummary.fromJson(whoami.data), targetProfileId)
                }
            }

            // Fast O(1) swap if target profile is already unlocked and running in standby
            if (!inCall && standbyEngineHandle != 0L && targetProfileId == standbyProfileId) {
                var swappedHandle = 0L
                var demotedNeedsListenHandle = 0L
                synchronized(pollLock) {
                    if (!inCall && standbyEngineHandle != 0L && targetProfileId == standbyProfileId) {
                        val wasActiveListening = isListening
                        val oldActiveHandle = engineHandle
                        val oldActiveProfileId = activeProfileId
                        val newActiveHandle = standbyEngineHandle
                        engineHandle = newActiveHandle
                        activeProfileId = targetProfileId
                        standbyEngineHandle = oldActiveHandle
                        standbyProfileId = if (oldActiveHandle != 0L) oldActiveProfileId else null
                        if (!wasActiveListening && oldActiveHandle != 0L) {
                            demotedNeedsListenHandle = oldActiveHandle
                        }
                        swapUnreadMapsLocked()
                        pendingIncomingCaller = null
                        pendingIncomingFingerprint = null
                        pendingCallWaitingCaller = null
                        pendingCallWaitingFingerprint = null
                        standbyPendingIncomingCaller = null
                        standbyPendingIncomingFingerprint = null
                        localStandbyRejectInProgress = false
                        synchronized(uiQueueLock) {
                            pendingUiEvents.clear()
                        }
                        isListening = true
                        isProfileLockedByPassphrase = false
                        swappedHandle = newActiveHandle
                    }
                }
                if (demotedNeedsListenHandle != 0L) {
                    try {
                        NativeTalkBridge.nativeStartListen(demotedNeedsListenHandle)
                    } catch (_: Exception) {
                    }
                }
                if (swappedHandle != 0L) {
                    if (audioEngine == null) {
                        audioEngine = VoiceAudioEngine(appCtx).also { attachAudioEngineListeners(it) }
                    }
                    ProfileStore.setActiveProfileId(appCtx, targetProfileId)
                    val whoami = NativeTalkBridge.parseObjectEnvelope(
                        NativeTalkBridge.nativeWhoamiJson(swappedHandle)
                    )
                    val summary = if (whoami is NativeTalkBridge.JniResult.Ok) {
                        IdentitySummary.fromJson(whoami.data)
                    } else {
                        IdentitySummary("Unknown", "", "", "")
                    }
                    CallForegroundService.refreshStandbyNotification(appCtx)
                    onStandbyStateChangedCallback?.let { cb ->
                        mainHandler.post { cb.invoke() }
                    }
                    return ProfileInitResult.Unlocked(summary, targetProfileId)
                }
            }

            if (needsPassphrase && passphrase.isNullOrEmpty()) {
                return ProfileInitResult.PassphraseRequired(targetProfileId)
            }

            val ctxRes = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeInitAndroidContext(appCtx)
            )
            if (ctxRes is NativeTalkBridge.JniResult.Err) {
                return ProfileInitResult.Error("Context init failed: ${ctxRes.error}")
            }

            // Probe/unlock target handle FIRST so wrong passphrase never drops the active profile.
            val tempHandle = NativeTalkBridge.nativeCreateEngine(stateDir.absolutePath)
            if (tempHandle == 0L) {
                return ProfileInitResult.Error("nativeCreateEngine returned null handle")
            }

            val summaryResult: ProfileInitResult = if (idFile.isFile) {
                val unlocked = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeUnlockIdentity(tempHandle, passphrase?.ifEmpty { null })
                )
                when (unlocked) {
                    is NativeTalkBridge.JniResult.Ok ->
                        ProfileInitResult.Unlocked(IdentitySummary.fromJson(unlocked.data), targetProfileId)
                    is NativeTalkBridge.JniResult.Err -> {
                        if (needsPassphrase || isPassphraseError(unlocked.error)) {
                            ProfileInitResult.PassphraseRequired(targetProfileId)
                        } else {
                            ProfileInitResult.Error(unlocked.error)
                        }
                    }
                }
            } else {
                val defaultName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android-Peer"
                val created = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeInitIdentity(tempHandle, defaultName, passphrase?.ifEmpty { null })
                )
                when (created) {
                    is NativeTalkBridge.JniResult.Ok ->
                        ProfileInitResult.Unlocked(IdentitySummary.fromJson(created.data), targetProfileId)
                    is NativeTalkBridge.JniResult.Err ->
                        ProfileInitResult.Error(created.error)
                }
            }

            if (summaryResult !is ProfileInitResult.Unlocked) {
                try {
                    NativeTalkBridge.nativeDestroyEngine(tempHandle)
                } catch (_: Exception) {
                }
                return summaryResult
            }

            synchronized(pollLock) {
                teardownActiveEngineLocked()
                engineHandle = tempHandle
                activeProfileId = targetProfileId
                isProfileLockedByPassphrase = false
            }
            if (audioEngine == null) {
                audioEngine = VoiceAudioEngine(appCtx).also { attachAudioEngineListeners(it) }
            }
            ProfileStore.setActiveProfileId(appCtx, targetProfileId)
            return summaryResult
        }
    }

    fun createAndSwitchProfile(
        context: Context,
        label: String,
        icon: String,
        displayName: String,
        passphrase: String?,
    ): ProfileInitResult {
        val appCtx = context.applicationContext
        AppLang.init(appCtx)
        DebugLogStore.init(appCtx)
        if (inCall) {
            return ProfileInitResult.Error("Cannot switch profile during an active call")
        }
        val cleanPw = passphrase?.takeIf { it.isNotEmpty() }
        val meta = try {
            ProfileStore.createProfileMeta(appCtx, label, icon)
        } catch (e: Exception) {
            return ProfileInitResult.Error(e.message ?: "Cannot create profile")
        }
        val stateDir = ProfileStore.getStateDir(appCtx, meta.id).apply { mkdirs() }

        synchronized(lock) {
            if (inCall) {
                ProfileStore.deleteProfileData(appCtx, meta.id)
                return ProfileInitResult.Error("Cannot switch profile during an active call")
            }
            val ctxRes = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeInitAndroidContext(appCtx)
            )
            if (ctxRes is NativeTalkBridge.JniResult.Err) {
                ProfileStore.deleteProfileData(appCtx, meta.id)
                return ProfileInitResult.Error("Context init failed: ${ctxRes.error}")
            }

            val newHandle = NativeTalkBridge.nativeCreateEngine(stateDir.absolutePath)
            if (newHandle == 0L) {
                ProfileStore.deleteProfileData(appCtx, meta.id)
                return ProfileInitResult.Error("nativeCreateEngine returned null handle")
            }
            val resolvedName = displayName.trim().ifBlank {
                label.trim().ifBlank { Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android-Peer" }
            }
            val created = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeInitIdentity(newHandle, resolvedName, cleanPw)
            )
            if (created !is NativeTalkBridge.JniResult.Ok) {
                try {
                    NativeTalkBridge.nativeDestroyEngine(newHandle)
                } catch (_: Exception) {
                }
                ProfileStore.deleteProfileData(appCtx, meta.id)
                val errMsg = (created as NativeTalkBridge.JniResult.Err).error
                return ProfileInitResult.Error(errMsg)
            }

            synchronized(pollLock) {
                teardownActiveEngineLocked()
                engineHandle = newHandle
                activeProfileId = meta.id
                isProfileLockedByPassphrase = false
            }
            if (audioEngine == null) {
                audioEngine = VoiceAudioEngine(appCtx).also { attachAudioEngineListeners(it) }
            }
            ProfileStore.setActiveProfileId(appCtx, meta.id)
            return ProfileInitResult.Unlocked(IdentitySummary.fromJson(created.data), meta.id)
        }
    }

    private fun attachAudioEngineListeners(engine: VoiceAudioEngine) {
        engine.onAudioFocusChanged = { interrupted ->
            isAudioFocusInterrupted = interrupted
            onAudioFocusInterruptedCallback?.let { cb ->
                mainHandler.post { cb.invoke(interrupted) }
            }
        }
    }

    fun startCallMedia(context: Context, peerName: String) {
        val appCtx = context.applicationContext
        val handle = engineHandle
        if (handle == 0L) return
        if (inCall && activeCallStartedElapsedMs > 0L && !activePeerName.isNullOrBlank() && activePeerName != peerName) {
            finalizeActiveCallLog(appCtx)
        }
        isDialing = false
        inCall = true
        activePeerName = peerName
        isMuted = false
        isAudioFocusInterrupted = false
        if (activeCallStartedElapsedMs == 0L) {
            activeCallStartedElapsedMs = SystemClock.elapsedRealtime()
            activeCallStartedEpochSec = System.currentTimeMillis() / 1000L
        }
        val engine = synchronized(lock) {
            (audioEngine ?: VoiceAudioEngine(appCtx).also { audioEngine = it }).also {
                attachAudioEngineListeners(it)
            }
        }
        engine.setMuted(false)
        engine.start(handle)
        CallForegroundService.startCall(appCtx, peerName, "🔒 X25519+ML-KEM-768 · Active Call")
    }

    fun stopCallMedia(context: Context) {
        val appCtx = context.applicationContext
        finalizeActiveCallLog(appCtx)
        isDialing = false
        inCall = false
        activePeerName = null
        isMuted = false
        isAudioFocusInterrupted = false
        audioEngine?.stop()
        CallForegroundService.stopCall(appCtx)
    }

    fun pauseCallAudio() {
        audioEngine?.stop()
    }

    fun resumeCallAudio() {
        val handle = engineHandle
        if (inCall && handle != 0L) {
            audioEngine?.setMuted(isMuted)
            audioEngine?.start(handle)
        }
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

    fun listAudioRoutes(): List<AudioRouteOption> =
        audioEngine?.listAvailableRoutes() ?: emptyList()

    fun selectAudioRoute(option: AudioRouteOption) {
        audioEngine?.selectRoute(option)
    }

    fun getActiveAudioRouteLabel(): Pair<String, String> {
        val eng = audioEngine ?: return "🔊" to AppLang.tr("ลำโพง", "Speaker")
        return eng.getActiveRouteIcon() to eng.getActiveRouteShortLabel()
    }

    fun setOnAudioRouteChangedListener(cb: (() -> Unit)?) {
        audioEngine?.onAudioRouteChanged = cb
    }

    fun hangupActiveCall(context: Context) {
        isDialing = false
        val handle = engineHandle
        if (handle != 0L) {
            try {
                NativeTalkBridge.nativeHangup(handle)
            } catch (_: Exception) {
            }
        }
        stopCallMedia(context)
        onExternalHangupCallback?.invoke()
        notifyLockScreenCallEnded()
    }

    private fun swapUnreadMapsLocked() {
        val activeSnap = HashMap(unreadCountsByPeer)
        val standbySnap = HashMap(standbyUnreadCountsByPeer)
        unreadCountsByPeer.clear()
        standbyUnreadCountsByPeer.clear()
        unreadCountsByPeer.putAll(standbySnap)
        standbyUnreadCountsByPeer.putAll(activeSnap)
    }

    fun startStandbyWatch(
        context: Context,
        targetProfileId: String,
        passphrase: String? = null,
    ): ProfileInitResult {
        val appCtx = context.applicationContext
        AppLang.init(appCtx)
        DebugLogStore.init(appCtx)
        if (!ProfileStore.isValidProfileId(targetProfileId)) {
            return ProfileInitResult.Error("Invalid profile id")
        }
        val exists = ProfileStore.listProfiles(appCtx).any { it.id == targetProfileId }
        if (!exists) {
            return ProfileInitResult.Error("Profile does not exist")
        }
        if (targetProfileId == activeProfileId) {
            return ProfileInitResult.Error("Cannot watch active profile in standby")
        }
        val stateDir = ProfileStore.getStateDir(appCtx, targetProfileId)
        val idFile = File(stateDir, "identity.enc")
        if (!idFile.isFile) {
            return ProfileInitResult.Error("Profile not initialized yet — switch to it once first")
        }
        val needsPassphrase = ProfileStore.isIdentityPassphraseProtected(stateDir)
        if (needsPassphrase && passphrase.isNullOrEmpty()) {
            return ProfileInitResult.PassphraseRequired(targetProfileId)
        }

        val ctxRes = NativeTalkBridge.parseObjectEnvelope(
            NativeTalkBridge.nativeInitAndroidContext(appCtx)
        )
        if (ctxRes is NativeTalkBridge.JniResult.Err) {
            return ProfileInitResult.Error("Context init failed: ${ctxRes.error}")
        }

        val tempHandle = NativeTalkBridge.nativeCreateEngine(stateDir.absolutePath)
        if (tempHandle == 0L) {
            return ProfileInitResult.Error("nativeCreateEngine returned null handle")
        }

        val unlocked = NativeTalkBridge.parseObjectEnvelope(
            NativeTalkBridge.nativeUnlockIdentity(tempHandle, passphrase?.ifEmpty { null })
        )
        if (unlocked !is NativeTalkBridge.JniResult.Ok) {
            val errMsg = (unlocked as NativeTalkBridge.JniResult.Err).error
            try {
                NativeTalkBridge.nativeDestroyEngine(tempHandle)
            } catch (_: Exception) {
            }
            return if (needsPassphrase || isPassphraseError(errMsg)) {
                ProfileInitResult.PassphraseRequired(targetProfileId)
            } else {
                ProfileInitResult.Error(errMsg)
            }
        }

        val listenRes = NativeTalkBridge.parseObjectEnvelope(
            NativeTalkBridge.nativeStartListen(tempHandle)
        )
        if (listenRes is NativeTalkBridge.JniResult.Err) {
            try {
                NativeTalkBridge.nativeDestroyEngine(tempHandle)
            } catch (_: Exception) {
            }
            return ProfileInitResult.Error("Standby listen failed: ${listenRes.error}")
        }

        var oldStandby = 0L
        var conflictWithActive = false
        synchronized(lock) {
            synchronized(pollLock) {
                if (targetProfileId == activeProfileId) {
                    conflictWithActive = true
                } else {
                    oldStandby = standbyEngineHandle
                    standbyEngineHandle = tempHandle
                    standbyProfileId = targetProfileId
                    standbyPendingIncomingCaller = null
                    standbyPendingIncomingFingerprint = null
                    localStandbyRejectInProgress = false
                    standbyUnreadCountsByPeer.clear()
                }
            }
        }
        if (conflictWithActive) {
            try {
                NativeTalkBridge.nativeStopListen(tempHandle)
            } catch (_: Exception) {
            }
            try {
                NativeTalkBridge.nativeDestroyEngine(tempHandle)
            } catch (_: Exception) {
            }
            return ProfileInitResult.Error("Cannot watch active profile in standby")
        }
        if (oldStandby != 0L) {
            try {
                NativeTalkBridge.nativeStopListen(oldStandby)
            } catch (_: Exception) {
            }
            try {
                NativeTalkBridge.nativeDestroyEngine(oldStandby)
            } catch (_: Exception) {
            }
        }
        DebugLogStore.log("STBY", "Dual-standby watch started for profile=$targetProfileId")
        if (CallForegroundService.isRunning) {
            CallForegroundService.refreshStandbyNotification(appCtx)
        } else {
            CallForegroundService.startStandby(appCtx)
        }
        onStandbyStateChangedCallback?.let { cb ->
            mainHandler.post { cb.invoke() }
        }
        return ProfileInitResult.Unlocked(IdentitySummary.fromJson(unlocked.data), targetProfileId)
    }

    fun stopStandbyWatch(context: Context, syncService: Boolean = true) {
        val appCtx = context.applicationContext
        var oldStandby = 0L
        synchronized(lock) {
            synchronized(pollLock) {
                oldStandby = standbyEngineHandle
                standbyEngineHandle = 0L
                standbyProfileId = null
                standbyPendingIncomingCaller = null
                standbyPendingIncomingFingerprint = null
                localStandbyRejectInProgress = false
                standbyUnreadCountsByPeer.clear()
            }
        }
        CallForegroundService.dismissStandbyIncomingCallAlert(appCtx)
        if (oldStandby != 0L) {
            try {
                NativeTalkBridge.nativeStopListen(oldStandby)
            } catch (_: Exception) {
            }
            try {
                NativeTalkBridge.nativeDestroyEngine(oldStandby)
            } catch (_: Exception) {
            }
            DebugLogStore.log("STBY", "Dual-standby watch stopped")
        }
        if (syncService) {
            if (!inCall && !hasAnyActiveListener()) {
                CallForegroundService.stopStandby(appCtx)
            } else {
                CallForegroundService.refreshStandbyNotification(appCtx)
            }
        }
        onStandbyStateChangedCallback?.let { cb ->
            mainHandler.post { cb.invoke() }
        }
        onStandbyIncomingEndedCallback?.let { cb ->
            mainHandler.post { cb.invoke() }
        }
    }

    fun stopStandbyIfMatching(context: Context, profileId: String) {
        val matches = synchronized(pollLock) { standbyProfileId == profileId }
        if (matches) {
            stopStandbyWatch(context)
        }
    }

    fun acceptStandbyIncomingCall(context: Context): ProfileInitResult {
        val appCtx = context.applicationContext
        if (inCall) {
            return ProfileInitResult.Error("Cannot answer standby call during an active call")
        }
        var newActiveHandle = 0L
        var newActiveProfileId = ""
        var callerName = AppLang.tr("คู่สาย", "Peer")
        var callerFp = ""
        var acceptErr: String? = null

        synchronized(lock) {
            synchronized(pollLock) {
                if (inCall) {
                    return ProfileInitResult.Error("Cannot answer standby call during an active call")
                }
                val sHandle = standbyEngineHandle
                val sProfileId = standbyProfileId
                if (sHandle == 0L || sProfileId == null) {
                    return ProfileInitResult.Error("No active standby engine")
                }
                val acceptRes = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeAcceptIncoming(sHandle)
                )
                if (acceptRes is NativeTalkBridge.JniResult.Err) {
                    standbyPendingIncomingCaller = null
                    standbyPendingIncomingFingerprint = null
                    acceptErr = acceptRes.error
                } else {
                    val oldActiveHandle = engineHandle
                    val oldActiveProfileId = activeProfileId
                    callerName = standbyPendingIncomingCaller ?: AppLang.tr("คู่สาย", "Peer")
                    callerFp = standbyPendingIncomingFingerprint.orEmpty()
                    engineHandle = sHandle
                    activeProfileId = sProfileId
                    standbyEngineHandle = oldActiveHandle
                    standbyProfileId = if (oldActiveHandle != 0L) oldActiveProfileId else null
                    swapUnreadMapsLocked()
                    pendingIncomingCaller = null
                    pendingIncomingFingerprint = null
                    pendingCallWaitingCaller = null
                    pendingCallWaitingFingerprint = null
                    standbyPendingIncomingCaller = null
                    standbyPendingIncomingFingerprint = null
                    localStandbyRejectInProgress = false
                    synchronized(uiQueueLock) {
                        pendingUiEvents.clear()
                    }
                    isListening = true
                    isProfileLockedByPassphrase = false
                    ProfileStore.setActiveProfileId(appCtx, sProfileId)
                    newActiveHandle = sHandle
                    newActiveProfileId = sProfileId
                }
            }
        }
        CallForegroundService.dismissStandbyIncomingCallAlert(appCtx)
        if (acceptErr != null) {
            return ProfileInitResult.Error(acceptErr!!)
        }
        recordConnectedCallContext(callerFp, callerName, "in", null, null)
        startCallMedia(appCtx, callerName)
        val whoami = NativeTalkBridge.parseObjectEnvelope(
            NativeTalkBridge.nativeWhoamiJson(newActiveHandle)
        )
        val summary = if (whoami is NativeTalkBridge.JniResult.Ok) {
            IdentitySummary.fromJson(whoami.data)
        } else {
            IdentitySummary("Unknown", "", "", "")
        }
        CallForegroundService.refreshStandbyNotification(appCtx)
        onStandbyProfileSwappedCallback?.let { cb ->
            mainHandler.post { cb.invoke(newActiveProfileId, true) }
        }
        onStandbyStateChangedCallback?.let { cb ->
            mainHandler.post { cb.invoke() }
        }
        return ProfileInitResult.Unlocked(summary, newActiveProfileId)
    }

    fun rejectStandbyIncomingCall(context: Context) {
        val appCtx = context.applicationContext
        localStandbyRejectInProgress = true
        standbyPendingIncomingCaller = null
        standbyPendingIncomingFingerprint = null
        CallForegroundService.dismissStandbyIncomingCallAlert(appCtx)
        onStandbyIncomingEndedCallback?.let { cb ->
            mainHandler.post { cb.invoke() }
        }
        try {
            silentRejectExecutor.execute {
                synchronized(pollLock) {
                    val h = standbyEngineHandle
                    if (h != 0L) {
                        try {
                            NativeTalkBridge.nativeRejectIncoming(h, "declined")
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun notifyNetworkChangeAsync(executor: java.util.concurrent.Executor?) {
        if (executor == null) return
        try {
            executor.execute {
                synchronized(pollLock) {
                    val h1 = engineHandle
                    if (h1 != 0L) {
                        try {
                            NativeTalkBridge.nativeNetworkChange(h1)
                            DebugLogStore.log("NET", "nativeNetworkChange() notified iroh (active)")
                        } catch (e: Exception) {
                            DebugLogStore.log("NET", "nativeNetworkChange() failed (active): ${e.message}")
                        }
                    }
                    val h2 = standbyEngineHandle
                    if (h2 != 0L) {
                        try {
                            NativeTalkBridge.nativeNetworkChange(h2)
                            DebugLogStore.log("NET", "nativeNetworkChange() notified iroh (standby)")
                        } catch (e: Exception) {
                            DebugLogStore.log("NET", "nativeNetworkChange() failed (standby): ${e.message}")
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun exportBackupToFile(
        outPath: String,
        passphrase: String,
        includeChats: Boolean,
    ): NativeTalkBridge.JniResult<JSONObject> {
        val handle = engineHandle
        if (handle == 0L) return NativeTalkBridge.JniResult.Err("Engine not initialized")
        return NativeTalkBridge.parseObjectEnvelope(
            NativeTalkBridge.nativeExportBackup(handle, outPath, passphrase, includeChats)
        )
    }

    fun importBackupFromFile(
        inPath: String,
        passphrase: String,
    ): NativeTalkBridge.JniResult<JSONObject> {
        val handle = engineHandle
        if (handle == 0L) return NativeTalkBridge.JniResult.Err("Engine not initialized")
        return NativeTalkBridge.parseObjectEnvelope(
            NativeTalkBridge.nativeImportBackup(handle, inPath, passphrase)
        )
    }

    fun clearChatHistory(peerFingerprint: String): NativeTalkBridge.JniResult<Int> {
        val handle = engineHandle
        if (handle == 0L) return NativeTalkBridge.JniResult.Err("Engine not initialized")
        return when (
            val parsed = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeClearChatHistory(handle, peerFingerprint)
            )
        ) {
            is NativeTalkBridge.JniResult.Ok ->
                NativeTalkBridge.JniResult.Ok(parsed.data.optInt("removedCount", 0))
            is NativeTalkBridge.JniResult.Err -> parsed
        }
    }

    fun pruneChatHistory(peerFingerprint: String, maxAgeSecs: Long): NativeTalkBridge.JniResult<Int> {
        val handle = engineHandle
        if (handle == 0L) return NativeTalkBridge.JniResult.Err("Engine not initialized")
        return when (
            val parsed = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativePruneChatHistory(handle, peerFingerprint, maxAgeSecs)
            )
        ) {
            is NativeTalkBridge.JniResult.Ok ->
                NativeTalkBridge.JniResult.Ok(parsed.data.optInt("prunedCount", 0))
            is NativeTalkBridge.JniResult.Err -> parsed
        }
    }

    fun getCustomRelayUrl(): NativeTalkBridge.JniResult<String?> {
        val handle = engineHandle
        if (handle == 0L) return NativeTalkBridge.JniResult.Err("Engine not initialized")
        return when (
            val parsed = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeGetCustomRelayUrl(handle)
            )
        ) {
            is NativeTalkBridge.JniResult.Ok -> {
                val url = if (parsed.data.isNull("customRelayUrl")) {
                    null
                } else {
                    parsed.data.optString("customRelayUrl", "").takeIf { it.isNotBlank() }
                }
                NativeTalkBridge.JniResult.Ok(url)
            }
            is NativeTalkBridge.JniResult.Err -> parsed
        }
    }

    fun setCustomRelayUrl(urlOrNull: String?): NativeTalkBridge.JniResult<String?> {
        val handle = engineHandle
        if (handle == 0L) return NativeTalkBridge.JniResult.Err("Engine not initialized")
        return when (
            val parsed = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeSetCustomRelayUrl(handle, urlOrNull)
            )
        ) {
            is NativeTalkBridge.JniResult.Ok -> {
                val url = if (parsed.data.isNull("customRelayUrl")) {
                    null
                } else {
                    parsed.data.optString("customRelayUrl", "").takeIf { it.isNotBlank() }
                }
                NativeTalkBridge.JniResult.Ok(url)
            }
            is NativeTalkBridge.JniResult.Err -> parsed
        }
    }

    fun sendDirectTextReply(
        contactName: String,
        text: String,
        replyToId: String?,
        replyToPreview: String?,
    ): NativeTalkBridge.JniResult<ChatRecordItem> {
        val handle = engineHandle
        if (handle == 0L) return NativeTalkBridge.JniResult.Err("Engine not initialized")
        return when (
            val parsed = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeSendDirectTextReply(
                    handle,
                    contactName,
                    text,
                    replyToId,
                    replyToPreview,
                )
            )
        ) {
            is NativeTalkBridge.JniResult.Ok ->
                NativeTalkBridge.JniResult.Ok(ChatRecordItem.fromJson(parsed.data))
            is NativeTalkBridge.JniResult.Err -> parsed
        }
    }

    fun deleteChatMessage(
        peerFingerprint: String,
        messageId: String,
    ): NativeTalkBridge.JniResult<Boolean> {
        val handle = engineHandle
        if (handle == 0L) return NativeTalkBridge.JniResult.Err("Engine not initialized")
        return try {
            val root = JSONObject(
                NativeTalkBridge.nativeDeleteChatMessage(handle, peerFingerprint, messageId)
            )
            if (root.optBoolean("ok", false)) {
                NativeTalkBridge.JniResult.Ok(root.optBoolean("data", false))
            } else {
                NativeTalkBridge.JniResult.Err(root.optString("error", "Delete failed"))
            }
        } catch (e: Exception) {
            NativeTalkBridge.JniResult.Err("Malformed delete response: ${e.message}")
        }
    }

    fun renameContact(
        peerFpOrName: String,
        newAlias: String?,
    ): NativeTalkBridge.JniResult<ContactSummary> {
        val handle = engineHandle
        if (handle == 0L) return NativeTalkBridge.JniResult.Err("Engine not initialized")
        return when (
            val parsed = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeRenameContact(handle, peerFpOrName, newAlias)
            )
        ) {
            is NativeTalkBridge.JniResult.Ok ->
                NativeTalkBridge.JniResult.Ok(ContactSummary.fromJson(parsed.data))
            is NativeTalkBridge.JniResult.Err -> parsed
        }
    }
}

/**
 * Privacy-safe in-memory ring buffer (max 500 lines) for network/relay/call diagnostics.
 * Disabled by default; never logs message plaintext, private keys, or PSKs.
 */
object DebugLogStore {
    private const val PREFS_NAME = "p2pecho_prefs"
    private const val KEY_ENABLED = "debug_log_enabled"
    private const val MAX_LINES = 500

    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private val timeFmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    var enabled: Boolean = false
        private set

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        enabled = prefs.getBoolean(KEY_ENABLED, false)
    }

    fun setEnabled(context: Context, on: Boolean) {
        enabled = on
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, on)
            .apply()
        if (on) {
            log("DBG", "Debug logging enabled")
        }
    }

    fun log(tag: String, msg: String) {
        if (!enabled) return
        val line = synchronized(lock) {
            val stamp = timeFmt.format(java.util.Date())
            "$stamp [$tag] $msg"
        }
        synchronized(lock) {
            if (lines.size >= MAX_LINES) {
                lines.removeFirst()
            }
            lines.addLast(line)
        }
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
        }
    }

    fun lineCount(): Int = synchronized(lock) { lines.size }

    fun buildReport(header: String): String {
        val snapshot = synchronized(lock) { lines.toList() }
        return buildString {
            append(header)
            if (!header.endsWith('\n')) append('\n')
            append("--- Log Lines (${snapshot.size}) ---\n")
            if (snapshot.isEmpty()) {
                append(AppLang.tr("(ยังไม่มี log ในรอบนี้)\n", "(No log entries yet)\n"))
            } else {
                for (l in snapshot) {
                    append(l).append('\n')
                }
            }
        }
    }
}
