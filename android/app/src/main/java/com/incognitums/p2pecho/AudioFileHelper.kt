package com.incognitums.p2pecho

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure Android `MediaExtractor` + `MediaCodec` helper for importing custom ringtones
 * and transcoding remote caller tunes to `16 kHz` mono PCM16 LE (`<= 300s`).
 */
object AudioFileHelper {
    const val MAX_RINGTONE_BYTES = 50L * 1024 * 1024
    const val MAX_CALLER_TUNE_INPUT_BYTES = 128L * 1024 * 1024
    const val MAX_CALLER_TUNE_SECONDS = 300
    const val TARGET_SAMPLE_RATE_HZ = 16_000
    const val FRAME_BYTES = 640 // 320 samples * 2 bytes (20 ms @ 16 kHz)
    const val MAX_CALLER_TUNE_PCM_BYTES = MAX_CALLER_TUNE_SECONDS * TARGET_SAMPLE_RATE_HZ * 2

    data class ImportResult(
        val path: String,
        val label: String,
        val durationSec: Int = 0,
    )

    private fun queryDisplayNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = "audio"
        var size = -1L
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) {
                        name = c.getString(nameIdx)?.takeIf { it.isNotBlank() } ?: name
                    }
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                        size = c.getLong(sizeIdx)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return name to size
    }

    private fun safeExtensionFromName(name: String): String {
        val lower = name.substringAfterLast('.', "").lowercase()
        return when (lower) {
            "mp3", "m4a", "ogg", "wav", "opus", "flac", "aac" -> lower
            else -> "audio"
        }
    }

    private fun hasAudioTrack(context: Context, uri: Uri): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    fun importRingtoneFile(
        context: Context,
        uri: Uri,
        scopeKey: String,
    ): Result<ImportResult> {
        val appCtx = context.applicationContext
        val sk = SoundPrefs.sanitizeScopeKey(scopeKey)
        val (displayName, size) = queryDisplayNameAndSize(appCtx, uri)
        if (size > MAX_RINGTONE_BYTES) {
            return Result.failure(
                IllegalArgumentException(
                    AppLang.tr("ไฟล์เสียงใหญ่เกิน 50 MB", "Audio file exceeds 50 MB limit")
                )
            )
        }
        if (!hasAudioTrack(appCtx, uri)) {
            return Result.failure(
                IllegalArgumentException(
                    AppLang.tr("ไม่พบแทร็กเสียงในไฟล์นี้", "No audio track found in selected file")
                )
            )
        }

        val ext = safeExtensionFromName(displayName)
        val dir = SoundPrefs.soundsDir(appCtx)
        val dest = File(dir, "ringtone_${sk}.$ext")
        val tmp = File(dir, "ringtone_${sk}.$ext.tmp")
        var copied = 0L

        return try {
            val input = appCtx.contentResolver.openInputStream(uri)
                ?: return Result.failure(IllegalStateException("Unable to open audio stream"))
            input.use { ins ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        copied += n
                        if (copied > MAX_RINGTONE_BYTES) {
                            throw IllegalArgumentException(
                                AppLang.tr("ไฟล์เสียงใหญ่เกิน 50 MB", "Audio file exceeds 50 MB limit")
                            )
                        }
                        out.write(buf, 0, n)
                    }
                    out.fd.sync()
                }
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            dir.listFiles()?.forEach { f ->
                if (f.name.startsWith("ringtone_${sk}.") && f.absolutePath != dest.absolutePath) {
                    f.delete()
                }
            }
            Result.success(ImportResult(path = dest.absolutePath, label = displayName))
        } catch (e: Exception) {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
            Result.failure(e)
        }
    }

    fun transcodeCallerTuneToPcm16(
        context: Context,
        uri: Uri,
        scopeKey: String,
        maxDurationSec: Int = MAX_CALLER_TUNE_SECONDS,
        onProgress: ((percent: Int, convertedSec: Int) -> Unit)? = null,
    ): Result<ImportResult> {
        val appCtx = context.applicationContext
        val sk = SoundPrefs.sanitizeScopeKey(scopeKey)
        val (displayName, size) = queryDisplayNameAndSize(appCtx, uri)
        if (size > MAX_CALLER_TUNE_INPUT_BYTES) {
            return Result.failure(
                IllegalArgumentException(
                    AppLang.tr("ไฟล์เพลงรอสายใหญ่เกิน 128 MB", "Caller tune file exceeds 128 MB limit")
                )
            )
        }

        val cappedSec = maxDurationSec.coerceIn(1, MAX_CALLER_TUNE_SECONDS)
        val maxSamplesOut = cappedSec * TARGET_SAMPLE_RATE_HZ

        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        val dir = SoundPrefs.soundsDir(appCtx)
        val dest = File(dir, "caller_tune_${sk}.pcm")
        val tmp = File(dir, "caller_tune_${sk}.pcm.tmp")

        return try {
            val ex = MediaExtractor()
            extractor = ex
            ex.setDataSource(appCtx, uri, null)

            var audioTrackIdx = -1
            var trackFormat: MediaFormat? = null
            var trackMime = ""
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    trackFormat = fmt
                    trackMime = mime
                    break
                }
            }
            if (audioTrackIdx < 0 || trackFormat == null) {
                return Result.failure(
                    IllegalArgumentException(
                        AppLang.tr("ไม่พบแทร็กเสียงในไฟล์นี้", "No audio track found in selected file")
                    )
                )
            }

            ex.selectTrack(audioTrackIdx)
            var sampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
            ) {
                pcmEncoding = trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            }

            val dec = MediaCodec.createDecoderByType(trackMime)
            codec = dec
            dec.configure(trackFormat, null, null, 0)
            dec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val durUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                try {
                    trackFormat.getLong(MediaFormat.KEY_DURATION)
                } catch (_: Exception) {
                    -1L
                }
            } else {
                -1L
            }
            val expectedSamples = if (durUs > 0L) {
                val cappedUs = min(durUs, cappedSec.toLong() * 1_000_000L)
                ((cappedUs * TARGET_SAMPLE_RATE_HZ.toLong()) / 1_000_000L)
                    .toInt()
                    .coerceIn(320, maxSamplesOut)
            } else {
                maxSamplesOut
            }
            var monoBuf = FloatArray(min(expectedSamples, TARGET_SAMPLE_RATE_HZ * 15).coerceAtLeast(16_000))
            var monoCount = 0
            var lastProgressMs = 0L
            var lastProgressPct = -1
            var srcPos = 0.0
            var lastSrcSample = 0f
            var hasLastSrc = false

            while (!outputDone && monoCount < maxSamplesOut) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val read = ex.readSampleData(inBuf, 0)
                            if (read < 0) {
                                dec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                dec.queueInputBuffer(inIdx, 0, read, ex.sampleTime, 0)
                                ex.advance()
                            }
                        }
                    }
                }

                val outIdx = dec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = dec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                            outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ) {
                            pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = dec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val chunkMono = decodeChunkToMonoFloat(outBuf, channels, pcmEncoding)
                            val step = sampleRate.toDouble() / TARGET_SAMPLE_RATE_HZ.toDouble()
                            if (chunkMono.isNotEmpty() && step > 0.0) {
                                while (srcPos < chunkMono.size && monoCount < maxSamplesOut) {
                                    val i0 = srcPos.toInt()
                                    val frac = (srcPos - i0).toFloat()
                                    val s0 = if (i0 < 0 && hasLastSrc) lastSrcSample else chunkMono[i0.coerceIn(0, chunkMono.lastIndex)]
                                    val s1 = chunkMono[(i0 + 1).coerceIn(0, chunkMono.lastIndex)]
                                    if (monoCount == monoBuf.size) {
                                        val nextSize = min(maxSamplesOut, monoBuf.size * 2)
                                        monoBuf = monoBuf.copyOf(nextSize)
                                    }
                                    monoBuf[monoCount++] = s0 + (s1 - s0) * frac
                                    srcPos += step
                                }
                                lastSrcSample = chunkMono.last()
                                hasLastSrc = true
                                srcPos -= chunkMono.size
                                if (onProgress != null && expectedSamples > 0) {
                                    val nowMs = System.currentTimeMillis()
                                    val pct = ((monoCount.toLong() * 90L) / expectedSamples.toLong()).toInt().coerceIn(0, 90)
                                    if (nowMs - lastProgressMs >= 250L || (pct - lastProgressPct >= 5)) {
                                        lastProgressMs = nowMs
                                        lastProgressPct = pct
                                        onProgress(pct, monoCount / TARGET_SAMPLE_RATE_HZ)
                                    }
                                }
                            }
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            val alignedSamples = (monoCount / 320) * 320
            if (alignedSamples < 320) {
                return Result.failure(
                    IllegalArgumentException(
                        AppLang.tr("ไฟล์เสียงสั้นเกินไป", "Audio file is too short")
                    )
                )
            }

            var peak = 0f
            for (i in 0 until alignedSamples) {
                val a = abs(monoBuf[i])
                if (a > peak) peak = a
            }
            val gain = if (peak > 1e-4f) (0.707f / peak).coerceAtMost(8.0f) else 1.0f

            val fadeInSamples = min(alignedSamples / 2, (TARGET_SAMPLE_RATE_HZ * 0.3).roundToInt())
            val fadeOutSamples = min(alignedSamples / 2, (TARGET_SAMPLE_RATE_HZ * 0.5).roundToInt())

            onProgress?.invoke(95, alignedSamples / TARGET_SAMPLE_RATE_HZ)
            val writeBuf = ByteArray(32_768)
            var writePos = 0
            FileOutputStream(tmp).use { out ->
                for (i in 0 until alignedSamples) {
                    var v = monoBuf[i] * gain
                    if (i < fadeInSamples && fadeInSamples > 0) {
                        v *= (i.toFloat() / fadeInSamples.toFloat())
                    }
                    val rem = alignedSamples - 1 - i
                    if (rem < fadeOutSamples && fadeOutSamples > 0) {
                        v *= (rem.toFloat() / fadeOutSamples.toFloat())
                    }
                    val s = (v * 32767f).roundToInt().coerceIn(-32768, 32767)
                    writeBuf[writePos++] = (s and 0xFF).toByte()
                    writeBuf[writePos++] = ((s shr 8) and 0xFF).toByte()
                    if (writePos == writeBuf.size) {
                        out.write(writeBuf, 0, writePos)
                        writePos = 0
                    }
                }
                if (writePos > 0) {
                    out.write(writeBuf, 0, writePos)
                }
                out.fd.sync()
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }

            val durationSec = (alignedSamples / TARGET_SAMPLE_RATE_HZ).coerceAtLeast(1)
            onProgress?.invoke(100, durationSec)
            Result.success(
                ImportResult(
                    path = dest.absolutePath,
                    label = displayName,
                    durationSec = durationSec,
                )
            )
        } catch (e: Exception) {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
            Result.failure(e)
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                extractor?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun decodeChunkToMonoFloat(
        buffer: ByteBuffer,
        channels: Int,
        pcmEncoding: Int,
    ): FloatArray {
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val totalFloats = dup.remaining() / 4
                val frames = totalFloats / channels
                if (frames <= 0) return FloatArray(0)
                val out = FloatArray(frames)
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channels) {
                        sum += dup.float
                    }
                    out[f] = (sum / channels).coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val totalBytes = dup.remaining()
                val frames = totalBytes / channels
                if (frames <= 0) return FloatArray(0)
                val out = FloatArray(frames)
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channels) {
                        val b = dup.get().toInt() and 0xFF
                        sum += (b - 128) / 128f
                    }
                    out[f] = (sum / channels).coerceIn(-1f, 1f)
                }
                out
            }
            else -> {
                val totalShorts = dup.remaining() / 2
                val frames = totalShorts / channels
                if (frames <= 0) return FloatArray(0)
                val out = FloatArray(frames)
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channels) {
                        sum += dup.short / 32768f
                    }
                    out[f] = (sum / channels).coerceIn(-1f, 1f)
                }
                out
            }
        }
    }
}
