package com.incognitums.p2pecho

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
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
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val speakerOn = AtomicBoolean(false)

    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    fun start(engineHandle: Long) {
        if (engineHandle == 0L) return
        if (!running.compareAndSet(false, true)) return

        previousAudioMode = audioManager.mode
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            applySpeakerRoute(speakerOn.get())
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
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val targetType = if (enabled) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } else {
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
                val device = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == targetType
                }
                if (device != null) {
                    audioManager.setCommunicationDevice(device)
                    return
                }
            }
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = enabled
        } catch (_: Exception) {
        }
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
