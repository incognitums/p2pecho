package com.incognitums.p2pecho

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ScanQrActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_QR_TEXT = "qr_text"
        const val TALK1_PREFIX = "ECHO1."
        private const val MAX_IMAGE_DIMENSION_PX = 1600

        private const val COL_BG = 0xFF0B0F1A.toInt()
        private const val COL_SURFACE = 0xCC0F172A.toInt()
        private const val COL_SURFACE_ALT = 0xFF162036.toInt()
        private const val COL_BORDER = 0xFF24324D.toInt()
        private const val COL_ACCENT = 0xFF38BDF8.toInt()
        private const val COL_TEXT = 0xFFF1F5F9.toInt()
        private const val COL_SUBTEXT = 0xFF94A3B8.toInt()

        private val decodeHints: Map<DecodeHintType, Any> = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.CHARACTER_SET to "UTF-8",
        )

        /**
         * Decodes a QR payload from a gallery/document [Uri], downsampling large bitmaps
         * to at most ~1600 px on the longest side to prevent OOM, and attempting both
         * standard and inverted luminance passes.
         */
        fun decodeQrFromUri(context: Context, uri: Uri): String? {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            } ?: return null

            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return null

            var sampleSize = 1
            while (maxOf(srcW / sampleSize, srcH / sampleSize) > MAX_IMAGE_DIMENSION_PX) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return null

            val bitmap = if (maxOf(decoded.width, decoded.height) > MAX_IMAGE_DIMENSION_PX) {
                val scale = MAX_IMAGE_DIMENSION_PX.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
                val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }

            return try {
                val w = bitmap.width
                val h = bitmap.height
                val pixels = IntArray(w * h)
                bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                val source = RGBLuminanceSource(w, h, pixels)
                val reader = QRCodeReader()
                val multiReader = MultiFormatReader().apply { setHints(decodeHints) }
                decodeWithReaders(source, reader, multiReader)
                    ?: decodeWithReaders(source.invert(), reader, multiReader)
            } catch (_: Exception) {
                null
            } finally {
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        }

        private fun decodeWithReaders(
            source: LuminanceSource,
            qrReader: QRCodeReader,
            multiReader: MultiFormatReader,
        ): String? {
            val binarizers = listOf(HybridBinarizer(source), GlobalHistogramBinarizer(source))
            for (binarizer in binarizers) {
                val bitmap = BinaryBitmap(binarizer)
                try {
                    val text = qrReader.decode(bitmap, decodeHints).text?.trim()
                    if (!text.isNullOrEmpty()) return text
                } catch (_: ReaderException) {
                } finally {
                    qrReader.reset()
                }

                try {
                    val text = multiReader.decodeWithState(bitmap).text?.trim()
                    if (!text.isNullOrEmpty()) return text
                } catch (_: ReaderException) {
                } finally {
                    multiReader.reset()
                }
            }
            return null
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val finished = AtomicBoolean(false)
    private val qrReader = QRCodeReader()
    private val multiReader = MultiFormatReader().apply { setHints(decodeHints) }

    private lateinit var previewView: PreviewView
    private lateinit var hintTextView: TextView
    private var lastInvalidQrToastMs = 0L

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startCameraPreview()
        } else {
            hintTextView.text = AppLang.tr(
                "ไม่ได้รับสิทธิ์กล้อง — กด 'เลือกรูป QR' ด้านล่างเพื่อเพิ่มเพื่อนจากรูปภาพได้",
                "Camera permission denied — tap 'Pick QR Image' below to add a friend from a photo",
            )
        }
    }

    private val pickQrImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null || finished.get()) return@registerForActivityResult
        hintTextView.text = AppLang.tr("กำลังอ่าน QR จากรูปภาพ...", "Reading QR from image...")
        executor.execute {
            val decoded = decodeQrFromUri(applicationContext, uri)?.trim()
            runOnUiThread {
                if (finished.get()) return@runOnUiThread
                when {
                    decoded.isNullOrEmpty() -> {
                        hintTextView.text = AppLang.tr(
                            "เล็งกล้องไปที่ QR Code (ECHO1.) หรือเลือกรูปภาพ",
                            "Point camera at QR Code (ECHO1.) or pick an image",
                        )
                        Toast.makeText(
                            this,
                            AppLang.tr("ไม่พบ QR Code ในรูปภาพที่เลือก", "No QR Code found in selected image"),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    decoded.startsWith(TALK1_PREFIX) -> {
                        deliverQrResult(decoded)
                    }
                    else -> {
                        hintTextView.text = AppLang.tr(
                            "เล็งกล้องไปที่ QR Code (ECHO1.) หรือเลือกรูปภาพ",
                            "Point camera at QR Code (ECHO1.) or pick an image",
                        )
                        Toast.makeText(
                            this,
                            AppLang.tr("QR นี้ไม่ใช่โค้ด ECHO1. ของ p2pecho", "This QR is not a p2pecho ECHO1. code"),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLang.init(applicationContext)
        PrivacyPrefs.applyScreenSecurity(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(COL_BG)
        }
        val basePadL = root.paddingLeft
        val basePadT = root.paddingTop
        val basePadR = root.paddingRight
        val basePadB = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                basePadL + insets.left,
                basePadT + insets.top,
                basePadR + insets.right,
                basePadB + insets.bottom,
            )
            windowInsets
        }

        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        root.addView(previewView)

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            )
        }
        val closeBtn = Button(this).apply {
            text = AppLang.tr("✕ ปิด", "✕ Close")
            isAllCaps = false
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            minHeight = 0
            minimumHeight = 0
            setOnClickListener {
                setResult(Activity.RESULT_CANCELED)
                finish()
            }
        }
        val titleTv = TextView(this).apply {
            text = AppLang.tr("สแกน QR ของเพื่อน", "Scan Friend QR")
            textSize = 17f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            setPadding(dp(12), 0, 0, 0)
        }
        topBar.addView(closeBtn)
        topBar.addView(titleTv)
        root.addView(topBar)

        // Center Viewfinder Guide
        val reticle = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(0x00000000)
                setStroke(dp(3), COL_ACCENT)
            }
            layoutParams = FrameLayout.LayoutParams(dp(240), dp(240), Gravity.CENTER)
        }
        root.addView(reticle)

        // Bottom Controls Bar
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(16), dp(14), dp(16), dp(20))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        }
        hintTextView = TextView(this).apply {
            text = AppLang.tr(
                "เล็งกล้องไปที่ QR Code (ECHO1.) หรือเลือกรูปภาพ",
                "Point camera at QR Code (ECHO1.) or pick an image",
            )
            textSize = 13f
            setTextColor(COL_SUBTEXT)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        }
        val pickImageBtn = Button(this).apply {
            text = AppLang.tr("🖼️ เลือกรูป QR", "🖼️ Pick QR Image")
            isAllCaps = false
            textSize = 15f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = pillDrawable(COL_ACCENT, COL_ACCENT)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                pickQrImageLauncher.launch("image/*")
            }
        }
        bottomBar.addView(hintTextView)
        bottomBar.addView(pickImageBtn)
        root.addView(bottomBar)

        setContentView(root)
        ViewCompat.requestApplyInsets(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCameraPreview()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCameraPreview() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = try {
                future.get()
            } catch (_: Exception) {
                hintTextView.text = AppLang.tr(
                    "ไม่สามารถเปิดกล้องได้ — กด 'เลือกรูป QR' ด้านล่างแทนได้",
                    "Unable to open camera — tap 'Pick QR Image' below instead",
                )
                return@addListener
            }

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                    )
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(resolutionSelector)
                .build()

            analysis.setAnalyzer(executor) { imageProxy ->
                try {
                    if (!finished.get()) {
                        val match = decodeQrFromImage(imageProxy)?.trim()
                        if (!match.isNullOrEmpty()) {
                            if (match.startsWith(TALK1_PREFIX)) {
                                deliverQrResult(match)
                            } else {
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastInvalidQrToastMs > 2500L) {
                                    lastInvalidQrToastMs = now
                                    runOnUiThread {
                                        Toast.makeText(
                                            this,
                                            AppLang.tr("พบ QR แต่ไม่ใช่โค้ด ECHO1.", "QR found, but not an ECHO1. code"),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    imageProxy.close()
                }
            }

            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (_: Exception) {
                hintTextView.text = AppLang.tr(
                    "ไม่พบกล้องหลัง — กด 'เลือกรูป QR' ด้านล่างแทนได้",
                    "Rear camera unavailable — tap 'Pick QR Image' below instead",
                )
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun deliverQrResult(qrText: String) {
        if (finished.compareAndSet(false, true)) {
            runOnUiThread {
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_QR_TEXT, qrText))
                finish()
            }
        }
    }

    private fun decodeQrFromImage(imageProxy: ImageProxy): String? {
        if (imageProxy.planes.isEmpty()) return null
        val width = imageProxy.width
        val height = imageProxy.height
        if (width <= 0 || height <= 0) return null

        val yBytes = extractYPlane(imageProxy.planes[0], width, height)
        val source = PlanarYUVLuminanceSource(yBytes, width, height, 0, 0, width, height, false)
        return decodeWithReaders(source, qrReader, multiReader)
            ?: decodeWithReaders(source.invert(), qrReader, multiReader)
    }

    private fun extractYPlane(plane: ImageProxy.PlaneProxy, width: Int, height: Int): ByteArray {
        val buf = plane.buffer
        buf.rewind()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val out = ByteArray(width * height)

        if (pixelStride == 1 && rowStride == width) {
            buf.get(out, 0, minOf(out.size, buf.remaining()))
            return out
        }

        if (pixelStride == 1) {
            for (y in 0 until height) {
                val rowStart = y * rowStride
                if (rowStart >= buf.limit()) break
                buf.position(rowStart)
                val toCopy = minOf(width, buf.remaining())
                buf.get(out, y * width, toCopy)
            }
            return out
        }

        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * rowStride + x * pixelStride
                if (idx < buf.limit()) {
                    out[y * width + x] = buf.get(idx)
                }
            }
        }
        return out
    }

    private fun pillDrawable(fill: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        PrivacyPrefs.applyScreenSecurity(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }
}
