package com.incognitums.p2pecho

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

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
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val speakerOn = AtomicBoolean(false)

    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var deviceCallback: AudioDeviceCallback? = null

    fun start(engineHandle: Long) {
        if (engineHandle == 0L) return
        if (!running.compareAndSet(false, true)) return

        previousAudioMode = audioManager.mode
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            applySpeakerRoute(speakerOn.get())
        } catch (_: Exception) {
        }

        try {
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    if (!running.get()) return
                    if (addedDevices.any { isHeadsetDeviceType(it.type) }) {
                        speakerOn.set(false)
                        applySpeakerRoute(false)
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    if (!running.get()) return
                    applySpeakerRoute(speakerOn.get())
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
        if (!running.compareAndSet(true, false)) return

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
        }
    }

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
    }

    fun setSpeakerphone(enabled: Boolean) {
        speakerOn.set(enabled)
        if (running.get()) {
            applySpeakerRoute(enabled)
        }
    }

    fun isSpeakerphoneOn(): Boolean = speakerOn.get()

    private fun applySpeakerRoute(enabled: Boolean) {
        applyPreferredCallRoute(audioManager, enabled)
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

            val sessionId = recorder.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }

            recorder.startRecording()
            val frameBuf = ByteArray(FRAME_BYTES)

            while (running.get() && !Thread.currentThread().isInterrupted) {
                val ok = readExactFrame(recorder, frameBuf)
                if (!ok) {
                    SystemClock.sleep(5)
                    continue
                }
                if (!muted.get()) {
                    NativeTalkBridge.nativeSendVoiceFrame(engineHandle, frameBuf)
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                aec?.release()
            } catch (_: Exception) {
            }
            try {
                ns?.release()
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
                val pcmOut = if (popped != null && popped.size == FRAME_BYTES) {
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
