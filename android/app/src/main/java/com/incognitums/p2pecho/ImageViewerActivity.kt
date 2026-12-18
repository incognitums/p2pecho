package com.incognitums.p2pecho

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.ExifInterface
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.hypot

class ImageViewerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_PATH = "image_path"
        const val EXTRA_IMAGE_NAME = "image_name"
        const val EXTRA_ANNOTATED_PATH = "annotated_path"

        private const val MAX_VIEWER_DIM_PX = 2048
        private const val MIN_ZOOM = 1.0f
        private const val DOUBLE_TAP_ZOOM = 2.5f
        private const val MAX_ZOOM = 5.0f

        // Dark-Navy palette matching MainActivity & ScanQrActivity
        private const val COL_BG = 0xFF0B0F1A.toInt()
        private const val COL_SURFACE = 0xFF0F172A.toInt()
        private const val COL_SURFACE_ALT = 0xFF162036.toInt()
        private const val COL_BORDER = 0xFF24324D.toInt()
        private const val COL_ACCENT = 0xFF38BDF8.toInt()
        private const val COL_EMERALD = 0xFF10B981.toInt()
        private const val COL_DANGER = 0xFFEF4444.toInt()
        private const val COL_YELLOW = 0xFFFACC15.toInt()
        private const val COL_TEXT = 0xFFF1F5F9.toInt()
        private const val COL_SUBTEXT = 0xFF94A3B8.toInt()

        private fun annotateColorOptions(): List<Pair<Int, String>> = listOf(
            COL_DANGER to AppLang.tr("แดง", "Red"),
            COL_YELLOW to AppLang.tr("เหลือง", "Yellow"),
            COL_EMERALD to AppLang.tr("เขียว", "Green"),
            COL_ACCENT to AppLang.tr("ฟ้า", "Blue"),
            Color.WHITE to AppLang.tr("ขาว", "White"),
        )

        fun createIntent(
            context: Context,
            imagePath: String,
            imageName: String,
        ): Intent = Intent(context, ImageViewerActivity::class.java).apply {
            putExtra(EXTRA_IMAGE_PATH, imagePath)
            putExtra(EXTRA_IMAGE_NAME, imageName)
        }
    }

    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var imageFile: File
    private var displayImageName: String = "image.jpg"

    private lateinit var modeToggleBtn: Button
    private lateinit var titleTextView: TextView
    private lateinit var zoomAnnotateView: ZoomAnnotateImageView
    private lateinit var loadingSpinner: ProgressBar
    private lateinit var viewModeBottomBar: LinearLayout
    private lateinit var annotateModeBottomBar: LinearLayout
    private lateinit var undoBtn: Button
    private lateinit var clearBtn: Button
    private lateinit var sendAnnotatedBtn: Button
    private lateinit var saveGalleryBtn: Button
    private lateinit var shareImageBtn: Button

    private val colorSwatchViews = mutableListOf<Pair<Int, View>>()
    private var selectedColor: Int = COL_DANGER
    private var isAnnotateMode: Boolean = false
    private var isExporting: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLang.init(applicationContext)
        PrivacyPrefs.applyScreenSecurity(this)

        val rawPath = intent?.getStringExtra(EXTRA_IMAGE_PATH)?.trim().orEmpty()
        if (rawPath.isEmpty()) {
            toast(AppLang.tr("ไม่พบเส้นทางไฟล์รูปภาพ", "Image file path not found"))
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        imageFile = File(rawPath)
        if (!imageFile.exists() || !imageFile.isFile) {
            toast(AppLang.tr("ไม่พบไฟล์รูปภาพในเครื่อง", "Image file not found on device"))
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        displayImageName = intent?.getStringExtra(EXTRA_IMAGE_NAME)
            ?.takeIf { it.isNotBlank() }
            ?: imageFile.name

        buildViewerUi()
        setupBackNavigation()
        loadBitmapAsync()
    }

    override fun onResume() {
        super.onResume()
        PrivacyPrefs.applyScreenSecurity(this)
    }

    override fun onDestroy() {
        if (::zoomAnnotateView.isInitialized) {
            zoomAnnotateView.releaseBitmap()
        }
        ioExecutor.shutdown()
        super.onDestroy()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleCloseRequested()
            }
        })
    }

    private fun handleCloseRequested() {
        if (isExporting) return
        if (::zoomAnnotateView.isInitialized && zoomAnnotateView.hasStrokes()) {
            AlertDialog.Builder(this)
                .setTitle(AppLang.tr("ยกเลิกการขีดเขียน?", "Discard annotations?"))
                .setMessage(
                    AppLang.tr(
                        "คุณมีเส้นที่วาดไว้บนรูปภาพ ต้องการละทิ้งและปิดหน้าต่างนี้หรือไม่?",
                        "You have drawings on this image. Discard them and close?",
                    )
                )
                .setPositiveButton(AppLang.tr("ละทิ้งและปิด", "Discard & Close")) { _, _ ->
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                }
                .setNegativeButton(AppLang.tr("วาดต่อ", "Keep Editing"), null)
                .show()
        } else {
            setResult(Activity.RESULT_CANCELED)
            finish()
        }
    }

    private fun buildViewerUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_BG)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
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

        // Top Bar: [← ปิด] [ชื่อไฟล์] [✏️ ขีดเขียน]
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val closeBtn = makeActionButton(AppLang.tr("← ปิด", "← Close"), COL_SURFACE_ALT, COL_TEXT).apply {
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(38),
            )
            setOnClickListener { handleCloseRequested() }
        }

        titleTextView = TextView(this).apply {
            text = displayImageName
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply {
                    leftMargin = dp(10)
                    rightMargin = dp(10)
                }
        }

        modeToggleBtn = makeActionButton(AppLang.tr("✏️ ขีดเขียน", "✏️ Annotate"), COL_SURFACE_ALT, COL_ACCENT).apply {
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(38),
            )
            setOnClickListener { setAnnotateMode(!isAnnotateMode) }
        }

        topBar.addView(closeBtn)
        topBar.addView(titleTextView)
        topBar.addView(modeToggleBtn)
        root.addView(topBar)

        root.addView(makeDivider())

        // Center Canvas Host
        val canvasHost = FrameLayout(this).apply {
            setBackgroundColor(COL_BG)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        zoomAnnotateView = ZoomAnnotateImageView(this).apply {
            setStrokeColor(selectedColor)
            onStrokesChangedListener = { hasStrokes ->
                updateAnnotateActionStates(hasStrokes)
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        canvasHost.addView(zoomAnnotateView)

        loadingSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            layoutParams = FrameLayout.LayoutParams(
                dp(44),
                dp(44),
                Gravity.CENTER,
            )
        }
        canvasHost.addView(loadingSpinner)

        root.addView(canvasHost)
        root.addView(makeDivider())

        // Bottom Bar Host (View Mode vs Annotate Mode)
        val bottomHost = FrameLayout(this).apply {
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(12), dp(10), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        // 1) View Mode Bottom Bar: [✏️ วาดส่ง] [💾 บันทึก] [📤 แชร์]
        viewModeBottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val annotateReplyBtn = makeActionButton(AppLang.tr("✏️ วาดส่ง", "✏️ Annotate"), COL_ACCENT, COL_BG).apply {
            textSize = 12.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
                .apply { rightMargin = dp(8) }
            setOnClickListener { setAnnotateMode(true) }
        }

        saveGalleryBtn = makeActionButton(AppLang.tr("💾 บันทึก", "💾 Save"), COL_SURFACE_ALT, COL_TEXT).apply {
            textSize = 12.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
                .apply { rightMargin = dp(8) }
            setOnClickListener { saveImageToGallery() }
        }

        shareImageBtn = makeActionButton(AppLang.tr("📤 แชร์", "📤 Share"), COL_SURFACE_ALT, COL_TEXT).apply {
            textSize = 12.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
            setOnClickListener { shareCurrentImage() }
        }

        viewModeBottomBar.addView(annotateReplyBtn)
        viewModeBottomBar.addView(saveGalleryBtn)
        viewModeBottomBar.addView(shareImageBtn)
        bottomHost.addView(viewModeBottomBar)

        // 2) Annotate Mode Bottom Bar:
        //    Row 1: [5 Color Swatches] + [↩ ย้อนกลับ] + [ล้าง]
        //    Row 2: Prominent [📤 ส่งกลับในแชท]
        annotateModeBottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val toolsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

        val paletteRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        colorSwatchViews.clear()
        for ((colorInt, colorName) in annotateColorOptions()) {
            val swatch = View(this).apply {
                contentDescription = AppLang.tr("สี$colorName", "$colorName color")
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply {
                    rightMargin = dp(8)
                }
                setOnClickListener {
                    selectAnnotateColor(colorInt)
                }
            }
            colorSwatchViews.add(colorInt to swatch)
            paletteRow.addView(swatch)
        }
        refreshColorSwatchesUi()

        undoBtn = makeActionButton(AppLang.tr("↩ ย้อนกลับ", "↩ Undo"), COL_SURFACE_ALT, COL_TEXT).apply {
            textSize = 12f
            isEnabled = false
            alpha = 0.45f
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) }
            setOnClickListener {
                zoomAnnotateView.undoLastStroke()
            }
        }

        clearBtn = makeActionButton(AppLang.tr("ล้าง", "Clear"), COL_SURFACE_ALT, COL_DANGER).apply {
            textSize = 12f
            isEnabled = false
            alpha = 0.45f
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                zoomAnnotateView.clearAllStrokes()
            }
        }

        toolsRow.addView(paletteRow)
        toolsRow.addView(undoBtn)
        toolsRow.addView(clearBtn)
        annotateModeBottomBar.addView(toolsRow)

        sendAnnotatedBtn = Button(this).apply {
            text = AppLang.tr("📤 ส่งกลับในแชท", "📤 Send in Chat")
            isAllCaps = false
            textSize = 15f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = pillDrawable(COL_EMERALD, COL_EMERALD)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { exportAndReturnAnnotatedImage() }
        }
        annotateModeBottomBar.addView(sendAnnotatedBtn)

        bottomHost.addView(annotateModeBottomBar)
        root.addView(bottomHost)

        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        setAnnotateMode(false)
    }

    private fun setAnnotateMode(enabled: Boolean) {
        isAnnotateMode = enabled
        zoomAnnotateView.isAnnotateMode = enabled
        if (enabled) {
            modeToggleBtn.text = AppLang.tr("👁️ ดูภาพ", "👁️ View")
            modeToggleBtn.background = pillDrawable(COL_ACCENT, COL_ACCENT)
            modeToggleBtn.setTextColor(COL_BG)
            viewModeBottomBar.visibility = View.GONE
            annotateModeBottomBar.visibility = View.VISIBLE
        } else {
            modeToggleBtn.text = AppLang.tr("✏️ ขีดเขียน", "✏️ Annotate")
            modeToggleBtn.background = pillDrawable(COL_SURFACE_ALT, COL_ACCENT)
            modeToggleBtn.setTextColor(COL_ACCENT)
            annotateModeBottomBar.visibility = View.GONE
            viewModeBottomBar.visibility = View.VISIBLE
        }
    }

    private fun selectAnnotateColor(color: Int) {
        selectedColor = color
        zoomAnnotateView.setStrokeColor(color)
        refreshColorSwatchesUi()
    }

    private fun refreshColorSwatchesUi() {
        for ((colorInt, view) in colorSwatchViews) {
            val selected = colorInt == selectedColor
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorInt)
                if (selected) {
                    setStroke(dp(3), COL_ACCENT)
                } else {
                    setStroke(dp(1), COL_BORDER)
                }
            }
            view.scaleX = if (selected) 1.15f else 1.0f
            view.scaleY = if (selected) 1.15f else 1.0f
        }
    }

    private fun updateAnnotateActionStates(hasStrokes: Boolean) {
        undoBtn.isEnabled = hasStrokes
        undoBtn.alpha = if (hasStrokes) 1.0f else 0.45f
        clearBtn.isEnabled = hasStrokes
        clearBtn.alpha = if (hasStrokes) 1.0f else 0.45f
    }

    // -------------------------------------------------------------------------
    // Memory-Safe Bitmap Loader (<= 2048px longest side + EXIF Orientation)
    // -------------------------------------------------------------------------
    private fun loadBitmapAsync() {
        loadingSpinner.visibility = View.VISIBLE
        ioExecutor.execute {
            val bitmap = decodeSafeViewerBitmap(imageFile, MAX_VIEWER_DIM_PX)
            runOnUiThread {
                if (isDestroyed) {
                    bitmap?.recycle()
                    return@runOnUiThread
                }
                loadingSpinner.visibility = View.GONE
                if (bitmap == null) {
                    toast(AppLang.tr("ไม่สามารถเปิดรูปภาพนี้ได้", "Unable to open this image"))
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                    return@runOnUiThread
                }
                zoomAnnotateView.setImageBitmap(bitmap)
            }
        }
    }

    private fun decodeSafeViewerBitmap(file: File, maxDimPx: Int): Bitmap? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            val rawW = boundsOpts.outWidth
            val rawH = boundsOpts.outHeight
            if (rawW <= 0 || rawH <= 0) return null

            var inSampleSize = 1
            val maxSide = maxOf(rawW, rawH)
            while (maxSide / inSampleSize > maxDimPx) {
                inSampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
            applyExifOrientation(file, decoded)
        } catch (_: OutOfMemoryError) {
            System.gc()
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun applyExifOrientation(file: File, source: Bitmap): Bitmap {
        return try {
            val exif = ExifInterface(file.absolutePath)
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                    matrix.setRotate(180f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.setRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.setRotate(-90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
                else -> return source
            }
            val transformed = Bitmap.createBitmap(
                source,
                0,
                0,
                source.width,
                source.height,
                matrix,
                true,
            )
            if (transformed !== source) {
                source.recycle()
            }
            transformed
        } catch (_: Exception) {
            source
        }
    }

    // -------------------------------------------------------------------------
    // Export Annotated JPEG to cacheDir & Return RESULT_OK
    // -------------------------------------------------------------------------
    private fun exportAndReturnAnnotatedImage() {
        if (isExporting) return
        val rendered = zoomAnnotateView.renderAnnotatedBitmap()
        if (rendered == null) {
            toast(AppLang.tr("รูปภาพยังไม่พร้อมสำหรับส่ง", "Image is not ready to send"))
            return
        }

        isExporting = true
        sendAnnotatedBtn.isEnabled = false
        sendAnnotatedBtn.text = AppLang.tr("กำลังเตรียมรูปภาพ...", "Preparing image...")

        ioExecutor.execute {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(cacheDir, "annotated_$stamp.jpg")
            var saveError: String? = null
            try {
                FileOutputStream(outFile).use { fos ->
                    val ok = rendered.compress(Bitmap.CompressFormat.JPEG, 90, fos)
                    fos.flush()
                    if (!ok) {
                        saveError = AppLang.tr("บีบอัดไฟล์ JPEG ไม่สำเร็จ", "Failed to compress JPEG file")
                    }
                }
            } catch (e: Exception) {
                saveError = e.message ?: AppLang.tr("บันทึกไฟล์ชั่วคราวไม่สำเร็จ", "Failed to save temporary file")
            } finally {
                if (!rendered.isRecycled) {
                    rendered.recycle()
                }
            }

            runOnUiThread {
                isExporting = false
                sendAnnotatedBtn.isEnabled = true
                sendAnnotatedBtn.text = AppLang.tr("📤 ส่งกลับในแชท", "📤 Send in Chat")

                if (saveError != null || !outFile.exists() || outFile.length() <= 0L) {
                    outFile.delete()
                    val fallbackErr = AppLang.tr("ไฟล์ว่าง", "empty file")
                    toast(
                        AppLang.tr(
                            "เตรียมรูปภาพไม่สำเร็จ: ${saveError ?: fallbackErr}",
                            "Failed to prepare image: ${saveError ?: fallbackErr}",
                        )
                    )
                    return@runOnUiThread
                }

                val resultIntent = Intent().putExtra(EXTRA_ANNOTATED_PATH, outFile.absolutePath)
                setResult(Activity.RESULT_OK, resultIntent)
                finish()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Save to Gallery (Pictures/p2pecho via MediaStore on API 29+)
    // -------------------------------------------------------------------------
    private fun saveImageToGallery() {
        if (isExporting) return
        val hasAnnotations = zoomAnnotateView.hasStrokes()
        val annotatedSnapshot = if (hasAnnotations) zoomAnnotateView.renderAnnotatedBitmap() else null
        if (hasAnnotations && annotatedSnapshot == null) {
            toast(AppLang.tr("ไม่สามารถเตรียมรูปภาพสำหรับบันทึกได้", "Unable to prepare image for saving"))
            return
        }

        saveGalleryBtn.isEnabled = false
        toast(AppLang.tr("กำลังบันทึกรูปภาพลงแกลเลอรี...", "Saving image to gallery..."))

        ioExecutor.execute {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val sanitizedBase = displayImageName
                .replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_")
                .trim()
            val targetName = if (annotatedSnapshot != null) {
                "p2pecho_$stamp.jpg"
            } else if (sanitizedBase.isNotEmpty()) {
                sanitizedBase
            } else {
                "p2pecho_$stamp.jpg"
            }
            val ext = targetName.substringAfterLast('.', "jpg").lowercase(Locale.US)
            val mimeType = if (annotatedSnapshot != null) {
                "image/jpeg"
            } else {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "image/jpeg"
            }

            var errorMsg: String? = null
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, targetName)
                        put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                        put(
                            MediaStore.Images.Media.RELATIVE_PATH,
                            "${Environment.DIRECTORY_PICTURES}/p2pecho",
                        )
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val collection =
                        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    val itemUri = contentResolver.insert(collection, values)
                        ?: throw IllegalStateException(
                            AppLang.tr("ไม่สามารถสร้างไฟล์ใน MediaStore ได้", "Unable to create file in MediaStore")
                        )
                    try {
                        contentResolver.openOutputStream(itemUri)?.use { out ->
                            writeImagePayloadToStream(out, annotatedSnapshot)
                        } ?: throw IllegalStateException(
                            AppLang.tr("ไม่สามารถเปิดสตรีมบันทึกไฟล์ได้", "Unable to open output stream")
                        )

                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        contentResolver.update(itemUri, values, null, null)
                    } catch (e: Exception) {
                        contentResolver.delete(itemUri, null, null)
                        throw e
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val publicDir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                        "p2pecho",
                    )
                    val targetDir = if (publicDir.exists() || publicDir.mkdirs()) {
                        publicDir
                    } else {
                        File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "p2pecho")
                            .apply { mkdirs() }
                    }
                    val destFile = File(targetDir, targetName)
                    FileOutputStream(destFile).use { out ->
                        writeImagePayloadToStream(out, annotatedSnapshot)
                    }
                    MediaScannerConnection.scanFile(
                        applicationContext,
                        arrayOf(destFile.absolutePath),
                        arrayOf(mimeType),
                        null,
                    )
                }
            } catch (e: Exception) {
                errorMsg = e.message ?: AppLang.tr("เกิดข้อผิดพลาดในการบันทึก", "Error while saving")
            } finally {
                if (annotatedSnapshot != null && !annotatedSnapshot.isRecycled) {
                    annotatedSnapshot.recycle()
                }
            }

            runOnUiThread {
                saveGalleryBtn.isEnabled = true
                if (errorMsg == null) {
                    toast(AppLang.tr("บันทึกรูปภาพลง Pictures/p2pecho แล้ว", "Saved image to Pictures/p2pecho"))
                } else {
                    toast(
                        AppLang.tr(
                            "บันทึกรูปภาพไม่สำเร็จ: $errorMsg",
                            "Failed to save image: $errorMsg",
                        )
                    )
                }
            }
        }
    }

    private fun writeImagePayloadToStream(out: OutputStream, annotatedBitmap: Bitmap?) {
        if (annotatedBitmap != null) {
            val ok = annotatedBitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            out.flush()
            if (!ok) {
                throw IllegalStateException(AppLang.tr("บีบอัด JPEG ไม่สำเร็จ", "Failed to compress JPEG"))
            }
        } else {
            FileInputStream(imageFile).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                }
                out.flush()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Share Image via FileProvider
    // -------------------------------------------------------------------------
    private fun shareCurrentImage() {
        if (isExporting) return
        val hasAnnotations = zoomAnnotateView.hasStrokes()
        if (!hasAnnotations) {
            val ext = displayImageName.substringAfterLast('.', "jpg").lowercase(Locale.US)
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "image/*"
            val shareFile = ensureFileProviderReachableFile(imageFile, displayImageName)
            if (shareFile == null) {
                toast(AppLang.tr("ไม่สามารถเตรียมไฟล์สำหรับแชร์ได้", "Unable to prepare file for sharing"))
                return
            }
            launchShareChooser(shareFile, displayImageName, mimeType)
            return
        }

        val annotatedSnapshot = zoomAnnotateView.renderAnnotatedBitmap() ?: run {
            toast(AppLang.tr("ไม่สามารถเตรียมรูปภาพสำหรับแชร์ได้", "Unable to prepare image for sharing"))
            return
        }
        shareImageBtn.isEnabled = false
        ioExecutor.execute {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outName = "annotated_$stamp.jpg"
            val outFile = File(cacheDir, outName)
            val ok = try {
                FileOutputStream(outFile).use { fos ->
                    val compressed = annotatedSnapshot.compress(Bitmap.CompressFormat.JPEG, 90, fos)
                    fos.flush()
                    compressed
                }
            } catch (_: Exception) {
                false
            } finally {
                if (!annotatedSnapshot.isRecycled) {
                    annotatedSnapshot.recycle()
                }
            }

            runOnUiThread {
                shareImageBtn.isEnabled = true
                if (!ok || !outFile.exists()) {
                    outFile.delete()
                    toast(AppLang.tr("เตรียมไฟล์แชร์ไม่สำเร็จ", "Failed to prepare share file"))
                    return@runOnUiThread
                }
                launchShareChooser(outFile, outName, "image/jpeg")
            }
        }
    }

    private fun ensureFileProviderReachableFile(source: File, preferredName: String): File? {
        return try {
            FileProvider.getUriForFile(this, "${packageName}.fileprovider", source)
            source
        } catch (_: IllegalArgumentException) {
            try {
                val safeName = preferredName
                    .replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_")
                    .ifBlank { "shared_image.jpg" }
                val cachedCopy = File(cacheDir, "share_$safeName")
                FileInputStream(source).use { input ->
                    FileOutputStream(cachedCopy).use { output ->
                        input.copyTo(output)
                        output.flush()
                    }
                }
                cachedCopy
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun launchShareChooser(file: File, subjectName: String, mimeType: String) {
        try {
            val uri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                file,
            )
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, subjectName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(
                Intent.createChooser(
                    sendIntent,
                    AppLang.tr("แชร์รูปภาพ $subjectName", "Share image $subjectName"),
                )
            )
        } catch (e: Exception) {
            toast(AppLang.tr("ไม่สามารถแชร์รูปภาพได้: ${e.message}", "Unable to share image: ${e.message}"))
        }
    }

    // -------------------------------------------------------------------------
    // UI Helpers
    // -------------------------------------------------------------------------
    private fun makeActionButton(label: String, bgColor: Int, fgColor: Int): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(fgColor)
            background = pillDrawable(bgColor, COL_BORDER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
        }

    private fun makeDivider(): View = View(this).apply {
        setBackgroundColor(COL_BORDER)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            1,
        )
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

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // =========================================================================
    // Custom View: Pinch-to-Zoom (1.0x..5.0x), Double-Tap (1.0x <-> 2.5x),
    // Pan & Image-Space Coordinate Freehand Annotation
    // =========================================================================
    private class ZoomAnnotateImageView(context: Context) : View(context) {

        private data class ImageStroke(
            val points: MutableList<PointF>,
            val color: Int,
            val strokeWidthImagePx: Float,
        )

        var isAnnotateMode: Boolean = false
        var onStrokesChangedListener: ((Boolean) -> Unit)? = null

        private var bitmap: Bitmap? = null
        private val baseMatrix = Matrix()
        private val userMatrix = Matrix()
        private val drawMatrix = Matrix()
        private val inverseMatrix = Matrix()
        private val matrixValues = FloatArray(9)
        private val imageBoundsRect = RectF()
        private val touchCoords = FloatArray(2)

        private var currentZoom: Float = MIN_ZOOM
        private var currentStrokeColor: Int = COL_DANGER

        private val strokes = mutableListOf<ImageStroke>()
        private var activeStroke: ImageStroke? = null
        private var isMultiTouchGesture: Boolean = false

        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val reusablePath = Path()

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val bmp = bitmap ?: return false
                    if (bmp.isRecycled) return false

                    val factor = detector.scaleFactor
                    if (factor.isNaN() || factor <= 0f) return false

                    val targetZoom = (currentZoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                    val appliedFactor = targetZoom / currentZoom
                    if (appliedFactor != 1.0f) {
                        userMatrix.postScale(
                            appliedFactor,
                            appliedFactor,
                            detector.focusX,
                            detector.focusY,
                        )
                        currentZoom = targetZoom
                        clampTranslationAndUpdateDrawMatrix()
                        invalidate()
                    }
                    return true
                }
            },
        )

        private val gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (isAnnotateMode) return false
                    val bmp = bitmap ?: return false
                    if (bmp.isRecycled) return false

                    if (currentZoom > MIN_ZOOM + 0.05f) {
                        userMatrix.reset()
                        currentZoom = MIN_ZOOM
                    } else {
                        userMatrix.reset()
                        userMatrix.postScale(DOUBLE_TAP_ZOOM, DOUBLE_TAP_ZOOM, e.x, e.y)
                        currentZoom = DOUBLE_TAP_ZOOM
                    }
                    clampTranslationAndUpdateDrawMatrix()
                    invalidate()
                    return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float,
                ): Boolean {
                    if (isAnnotateMode) return false
                    if (scaleDetector.isInProgress || isMultiTouchGesture) return false
                    if (currentZoom <= MIN_ZOOM + 0.001f) return false

                    userMatrix.postTranslate(-distanceX, -distanceY)
                    clampTranslationAndUpdateDrawMatrix()
                    invalidate()
                    return true
                }
            },
        )

        fun setImageBitmap(bmp: Bitmap) {
            val prev = bitmap
            bitmap = bmp
            if (prev != null && prev !== bmp && !prev.isRecycled) {
                prev.recycle()
            }
            strokes.clear()
            activeStroke = null
            userMatrix.reset()
            currentZoom = MIN_ZOOM
            recomputeBaseMatrix()
            notifyStrokesChanged()
            invalidate()
        }

        fun releaseBitmap() {
            val prev = bitmap
            bitmap = null
            if (prev != null && !prev.isRecycled) {
                prev.recycle()
            }
        }

        fun setStrokeColor(color: Int) {
            currentStrokeColor = color
        }

        fun hasStrokes(): Boolean = strokes.isNotEmpty()

        fun undoLastStroke() {
            if (strokes.isNotEmpty()) {
                strokes.removeAt(strokes.lastIndex)
                notifyStrokesChanged()
                invalidate()
            }
        }

        fun clearAllStrokes() {
            if (strokes.isNotEmpty() || activeStroke != null) {
                strokes.clear()
                activeStroke = null
                notifyStrokesChanged()
                invalidate()
            }
        }

        /**
         * Renders a full-resolution mutable copy of the loaded bitmap with all
         * image-space annotation strokes drawn onto it.
         */
        fun renderAnnotatedBitmap(): Bitmap? {
            val bmp = bitmap ?: return null
            if (bmp.isRecycled) return null
            val out = try {
                bmp.copy(Bitmap.Config.ARGB_8888, true)
            } catch (_: OutOfMemoryError) {
                return null
            } ?: return null

            val exportCanvas = Canvas(out)
            for (stroke in strokes) {
                drawStrokeOnCanvas(exportCanvas, stroke)
            }
            activeStroke?.let { drawStrokeOnCanvas(exportCanvas, it) }
            return out
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            recomputeBaseMatrix()
        }

        private fun recomputeBaseMatrix() {
            val bmp = bitmap ?: return
            if (bmp.isRecycled || width <= 0 || height <= 0) return

            val bmpW = bmp.width.toFloat()
            val bmpH = bmp.height.toFloat()
            val fitScale = minOf(width.toFloat() / bmpW, height.toFloat() / bmpH)
            val dx = (width - bmpW * fitScale) * 0.5f
            val dy = (height - bmpH * fitScale) * 0.5f

            baseMatrix.reset()
            baseMatrix.postScale(fitScale, fitScale)
            baseMatrix.postTranslate(dx, dy)

            clampTranslationAndUpdateDrawMatrix()
        }

        private fun clampTranslationAndUpdateDrawMatrix() {
            val bmp = bitmap ?: return
            if (bmp.isRecycled || width <= 0 || height <= 0) return

            drawMatrix.set(baseMatrix)
            drawMatrix.postConcat(userMatrix)

            imageBoundsRect.set(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
            drawMatrix.mapRect(imageBoundsRect)

            val viewW = width.toFloat()
            val viewH = height.toFloat()

            val adjustX = when {
                imageBoundsRect.width() <= viewW ->
                    (viewW - imageBoundsRect.width()) * 0.5f - imageBoundsRect.left
                imageBoundsRect.left > 0f ->
                    -imageBoundsRect.left
                imageBoundsRect.right < viewW ->
                    viewW - imageBoundsRect.right
                else -> 0f
            }

            val adjustY = when {
                imageBoundsRect.height() <= viewH ->
                    (viewH - imageBoundsRect.height()) * 0.5f - imageBoundsRect.top
                imageBoundsRect.top > 0f ->
                    -imageBoundsRect.top
                imageBoundsRect.bottom < viewH ->
                    viewH - imageBoundsRect.bottom
                else -> 0f
            }

            if (adjustX != 0f || adjustY != 0f) {
                userMatrix.postTranslate(adjustX, adjustY)
                drawMatrix.set(baseMatrix)
                drawMatrix.postConcat(userMatrix)
            }

            userMatrix.getValues(matrixValues)
            currentZoom = matrixValues[Matrix.MSCALE_X].coerceIn(MIN_ZOOM, MAX_ZOOM)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val bmp = bitmap ?: return false
            if (bmp.isRecycled) return false

            if (event.pointerCount > 1) {
                isMultiTouchGesture = true
                // Cancel accidental 1-finger stroke start when a 2nd finger touches down to pinch
                val current = activeStroke
                if (current != null && current.points.size <= 2) {
                    activeStroke = null
                    invalidate()
                }
            }

            scaleDetector.onTouchEvent(event)

            if (!isAnnotateMode) {
                gestureDetector.onTouchEvent(event)
                if (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL
                ) {
                    isMultiTouchGesture = false
                }
                return true
            }

            // Annotate Mode: single-finger freehand drawing in image-space coordinates
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isMultiTouchGesture = false
                    val pt = mapViewPointToImage(event.x, event.y, bmp) ?: return true
                    val strokeWidthImgPx = (maxOf(bmp.width, bmp.height) * 0.008f)
                        .coerceIn(4f, 24f)
                    activeStroke = ImageStroke(
                        points = mutableListOf(pt),
                        color = currentStrokeColor,
                        strokeWidthImagePx = strokeWidthImgPx,
                    )
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isMultiTouchGesture && !scaleDetector.isInProgress && event.pointerCount == 1) {
                        val stroke = activeStroke ?: return true
                        val pt = mapViewPointToImage(event.x, event.y, bmp) ?: return true
                        val last = stroke.points.lastOrNull()
                        if (last == null || hypot(pt.x - last.x, pt.y - last.y) >= 0.5f) {
                            stroke.points.add(pt)
                            invalidate()
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val finished = activeStroke
                    activeStroke = null
                    if (finished != null && finished.points.isNotEmpty() && !isMultiTouchGesture) {
                        strokes.add(finished)
                        notifyStrokesChanged()
                    }
                    isMultiTouchGesture = false
                    invalidate()
                }
            }
            return true
        }

        private fun mapViewPointToImage(viewX: Float, viewY: Float, bmp: Bitmap): PointF? {
            if (!drawMatrix.invert(inverseMatrix)) return null
            touchCoords[0] = viewX
            touchCoords[1] = viewY
            inverseMatrix.mapPoints(touchCoords)
            val ix = touchCoords[0].coerceIn(0f, bmp.width.toFloat())
            val iy = touchCoords[1].coerceIn(0f, bmp.height.toFloat())
            return PointF(ix, iy)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bmp = bitmap ?: return
            if (bmp.isRecycled) return

            canvas.save()
            canvas.concat(drawMatrix)
            canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)

            for (stroke in strokes) {
                drawStrokeOnCanvas(canvas, stroke)
            }
            activeStroke?.let { drawStrokeOnCanvas(canvas, it) }

            canvas.restore()
        }

        private fun drawStrokeOnCanvas(canvas: Canvas, stroke: ImageStroke) {
            val pts = stroke.points
            if (pts.isEmpty()) return

            if (pts.size == 1) {
                dotPaint.color = stroke.color
                canvas.drawCircle(pts[0].x, pts[0].y, stroke.strokeWidthImagePx * 0.5f, dotPaint)
                return
            }

            strokePaint.color = stroke.color
            strokePaint.strokeWidth = stroke.strokeWidthImagePx

            reusablePath.reset()
            reusablePath.moveTo(pts[0].x, pts[0].y)
            for (i in 1 until pts.size) {
                val prev = pts[i - 1]
                val curr = pts[i]
                val midX = (prev.x + curr.x) * 0.5f
                val midY = (prev.y + curr.y) * 0.5f
                reusablePath.quadTo(prev.x, prev.y, midX, midY)
            }
            val last = pts.last()
            reusablePath.lineTo(last.x, last.y)
            canvas.drawPath(reusablePath, strokePaint)
        }

        private fun notifyStrokesChanged() {
            onStrokesChangedListener?.invoke(strokes.isNotEmpty())
        }
    }
}
