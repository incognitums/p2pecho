package com.incognitums.p2pecho

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * Thread-safe singleton managing incoming ringtone, vibration, local default ringback,
 * and 8-second settings previews.
 */
object CallSoundController {
    private const val SAMPLE_RATE_HZ = 16_000
    private const val PREVIEW_TIMEOUT_MS = 8_000L

    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeIncoming = false
    private var incomingRingtone: Ringtone? = null
    private var incomingMediaPlayer: MediaPlayer? = null
    private var incomingAudioTrack: AudioTrack? = null
    private var incomingVibrator: Vibrator? = null

    private var ringbackTrack: AudioTrack? = null

    private var previewRingtone: Ringtone? = null
    private var previewMediaPlayer: MediaPlayer? = null
    private var previewAudioTrack: AudioTrack? = null
    private val previewStopRunnable = Runnable { stopPreview() }

    @Synchronized
    fun startIncomingAlert(context: Context, profileId: String? = null) {
        val appCtx = context.applicationContext
        if (activeIncoming) return

        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        if (ringerMode == AudioManager.RINGER_MODE_SILENT) {
            return
        }

        val cfg = SoundPrefs.getEffectiveRingtoneConfig(appCtx, profileId)
        activeIncoming = true

        if (ringerMode == AudioManager.RINGER_MODE_NORMAL && cfg.mode != SoundPrefs.RINGTONE_SILENT) {
            playRingtoneConfig(appCtx, cfg, AudioAttributes.USAGE_NOTIFICATION_RINGTONE, true)
        }

        if (cfg.vibrateEnabled) {
            startVibration(appCtx)
        }
    }

    @Synchronized
    fun stopIncomingAlert() {
        activeIncoming = false
        try {
            incomingRingtone?.stop()
        } catch (_: Exception) {
        }
        incomingRingtone = null

        try {
            incomingMediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            incomingMediaPlayer?.release()
        } catch (_: Exception) {
        }
        incomingMediaPlayer = null

        releaseAudioTrack(incomingAudioTrack)
        incomingAudioTrack = null

        try {
            incomingVibrator?.cancel()
        } catch (_: Exception) {
        }
        incomingVibrator = null
    }

    @Synchronized
    fun startLocalRingback(context: Context, profileId: String? = null) {
        stopLocalRingback()
        val appCtx = context.applicationContext
        val mode = SoundPrefs.getEffectiveRingbackMode(appCtx, profileId)
        if (mode == SoundPrefs.RINGBACK_SILENT) return

        val pcm = synthesizeRingbackPcm(mode) ?: return
        ringbackTrack = playStaticLoopPcm(
            pcm,
            AudioAttributes.USAGE_VOICE_COMMUNICATION,
            AudioAttributes.CONTENT_TYPE_SPEECH,
            true,
        )
    }

    @Synchronized
    fun stopLocalRingback() {
        releaseAudioTrack(ringbackTrack)
        ringbackTrack = null
    }

    @Synchronized
    fun previewRingtone(context: Context, cfg: SoundPrefs.RingtoneConfig) {
        stopPreview()
        if (cfg.mode == SoundPrefs.RINGTONE_SILENT) return
        val appCtx = context.applicationContext
        playRingtoneConfig(appCtx, cfg, AudioAttributes.USAGE_MEDIA, false)
        mainHandler.postDelayed(previewStopRunnable, PREVIEW_TIMEOUT_MS)
    }

    @Synchronized
    fun previewRingback(context: Context, mode: String) {
        stopPreview()
        if (mode == SoundPrefs.RINGBACK_SILENT) return
        val pcm = synthesizeRingbackPcm(mode) ?: return
        previewAudioTrack = playStaticLoopPcm(
            pcm,
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.CONTENT_TYPE_MUSIC,
            true,
        )
        mainHandler.postDelayed(previewStopRunnable, PREVIEW_TIMEOUT_MS)
    }

    @Synchronized
    fun previewCallerTunePcm(pcmPath: String) {
        stopPreview()
        val f = File(pcmPath)
        if (!f.isFile || f.length() < 640L) return
        val maxBytes = minOf(f.length().toInt(), SAMPLE_RATE_HZ * 2 * 8)
        val aligned = (maxBytes / 2) * 2
        if (aligned <= 0) return
        val bytes = try {
            f.inputStream().use { ins ->
                val out = ByteArray(aligned)
                var off = 0
                while (off < aligned) {
                    val n = ins.read(out, off, aligned - off)
                    if (n <= 0) break
                    off += n
                }
                if (off < aligned) out.copyOf(off) else out
            }
        } catch (_: Exception) {
            return
        }
        val shorts = ShortArray(bytes.size / 2)
        for (i in shorts.indices) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            shorts[i] = ((hi shl 8) or lo).toShort()
        }
        previewAudioTrack = playStaticLoopPcm(
            shorts,
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.CONTENT_TYPE_MUSIC,
            false,
        )
        mainHandler.postDelayed(previewStopRunnable, PREVIEW_TIMEOUT_MS)
    }

    @Synchronized
    fun stopPreview() {
        mainHandler.removeCallbacks(previewStopRunnable)
        try {
            previewRingtone?.stop()
        } catch (_: Exception) {
        }
        previewRingtone = null

        try {
            previewMediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            previewMediaPlayer?.release()
        } catch (_: Exception) {
        }
        previewMediaPlayer = null

        releaseAudioTrack(previewAudioTrack)
        previewAudioTrack = null
    }

    private fun playRingtoneConfig(
        appCtx: Context,
        cfg: SoundPrefs.RingtoneConfig,
        usage: Int,
        isIncoming: Boolean,
    ) {
        when (cfg.mode) {
            SoundPrefs.RINGTONE_BUILTIN_ECHO,
            SoundPrefs.RINGTONE_BUILTIN_CLASSIC,
            SoundPrefs.RINGTONE_BUILTIN_PULSE -> {
                val pcm = synthesizeRingtonePcm(cfg.mode)
                val track = playStaticLoopPcm(
                    pcm,
                    usage,
                    AudioAttributes.CONTENT_TYPE_SONIFICATION,
                    isIncoming,
                )
                if (isIncoming) incomingAudioTrack = track else previewAudioTrack = track
            }
            SoundPrefs.RINGTONE_CUSTOM_FILE -> {
                val file = File(cfg.value)
                if (file.isFile) {
                    val mp = startMediaPlayer(appCtx, Uri.fromFile(file), usage, isIncoming)
                    if (mp != null) {
                        if (isIncoming) incomingMediaPlayer = mp else previewMediaPlayer = mp
                        return
                    }
                }
                playSystemRingtoneUri(appCtx, null, usage, isIncoming)
            }
            SoundPrefs.RINGTONE_SYSTEM_PICKER -> {
                val uri = cfg.value.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
                playSystemRingtoneUri(appCtx, uri, usage, isIncoming)
            }
            else -> {
                playSystemRingtoneUri(appCtx, null, usage, isIncoming)
            }
        }
    }

    private fun playSystemRingtoneUri(
        appCtx: Context,
        explicitUri: Uri?,
        usage: Int,
        isIncoming: Boolean,
    ) {
        try {
            val uri = explicitUri
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: return
            val rt = RingtoneManager.getRingtone(appCtx, uri) ?: return
            rt.audioAttributes = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                rt.isLooping = isIncoming
            }
            rt.play()
            if (isIncoming) incomingRingtone = rt else previewRingtone = rt
        } catch (_: Exception) {
        }
    }

    private fun startMediaPlayer(
        appCtx: Context,
        uri: Uri,
        usage: Int,
        looping: Boolean,
    ): MediaPlayer? {
        return try {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(appCtx, uri)
                isLooping = looping
                prepare()
                start()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun startVibration(appCtx: Context) {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appCtx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            incomingVibrator = vib
            val pattern = longArrayOf(0, 600, 600)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(pattern, 0)
            }
        } catch (_: Exception) {
        }
    }

    private fun synthesizeRingtonePcm(mode: String): ShortArray {
        val totalSamples = SAMPLE_RATE_HZ * 2
        val out = ShortArray(totalSamples)
        when (mode) {
            SoundPrefs.RINGTONE_BUILTIN_CLASSIC -> {
                for (i in 0 until totalSamples) {
                    val t = i.toDouble() / SAMPLE_RATE_HZ
                    if (t < 1.0) {
                        val env = sin(PI * t)
                        val wave = 0.55 * sin(2 * PI * 440.0 * t) + 0.45 * sin(2 * PI * 480.0 * t)
                        out[i] = (wave * env * 18_000.0).toInt().coerceIn(-32768, 32767).toShort()
                    }
                }
            }
            SoundPrefs.RINGTONE_BUILTIN_PULSE -> {
                for (i in 0 until totalSamples) {
                    val t = i.toDouble() / SAMPLE_RATE_HZ
                    val inBeep = (t in 0.0..0.18) || (t in 0.28..0.46) || (t in 0.56..0.74)
                    if (inBeep) {
                        val wave = 0.65 * sin(2 * PI * 880.0 * t) + 0.35 * sin(2 * PI * 1320.0 * t)
                        out[i] = (wave * 15_000.0).toInt().coerceIn(-32768, 32767).toShort()
                    }
                }
            }
            else -> {
                for (i in 0 until totalSamples) {
                    val t = i.toDouble() / SAMPLE_RATE_HZ
                    val s = when {
                        t in 0.0..0.45 -> {
                            val env = (1.0 - t / 0.45)
                            (0.6 * sin(2 * PI * 523.25 * t) + 0.4 * sin(2 * PI * 783.99 * t)) * env
                        }
                        t in 0.5..1.1 -> {
                            val lt = t - 0.5
                            val env = (1.0 - lt / 0.6)
                            (0.6 * sin(2 * PI * 659.25 * t) + 0.4 * sin(2 * PI * 987.77 * t)) * env
                        }
                        else -> 0.0
                    }
                    out[i] = (s * 17_000.0).toInt().coerceIn(-32768, 32767).toShort()
                }
            }
        }
        return out
    }

    private fun synthesizeRingbackPcm(mode: String): ShortArray? {
        return when (mode) {
            SoundPrefs.RINGBACK_SILENT -> null
            SoundPrefs.RINGBACK_ECHO_SOFT -> {
                val totalSamples = (SAMPLE_RATE_HZ * 3.0).toInt()
                val out = ShortArray(totalSamples)
                for (i in 0 until totalSamples) {
                    val t = i.toDouble() / SAMPLE_RATE_HZ
                    if (t < 0.8) {
                        val env = sin(PI * (t / 0.8))
                        val w = 0.55 * sin(2 * PI * 392.0 * t) + 0.45 * sin(2 * PI * 523.25 * t)
                        out[i] = (w * env * 11_000.0).toInt().coerceIn(-32768, 32767).toShort()
                    }
                }
                out
            }
            SoundPrefs.RINGBACK_PULSE -> {
                val totalSamples = (SAMPLE_RATE_HZ * 2.5).toInt()
                val out = ShortArray(totalSamples)
                for (i in 0 until totalSamples) {
                    val t = i.toDouble() / SAMPLE_RATE_HZ
                    if (t in 0.0..0.22 || t in 0.34..0.56) {
                        val w = sin(2 * PI * 425.0 * t)
                        out[i] = (w * 11_000.0).toInt().coerceIn(-32768, 32767).toShort()
                    }
                }
                out
            }
            else -> {
                val totalSamples = (SAMPLE_RATE_HZ * 3.5).toInt()
                val out = ShortArray(totalSamples)
                for (i in 0 until totalSamples) {
                    val t = i.toDouble() / SAMPLE_RATE_HZ
                    if (t < 1.0) {
                        val w = sin(2 * PI * 425.0 * t)
                        out[i] = (w * 12_000.0).toInt().coerceIn(-32768, 32767).toShort()
                    }
                }
                out
            }
        }
    }

    private fun playStaticLoopPcm(
        samples: ShortArray,
        usage: Int,
        contentType: Int,
        loop: Boolean,
    ): AudioTrack? {
        if (samples.isEmpty()) return null
        return try {
            val attrs = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE_HZ)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            val track = AudioTrack(
                attrs,
                format,
                samples.size * 2,
                AudioTrack.MODE_STATIC,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                return null
            }
            track.write(samples, 0, samples.size)
            if (loop) {
                track.setLoopPoints(0, samples.size, -1)
            }
            track.play()
            track
        } catch (_: Exception) {
            null
        }
    }

    private fun releaseAudioTrack(track: AudioTrack?) {
        if (track == null) return
        try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
                track.flush()
                track.stop()
            }
        } catch (_: Exception) {
        }
        try {
            track.release()
        } catch (_: Exception) {
        }
    }
}
