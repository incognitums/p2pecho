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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin

/**
 * Thread-safe singleton managing incoming ringtone, vibration, local default ringback,
 * 30-second looping ringtone/ringback previews, and full-length streaming caller-tune previews.
 */
object CallSoundController {
    enum class PreviewKind {
        NONE,
        RINGTONE,
        CALLER_TUNE,
        RINGBACK,
    }

    private const val SAMPLE_RATE_HZ = 16_000
    private const val PREVIEW_TIMEOUT_MS = 30_000L

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var currentPreviewKind: PreviewKind = PreviewKind.NONE
        private set

    @Volatile
    var onPreviewStateChanged: ((PreviewKind) -> Unit)? = null

    private fun setPreviewKind(kind: PreviewKind) {
        if (currentPreviewKind != kind) {
            currentPreviewKind = kind
            val cb = onPreviewStateChanged
            if (cb != null) {
                mainHandler.post { cb(kind) }
            }
        }
    }

    private var activeIncoming = false
    private var incomingRingtone: Ringtone? = null
    private var incomingMediaPlayer: MediaPlayer? = null
    private var incomingAudioTrack: AudioTrack? = null
    private var incomingVibrator: Vibrator? = null

    private var ringbackTrack: AudioTrack? = null

    private var previewRingtone: Ringtone? = null
    private var previewMediaPlayer: MediaPlayer? = null
    private var previewAudioTrack: AudioTrack? = null
    private val previewGeneration = AtomicLong(0L)
    @Volatile
    private var previewStreamCancelled = false
    private var previewStreamThread: Thread? = null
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
    fun togglePreviewRingtone(context: Context, cfg: SoundPrefs.RingtoneConfig): Boolean {
        if (currentPreviewKind == PreviewKind.RINGTONE) {
            stopPreview()
            return false
        }
        return previewRingtone(context, cfg)
    }

    @Synchronized
    fun previewRingtone(context: Context, cfg: SoundPrefs.RingtoneConfig): Boolean {
        stopPreview()
        if (cfg.mode == SoundPrefs.RINGTONE_SILENT) return false
        val appCtx = context.applicationContext
        val started = playRingtoneConfig(appCtx, cfg, AudioAttributes.USAGE_MEDIA, false)
        if (started) {
            setPreviewKind(PreviewKind.RINGTONE)
            mainHandler.postDelayed(previewStopRunnable, PREVIEW_TIMEOUT_MS)
        }
        return started
    }

    @Synchronized
    fun togglePreviewRingback(context: Context, mode: String): Boolean {
        if (currentPreviewKind == PreviewKind.RINGBACK) {
            stopPreview()
            return false
        }
        return previewRingback(context, mode)
    }

    @Synchronized
    fun previewRingback(context: Context, mode: String): Boolean {
        stopPreview()
        if (mode == SoundPrefs.RINGBACK_SILENT) return false
        val pcm = synthesizeRingbackPcm(mode) ?: return false
        val track = playStaticLoopPcm(
            pcm,
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.CONTENT_TYPE_MUSIC,
            true,
        ) ?: return false
        previewAudioTrack = track
        setPreviewKind(PreviewKind.RINGBACK)
        mainHandler.postDelayed(previewStopRunnable, PREVIEW_TIMEOUT_MS)
        return true
    }

    @Synchronized
    fun togglePreviewCallerTunePcm(pcmPath: String): Boolean {
        if (currentPreviewKind == PreviewKind.CALLER_TUNE) {
            stopPreview()
            return false
        }
        return previewCallerTunePcm(pcmPath)
    }

    @Synchronized
    fun previewCallerTunePcm(pcmPath: String): Boolean {
        stopPreview()
        val f = File(pcmPath)
        if (!f.isFile || f.length() < 640L) return false
        val track = try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE_HZ)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(3200)
            val bufBytes = maxOf(minBuf, 16_384)
            val t = AudioTrack(
                attrs,
                format,
                bufBytes,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                t.release()
                return false
            }
            t.play()
            t
        } catch (_: Exception) {
            return false
        }

        val gen = previewGeneration.incrementAndGet()
        previewStreamCancelled = false
        previewAudioTrack = track
        setPreviewKind(PreviewKind.CALLER_TUNE)

        val streamThread = Thread(
            {
                val buf = ByteArray(6400)
                try {
                    f.inputStream().use { ins ->
                        while (!previewStreamCancelled && previewGeneration.get() == gen) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            val aligned = (n / 2) * 2
                            var off = 0
                            while (off < aligned && !previewStreamCancelled && previewGeneration.get() == gen) {
                                val written = try {
                                    track.write(buf, off, aligned - off)
                                } catch (_: Exception) {
                                    -1
                                }
                                if (written <= 0) break
                                off += written
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    if (!previewStreamCancelled && previewGeneration.get() == gen) {
                        stopPreviewIfGeneration(gen)
                    }
                }
            },
            "p2pecho-caller-tune-preview",
        ).apply {
            isDaemon = true
            start()
        }
        previewStreamThread = streamThread
        return true
    }

    @Synchronized
    private fun stopPreviewIfGeneration(gen: Long) {
        if (previewGeneration.get() == gen && currentPreviewKind == PreviewKind.CALLER_TUNE) {
            previewStreamThread = null
            releaseAudioTrack(previewAudioTrack)
            previewAudioTrack = null
            setPreviewKind(PreviewKind.NONE)
        }
    }

    @Synchronized
    fun stopPreview() {
        mainHandler.removeCallbacks(previewStopRunnable)
        previewGeneration.incrementAndGet()
        previewStreamCancelled = true

        val track = previewAudioTrack
        previewAudioTrack = null
        if (track != null) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                    track.stop()
                }
            } catch (_: Exception) {
            }
        }

        val st = previewStreamThread
        previewStreamThread = null
        if (st != null && st !== Thread.currentThread()) {
            st.interrupt()
            try {
                st.join(250L)
            } catch (_: InterruptedException) {
            }
        }

        if (track != null) {
            try {
                track.release()
            } catch (_: Exception) {
            }
        }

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

        setPreviewKind(PreviewKind.NONE)
    }

    private fun playRingtoneConfig(
        appCtx: Context,
        cfg: SoundPrefs.RingtoneConfig,
        usage: Int,
        isIncoming: Boolean,
    ): Boolean {
        when (cfg.mode) {
            SoundPrefs.RINGTONE_BUILTIN_ECHO,
            SoundPrefs.RINGTONE_BUILTIN_CLASSIC,
            SoundPrefs.RINGTONE_BUILTIN_PULSE -> {
                val pcm = synthesizeRingtonePcm(cfg.mode)
                val track = playStaticLoopPcm(
                    pcm,
                    usage,
                    AudioAttributes.CONTENT_TYPE_SONIFICATION,
                    true,
                ) ?: return false
                if (isIncoming) incomingAudioTrack = track else previewAudioTrack = track
                return true
            }
            SoundPrefs.RINGTONE_CUSTOM_FILE -> {
                val file = File(cfg.value)
                if (file.isFile) {
                    val mp = startMediaPlayer(appCtx, Uri.fromFile(file), usage, true)
                    if (mp != null) {
                        if (isIncoming) incomingMediaPlayer = mp else previewMediaPlayer = mp
                        return true
                    }
                }
                return playSystemRingtoneUri(appCtx, null, usage, isIncoming)
            }
            SoundPrefs.RINGTONE_SYSTEM_PICKER -> {
                val uri = cfg.value.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
                return playSystemRingtoneUri(appCtx, uri, usage, isIncoming)
            }
            else -> {
                return playSystemRingtoneUri(appCtx, null, usage, isIncoming)
            }
        }
    }

    private fun playSystemRingtoneUri(
        appCtx: Context,
        explicitUri: Uri?,
        usage: Int,
        isIncoming: Boolean,
    ): Boolean {
        try {
            val uri = explicitUri
                ?: RingtoneManager.getActualDefaultRingtoneUri(appCtx, RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            if (uri != null) {
                val rt = RingtoneManager.getRingtone(appCtx, uri)
                if (rt != null) {
                    rt.audioAttributes = AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        rt.isLooping = true
                    }
                    rt.play()
                    if (isIncoming) incomingRingtone = rt else previewRingtone = rt
                    return true
                }
            }
        } catch (_: Exception) {
        }
        if (!isIncoming) {
            val fallback = playStaticLoopPcm(
                synthesizeRingtonePcm(SoundPrefs.RINGTONE_BUILTIN_ECHO),
                usage,
                AudioAttributes.CONTENT_TYPE_SONIFICATION,
                true,
            )
            if (fallback != null) {
                previewAudioTrack = fallback
                return true
            }
        }
        return false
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
            if (track.state == AudioTrack.STATE_UNINITIALIZED) {
                track.release()
                return null
            }
            val written = track.write(samples, 0, samples.size)
            if (written <= 0 || track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                return null
            }
            if (loop) {
                track.setLoopPoints(0, written, -1)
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
