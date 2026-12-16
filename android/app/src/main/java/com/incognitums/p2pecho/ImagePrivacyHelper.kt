package com.incognitums.p2pecho

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * Strips EXIF / GPS / camera device metadata from supported raster images (`.jpg`, `.jpeg`,
 * `.png`, `.webp`) by decoding pixels, normalizing orientation, and re-encoding into a clean
 * file without metadata chunks. Non-raster files (`.gif`, `.pdf`, `.zip`, `.mp4`, `.m4a`, `.txt`)
 * are returned untouched.
 */
object ImagePrivacyHelper {
    private const val MAX_OUTPUT_DIMENSION = 4096

    data class StripResult(
        val file: File,
        val stripped: Boolean,
        val note: String,
    )

    fun isSupportedRasterImage(fileName: String): Boolean {
        val dot = fileName.lastIndexOf('.')
        if (dot < 0 || dot == fileName.length - 1) return false
        val ext = fileName.substring(dot + 1).lowercase(Locale.US)
        return ext == "jpg" || ext == "jpeg" || ext == "png" || ext == "webp"
    }

    fun stripMetadataIfRasterImage(sourceFile: File, outDir: File): StripResult {
        if (!sourceFile.isFile || !isSupportedRasterImage(sourceFile.name)) {
            return StripResult(sourceFile, false, "skipped")
        }

        val dot = sourceFile.name.lastIndexOf('.')
        val ext = if (dot >= 0 && dot < sourceFile.name.length - 1) {
            sourceFile.name.substring(dot + 1).lowercase(Locale.US)
        } else {
            "jpg"
        }

        var decoded: Bitmap? = null
        var oriented: Bitmap? = null
        var tempOut: File? = null

        try {
            val orientation = try {
                ExifInterface(sourceFile.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            } catch (_: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }

            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(sourceFile.absolutePath, boundsOpts)
            val srcW = boundsOpts.outWidth
            val srcH = boundsOpts.outHeight
            if (srcW <= 0 || srcH <= 0) {
                return StripResult(sourceFile, false, "fallback")
            }

            var sampleSize = 1
            val longestSide = maxOf(srcW, srcH)
            while ((longestSide / sampleSize) > MAX_OUTPUT_DIMENSION) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            decoded = BitmapFactory.decodeFile(sourceFile.absolutePath, decodeOpts)
                ?: return StripResult(sourceFile, false, "fallback")

            val matrix = buildOrientationMatrix(orientation)
            oriented = if (matrix != null) {
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            } else {
                decoded
            }

            outDir.mkdirs()
            val targetDir = if (sourceFile.parentFile?.canonicalPath == outDir.canonicalPath) {
                File(outDir, "clean_${System.nanoTime()}").apply { mkdirs() }
            } else {
                outDir
            }

            val tmpFile = File(targetDir, ".tmp_${System.nanoTime()}_${sourceFile.name}")
            tempOut = tmpFile
            val finalFile = File(targetDir, sourceFile.name)

            FileOutputStream(tmpFile).use { fos ->
                val ok = when (ext) {
                    "png" -> oriented.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    "webp" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            oriented.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, fos)
                        } else {
                            @Suppress("DEPRECATION")
                            oriented.compress(Bitmap.CompressFormat.WEBP, 90, fos)
                        }
                    }
                    else -> oriented.compress(Bitmap.CompressFormat.JPEG, 90, fos)
                }
                fos.flush()
                if (!ok) {
                    tmpFile.delete()
                    return StripResult(sourceFile, false, "fallback")
                }
            }

            if (finalFile.exists() && finalFile.canonicalPath != sourceFile.canonicalPath) {
                finalFile.delete()
            }
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
            tempOut = null
            DebugLogStore.log("PRIVACY", "EXIF metadata stripped ($ext, ${finalFile.length()}B)")
            return StripResult(finalFile, true, "stripped")
        } catch (oom: OutOfMemoryError) {
            tempOut?.delete()
            DebugLogStore.log("PRIVACY", "EXIF strip fallback: OutOfMemoryError")
            return StripResult(sourceFile, false, "fallback")
        } catch (e: Exception) {
            tempOut?.delete()
            DebugLogStore.log("PRIVACY", "EXIF strip fallback: ${e.javaClass.simpleName}")
            return StripResult(sourceFile, false, "fallback")
        } finally {
            if (oriented != null && oriented !== decoded && !oriented.isRecycled) {
                oriented.recycle()
            }
            if (decoded != null && !decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    private fun buildOrientationMatrix(orientation: Int): Matrix? {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.postRotate(90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.postRotate(270f)
                m.postScale(-1f, 1f)
            }
            else -> return null
        }
        return m
    }
}
