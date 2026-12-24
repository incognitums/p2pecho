package com.incognitums.p2pecho

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

data class AudioRouteOption(
    val id: Int,
    val type: Int,
    val label: String,
    val shortLabel: String,
    val icon: String,
    val isSelected: Boolean,
)

/**
 * Real-time 20 ms full-duplex voice pipeline (`16 kHz`, mono, `PCM16` = `320 samples` / `640 bytes`)
 * bridging Android `AudioRecord` / `AudioTrack` directly to `NativeTalkBridge`.
 */
class VoiceAudioEngine(context: Context) {

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val FRAME_SAMPLES = 320
        const val FRAME_BYTES = 640 // 320 samples * 2 bytes (20 ms @ 16 kHz)
        const val FRAME_INTERVAL_MS = 20L

        private fun isHeadsetDeviceType(type: Int): Boolean {
            return type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }

        private fun describeOutputDevice(device: AudioDeviceInfo): Triple<String, String, String> {
            val rawName = device.productName?.toString()?.trim().orEmpty()
            return when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && device.type == AudioDeviceInfo.TYPE_BLE_HEADSET -> {
                    val base = rawName.ifBlank { "Bluetooth BLE" }
                    Triple("🎧", "$base (BLE)", base.take(10))
                }
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> {
                    val base = rawName.ifBlank { "Bluetooth" }
                    Triple("🎧", "$base (Bluetooth)", base.take(10))
                }
                device.type == AudioDeviceInfo.TYPE_USB_HEADSET -> {
                    val base = rawName.ifBlank { AppLang.tr("หูฟัง USB", "USB Headset") }
                    Triple("🎧", "$base (USB)", AppLang.tr("หูฟัง USB", "USB"))
                }
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> {
                    Triple(
                        "🎧",
                        AppLang.tr("หูฟังมีสาย", "Wired Headset"),
                        AppLang.tr("หูฟังสาย", "Wired"),
                    )
                }
                device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> {
                    Triple(
                        "🔊",
                        AppLang.tr("ลำโพงเครื่อง", "Speakerphone"),
                        AppLang.tr("ลำโพงเปิด", "Speaker"),
                    )
                }
                else -> {
                    Triple(
                        "📱",
                        AppLang.tr("หูแนบโทรศัพท์", "Earpiece"),
                        AppLang.tr("หูแนบ", "Earpiece"),
                    )
                }
            }
        }

        /**
         * Routes call audio + microphone to the user's connected headset (Bluetooth BLE/SCO,
         * USB-C, or wired) by default, or to the speakerphone when [speakerEnabled] is true.
         */
        fun applyPreferredCallRoute(audioManager: AudioManager, speakerEnabled: Boolean): String {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val available = audioManager.availableCommunicationDevices
                    val chosen: AudioDeviceInfo? = if (speakerEnabled) {
                        available.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    } else {
                        val priority = intArrayOf(
                            AudioDeviceInfo.TYPE_BLE_HEADSET,
                            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                            AudioDeviceInfo.TYPE_USB_HEADSET,
                            AudioDeviceInfo.TYPE_WIRED_HEADSET,
                            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                        )
                        var picked: AudioDeviceInfo? = null
                        for (t in priority) {
                            picked = available.firstOrNull { it.type == t }
                            if (picked != null) break
                        }
                        picked
                    }
                    if (chosen != null) {
                        val ok = audioManager.setCommunicationDevice(chosen)
                        val label = "API31+ type=${chosen.type} name=${chosen.productName} ok=$ok"
                        DebugLogStore.log("AUDIO", "route -> $label")
                        return label
                    }
                }

                @Suppress("DEPRECATION")
                val hasBtSco = !speakerEnabled && audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (hasBtSco) {
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                    @Suppress("DEPRECATION")
                    audioManager.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = true
                    DebugLogStore.log("AUDIO", "route -> legacy BT_SCO")
                    return "legacy BT_SCO"
                } else {
                    @Suppress("DEPRECATION")
                    if (audioManager.isBluetoothScoOn) {
                        audioManager.isBluetoothScoOn = false
                        audioManager.stopBluetoothSco()
                    }
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = speakerEnabled
                    val label = if (speakerEnabled) "legacy SPEAKER" else "legacy EARPIECE_OR_WIRED"
                    DebugLogStore.log("AUDIO", "route -> $label")
                    return label
                }
            } catch (e: Exception) {
                DebugLogStore.log("AUDIO", "route error: ${e.message}")
                return "error: ${e.message}"
            }
        }
    }

    private val appContext = context.applicationContext

    init {
        AppLang.init(appContext)
    }

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val running = AtomicBoolean(false)
    private val earlyMediaRunning = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val speakerOn = AtomicBoolean(false)
    private val audioFocusInterrupted = AtomicBoolean(false)

    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private var earlyMediaThread: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var deviceCallback: AudioDeviceCallback? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private val proximityWakeLock: PowerManager.WakeLock? = try {
        if (powerManager != null &&
            powerManager.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)
        ) {
            powerManager.newWakeLock(
                PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                "p2pecho:proximity",
            ).apply {
                setReferenceCounted(false)
            }
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    @Volatile
    private var selectedDeviceId: Int? = null

    @Volatile
    private var activeRouteType: Int = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE

    @Volatile
    private var activeRouteShortLabel: String = AppLang.tr("ลำโพง", "Speaker")

    @Volatile
    private var activeRouteIcon: String = "🔊"

    @Volatile
    private var activeRecorder: AudioRecord? = null

    @Volatile
    var onAudioRouteChanged: (() -> Unit)? = null

    @Volatile
    var onAudioFocusChanged: ((interrupted: Boolean) -> Unit)? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS -> {
                if (audioFocusInterrupted.compareAndSet(false, true)) {
                    releaseProximityWakeLock()
                    DebugLogStore.log("AUDIO", "audio focus lost ($focusChange) -> pausing call audio")
                    onAudioFocusChanged?.invoke(true)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (audioFocusInterrupted.compareAndSet(true, false)) {
                    if (running.get()) {
                        try {
                            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                            applyCurrentRoute()
                        } catch (_: Exception) {
                        }
                    }
                    updateProximityWakeLock()
                    DebugLogStore.log("AUDIO", "audio focus regained -> resuming call audio")
                    onAudioFocusChanged?.invoke(false)
                }
            }
        }
    }

    private fun updateProximityWakeLock() {
        val shouldHold = running.get() &&
            activeRouteType == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE &&
            !audioFocusInterrupted.get()
        if (shouldHold) {
            val wl = proximityWakeLock ?: return
            try {
                if (!wl.isHeld) {
                    wl.acquire(2L * 60L * 60L * 1000L)
                    DebugLogStore.log("AUDIO", "proximity wake lock acquired")
                }
            } catch (e: Exception) {
                DebugLogStore.log("AUDIO", "proximity wake lock acquire error: ${e.message}")
            }
        } else {
            releaseProximityWakeLock()
        }
    }

    private fun releaseProximityWakeLock() {
        val wl = proximityWakeLock ?: return
        try {
            if (wl.isHeld) {
                try {
                    wl.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
                } catch (_: Throwable) {
                    wl.release()
                }
                DebugLogStore.log("AUDIO", "proximity wake lock released")
            }
        } catch (_: Exception) {
        }
    }

    fun start(engineHandle: Long) {
        if (engineHandle == 0L) return
        stopEarlyMediaPlayback()
        if (!running.compareAndSet(false, true)) return

        selectedDeviceId = null
        audioFocusInterrupted.set(false)
        previousAudioMode = audioManager.mode

        try {
            val focusAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(focusAttrs)
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
                .build()
            audioFocusRequest = req
            val focusRes = audioManager.requestAudioFocus(req)
            DebugLogStore.log("AUDIO", "requestAudioFocus -> $focusRes")
        } catch (e: Exception) {
            DebugLogStore.log("AUDIO", "requestAudioFocus error: ${e.message}")
        }

        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            applyCurrentRoute()
            updateProximityWakeLock()
        } catch (_: Exception) {
        }

        try {
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    if (!running.get()) return
                    if (addedDevices.any { isHeadsetDeviceType(it.type) }) {
                        selectedDeviceId = null
                        speakerOn.set(false)
                        applyCurrentRoute()
                        updateProximityWakeLock()
                        onAudioRouteChanged?.invoke()
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    if (!running.get()) return
                    val selId = selectedDeviceId
                    if (selId != null && removedDevices.any { it.id == selId }) {
                        selectedDeviceId = null
                    }
                    applyCurrentRoute()
                    updateProximityWakeLock()
                    onAudioRouteChanged?.invoke()
                }
            }
            audioManager.registerAudioDeviceCallback(cb, mainHandler)
            deviceCallback = cb
        } catch (_: Exception) {
        }

        captureThread = Thread({ runCaptureLoop(engineHandle) }, "p2pecho-audio-cap").apply {
            isDaemon = true
            start()
        }
        playbackThread = Thread({ runPlaybackLoop(engineHandle) }, "p2pecho-audio-play").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        stopEarlyMediaPlayback()
        if (!running.compareAndSet(true, false)) {
            releaseProximityWakeLock()
            return
        }

        releaseProximityWakeLock()
        audioFocusInterrupted.set(false)

        captureThread?.interrupt()
        playbackThread?.interrupt()
        try {
            captureThread?.join(300)
        } catch (_: InterruptedException) {
        }
        try {
            playbackThread?.join(300)
        } catch (_: InterruptedException) {
        }
        captureThread = null
        playbackThread = null

        try {
            val cb = deviceCallback
            if (cb != null) {
                audioManager.unregisterAudioDeviceCallback(cb)
            }
        } catch (_: Exception) {
        }
        deviceCallback = null

        try {
            val req = audioFocusRequest
            if (req != null) {
                audioManager.abandonAudioFocusRequest(req)
            }
        } catch (_: Exception) {
        }
        audioFocusRequest = null

        try {
            @Suppress("DEPRECATION")
            if (audioManager.isBluetoothScoOn) {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = previousAudioMode
        } catch (_: Exception) {
        } finally {
            releaseProximityWakeLock()
        }
    }

    /**
     * Starts receive-only early-media caller-tune playback (`16 kHz` mono PCM16 LE) without
     * opening `AudioRecord` (microphone stays closed until call is answered).
     */
    fun startEarlyMediaPlayback(engineHandle: Long) {
        if (engineHandle == 0L || running.get()) return
        if (!earlyMediaRunning.compareAndSet(false, true)) return

        audioFocusInterrupted.set(false)
        previousAudioMode = audioManager.mode

        try {
            val focusAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(focusAttrs)
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
                .build()
            audioFocusRequest = req
            audioManager.requestAudioFocus(req)
        } catch (_: Exception) {
        }

        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            applyCurrentRoute()
        } catch (_: Exception) {
        }

        earlyMediaThread = Thread({ runEarlyMediaPlaybackLoop(engineHandle) }, "p2pecho-early-media").apply {
            isDaemon = true
            start()
        }
    }

    /** Stops receive-only early-media caller-tune playback cleanly. */
    fun stopEarlyMediaPlayback() {
        if (!earlyMediaRunning.compareAndSet(true, false)) return
        earlyMediaThread?.interrupt()
        try {
            earlyMediaThread?.join(300)
        } catch (_: InterruptedException) {
        }
        earlyMediaThread = null

        if (!running.get()) {
            try {
                val req = audioFocusRequest
                if (req != null) {
                    audioManager.abandonAudioFocusRequest(req)
                }
            } catch (_: Exception) {
            }
            audioFocusRequest = null
            try {
                audioManager.mode = previousAudioMode
            } catch (_: Exception) {
            }
        }
    }

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
    }

    fun setSpeakerphone(enabled: Boolean) {
        speakerOn.set(enabled)
        selectedDeviceId = null
        if (running.get() || earlyMediaRunning.get()) {
            applyCurrentRoute()
            updateProximityWakeLock()
        }
    }

    fun isSpeakerphoneOn(): Boolean = speakerOn.get()

    fun getActiveRouteShortLabel(): String = activeRouteShortLabel

    fun getActiveRouteIcon(): String = activeRouteIcon

    fun listAvailableRoutes(): List<AudioRouteOption> {
        val currentId = selectedDeviceId
        val currentType = activeRouteType
        val result = mutableListOf<AudioRouteOption>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val seenTypes = HashSet<Int>()
            for (dev in audioManager.availableCommunicationDevices) {
                if (dev.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
                    dev.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                    isHeadsetDeviceType(dev.type)
                ) {
                    if (!isHeadsetDeviceType(dev.type) && !seenTypes.add(dev.type)) {
                        continue
                    }
                    val (icon, label, shortLabel) = describeOutputDevice(dev)
                    val selected = if (currentId != null) {
                        dev.id == currentId
                    } else {
                        dev.type == currentType
                    }
                    result.add(
                        AudioRouteOption(
                            id = dev.id,
                            type = dev.type,
                            label = label,
                            shortLabel = shortLabel,
                            icon = icon,
                            isSelected = selected,
                        )
                    )
                }
            }
        }
        if (result.isEmpty()) {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val bt = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            if (bt != null) {
                val (icon, label, shortLabel) = describeOutputDevice(bt)
                result.add(
                    AudioRouteOption(
                        id = bt.id,
                        type = bt.type,
                        label = label,
                        shortLabel = shortLabel,
                        icon = icon,
                        isSelected = currentType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    )
                )
            }
            val wired = outputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
            }
            if (wired != null) {
                val (icon, label, shortLabel) = describeOutputDevice(wired)
                result.add(
                    AudioRouteOption(
                        id = wired.id,
                        type = wired.type,
                        label = label,
                        shortLabel = shortLabel,
                        icon = icon,
                        isSelected = currentType == wired.type,
                    )
                )
            }
            result.add(
                AudioRouteOption(
                    id = -1,
                    type = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                    label = AppLang.tr("หูแนบโทรศัพท์", "Earpiece"),
                    shortLabel = AppLang.tr("หูแนบ", "Earpiece"),
                    icon = "📱",
                    isSelected = !speakerOn.get() && bt == null && wired == null,
                )
            )
            result.add(
                AudioRouteOption(
                    id = -2,
                    type = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                    label = AppLang.tr("ลำโพงเครื่อง", "Speakerphone"),
                    shortLabel = AppLang.tr("ลำโพงเปิด", "Speaker"),
                    icon = "🔊",
                    isSelected = speakerOn.get(),
                )
            )
        }
        return result
    }

    fun selectRoute(option: AudioRouteOption) {
        selectedDeviceId = if (option.id > 0) option.id else null
        speakerOn.set(option.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        activeRouteType = option.type
        activeRouteLabelUpdate(option.icon, option.shortLabel)
        if (running.get()) {
            applyCurrentRoute()
            updateProximityWakeLock()
        }
        onAudioRouteChanged?.invoke()
    }

    private fun activeRouteLabelUpdate(icon: String, shortLabel: String) {
        activeRouteIcon = icon
        activeRouteShortLabel = shortLabel
    }

    private fun findMatchingInputDevice(outputType: Int): AudioDeviceInfo? {
        return try {
            val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    outputType == AudioDeviceInfo.TYPE_BLE_HEADSET -> {
                    inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                        ?: inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                }
                outputType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> {
                    inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                }
                outputType == AudioDeviceInfo.TYPE_USB_HEADSET -> {
                    inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
                }
                outputType == AudioDeviceInfo.TYPE_WIRED_HEADSET -> {
                    inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                }
                else -> {
                    inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun applyPreferredInputDevice(recorder: AudioRecord?, outputType: Int) {
        if (recorder == null) return
        try {
            val mic = findMatchingInputDevice(outputType)
            val ok = recorder.setPreferredDevice(mic)
            DebugLogStore.log(
                "AUDIO",
                "mic preferred -> ${mic?.type ?: -1} (${mic?.productName ?: "default"}) ok=$ok",
            )
        } catch (e: Exception) {
            DebugLogStore.log("AUDIO", "mic preferred error: ${e.message}")
        }
    }

    private fun applyCurrentRoute() {
        val spk = speakerOn.get()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val available = audioManager.availableCommunicationDevices
                val selId = selectedDeviceId
                val chosen: AudioDeviceInfo? = if (selId != null) {
                    available.firstOrNull { it.id == selId }
                } else if (spk) {
                    available.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                } else {
                    val priority = intArrayOf(
                        AudioDeviceInfo.TYPE_BLE_HEADSET,
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        AudioDeviceInfo.TYPE_USB_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                    )
                    var picked: AudioDeviceInfo? = null
                    for (t in priority) {
                        picked = available.firstOrNull { it.type == t }
                        if (picked != null) break
                    }
                    picked
                }
                if (chosen != null) {
                    val ok = audioManager.setCommunicationDevice(chosen)
                    activeRouteType = chosen.type
                    val (icon, _, shortLbl) = describeOutputDevice(chosen)
                    activeRouteLabelUpdate(icon, shortLbl)
                    DebugLogStore.log("AUDIO", "route -> API31+ type=${chosen.type} name=${chosen.productName} ok=$ok")
                    applyPreferredInputDevice(activeRecorder, chosen.type)
                    return
                }
            } catch (_: Exception) {
            }
        }
        val legacyLabel = applyPreferredCallRoute(audioManager, spk)
        val outType = when {
            legacyLabel.contains("BT_SCO") -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            spk -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            else -> AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        }
        activeRouteType = outType
        when (outType) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> activeRouteLabelUpdate("🎧", "Bluetooth")
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> activeRouteLabelUpdate(
                "🔊",
                AppLang.tr("ลำโพงเปิด", "Speaker"),
            )
            else -> activeRouteLabelUpdate("🔊", AppLang.tr("ลำโพง", "Speaker"))
        }
        applyPreferredInputDevice(activeRecorder, outType)
    }

    @SuppressLint("MissingPermission")
    private fun runCaptureLoop(engineHandle: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(FRAME_BYTES * 2)
        val bufferSize = maxOf(minBuf, FRAME_BYTES * 4)

        var recorder: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        var agc: AutomaticGainControl? = null

        try {
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                return
            }

            activeRecorder = recorder
            applyPreferredInputDevice(recorder, activeRouteType)

            val sessionId = recorder.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }

            recorder.startRecording()
            DebugLogStore.log(
                "AUDIO",
                "capture started routedDevice=${recorder.routedDevice?.type ?: -1} (${recorder.routedDevice?.productName ?: "?"}) aec=${aec?.enabled ?: false} ns=${ns?.enabled ?: false} agc=${agc?.enabled ?: false}",
            )
            val frameBuf = ByteArray(FRAME_BYTES)

            while (running.get() && !Thread.currentThread().isInterrupted) {
                val ok = readExactFrame(recorder, frameBuf)
                if (!ok) {
                    SystemClock.sleep(5)
                    continue
                }
                if (!muted.get() && !audioFocusInterrupted.get()) {
                    NativeTalkBridge.nativeSendVoiceFrame(engineHandle, frameBuf)
                }
            }
        } catch (_: Exception) {
        } finally {
            activeRecorder = null
            try {
                aec?.release()
            } catch (_: Exception) {
            }
            try {
                ns?.release()
            } catch (_: Exception) {
            }
            try {
                agc?.release()
            } catch (_: Exception) {
            }
            try {
                if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (_: Exception) {
            }
            try {
                recorder?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun readExactFrame(recorder: AudioRecord, dest: ByteArray): Boolean {
        var offset = 0
        while (offset < dest.size && running.get()) {
            val read = recorder.read(dest, offset, dest.size - offset, AudioRecord.READ_BLOCKING)
            if (read <= 0) {
                return false
            }
            offset += read
        }
        return offset == dest.size
    }

    private fun runEarlyMediaPlaybackLoop(engineHandle: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(FRAME_BYTES * 2)
        val bufferSize = maxOf(minBuf, FRAME_BYTES * 4)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        var track: AudioTrack? = null
        val silenceFrame = ByteArray(FRAME_BYTES)
        try {
            track = AudioTrack(
                attributes,
                format,
                bufferSize,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
            if (track.state != AudioTrack.STATE_INITIALIZED) return
            track.play()
            var nextTickMs = SystemClock.elapsedRealtime()
            while (earlyMediaRunning.get() && !Thread.currentThread().isInterrupted) {
                val popped = NativeTalkBridge.nativePopEarlyMediaFrame(engineHandle)
                val pcmOut = if (!audioFocusInterrupted.get() && popped != null && popped.size == FRAME_BYTES) {
                    popped
                } else {
                    silenceFrame
                }
                track.write(pcmOut, 0, pcmOut.size, AudioTrack.WRITE_BLOCKING)
                nextTickMs += FRAME_INTERVAL_MS
                val nowMs = SystemClock.elapsedRealtime()
                val sleepMs = nextTickMs - nowMs
                if (sleepMs > 0) {
                    SystemClock.sleep(sleepMs)
                } else if (sleepMs < -100L) {
                    nextTickMs = nowMs
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                if (track?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                    track.stop()
                }
            } catch (_: Exception) {
            }
            try {
                track?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun runPlaybackLoop(engineHandle: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(FRAME_BYTES * 2)
        val bufferSize = maxOf(minBuf, FRAME_BYTES * 4)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        var track: AudioTrack? = null
        val silenceFrame = ByteArray(FRAME_BYTES)

        try {
            track = AudioTrack(
                attributes,
                format,
                bufferSize,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                return
            }

            track.play()
            var nextTickMs = SystemClock.elapsedRealtime()

            while (running.get() && !Thread.currentThread().isInterrupted) {
                val popped = NativeTalkBridge.nativePopVoiceFrame(engineHandle)
                val pcmOut = if (!audioFocusInterrupted.get() && popped != null && popped.size == FRAME_BYTES) {
                    popped
                } else {
                    silenceFrame
                }

                track.write(pcmOut, 0, pcmOut.size, AudioTrack.WRITE_BLOCKING)

                nextTickMs += FRAME_INTERVAL_MS
                val nowMs = SystemClock.elapsedRealtime()
                val sleepMs = nextTickMs - nowMs
                if (sleepMs > 0) {
                    SystemClock.sleep(sleepMs)
                } else if (sleepMs < -100L) {
                    nextTickMs = nowMs
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                if (track?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                    track.stop()
                }
            } catch (_: Exception) {
            }
            try {
                track?.release()
            } catch (_: Exception) {
            }
        }
    }
}
