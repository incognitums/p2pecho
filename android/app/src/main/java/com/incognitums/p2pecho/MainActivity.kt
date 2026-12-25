package com.incognitums.p2pecho

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private const val POLL_INTERVAL_MS = 200L
        private const val TIMER_INTERVAL_MS = 1000L
        private const val AUDIO_PROGRESS_INTERVAL_MS = 200L
        private const val MAX_IMAGE_PREVIEW_DIM_PX = 480
        private const val IMAGE_CACHE_BYTES = 8 * 1024 * 1024
        private const val PREFS_NICKNAMES = "p2pecho_contact_nicknames"
        private const val MESSAGE_CHANNEL_ID = "p2pecho_messages"
        const val ACTION_OPEN_CHAT = "com.incognitums.p2pecho.ACTION_OPEN_CHAT"
        const val ACTION_CALLBACK_PEER = "com.incognitums.p2pecho.ACTION_CALLBACK_PEER"
        const val EXTRA_OPEN_CHAT_PEER_FP = "open_chat_peer_fp"
        const val EXTRA_OPEN_CHAT_PEER_NAME = "open_chat_peer_name"
        const val EXTRA_INCOMING_CALL = "incoming_call"
        const val EXTRA_INCOMING_CALLER = "incoming_caller"
        const val EXTRA_INCOMING_FP = "incoming_fp"
        const val EXTRA_AUTO_ACCEPT = "auto_accept_incoming"
        const val ACTION_SHOW_INCOMING = "com.incognitums.p2pecho.ACTION_SHOW_INCOMING"
        const val ACTION_ACCEPT_INCOMING = "com.incognitums.p2pecho.ACTION_ACCEPT_INCOMING"
        const val ACTION_SWITCH_ACCEPT_STANDBY = "com.incognitums.p2pecho.ACTION_SWITCH_ACCEPT_STANDBY"
        const val ACTION_SWITCH_TO_PROFILE = "com.incognitums.p2pecho.ACTION_SWITCH_TO_PROFILE"
        const val EXTRA_TARGET_PROFILE_ID = "extra_target_profile_id"

        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif")
        private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "aac", "ogg", "wav", "opus")

        private val QUICK_EMOJIS = listOf(
            "😊", "😂", "🥰", "😍", "😎",
            "🤔", "😢", "😡", "👍", "👎",
            "🙏", "❤️", "🔥", "🎉", "✨",
            "👌", "✅", "❌", "📞", "💬",
            "📎", "📁", "🎵", "📷", "🔒",
        )

        // Dark-Navy palette
        private const val COL_BG = 0xFF0B0F1A.toInt()
        private const val COL_SURFACE = 0xFF0F172A.toInt()
        private const val COL_SURFACE_ALT = 0xFF162036.toInt()
        private const val COL_BORDER = 0xFF24324D.toInt()
        private const val COL_ACCENT = 0xFF38BDF8.toInt()
        private const val COL_EMERALD = 0xFF10B981.toInt()
        private const val COL_EMERALD_BG = 0xFF0F2922.toInt()
        private const val COL_DANGER = 0xFFEF4444.toInt()
        private const val COL_AMBER = 0xFFF59E0B.toInt()
        private const val COL_TEXT = 0xFFF1F5F9.toInt()
        private const val COL_SUBTEXT = 0xFF94A3B8.toInt()
        private const val COL_MUTED = COL_SUBTEXT

        private val AVATAR_COLORS = intArrayOf(
            0xFF0284C7.toInt(),
            0xFF059669.toInt(),
            0xFF7C3AED.toInt(),
            0xFFD97706.toInt(),
            0xFFDB2777.toInt(),
            0xFF2563EB.toInt(),
        )
    }

    private data class DecodedEcho1Preview(
        val name: String,
        val fingerprintHex: String,
    )

    private data class AudioPlayerRowUi(
        val playButton: Button,
        val timeText: TextView,
        val progressBar: ProgressBar,
        val filePath: String,
    )

    private val worker = Executors.newSingleThreadExecutor()
    private val controlExecutor = Executors.newSingleThreadExecutor()
    private val mediaExecutor = Executors.newFixedThreadPool(2)
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    // L1: In-memory LRU thumbnail cache (8 MiB, max 480px dimension)
    private val imagePreviewCache = object : LruCache<String, Bitmap>(IMAGE_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // L2: Shared MediaPlayer state & duration cache for inline audio playback
    private val audioDurationCache = ConcurrentHashMap<String, Int>()
    private val audioRowBindings = HashMap<String, AudioPlayerRowUi>()
    private var activeAudioPlayer: MediaPlayer? = null
    private var activeAudioKey: String? = null
    private var activeAudioFilePath: String? = null
    private var activeAudioDurationMs: Int = 0
    private var isAudioPlaying: Boolean = false

    // L3: Voice Note Recorder state
    private var activeVoiceRecorder: MediaRecorder? = null
    private var activeVoiceRecordFile: File? = null
    private var isRecordingVoiceNote: Boolean = false
    private var voiceNoteStartedAtElapsedMs: Long = 0L

    // Navigation (3 tabs: 0 = รายชื่อ, 1 = QR ของฉัน, 2 = ตั้งค่า)
    private var activeTab = 0
    private lateinit var tabBtnContacts: Button
    private lateinit var tabBtnMe: Button
    private lateinit var tabBtnSettings: Button
    private lateinit var pageContacts: ScrollView
    private lateinit var pageMe: ScrollView
    private lateinit var pageSettings: ScrollView
    private lateinit var listenStatusBadge: TextView

    // Live Network / Relay Health & Debug Log UI
    private var netTransportLabel: String = AppLang.tr("กำลังตรวจ...", "Checking...")
    private var hasValidatedInternet: Boolean = true
    private var relayConnected: Boolean = false
    private var relayUrlText: String = ""
    private var relayLastError: String = ""
    private var lastLoggedNetSummary: String = ""
    private lateinit var netHealthStatusText: TextView
    private lateinit var debugLogToggleBtn: Button
    private lateinit var debugLogShareBtn: Button
    private lateinit var debugLogClearBtn: Button

    // Tab 0: รายชื่อ
    private lateinit var contactsCountLabel: TextView
    private lateinit var contactsListContainer: LinearLayout
    private var cachedContacts: List<ContactSummary> = emptyList()
    private var expandedContactFp: String? = null

    // Direct 1:1 Chat Overlay (Task J2.4)
    private lateinit var directChatOverlay: LinearLayout
    private lateinit var directChatPeerTitleText: TextView
    private lateinit var directChatSubBadgeText: TextView
    private lateinit var directChatFlushBtn: Button
    private lateinit var directChatSearchToggleBtn: Button
    private lateinit var callFromChatBtn: Button
    private lateinit var directChatMoreBtn: Button
    private lateinit var chatSearchBar: LinearLayout
    private lateinit var chatSearchInput: EditText
    private lateinit var chatSearchCountText: TextView
    private lateinit var directChatBlockedBanner: LinearLayout
    private lateinit var directChatActiveCallBanner: TextView
    private lateinit var directChatScrollView: ScrollView
    private lateinit var directChatMessagesContainer: LinearLayout
    private lateinit var replyPreviewBar: LinearLayout
    private lateinit var replyPreviewText: TextView
    private lateinit var directChatEmojiGrid: LinearLayout
    private lateinit var directChatAttachTray: LinearLayout
    private lateinit var directChatNormalInputRow: LinearLayout
    private lateinit var directChatEmojiToggleBtn: Button
    private lateinit var directChatAttachBtn: Button
    private lateinit var directChatCameraBtn: Button
    private lateinit var directChatGalleryBtn: Button
    private lateinit var directChatExpandToolsBtn: Button
    private lateinit var directChatVoiceBtn: Button
    private lateinit var directChatInput: EditText
    private lateinit var directChatSendBtn: Button
    private lateinit var directChatRecordingBar: LinearLayout
    private lateinit var directChatRecordSendPill: Button
    private lateinit var directChatRecordCancelBtn: Button
    private var activeDirectChatContact: ContactSummary? = null
    private var directChatRecords: MutableList<ChatRecordItem> = mutableListOf()
    private var pendingReplyTarget: Pair<String, String>? = null
    private var chatSearchQuery: String = ""
    private var isChatSearchOpen: Boolean = false
    private var isEmojiPickerOpen: Boolean = false
    private var isAttachTrayOpen: Boolean = false
    private var isComposerToolsExpanded: Boolean = true
    private var pendingCameraPhotoFile: File? = null
    private var pendingOpenChatPeerFp: String? = null
    private var pendingOpenChatPeerName: String? = null
    private var pendingCallbackPeerFp: String? = null
    private var pendingCallbackPeerName: String? = null

    // Active Add-Friend Dialog references (so Camera / Gallery callbacks update it live)
    private var activeAddFriendDialog: AlertDialog? = null
    private var activeDialogEcho1Input: EditText? = null
    private var activeDialogAliasInput: EditText? = null

    // Tab 1: QR ของฉัน & Tab 2: ตั้งค่า
    private lateinit var meNameText: TextView
    private lateinit var meQrImageView: ImageView
    private var keyDetailsExpanded: Boolean = false
    private lateinit var keyDetailsChevronText: TextView
    private lateinit var keyDetailsContainer: LinearLayout
    private lateinit var settingsProfileDataTitle: TextView
    private lateinit var settingsCustomRelayScopeHint: TextView
    private lateinit var advancedChevronText: TextView
    private lateinit var advancedContentContainer: LinearLayout
    private lateinit var meFingerprintText: TextView
    private lateinit var meEndpointText: TextView
    private lateinit var meEcho1CodeText: TextView
    private lateinit var receivedStorageStatsText: TextView
    private lateinit var clearReceivedFilesBtn: Button
    private lateinit var customRelayBtn: Button
    private lateinit var checkUpdateBtn: Button
    private lateinit var updateAvailableBanner: LinearLayout
    private lateinit var updateAvailableBannerTitle: TextView
    private lateinit var updateAvailableBannerDesc: TextView
    private lateinit var autoUpdateSwitch: Switch
    private lateinit var autoUpdateSwitchDesc: TextView
    private lateinit var appVersionInfoText: TextView
    private var isUpdatingAutoUpdateSwitch: Boolean = false
    private val isUpdateCheckInFlight = AtomicBoolean(false)
    private var pendingVerifiedInstallApkPath: String? = null
    private lateinit var renameInput: EditText
    private lateinit var bootStatusText: TextView
    private lateinit var quickLockBadge: TextView
    private lateinit var langSwitchBadge: TextView
    private lateinit var profileSwitchPill: TextView
    private lateinit var standbyWatchPill: TextView
    private lateinit var dualStandbySwitch: Switch
    private lateinit var dualStandbySwitchDesc: TextView
    private var isUpdatingDualStandbySwitch: Boolean = false
    private lateinit var standbyIncomingBanner: LinearLayout
    private lateinit var standbyIncomingBannerText: TextView
    private lateinit var standbyIncomingAcceptBtn: Button
    private lateinit var standbyIncomingRejectBtn: Button
    private var pendingSwitchProfileId: String? = null
    private var pendingSwitchAcceptStandby: Boolean = false
    private lateinit var languageSettingBtn: Button
    private lateinit var appLockSettingBtn: Button
    private lateinit var screenSecuritySettingBtn: Button
    private lateinit var stripImageExifSettingBtn: Button
    private lateinit var exportBackupBtn: Button
    private lateinit var importBackupBtn: Button
    private lateinit var appLockOverlay: LinearLayout
    private var isBiometricPromptShowing: Boolean = false
    private lateinit var backgroundSetupBanner: LinearLayout
    private lateinit var backgroundSetupBannerTitle: TextView
    private lateinit var backgroundSetupBannerDesc: TextView
    private lateinit var missedCallsBanner: LinearLayout
    private lateinit var missedCallsBannerTitle: TextView
    private lateinit var missedCallsBannerDesc: TextView
    private var latestMissedBannerEntry: MissedCallEntry? = null
    private var advancedExpanded = false
    private var currentIdentity: IdentitySummary? = null
    private var detectedMissedBootThisLaunch: Boolean = false
    private var bannerDismissedForSession: Boolean = false
    private var pendingExportBackupPassphrase: CharArray? = null
    private var pendingExportBackupIncludeChats: Boolean = true

    // Full-Screen Call Overlay
    private lateinit var callOverlay: FrameLayout
    private lateinit var incomingOverlayPane: LinearLayout
    private lateinit var incomingAvatarText: TextView
    private lateinit var incomingCallerText: TextView
    private lateinit var incomingFpText: TextView
    private lateinit var incomingRejectBtn: Button
    private lateinit var incomingAcceptBtn: Button
    private var isAcceptingIncomingCall: Boolean = false

    private lateinit var activeCallOverlayPane: LinearLayout
    private lateinit var callWaitingBanner: LinearLayout
    private lateinit var callWaitingTitleText: TextView
    private lateinit var callStatusBadge: TextView
    private lateinit var rekeyButton: Button
    private lateinit var callAvatarText: TextView
    private lateinit var callPeerText: TextView
    private lateinit var callTimerText: TextView
    private lateinit var callEpochSubText: TextView
    private lateinit var muteButton: Button
    private lateinit var muteLabelText: TextView
    private lateinit var speakerButton: Button
    private lateinit var speakerLabelText: TextView
    private lateinit var chatToggleButton: Button
    private lateinit var chatLabelText: TextView
    private lateinit var hangupButton: Button

    private var currentEpoch: Int = 1
    private var currentRoute: String = "IDLE"
    private var currentCodec: String = ""
    private var currentRttMs: Double? = null
    private var pendingIncomingCaller: String? = null
    private var pendingIncomingFingerprint: String? = null
    private var pendingCallWaitingCaller: String? = null
    private var pendingCallWaitingFingerprint: String? = null
    private var pendingAutoAcceptIncoming: Boolean = false
    private var callConnectedAtElapsedMs: Long = 0L
    private var isCallTimerRunning: Boolean = false
    private var openedFromActiveCall: Boolean = false
    private var activeCallPeerFingerprint: String? = null
    private var unreadChatCount: Int = 0
    private var hangupRequested: Boolean = false
    private var activeRingtone: Ringtone? = null
    private var activeVibrator: Vibrator? = null
    private var ringbackTone: ToneGenerator? = null
    private var callWaitingTone: ToneGenerator? = null
    private var isDialingRingback: Boolean = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO]
            ?: hasMicPermission()
        if (!micGranted) {
            toast(
                AppLang.tr(
                    "จำเป็นต้องอนุญาตไมโครโฟนเพื่อใช้สายสนทนา",
                    "Microphone permission is required for voice calls",
                )
            )
        }
    }

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        val apkPath = pendingVerifiedInstallApkPath
        if (apkPath.isNullOrBlank()) return@registerForActivityResult
        val (updatesDir, apkFile) = try {
            File(cacheDir, "updates").canonicalFile to File(apkPath).canonicalFile
        } catch (_: Exception) {
            pendingVerifiedInstallApkPath = null
            return@registerForActivityResult
        }
        if (!apkFile.exists() || apkFile.parentFile != updatesDir) {
            pendingVerifiedInstallApkPath = null
            return@registerForActivityResult
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
            pendingVerifiedInstallApkPath = null
            launchVerifiedApkInstaller(apkFile)
        } else {
            toast(
                AppLang.tr(
                    "กรุณาเปิดสิทธิ์ \"ติดตั้งแอปที่ไม่รู้จัก\" สำหรับ p2pecho เพื่อดำเนินการติดตั้ง",
                    "Please allow \"Install unknown apps\" for p2pecho to continue installation",
                )
            )
        }
    }

    private val scanQrLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val qrText = result.data?.getStringExtra(ScanQrActivity.EXTRA_QR_TEXT)?.trim()
            if (!qrText.isNullOrEmpty()) {
                handleIncomingEcho1CodeFromPicker(qrText)
            }
        }
    }

    private val pickGalleryQrLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        toast(AppLang.tr("กำลังถอดรหัส QR จากรูปภาพ...", "Decoding QR from image..."))
        worker.execute {
            val decoded = ScanQrActivity.decodeQrFromUri(applicationContext, uri)?.trim()
            runOnUiThread {
                when {
                    decoded.isNullOrEmpty() -> {
                        toast(AppLang.tr("ไม่พบ QR Code ในรูปภาพที่เลือก", "No QR Code found in selected image"))
                    }
                    decoded.startsWith(ScanQrActivity.TALK1_PREFIX) -> {
                        handleIncomingEcho1CodeFromPicker(decoded)
                    }
                    else -> {
                        toast(AppLang.tr("QR ในรูปไม่ใช่โค้ด ECHO1. ของ p2pecho", "Selected QR is not a p2pecho ECHO1. code"))
                    }
                }
            }
        }
    }

    private val pickDirectFileLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val targetContact = activeDirectChatContact ?: return@registerForActivityResult
        sendPickedDirectFile(targetContact, uri)
    }

    private val takeDirectPhotoLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { saved: Boolean ->
        val photoFile = pendingCameraPhotoFile
        pendingCameraPhotoFile = null
        if (!saved || photoFile == null || !photoFile.exists() || photoFile.length() <= 0L) {
            photoFile?.delete()
            return@registerForActivityResult
        }
        val targetContact = activeDirectChatContact
        if (targetContact == null) {
            photoFile.delete()
            return@registerForActivityResult
        }
        sendDirectLocalTempFile(
            targetContact,
            photoFile,
            AppLang.tr("ส่งรูปถ่ายแล้ว", "Photo sent"),
        )
    }

    private val cameraPermissionForChatLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted) {
            launchDirectChatCamera()
        } else {
            toast(AppLang.tr("ต้องอนุญาตสิทธิ์กล้องเพื่อถ่ายรูป", "Camera permission is required to take photos"))
        }
    }

    private fun requestCameraAndTakeDirectPhoto() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            launchDirectChatCamera()
        } else {
            cameraPermissionForChatLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchDirectChatCamera() {
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val photoFile = File(cacheDir, "photo_$stamp.jpg")
            pendingCameraPhotoFile?.delete()
            pendingCameraPhotoFile = photoFile
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", photoFile)
            takeDirectPhotoLauncher.launch(uri)
        } catch (e: Exception) {
            pendingCameraPhotoFile?.delete()
            pendingCameraPhotoFile = null
            toast(AppLang.tr("เปิดกล้องไม่สำเร็จ: ${e.message}", "Failed to open camera: ${e.message}"))
        }
    }

    private fun sendDirectLocalTempFile(
        contact: ContactSummary,
        tempFile: File,
        successToast: String,
    ) {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) {
            tempFile.delete()
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            return
        }
        toast(AppLang.tr("กำลังส่งรูปถ่าย...", "Sending photo..."))
        worker.execute {
            val stripEnabled = PrivacyPrefs.isStripImageExifEnabled(applicationContext)
            val cleanSubDir = if (stripEnabled) {
                File(cacheDir, "clean_photo_${System.nanoTime()}").apply { mkdirs() }
            } else {
                null
            }
            var fileToSend = tempFile
            val raw = try {
                if (cleanSubDir != null) {
                    val stripResult = ImagePrivacyHelper.stripMetadataIfRasterImage(tempFile, cleanSubDir)
                    fileToSend = stripResult.file
                }
                NativeTalkBridge.nativeSendDirectFile(handle, contact.name, fileToSend.absolutePath)
            } finally {
                if (fileToSend.absolutePath != tempFile.absolutePath) {
                    fileToSend.delete()
                }
                tempFile.delete()
                cleanSubDir?.deleteRecursively()
            }
            val parsed = NativeTalkBridge.parseObjectEnvelope(raw)
            runOnUiThread {
                when (parsed) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        toast(successToast)
                        if (activeDirectChatContact?.peerFingerprint?.equals(
                                contact.peerFingerprint,
                                ignoreCase = true,
                            ) == true
                        ) {
                            loadDirectChatHistoryAsync(contact)
                        }
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast(AppLang.tr("ส่งรูปไม่สำเร็จ: ${parsed.error}", "Failed to send photo: ${parsed.error}"))
                    }
                }
            }
        }
    }

    private val imageViewerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val annotatedPath = result.data
                ?.getStringExtra(ImageViewerActivity.EXTRA_ANNOTATED_PATH)
                ?.trim()
            if (!annotatedPath.isNullOrEmpty()) {
                sendAnnotatedImageReply(annotatedPath)
            }
        }
    }

    private val exportBackupDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        val passChars = pendingExportBackupPassphrase
        val includeChats = pendingExportBackupIncludeChats
        pendingExportBackupPassphrase = null
        pendingExportBackupIncludeChats = true
        if (uri == null || passChars == null) {
            passChars?.fill('\u0000')
            return@registerForActivityResult
        }
        toast(AppLang.tr("กำลังเข้ารหัสและสร้างไฟล์สำรอง...", "Encrypting and creating backup..."))
        worker.execute {
            val tempFile = File(cacheDir, "export_bak_${System.currentTimeMillis()}.p2pecho-backup")
            try {
                val res = try {
                    TalkEngineManager.exportBackupToFile(
                        tempFile.absolutePath,
                        String(passChars),
                        includeChats,
                    )
                } finally {
                    passChars.fill('\u0000')
                }
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        val outStream = contentResolver.openOutputStream(uri)
                            ?: throw IllegalStateException("Cannot open destination URI")
                        outStream.use { out ->
                            tempFile.inputStream().use { input ->
                                input.copyTo(out)
                            }
                        }
                        val summary = res.data
                        runOnUiThread {
                            if (!isDestroyed) {
                                showBackupSummaryDialog(isRestore = false, summary = summary)
                            }
                        }
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        runOnUiThread {
                            if (!isDestroyed) {
                                toast(
                                    AppLang.tr(
                                        "สำรองข้อมูลไม่สำเร็จ: ${res.error}",
                                        "Backup export failed: ${res.error}",
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isDestroyed) {
                        toast(
                            AppLang.tr(
                                "บันทึกไฟล์สำรองไม่สำเร็จ: ${e.message}",
                                "Failed to write backup file: ${e.message}",
                            )
                        )
                    }
                }
            } finally {
                tempFile.delete()
            }
        }
    }

    private var soundSettingsScope: String = SoundPrefs.GLOBAL_SCOPE
    private var soundCardRefreshFn: (() -> Unit)? = null
    private var isConvertingCallerTune: Boolean = false
    private var convertingCallerTuneScope: String = ""
    private var convertingCallerTunePct: Int = 0
    private var convertingCallerTuneSec: Int = 0
    private var isImportingRingtone: Boolean = false
    private var importingRingtoneScope: String = ""

    private lateinit var pairRequestsSectionLabel: TextView
    private lateinit var pairRequestsContainer: LinearLayout
    private var cachedPairRequests: List<PendingPairRequestItem> = emptyList()
    private var cachedPairRequestStatus: PairRequestStatus = PairRequestStatus.OFF
    private val pairRequestModeRefreshers = mutableListOf<() -> Unit>()
    private val pairRequestCountdownRunnable = object : Runnable {
        override fun run() {
            if (cachedPairRequestStatus.mode == "window") {
                val rem = cachedPairRequestStatus.remainingSecs - 1L
                if (rem <= 0L) {
                    cachedPairRequestStatus = PairRequestStatus.OFF
                    for (fn in pairRequestModeRefreshers) fn()
                    refreshPairRequestStatusAsync()
                } else {
                    cachedPairRequestStatus = cachedPairRequestStatus.copy(remainingSecs = rem)
                    for (fn in pairRequestModeRefreshers) fn()
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }
    }

    private val pickRingtoneFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val scope = soundSettingsScope
        isImportingRingtone = true
        importingRingtoneScope = scope
        soundCardRefreshFn?.invoke()
        toast(AppLang.tr("กำลังนำเข้าเสียงเรียกเข้า...", "Importing ringtone..."))
        worker.execute {
            val res = AudioFileHelper.importRingtoneFile(applicationContext, uri, scope)
            runOnUiThread {
                isImportingRingtone = false
                res.onSuccess { imported ->
                    if (scope != SoundPrefs.GLOBAL_SCOPE) {
                        SoundPrefs.setProfileOverride(applicationContext, scope, true)
                    }
                    SoundPrefs.setRingtoneConfig(
                        applicationContext,
                        scope,
                        SoundPrefs.RINGTONE_CUSTOM_FILE,
                        imported.path,
                        imported.label,
                    )
                    soundCardRefreshFn?.invoke()
                    toast(AppLang.tr("ตั้งเสียงเรียกเข้าแล้ว", "Ringtone updated"))
                }.onFailure { err ->
                    soundCardRefreshFn?.invoke()
                    toast(
                        AppLang.tr(
                            "นำเข้าเสียงเรียกเข้าไม่สำเร็จ: ${err.message}",
                            "Failed to import ringtone: ${err.message}",
                        )
                    )
                }
            }
        }
    }

    private val pickSystemRingtoneLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        @Suppress("DEPRECATION")
        val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
        } else {
            data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        }
        val scope = soundSettingsScope
        if (scope != SoundPrefs.GLOBAL_SCOPE) {
            SoundPrefs.setProfileOverride(applicationContext, scope, true)
        }
        if (uri == null) {
            SoundPrefs.setRingtoneConfig(applicationContext, scope, SoundPrefs.RINGTONE_SILENT, "", "")
        } else {
            val title = try {
                RingtoneManager.getRingtone(applicationContext, uri)?.getTitle(applicationContext).orEmpty()
            } catch (_: Exception) {
                ""
            }
            SoundPrefs.setRingtoneConfig(
                applicationContext,
                scope,
                SoundPrefs.RINGTONE_SYSTEM_PICKER,
                uri.toString(),
                title.ifBlank { AppLang.tr("เสียงระบบ", "System tone") },
            )
        }
        soundCardRefreshFn?.invoke()
    }

    private val pickCallerTuneFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        if (isConvertingCallerTune) {
            toast(
                AppLang.tr(
                    "กำลังแปลงเพลงรอสายอยู่ กรุณารอสักครู่...",
                    "Already converting a caller tune, please wait...",
                )
            )
            return@registerForActivityResult
        }
        val scope = soundSettingsScope
        isConvertingCallerTune = true
        convertingCallerTuneScope = scope
        convertingCallerTunePct = 0
        convertingCallerTuneSec = 0
        CallSoundController.stopPreview()
        soundCardRefreshFn?.invoke()
        toast(AppLang.tr("กำลังแปลงเพลงรอสาย (≤5 นาที)...", "Converting caller tune (≤5 min)..."))
        worker.execute {
            val res = AudioFileHelper.transcodeCallerTuneToPcm16(
                applicationContext,
                uri,
                scope,
                onProgress = { pct, sec ->
                    runOnUiThread {
                        if (isConvertingCallerTune) {
                            convertingCallerTunePct = pct
                            convertingCallerTuneSec = sec
                            soundCardRefreshFn?.invoke()
                        }
                    }
                },
            )
            runOnUiThread {
                isConvertingCallerTune = false
                res.onSuccess { imported ->
                    if (scope != SoundPrefs.GLOBAL_SCOPE) {
                        SoundPrefs.setProfileOverride(applicationContext, scope, true)
                    }
                    SoundPrefs.setCallerTuneConfig(
                        applicationContext,
                        scope,
                        true,
                        imported.label,
                        imported.path,
                        imported.durationSec,
                    )
                    soundCardRefreshFn?.invoke()
                    toast(
                        AppLang.tr(
                            "ตั้งเพลงรอสายแล้ว (${imported.durationSec} วินาที)",
                            "Caller tune saved (${imported.durationSec}s)",
                        )
                    )
                }.onFailure { err ->
                    soundCardRefreshFn?.invoke()
                    toast(
                        AppLang.tr(
                            "แปลงเพลงรอสายไม่สำเร็จ: ${err.message}",
                            "Failed to convert caller tune: ${err.message}",
                        )
                    )
                }
            }
        }
    }

    private val importBackupDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        if (TalkEngineManager.inCall) {
            toast(
                AppLang.tr(
                    "กรุณาวางสายสนทนาก่อนกู้คืนข้อมูลสำรอง",
                    "Please end the active call before restoring a backup",
                )
            )
            return@registerForActivityResult
        }
        worker.execute {
            val maxBytes = 50L * 1024L * 1024L
            var reportedSize = -1L
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && cursor.moveToFirst() && !cursor.isNull(idx)) {
                        reportedSize = cursor.getLong(idx)
                    }
                }
            } catch (_: Exception) {
            }
            if (reportedSize > maxBytes) {
                runOnUiThread {
                    if (!isDestroyed) {
                        toast(
                            AppLang.tr(
                                "ไฟล์สำรองมีขนาดเกิน 50 MB",
                                "Backup file exceeds the 50 MB limit",
                            )
                        )
                    }
                }
                return@execute
            }

            val tempFile = File(cacheDir, "import_bak_${System.currentTimeMillis()}.p2pecho-backup")
            try {
                val inputStream = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open selected backup file")
                var totalCopied = 0L
                inputStream.use { input ->
                    FileOutputStream(tempFile).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            totalCopied += n
                            if (totalCopied > maxBytes) {
                                throw IllegalStateException("Backup file exceeds 50 MiB limit")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
                if (totalCopied <= 0L) {
                    tempFile.delete()
                    runOnUiThread {
                        if (!isDestroyed) {
                            toast(AppLang.tr("ไฟล์สำรองว่างเปล่า", "Selected backup file is empty"))
                        }
                    }
                    return@execute
                }
                runOnUiThread {
                    if (isDestroyed) {
                        tempFile.delete()
                    } else {
                        showRestoreBackupPassphraseDialog(tempFile)
                    }
                }
            } catch (e: Exception) {
                tempFile.delete()
                runOnUiThread {
                    if (!isDestroyed) {
                        toast(
                            AppLang.tr(
                                "อ่านไฟล์สำรองไม่สำเร็จ: ${e.message}",
                                "Failed to read backup file: ${e.message}",
                            )
                        )
                    }
                }
            }
        }
    }

    private val uiEventListener: (JSONObject) -> Unit = { ev ->
        handleEngineEventOnUi(ev)
    }

    private val fallbackEventPoller = object : Runnable {
        override fun run() {
            if (!CallForegroundService.isPollerActive) {
                worker.execute {
                    TalkEngineManager.pollAndDispatchEvents(applicationContext)
                }
            }
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private val networkStatusPoller = object : Runnable {
        override fun run() {
            refreshNetworkHealthAsync(forceNotifyChange = false)
            mainHandler.postDelayed(this, 4000L)
        }
    }

    private val callTimerRunnable = object : Runnable {
        override fun run() {
            if (!isCallTimerRunning) return
            val elapsedSec = ((SystemClock.elapsedRealtime() - callConnectedAtElapsedMs) / 1000L)
                .coerceAtLeast(0L)
            callTimerText.text = formatCallDuration(elapsedSec)
            updateDirectChatActiveCallBanner()
            mainHandler.postDelayed(this, TIMER_INTERVAL_MS)
        }
    }

    private val ringbackRunnable = object : Runnable {
        override fun run() {
            if (!isDialingRingback) return
            try {
                if (ringbackTone == null) {
                    ringbackTone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80)
                }
                ringbackTone?.startTone(ToneGenerator.TONE_SUP_RINGTONE, 1000)
            } catch (_: Exception) {
            }
            mainHandler.postDelayed(this, 3200L)
        }
    }

    private val audioProgressRunnable = object : Runnable {
        override fun run() {
            val player = activeAudioPlayer
            val key = activeAudioKey
            if (player == null || key == null || !isAudioPlaying) return
            try {
                val posMs = player.currentPosition.coerceAtLeast(0)
                val durMs = (if (player.duration > 0) player.duration else activeAudioDurationMs)
                    .coerceAtLeast(0)
                activeAudioDurationMs = durMs
                updateAudioRowProgressUi(key, posMs, durMs, playing = true)
            } catch (_: Exception) {
            }
            mainHandler.postDelayed(this, AUDIO_PROGRESS_INTERVAL_MS)
        }
    }

    private val voiceNoteTimerRunnable = object : Runnable {
        override fun run() {
            if (!isRecordingVoiceNote) return
            val elapsedSec = ((SystemClock.elapsedRealtime() - voiceNoteStartedAtElapsedMs) / 1000L)
                .coerceAtLeast(0L)
            if (::directChatRecordSendPill.isInitialized) {
                directChatRecordSendPill.text = AppLang.tr(
                    "🔴 กำลังอัด ${formatShortDurationSec(elapsedSec)} · แตะเพื่อส่ง",
                    "🔴 Recording ${formatShortDurationSec(elapsedSec)} · Tap to send",
                )
            }
            mainHandler.postDelayed(this, TIMER_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLang.init(applicationContext)
        PrivacyPrefs.applyScreenSecurity(this)
        detectedMissedBootThisLaunch = CallForegroundService.wasBootAutoStartMissed(applicationContext)
        CallForegroundService.recordUiSessionBootCount(applicationContext)
        clearLockScreenWakeupFlags()
        createMessageNotificationChannel()
        buildDarkNavyUi()
        if (!FlavorPlatform.IS_PLAY_FLAVOR) {
            updateExecutor.execute { AppUpdater.cleanupStaleUpdates(applicationContext) }
        }
        setupBackNavigation()
        requestRequiredPermissions()
        captureChatIntentExtras(intent)
        captureIncomingCallIntentExtras(intent)
        syncAppLockOverlayVisibility(autoPromptBiometric = false)

        TalkEngineManager.onExternalHangupCallback = {
            runOnUiThread {
                hideCallOverlay(AppLang.tr("วางสายจากการแจ้งเตือนแล้ว", "Call ended from notification"))
            }
        }
        TalkEngineManager.onMissedCallRecordedCallback = {
            if (!isDestroyed) {
                refreshMissedCallsBanner()
                renderContactListFromCache()
                if (::directChatOverlay.isInitialized && directChatOverlay.visibility == View.VISIBLE) {
                    renderDirectChatMessages()
                }
            }
        }
        TalkEngineManager.onCallLogRecordedCallback = {
            if (!isDestroyed && ::directChatOverlay.isInitialized && directChatOverlay.visibility == View.VISIBLE) {
                renderDirectChatMessages()
            }
        }
        TalkEngineManager.onAudioFocusInterruptedCallback = { _ ->
            if (!isDestroyed && ::callEpochSubText.isInitialized) {
                updateCallStatusBadge()
            }
        }
        TalkEngineManager.setOnAudioRouteChangedListener {
            runOnUiThread {
                syncCallControlsUi()
            }
        }
        TalkEngineManager.onStandbyStateChangedCallback = {
            if (!isDestroyed) {
                runOnUiThread {
                    updateProfileSwitchPillUi()
                    refreshStandbyIncomingBanner()
                }
            }
        }
        TalkEngineManager.onStandbyIncomingCallCallback = { _, _, _ ->
            if (!isDestroyed) {
                runOnUiThread {
                    refreshStandbyIncomingBanner()
                }
            }
        }
        TalkEngineManager.onStandbyIncomingEndedCallback = {
            if (!isDestroyed) {
                runOnUiThread {
                    refreshStandbyIncomingBanner()
                }
            }
        }
        TalkEngineManager.onStandbyProfileSwappedCallback = { _, _ ->
            if (!isDestroyed) {
                runOnUiThread {
                    updateProfileSwitchPillUi()
                    refreshStandbyIncomingBanner()
                }
            }
        }

        initializeEngineAsync()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureChatIntentExtras(intent)
        captureIncomingCallIntentExtras(intent)
        syncAppLockOverlayVisibility(autoPromptBiometric = false)
        tryConsumePendingNavigationIntents()
    }

    override fun onResume() {
        super.onResume()
        clearLockScreenWakeupFlags()
        PrivacyPrefs.applyScreenSecurity(this)
        CallForegroundService.recordUiSessionBootCount(applicationContext)
        TalkEngineManager.isActivityForeground = true
        TalkEngineManager.attachUiEventListener(uiEventListener)
        TalkEngineManager.notifyNetworkChangeAsync(worker)
        mainHandler.removeCallbacks(fallbackEventPoller)
        mainHandler.post(fallbackEventPoller)
        mainHandler.removeCallbacks(networkStatusPoller)
        mainHandler.post(networkStatusPoller)
        updateListenBadgeUi()
        updateProfileSwitchPillUi()
        refreshStandbyIncomingBanner()
        updateNetworkAndDebugUi()
        refreshBackgroundSetupBanner()
        if (::bootStatusText.isInitialized) {
            bootStatusText.text = AppLang.tr(
                "สถานะบูตล่าสุด: ${CallForegroundService.getLastBootStatus(applicationContext)}",
                "Last boot status: ${CallForegroundService.getLastBootStatus(applicationContext)}",
            )
        }
        renderContactListFromCache()
        refreshPairRequestStatusAsync()
        refreshPairRequestsAsync()
        TalkEngineManager.onPairRequestReceivedCallback = { _, pName, _, sas ->
            refreshPairRequestsAsync()
            refreshPairRequestStatusAsync()
            toast(
                AppLang.tr(
                    "📨 คำขอจับคู่จาก $pName (SAS: $sas)",
                    "📨 Pair request from $pName (SAS: $sas)",
                )
            )
        }
        TalkEngineManager.onPairRequestAcceptedCallback = { _, pName ->
            refreshContactsAsync()
            toast(
                AppLang.tr(
                    "✅ $pName ยอมรับคำขอจับคู่แล้ว",
                    "✅ $pName accepted your pair request",
                )
            )
        }
        syncCallControlsUi()

        val pendingCaller = TalkEngineManager.pendingIncomingCaller
        if (!pendingCaller.isNullOrBlank() && !TalkEngineManager.inCall && callOverlay.visibility != View.VISIBLE) {
            showIncomingOverlay(
                pendingCaller,
                TalkEngineManager.pendingIncomingFingerprint.orEmpty(),
            )
        } else if (
            TalkEngineManager.inCall &&
            callOverlay.visibility != View.VISIBLE &&
            (!::directChatOverlay.isInitialized || directChatOverlay.visibility != View.VISIBLE)
        ) {
            val peer = TalkEngineManager.activePeerName ?: AppLang.tr("คู่สาย", "Peer")
            showActiveCallOverlay(peer, isDialing = false)
            startCallTimerIfNeeded()
        }
        syncDirectChatCallStateUi()
        updateQuickLockBadgeVisibility()
        syncAppLockOverlayVisibility(autoPromptBiometric = true)
        refreshUpdateAvailableBanner()
        refreshAutoUpdateSettingsUi()
        maybeRunOptInAutoUpdateCheck()
        refreshMissedCallsBanner()
        renderContactListFromCache()
        tryConsumePendingNavigationIntents()
        pruneAllDisappearingChatsAsync()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            PrivacyPrefs.recordBackgrounded()
        }
    }

    override fun onPause() {
        TalkEngineManager.isActivityForeground = false
        TalkEngineManager.detachUiEventListener(uiEventListener)
        mainHandler.removeCallbacks(fallbackEventPoller)
        mainHandler.removeCallbacks(networkStatusPoller)
        stopAndReleaseAudioPlayer()
        CallSoundController.stopPreview()
        cancelVoiceNoteRecording(silent = true)
        super.onPause()
    }

    override fun onDestroy() {
        TalkEngineManager.isActivityForeground = false
        TalkEngineManager.detachUiEventListener(uiEventListener)
        mainHandler.removeCallbacks(fallbackEventPoller)
        mainHandler.removeCallbacks(callTimerRunnable)
        stopAndReleaseAudioPlayer()
        CallSoundController.stopPreview()
        cancelVoiceNoteRecording(silent = true)
        imagePreviewCache.evictAll()
        stopRingtoneAndRingback()
        try {
            callWaitingTone?.release()
        } catch (_: Exception) {
        }
        callWaitingTone = null
        CallSoundController.onPreviewStateChanged = null
        TalkEngineManager.onExternalHangupCallback = null
        TalkEngineManager.onMissedCallRecordedCallback = null
        TalkEngineManager.onCallLogRecordedCallback = null
        TalkEngineManager.onAudioFocusInterruptedCallback = null
        TalkEngineManager.onDialRingingCallback = null
        TalkEngineManager.onPairRequestReceivedCallback = null
        TalkEngineManager.onPairRequestAcceptedCallback = null
        mainHandler.removeCallbacks(pairRequestCountdownRunnable)
        TalkEngineManager.setOnAudioRouteChangedListener(null)
        TalkEngineManager.onStandbyStateChangedCallback = null
        TalkEngineManager.onStandbyIncomingCallCallback = null
        TalkEngineManager.onStandbyIncomingEndedCallback = null
        TalkEngineManager.onStandbyProfileSwappedCallback = null
        activeAddFriendDialog?.dismiss()
        worker.shutdown()
        controlExecutor.shutdown()
        mediaExecutor.shutdown()
        updateExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (callOverlay.visibility == View.VISIBLE) {
                    toast(AppLang.tr("กดปุ่มวางสายเพื่อจบการสนทนา", "Tap Hangup to end the call"))
                    return
                }
                if (::appLockOverlay.isInitialized && appLockOverlay.visibility == View.VISIBLE) {
                    return
                }
                if (::directChatOverlay.isInitialized && directChatOverlay.visibility == View.VISIBLE) {
                    if (isEmojiPickerOpen) {
                        setEmojiPickerVisible(false)
                    } else if (isAttachTrayOpen) {
                        setAttachTrayVisible(false)
                    } else {
                        closeDirectChatOverlay()
                    }
                    return
                }
                if (activeTab != 0) {
                    selectTab(0)
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestRequiredPermissions() {
        val needed = mutableListOf<String>()
        if (!hasMicPermission()) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    // -------------------------------------------------------------------------
    // Engine Initialization & Auto-Listen
    // -------------------------------------------------------------------------
    private fun initializeEngineAsync() {
        listenStatusBadge.text = AppLang.tr("กำลังเตรียมระบบ...", "Starting...")
        listenStatusBadge.setTextColor(COL_ACCENT)
        if (::profileSwitchPill.isInitialized) {
            updateProfileSwitchPillUi()
        }
        val targetProfileId = ProfileStore.getActiveProfileId(applicationContext)
        worker.execute {
            when (val res = TalkEngineManager.ensureProfileInitialized(applicationContext, targetProfileId, null)) {
                is TalkEngineManager.ProfileInitResult.Unlocked -> {
                    val id = res.summary
                    val handle = TalkEngineManager.engineHandle
                    var listenError: String? = null
                    if (handle != 0L && !TalkEngineManager.isListening) {
                        val listenRes = NativeTalkBridge.parseObjectEnvelope(
                            NativeTalkBridge.nativeStartListen(handle)
                        )
                        when (listenRes) {
                            is NativeTalkBridge.JniResult.Ok -> {
                                TalkEngineManager.isListening = true
                                CallForegroundService.startStandby(applicationContext)
                            }
                            is NativeTalkBridge.JniResult.Err -> {
                                TalkEngineManager.isListening = false
                                listenError = listenRes.error
                            }
                        }
                    } else if (handle != 0L && TalkEngineManager.isListening) {
                        CallForegroundService.startStandby(applicationContext)
                    }
                    runOnUiThread {
                        currentIdentity = id
                        bindIdentityUi(id)
                        updateProfileSwitchPillUi()
                        updateListenBadgeUi()
                        updateNetworkAndDebugUi()
                        refreshContactsAsync()
                        refreshCustomRelayLabelAsync()
                        refreshNetworkHealthAsync(forceNotifyChange = false)
                        if (listenError != null) {
                            toast(
                                AppLang.tr(
                                    "เปิดรับสายอัตโนมัติไม่สำเร็จ: $listenError",
                                    "Auto-standby failed: $listenError",
                                )
                            )
                        }
                        if (pendingAutoAcceptIncoming && !TalkEngineManager.inCall) {
                            pendingAutoAcceptIncoming = false
                            acceptIncomingCall(source = "pending_auto_accept")
                        } else if (!TalkEngineManager.inCall && TalkEngineManager.pendingIncomingCaller.isNullOrBlank()) {
                            maybePromptBatteryOptimizationOnce()
                        }
                    }
                }
                is TalkEngineManager.ProfileInitResult.PassphraseRequired -> {
                    runOnUiThread {
                        updateProfileSwitchPillUi()
                        listenStatusBadge.text = AppLang.tr("🔐 ล็อกอยู่", "🔐 Locked")
                        listenStatusBadge.setTextColor(COL_AMBER)
                        listenStatusBadge.background = pillDrawable(COL_SURFACE_ALT, COL_AMBER)
                        showUnlockProfileDialog(res.profileId, isColdStart = true)
                    }
                }
                is TalkEngineManager.ProfileInitResult.Error -> {
                    runOnUiThread {
                        updateProfileSwitchPillUi()
                        listenStatusBadge.text = AppLang.tr("○ ระบบขัดข้อง", "○ Engine Error")
                        listenStatusBadge.setTextColor(COL_DANGER)
                        listenStatusBadge.background = pillDrawable(COL_SURFACE_ALT, COL_DANGER)
                        toast(AppLang.tr("เริ่มต้นระบบไม่สำเร็จ: ${res.message}", "Init failed: ${res.message}"))
                    }
                }
            }
        }
    }

    private fun toggleListenState(enable: Boolean? = null) {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) {
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            return
        }
        val nextEnable = enable ?: !TalkEngineManager.isListening
        if (nextEnable && !hasMicPermission()) {
            requestRequiredPermissions()
        }
        listenStatusBadge.isEnabled = false
        worker.execute {
            val raw = if (nextEnable) {
                NativeTalkBridge.nativeStartListen(handle)
            } else {
                NativeTalkBridge.nativeStopListen(handle)
            }
            val parsed = NativeTalkBridge.parseObjectEnvelope(raw)
            runOnUiThread {
                listenStatusBadge.isEnabled = true
                when (parsed) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        TalkEngineManager.isListening = nextEnable
                        CallForegroundService.setStandbyDesired(applicationContext, nextEnable)
                        DebugLogStore.log("LISTEN", if (nextEnable) "started" else "stopped")
                        if (nextEnable) {
                            CallForegroundService.startStandby(applicationContext)
                        } else {
                            CallForegroundService.stopStandby(applicationContext)
                        }
                        updateListenBadgeUi()
                        refreshNetworkHealthAsync(forceNotifyChange = nextEnable)
                        toast(
                            when {
                                nextEnable -> AppLang.tr("เปิดโหมดพร้อมรับสายแล้ว", "Standby mode enabled")
                                TalkEngineManager.standbyProfileId != null -> AppLang.tr(
                                    "ปิดรับสายซิมหลักชั่วคราว (ซิมรองยังเฝ้ารอสายอยู่)",
                                    "Active SIM paused (Watching profile stays active)",
                                )
                                else -> AppLang.tr("ปิดรับสายชั่วคราว", "Standby paused")
                            }
                        )
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        updateListenBadgeUi()
                        toast(
                            AppLang.tr(
                                "เปลี่ยนสถานะรับสายไม่สำเร็จ: ${parsed.error}",
                                "Failed to toggle standby: ${parsed.error}",
                            )
                        )
                    }
                }
            }
        }
    }

    private fun updateListenBadgeUi() {
        if (TalkEngineManager.engineHandle == 0L) return
        if (!TalkEngineManager.isListening) {
            listenStatusBadge.text = AppLang.tr("○ ปิดรับสาย", "○ Standby Off")
            listenStatusBadge.setTextColor(COL_SUBTEXT)
            listenStatusBadge.background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            return
        }
        when {
            !hasValidatedInternet -> {
                listenStatusBadge.text = AppLang.tr("○ ไม่มีเน็ต", "○ Offline")
                listenStatusBadge.setTextColor(COL_DANGER)
                listenStatusBadge.background = pillDrawable(0xFF2D1219.toInt(), COL_DANGER)
            }
            relayConnected -> {
                listenStatusBadge.text = AppLang.tr("● พร้อมรับสาย", "● Ready")
                listenStatusBadge.setTextColor(COL_EMERALD)
                listenStatusBadge.background = pillDrawable(COL_EMERALD_BG, COL_EMERALD)
            }
            else -> {
                listenStatusBadge.text = AppLang.tr("● กำลังต่อ Relay...", "● Relaying...")
                listenStatusBadge.setTextColor(COL_AMBER)
                listenStatusBadge.background = pillDrawable(0xFF2B210B.toInt(), COL_AMBER)
            }
        }
    }

    private fun queryAndroidNetworkState(): Pair<Boolean, String> {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false to AppLang.tr("ไม่พบตัวจัดการเน็ต", "No network manager")
            val net = cm.activeNetwork ?: return false to AppLang.tr("ไม่มีเน็ต", "Offline")
            val caps = cm.getNetworkCapabilities(net) ?: return false to AppLang.tr("ไม่มีเน็ต", "Offline")
            val hasNet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val transport = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "4G/5G"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "LAN"
                else -> AppLang.tr("อื่นๆ", "Other")
            }
            hasNet to (if (hasNet) transport else AppLang.tr("ไม่มีเน็ต ($transport)", "Offline ($transport)"))
        } catch (_: Exception) {
            true to AppLang.tr("ไม่ทราบ", "Unknown")
        }
    }

    private fun refreshNetworkHealthAsync(forceNotifyChange: Boolean = false) {
        val (hasNet, transportLabel) = queryAndroidNetworkState()
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) {
            hasValidatedInternet = hasNet
            netTransportLabel = transportLabel
            updateListenBadgeUi()
            updateNetworkAndDebugUi()
            return
        }
        controlExecutor.execute {
            if (forceNotifyChange) {
                try {
                    NativeTalkBridge.nativeNetworkChange(handle)
                    DebugLogStore.log("NET", "Manual network refresh triggered")
                } catch (_: Exception) {
                }
            }
            val parsed = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeGetNetworkStatusJson(handle)
            )
            var rConnected = false
            var rUrl = ""
            var rErr = ""
            if (parsed is NativeTalkBridge.JniResult.Ok) {
                rConnected = parsed.data.optBoolean("relayConnected", false)
                rUrl = parsed.data.optString("relayUrl", "")
                rErr = parsed.data.optString("lastError", "")
            }
            runOnUiThread {
                hasValidatedInternet = hasNet
                netTransportLabel = transportLabel
                relayConnected = rConnected
                relayUrlText = rUrl
                relayLastError = rErr

                val summary = "net=$transportLabel valid=$hasNet relay=$rConnected url=$rUrl err=$rErr"
                if (summary != lastLoggedNetSummary) {
                    lastLoggedNetSummary = summary
                    DebugLogStore.log("HEALTH", summary)
                }
                updateListenBadgeUi()
                updateNetworkAndDebugUi()
            }
        }
    }

    private fun updateNetworkAndDebugUi() {
        if (::netHealthStatusText.isInitialized) {
            val relayLabel = when {
                !hasValidatedInternet -> AppLang.tr("ขาดการเชื่อมต่ออินเทอร์เน็ต", "No internet connection")
                relayConnected -> AppLang.tr(
                    "เชื่อมต่อแล้ว (${relayUrlText.ifBlank { "Home Relay" }})",
                    "Connected (${relayUrlText.ifBlank { "Home Relay" }})",
                )
                relayLastError.isNotBlank() -> AppLang.tr("ยังไม่ติด ($relayLastError)", "Disconnected ($relayLastError)")
                else -> AppLang.tr("กำลังเชื่อมต่อ Relay...", "Connecting to Relay...")
            }
            netHealthStatusText.text = AppLang.tr(
                "เครือข่าย: $netTransportLabel\nRelay: $relayLabel",
                "Network: $netTransportLabel\nRelay: $relayLabel",
            )
            netHealthStatusText.setTextColor(
                when {
                    !hasValidatedInternet -> COL_DANGER
                    relayConnected -> COL_EMERALD
                    else -> COL_AMBER
                }
            )
        }
        if (::debugLogToggleBtn.isInitialized) {
            val on = DebugLogStore.enabled
            val count = DebugLogStore.lineCount()
            debugLogToggleBtn.text = if (on) {
                AppLang.tr("🐞 Debug Log: เปิด ($count บรรทัด)", "🐞 Debug Log: ON ($count lines)")
            } else {
                AppLang.tr("🐞 Debug Log: ปิด ($count บรรทัด)", "🐞 Debug Log: OFF ($count lines)")
            }
            debugLogToggleBtn.setTextColor(if (on) COL_EMERALD else COL_SUBTEXT)
            debugLogToggleBtn.background = if (on) {
                pillDrawable(COL_EMERALD_BG, COL_EMERALD)
            } else {
                pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            }
        }
    }

    private fun shareDebugLogFile() {
        try {
            val (hasNet, transportLabel) = queryAndroidNetworkState()
            val header = buildString {
                append("=== p2pecho Debug Report ===\n")
                append("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT})\n")
                append("Listening: ${TalkEngineManager.isListening}, InCall: ${TalkEngineManager.inCall}\n")
                append("Network: $transportLabel (validated=$hasNet)\n")
                append("RelayConnected: $relayConnected, RelayUrl: $relayUrlText\n")
                if (relayLastError.isNotBlank()) {
                    append("RelayLastError: $relayLastError\n")
                }
                append("Identity: ${currentIdentity?.displayName ?: "-"} (${currentIdentity?.endpointId?.take(12) ?: "-"})\n")
            }
            val reportText = DebugLogStore.buildReport(header)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(cacheDir, "p2pecho_debug_$stamp.txt")
            outFile.writeText(reportText, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", outFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "p2pecho debug log ($stamp)")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, AppLang.tr("แชร์ Debug Log", "Share Debug Log")))
        } catch (e: Exception) {
            toast(AppLang.tr("แชร์ Debug Log ไม่สำเร็จ: ${e.message}", "Failed to share Debug Log: ${e.message}"))
        }
    }

    // -------------------------------------------------------------------------
    // Root UI & 2-Tab Navigation + Full-Screen Call Overlay
    // -------------------------------------------------------------------------
    private fun buildDarkNavyUi() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(COL_BG)
        }
        val basePadL = rootFrame.paddingLeft
        val basePadT = rootFrame.paddingTop
        val basePadR = rootFrame.paddingRight
        val basePadB = rootFrame.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { v, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(
                basePadL + insets.left,
                basePadT + insets.top,
                basePadR + insets.right,
                basePadB + insets.bottom,
            )
            windowInsets
        }

        val mainHomeLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_BG)
            setPadding(dp(14), dp(14), dp(14), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // Top Header
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(12))
        }
        val brandLogoView = ImageView(this).apply {
            setImageResource(R.drawable.ic_brand_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "p2pecho logo"
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                rightMargin = dp(10)
            }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val appTitle = TextView(this).apply {
            text = "p2pecho"
            textSize = 22f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
        }
        val appSub = TextView(this).apply {
            text = AppLang.tr("โทรและแชทเข้ารหัสควอนตัม 1:1", "PQ-Hybrid 1:1 Calls & Chat")
            textSize = 12f
            setTextColor(COL_SUBTEXT)
        }
        titleCol.addView(appTitle)
        titleCol.addView(appSub)

        quickLockBadge = TextView(this).apply {
            text = "🔒"
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_AMBER)
            background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            visibility = if (PrivacyPrefs.isAppLockEnabled(applicationContext)) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) }
            setOnClickListener {
                PrivacyPrefs.lockNow()
                syncAppLockOverlayVisibility(autoPromptBiometric = false)
                toast(AppLang.tr("ล็อกหน้าจอแล้ว", "Screen locked"))
            }
        }

        langSwitchBadge = TextView(this).apply {
            text = "🌐 ${AppLang.shortBadge()}"
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) }
            setOnClickListener { showLanguagePickerDialog() }
        }

        listenStatusBadge = TextView(this).apply {
            text = AppLang.tr("กำลังเตรียมระบบ...", "Starting...")
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_ACCENT)
            background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { toggleListenState() }
        }
        headerRow.addView(brandLogoView)
        headerRow.addView(titleCol)
        headerRow.addView(quickLockBadge)
        headerRow.addView(langSwitchBadge)
        headerRow.addView(listenStatusBadge)
        mainHomeLayout.addView(headerRow)

        val profileBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        profileSwitchPill = TextView(this).apply {
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { marginEnd = dp(6) }
            setOnClickListener { showProfileManagerDialog() }
        }
        standbyWatchPill = TextView(this).apply {
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_SUBTEXT)
            background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                if (TalkEngineManager.standbyProfileId != null) {
                    stopStandbyWatchAsync()
                } else {
                    handleEnableStandbyWatchRequest()
                }
            }
        }
        updateProfileSwitchPillUi()
        profileBarRow.addView(profileSwitchPill)
        profileBarRow.addView(standbyWatchPill)
        mainHomeLayout.addView(profileBarRow)

        standbyIncomingBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(0xFF1E293B.toInt(), COL_AMBER, 12)
            setPadding(dp(12), dp(8), dp(8), dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        standbyIncomingBannerText = TextView(this).apply {
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        standbyIncomingAcceptBtn = Button(this).apply {
            text = AppLang.tr("📞 สลับและรับ", "📞 Switch & Answer")
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = pillDrawable(COL_EMERALD, COL_EMERALD)
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
            setOnClickListener { performSwitchAndAcceptStandbyCall() }
        }
        standbyIncomingRejectBtn = Button(this).apply {
            text = "✕"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = pillDrawable(COL_DANGER, COL_DANGER)
            minWidth = dp(32)
            minimumWidth = dp(32)
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { TalkEngineManager.rejectStandbyIncomingCall(applicationContext) }
        }
        standbyIncomingBanner.addView(standbyIncomingBannerText)
        standbyIncomingBanner.addView(standbyIncomingAcceptBtn)
        standbyIncomingBanner.addView(standbyIncomingRejectBtn)
        mainHomeLayout.addView(standbyIncomingBanner)

        // 3-Tab Navigation Bar: รายชื่อ | QR ของฉัน | ตั้งค่า
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = cardDrawable(COL_SURFACE, COL_BORDER, 14)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        tabBtnContacts = makeTabButton(AppLang.tr("รายชื่อ", "Contacts")) { selectTab(0) }
        tabBtnMe = makeTabButton(AppLang.tr("QR ของฉัน", "My QR")) { selectTab(1) }
        tabBtnSettings = makeTabButton(AppLang.tr("ตั้งค่า", "Settings")) { selectTab(2) }
        tabBar.addView(tabBtnContacts)
        tabBar.addView(tabBtnMe)
        tabBar.addView(tabBtnSettings)
        mainHomeLayout.addView(tabBar)

        // Content Host
        val contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        pageContacts = buildContactsPage()
        pageMe = buildMyQrPage()
        pageSettings = buildSettingsPage()

        contentHost.addView(pageContacts)
        contentHost.addView(pageMe)
        contentHost.addView(pageSettings)
        mainHomeLayout.addView(contentHost)

        rootFrame.addView(mainHomeLayout)

        // Direct 1:1 Chat Overlay (Hidden until user opens 💬 แชท on a contact)
        directChatOverlay = buildDirectChatOverlay()
        rootFrame.addView(directChatOverlay)

        // App Lock Overlay (Covers Contacts & Direct Chat when locked, sits BELOW Full-Screen Call Overlay)
        appLockOverlay = buildAppLockOverlay()
        rootFrame.addView(appLockOverlay)

        // Full-Screen Call Overlay (Hidden until incoming/outgoing/active call)
        callOverlay = buildFullScreenCallOverlay()
        rootFrame.addView(callOverlay)

        setContentView(rootFrame)
        ViewCompat.requestApplyInsets(rootFrame)
        selectTab(0)
    }

    private fun selectTab(index: Int) {
        activeTab = index
        pageContacts.visibility = if (index == 0) View.VISIBLE else View.GONE
        pageMe.visibility = if (index == 1) View.VISIBLE else View.GONE
        pageSettings.visibility = if (index == 2) View.VISIBLE else View.GONE

        styleTabButton(tabBtnContacts, index == 0)
        styleTabButton(tabBtnMe, index == 1)
        styleTabButton(tabBtnSettings, index == 2)
        if (index == 2) {
            refreshReceivedStorageStatsAsync()
            refreshCustomRelayLabelAsync()
            updateNetworkAndDebugUi()
            updateDualStandbyUi()
            updateSettingsProfileScopeLabels()
            refreshAutoUpdateSettingsUi()
        }
    }

    // -------------------------------------------------------------------------
    // Tab 0: รายชื่อ (Phone-First Contacts Home)
    // -------------------------------------------------------------------------
    private fun buildContactsPage(): ScrollView {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }

        // Update Available Banner (shown when opt-in/manual check found a newer non-skipped release)
        updateAvailableBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(COL_SURFACE_ALT, COL_EMERALD, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
            visibility = View.GONE
        }
        updateAvailableBannerTitle = TextView(this).apply {
            text = AppLang.tr(
                "🆕 มีเวอร์ชันใหม่พร้อมอัปเดต",
                "🆕 Update available",
            )
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_EMERALD)
        }
        updateAvailableBannerDesc = TextView(this).apply {
            text = AppLang.tr(
                "รองรับการตรวจ SHA-256 และใบรับรอง Release ก่อนติดตั้งอัตโนมัติ",
                "Verifies SHA-256 checksum and Release signing certificate before installing",
            )
            textSize = 12f
            setTextColor(COL_TEXT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        val updateBannerBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val updateBannerSkipBtn = makeActionButton(
            AppLang.tr("ข้ามเวอร์ชันนี้", "Skip"),
            COL_SURFACE,
            COL_SUBTEXT,
        ).apply {
            textSize = 12f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(8) }
            setOnClickListener {
                val cached = AppUpdater.getCachedRelease(applicationContext)
                if (cached != null) {
                    AppUpdater.skipVersion(applicationContext, cached.tagName)
                }
                updateAvailableBanner.visibility = View.GONE
            }
        }
        val updateBannerDetailsBtn = makeActionButton(
            AppLang.tr("ดูรายละเอียด / อัปเดต", "Details / Update"),
            COL_EMERALD,
            COL_BG,
        ).apply {
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                val cached = AppUpdater.getCachedRelease(applicationContext)
                if (cached != null) {
                    val (localVersion, _) = AppUpdater.getInstalledVersionInfo(applicationContext)
                    val isUpToDate = !AppUpdater.isRemoteVersionNewer(cached.tagName, localVersion)
                    showUpdateDetailsDialog(cached, isUpToDate = isUpToDate)
                }
            }
        }
        updateBannerBtnRow.addView(updateBannerSkipBtn)
        updateBannerBtnRow.addView(updateBannerDetailsBtn)
        updateAvailableBanner.addView(updateAvailableBannerTitle)
        updateAvailableBanner.addView(updateAvailableBannerDesc)
        updateAvailableBanner.addView(updateBannerBtnRow)
        col.addView(updateAvailableBanner)

        // Background / Auto-Launch Warning Banner (shown when battery/notif/OEM autostart needs setup)
        backgroundSetupBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(0xFF2B2110.toInt(), COL_AMBER, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
            visibility = View.GONE
        }
        backgroundSetupBannerTitle = TextView(this).apply {
            text = AppLang.tr(
                "⚠️ ตั้งค่าการทำงานพื้นหลังเพื่อให้รับสายได้ตลอด (แม้ปิดจอ/รีบูต)",
                "⚠️ Configure background execution to receive calls reliably",
            )
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_AMBER)
        }
        backgroundSetupBannerDesc = TextView(this).apply {
            text = AppLang.tr(
                "แตะ \"ตั้งค่า\" เพื่อตรวจสิทธิ์แบตเตอรี่ การแจ้งเตือน และเปิดใช้งานอัตโนมัติ (Auto-launch)",
                "Tap \"Setup\" to check battery, notifications, and Auto-launch settings",
            )
            textSize = 12f
            setTextColor(COL_TEXT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        val bannerBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val bannerLaterBtn = makeActionButton(AppLang.tr("ไว้ทีหลัง", "Later"), COL_SURFACE_ALT, COL_SUBTEXT).apply {
            textSize = 12f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(8) }
            setOnClickListener {
                bannerDismissedForSession = true
                backgroundSetupBanner.visibility = View.GONE
            }
        }
        val bannerSetupBtn = makeActionButton(AppLang.tr("ตั้งค่า", "Setup"), COL_AMBER, COL_BG).apply {
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { showBackgroundSetupGuideDialog() }
        }
        bannerBtnRow.addView(bannerLaterBtn)
        bannerBtnRow.addView(bannerSetupBtn)
        backgroundSetupBanner.addView(backgroundSetupBannerTitle)
        backgroundSetupBanner.addView(backgroundSetupBannerDesc)
        backgroundSetupBanner.addView(bannerBtnRow)
        col.addView(backgroundSetupBanner)

        // Prominent "+ เพิ่มเพื่อน" CTA Button
        val addFriendBtn = Button(this).apply {
            text = AppLang.tr("+ เพิ่มเพื่อน", "+ Add Friend")
            isAllCaps = false
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = cardDrawable(COL_EMERALD, COL_EMERALD, 14)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
            setOnClickListener { showAddFriendDialog() }
        }
        col.addView(addFriendBtn)

        // In-App Missed Calls Summary Banner
        missedCallsBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(0xFF29151B.toInt(), COL_DANGER, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
            setOnClickListener {
                val target = resolveContactForMissedEntry(latestMissedBannerEntry)
                if (target != null) {
                    openDirectChat(target)
                }
            }
        }
        missedCallsBannerTitle = TextView(this).apply {
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_DANGER)
            setPadding(0, 0, 0, dp(4))
        }
        missedCallsBannerDesc = TextView(this).apply {
            textSize = 12.5f
            setTextColor(COL_TEXT)
            setPadding(0, 0, 0, dp(10))
        }
        val missedBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val missedDismissBtn = makeActionButton(AppLang.tr("✕ รับทราบ", "✕ Dismiss"), COL_SURFACE_ALT, COL_SUBTEXT).apply {
            textSize = 12f
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(8) }
            setOnClickListener {
                val unseen = MissedCallStore.listUnseen(applicationContext)
                MissedCallStore.markAllSeen(applicationContext)
                for (entry in unseen) {
                    CallForegroundService.dismissMissedCallNotification(applicationContext, entry.peerFingerprint)
                }
                refreshMissedCallsBanner()
                renderContactListFromCache()
            }
        }
        val missedCallBackBtn = makeActionButton(AppLang.tr("📞 โทรกลับ", "📞 Call Back"), COL_DANGER, Color.WHITE).apply {
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                val target = resolveContactForMissedEntry(latestMissedBannerEntry)
                if (target != null) {
                    MissedCallStore.markSeenForPeer(applicationContext, target.peerFingerprint)
                    refreshMissedCallsBanner()
                    renderContactListFromCache()
                    dialContact(target)
                } else {
                    toast(AppLang.tr("ไม่พบรายชื่อผู้โทรในสมุดเพื่อน", "Caller not found in contacts"))
                }
            }
        }
        missedBtnRow.addView(missedDismissBtn)
        missedBtnRow.addView(missedCallBackBtn)
        missedCallsBanner.addView(missedCallsBannerTitle)
        missedCallsBanner.addView(missedCallsBannerDesc)
        missedCallsBanner.addView(missedBtnRow)
        col.addView(missedCallsBanner)

        pairRequestsSectionLabel = makeSectionTitle(AppLang.tr("คำขอจับคู่", "Pair Requests")).apply {
            setPadding(dp(4), dp(2), dp(4), dp(8))
            visibility = View.GONE
        }
        col.addView(pairRequestsSectionLabel)

        pairRequestsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        col.addView(pairRequestsContainer)

        contactsCountLabel = makeSectionTitle(AppLang.tr("รายชื่อเพื่อน", "Contacts")).apply {
            setPadding(dp(4), dp(2), dp(4), dp(8))
        }
        col.addView(contactsCountLabel)

        contactsListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        col.addView(contactsListContainer)

        scroll.addView(col)
        return scroll
    }

    private fun refreshContactsAsync() {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        worker.execute {
            val res = NativeTalkBridge.parseArrayEnvelope(
                NativeTalkBridge.nativeListContactsJson(handle)
            )
            runOnUiThread {
                contactsListContainer.removeAllViews()
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        val arr = res.data
                        val list = mutableListOf<ContactSummary>()
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            list.add(ContactSummary.fromJson(obj))
                        }
                        cachedContacts = list
                        refreshMissedCallsBanner()
                        contactsCountLabel.text = if (list.isEmpty()) {
                            AppLang.tr("รายชื่อเพื่อน", "Contacts")
                        } else {
                            AppLang.tr("รายชื่อเพื่อน (${list.size})", "Contacts (${list.size})")
                        }

                        if (list.isEmpty()) {
                            val emptyCard = LinearLayout(this).apply {
                                orientation = LinearLayout.VERTICAL
                                gravity = Gravity.CENTER_HORIZONTAL
                                background = cardDrawable(COL_SURFACE, COL_BORDER, 14)
                                setPadding(dp(20), dp(28), dp(20), dp(28))
                            }
                            val emptyTitle = TextView(this).apply {
                                text = AppLang.tr("ยังไม่มีรายชื่อเพื่อน", "No contacts yet")
                                textSize = 16f
                                setTypeface(Typeface.DEFAULT_BOLD)
                                setTextColor(COL_TEXT)
                                gravity = Gravity.CENTER
                                setPadding(0, 0, 0, dp(6))
                            }
                            val emptySub = TextView(this).apply {
                                text = AppLang.tr(
                                    "กดปุ่ม '+ เพิ่มเพื่อน' ด้านบนเพื่อสแกน QR เลือกรูป หรือวางโค้ด ECHO1. ของเพื่อน",
                                    "Tap '+ Add Friend' above to scan a QR, pick an image, or paste a friend's ECHO1. code",
                                )
                                textSize = 13f
                                setTextColor(COL_SUBTEXT)
                                gravity = Gravity.CENTER
                            }
                            emptyCard.addView(emptyTitle)
                            emptyCard.addView(emptySub)
                            contactsListContainer.addView(emptyCard)
                        } else {
                            for (contact in list) {
                                contactsListContainer.addView(buildContactCard(contact))
                            }
                        }
                        tryConsumePendingNavigationIntents()
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast(
                            AppLang.tr(
                                "โหลดรายชื่อไม่สำเร็จ: ${res.error}",
                                "Failed to load contacts: ${res.error}",
                            )
                        )
                    }
                }
            }
        }
    }

    private fun refreshPairRequestStatusAsync() {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        worker.execute {
            val res = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeGetPairRequestStatusJson(handle)
            )
            if (res is NativeTalkBridge.JniResult.Ok) {
                val st = PairRequestStatus.fromJson(res.data)
                runOnUiThread {
                    cachedPairRequestStatus = st
                    mainHandler.removeCallbacks(pairRequestCountdownRunnable)
                    if (st.mode == "window" && st.remainingSecs > 0L) {
                        mainHandler.postDelayed(pairRequestCountdownRunnable, 1000L)
                    }
                    for (fn in pairRequestModeRefreshers) fn()
                }
            }
        }
    }

    private fun setPairRequestModeAsync(mode: String, durationSecs: Long = 600L) {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        worker.execute {
            val res = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeSetPairRequestMode(handle, mode, durationSecs)
            )
            runOnUiThread {
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        val st = PairRequestStatus.fromJson(res.data)
                        cachedPairRequestStatus = st
                        mainHandler.removeCallbacks(pairRequestCountdownRunnable)
                        if (st.mode == "window" && st.remainingSecs > 0L) {
                            mainHandler.postDelayed(pairRequestCountdownRunnable, 1000L)
                        }
                        for (fn in pairRequestModeRefreshers) fn()
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast(AppLang.tr("ตั้งค่าโหมดรับคำขอไม่สำเร็จ: ${res.error}", "Failed to update pair mode: ${res.error}"))
                    }
                }
            }
        }
    }

    private fun refreshPairRequestsAsync() {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        worker.execute {
            val res = NativeTalkBridge.parseArrayEnvelope(
                NativeTalkBridge.nativeListPairRequestsJson(handle)
            )
            if (res is NativeTalkBridge.JniResult.Ok) {
                val arr = res.data
                val items = mutableListOf<PendingPairRequestItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    items.add(PendingPairRequestItem.fromJson(obj))
                }
                runOnUiThread {
                    cachedPairRequests = items
                    renderPairRequestsFromCache()
                }
            }
        }
    }

    private fun buildPairRequestModeCard(): LinearLayout {
        val card = makeCard().apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val title = TextView(this).apply {
            text = AppLang.tr("📨 รับคำขอจับคู่ 1 ทาง", "📨 1-Way Pair Requests")
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
        }
        val statusTv = TextView(this).apply {
            textSize = 12f
            setTextColor(COL_SUBTEXT)
            setPadding(0, dp(4), 0, dp(8))
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val offBtn = makeActionButton(AppLang.tr("ปิด", "Off"), COL_SURFACE_ALT, COL_TEXT).apply {
            textSize = 12f
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { setPairRequestModeAsync("off", 0L) }
        }
        val winBtn = makeActionButton(AppLang.tr("เปิด 10 นาที", "10 min"), COL_SURFACE_ALT, COL_TEXT).apply {
            textSize = 12f
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { setPairRequestModeAsync("window", 600L) }
        }
        val alwaysBtn = makeActionButton(AppLang.tr("เปิดตลอด", "Always"), COL_SURFACE_ALT, COL_TEXT).apply {
            textSize = 12f
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { setPairRequestModeAsync("always", 0L) }
        }
        btnRow.addView(offBtn)
        btnRow.addView(winBtn)
        btnRow.addView(alwaysBtn)
        card.addView(title)
        card.addView(statusTv)
        card.addView(btnRow)

        val refresher = {
            val st = cachedPairRequestStatus
            statusTv.text = when (st.mode) {
                "window" -> {
                    val m = st.remainingSecs / 60L
                    val sec = st.remainingSecs % 60L
                    val cd = String.format(Locale.US, "%02d:%02d", m, sec)
                    AppLang.tr("เปิดรับคำขออยู่ (เหลือ $cd)", "Accepting requests ($cd remaining)")
                }
                "always" -> AppLang.tr("เปิดรับคำขอตลอดเวลา (ต้องกดยืนยันตัวตนก่อนเพิ่มเพื่อน)", "Always accepting (biometric/PIN required to approve)")
                else -> AppLang.tr("ปิดอยู่ (ค่าเริ่มต้นที่ปลอดภัย)", "Off (safe default)")
            }
            offBtn.background = cardDrawable(if (st.mode == "off") COL_ACCENT else COL_SURFACE_ALT, COL_BORDER, 8)
            offBtn.setTextColor(if (st.mode == "off") COL_BG else COL_TEXT)
            winBtn.background = cardDrawable(if (st.mode == "window") COL_EMERALD else COL_SURFACE_ALT, COL_BORDER, 8)
            winBtn.setTextColor(if (st.mode == "window") COL_BG else COL_TEXT)
            alwaysBtn.background = cardDrawable(if (st.mode == "always") COL_AMBER else COL_SURFACE_ALT, COL_BORDER, 8)
            alwaysBtn.setTextColor(if (st.mode == "always") COL_BG else COL_TEXT)
        }
        pairRequestModeRefreshers.add(refresher)
        refresher()
        return card
    }

    private fun authenticateForPairAccept(peerName: String, sas: String, onAuthenticated: () -> Unit) {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && km.isKeyguardLocked) {
            km.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        showPairAcceptBiometricPrompt(peerName, sas, onAuthenticated)
                    }

                    override fun onDismissError() {
                        toast(AppLang.tr("กรุณาปลดล็อกหน้าจอก่อนยืนยัน", "Please unlock the screen before approving"))
                    }
                },
            )
            return
        }
        showPairAcceptBiometricPrompt(peerName, sas, onAuthenticated)
    }

    private fun showPairAcceptBiometricPrompt(peerName: String, sas: String, onAuthenticated: () -> Unit) {
        val bm = BiometricManager.from(this)
        val authenticators = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            @Suppress("DEPRECATION")
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        }
        val canAuth = bm.canAuthenticate(authenticators)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            AlertDialog.Builder(this)
                .setTitle(AppLang.tr("ต้องตั้งค่าล็อกหน้าจอก่อน", "Device Lock Required"))
                .setMessage(
                    AppLang.tr(
                        "เพื่อความปลอดภัย การยอมรับคำขอจับคู่ 1 ทางต้องยืนยันด้วยลายนิ้วมือ ใบหน้า หรือ PIN ของเครื่อง กรุณาตั้งค่าล็อกหน้าจอก่อนแล้วลองใหม่",
                        "Approving a 1-way pair request requires fingerprint, face, or device PIN verification. Please set up a screen lock in device settings first.",
                    )
                )
                .setPositiveButton(AppLang.tr("ตกลง", "OK"), null)
                .show()
            return
        }
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    onAuthenticated()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    val ignored = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                    if (!ignored && errString.isNotBlank()) {
                        toast(AppLang.tr("ยืนยันตัวตนไม่สำเร็จ: $errString", "Verification failed: $errString"))
                    }
                }
            },
        )
        val builder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(AppLang.tr("ยอมรับคำขอจับคู่ · $peerName", "Approve Pair Request · $peerName"))
            .setSubtitle(AppLang.tr("ยืนยันรหัส SAS: $sas", "Verify SAS: $sas"))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(authenticators)
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }
        prompt.authenticate(builder.build())
    }

    private fun renderPairRequestsFromCache() {
        if (!::pairRequestsContainer.isInitialized || !::pairRequestsSectionLabel.isInitialized) return
        pairRequestsContainer.removeAllViews()
        if (cachedPairRequests.isEmpty()) {
            pairRequestsSectionLabel.visibility = View.GONE
            pairRequestsContainer.visibility = View.GONE
            return
        }
        pairRequestsSectionLabel.visibility = View.VISIBLE
        pairRequestsContainer.visibility = View.VISIBLE
        pairRequestsSectionLabel.text = AppLang.tr(
            "คำขอจับคู่ (${cachedPairRequests.size})",
            "Pair Requests (${cachedPairRequests.size})",
        )
        for (req in cachedPairRequests) {
            val card = makeCard().apply {
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
            }
            val titleTv = TextView(this).apply {
                text = req.peerName.ifBlank { AppLang.tr("ผู้ขอจับคู่", "Pair requester") }
                textSize = 15f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(COL_TEXT)
            }
            val fpShort = if (req.peerFingerprint.length >= 16) {
                "${req.peerFingerprint.take(8)}…${req.peerFingerprint.takeLast(8)}"
            } else {
                req.peerFingerprint
            }
            val metaTv = TextView(this).apply {
                text = AppLang.tr("FP: $fpShort", "FP: $fpShort")
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(COL_SUBTEXT)
            }
            val sasTv = TextView(this).apply {
                text = "SAS ${req.sas}"
                textSize = 18f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(COL_EMERALD)
                setPadding(0, dp(4), 0, dp(4))
            }
            card.addView(titleTv)
            card.addView(metaTv)
            card.addView(sasTv)
            if (req.note.isNotBlank()) {
                val noteTv = TextView(this).apply {
                    text = req.note
                    textSize = 12.5f
                    setTextColor(COL_TEXT)
                    setPadding(0, 0, 0, dp(6))
                }
                card.addView(noteTv)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            val rejectBtn = makeActionButton(AppLang.tr("ปฏิเสธ", "Reject"), COL_SURFACE_ALT, COL_DANGER).apply {
                textSize = 12.5f
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener {
                    val handle = TalkEngineManager.engineHandle
                    if (handle == 0L) return@setOnClickListener
                    worker.execute {
                        NativeTalkBridge.nativeRejectPairRequest(handle, req.peerFingerprint)
                        runOnUiThread {
                            refreshPairRequestsAsync()
                            refreshPairRequestStatusAsync()
                            toast(AppLang.tr("ปฏิเสธคำขอจับคู่แล้ว", "Pair request rejected"))
                        }
                    }
                }
            }
            val acceptBtn = makeActionButton(AppLang.tr("ยอมรับ", "Accept"), COL_EMERALD, COL_BG).apply {
                textSize = 12.5f
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    authenticateForPairAccept(req.peerName, req.sas) {
                        val handle = TalkEngineManager.engineHandle
                        if (handle == 0L) return@authenticateForPairAccept
                        worker.execute {
                            val res = NativeTalkBridge.parseObjectEnvelope(
                                NativeTalkBridge.nativeAcceptPairRequest(handle, req.peerFingerprint, null)
                            )
                            runOnUiThread {
                                when (res) {
                                    is NativeTalkBridge.JniResult.Ok -> {
                                        val notified = res.data.optBoolean("notified", false)
                                        val msg = if (notified) {
                                            AppLang.tr("ยอมรับ ${req.peerName} และแจ้งอีกฝ่ายแล้ว", "Approved ${req.peerName} and notified peer")
                                        } else {
                                            AppLang.tr("ยอมรับ ${req.peerName} แล้ว (อีกฝ่ายออฟไลน์)", "Approved ${req.peerName} (peer offline)")
                                        }
                                        toast(msg)
                                        refreshPairRequestsAsync()
                                        refreshPairRequestStatusAsync()
                                        refreshContactsAsync()
                                    }
                                    is NativeTalkBridge.JniResult.Err -> {
                                        toast(AppLang.tr("ยอมรับคำขอไม่สำเร็จ: ${res.error}", "Failed to accept: ${res.error}"))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            row.addView(rejectBtn)
            row.addView(acceptBtn)
            card.addView(row)
            pairRequestsContainer.addView(card)
        }
    }

    private fun renderContactListFromCache() {
        if (!::contactsListContainer.isInitialized) return
        contactsListContainer.removeAllViews()
        contactsCountLabel.text = if (cachedContacts.isEmpty()) {
            AppLang.tr("รายชื่อเพื่อน", "Contacts")
        } else {
            AppLang.tr("รายชื่อเพื่อน (${cachedContacts.size})", "Contacts (${cachedContacts.size})")
        }
        if (cachedContacts.isEmpty()) {
            val emptyCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = cardDrawable(COL_SURFACE, COL_BORDER, 14)
                setPadding(dp(20), dp(28), dp(20), dp(28))
            }
            val emptyTitle = TextView(this).apply {
                text = AppLang.tr("ยังไม่มีรายชื่อเพื่อน", "No contacts yet")
                textSize = 16f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(COL_TEXT)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(6))
            }
            val emptySub = TextView(this).apply {
                text = AppLang.tr(
                    "กดปุ่ม '+ เพิ่มเพื่อน' ด้านบนเพื่อสแกน QR เลือกรูป หรือวางโค้ด ECHO1. ของเพื่อน",
                    "Tap '+ Add Friend' above to scan a QR, pick an image, or paste a friend's ECHO1. code",
                )
                textSize = 13f
                setTextColor(COL_SUBTEXT)
                gravity = Gravity.CENTER
            }
            emptyCard.addView(emptyTitle)
            emptyCard.addView(emptySub)
            contactsListContainer.addView(emptyCard)
        } else {
            for (contact in cachedContacts) {
                contactsListContainer.addView(buildContactCard(contact))
            }
        }
    }

    private fun buildContactCard(contact: ContactSummary): View {
        val displayName = resolveContactDisplayName(contact)
        val unreadCount = TalkEngineManager.getUnreadCount(contact.peerFingerprint)
        val unseenMissedCount = MissedCallStore.getUnseenCount(applicationContext, contact.peerFingerprint)
        val latestMissedTs = if (unseenMissedCount > 0) {
            MissedCallStore.getLatestUnseenTs(applicationContext, contact.peerFingerprint)
        } else {
            null
        }
        val isExpanded = expandedContactFp == contact.peerFingerprint
        val card = makeCard().apply {
            setPadding(dp(14), dp(12), dp(12), dp(12))
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener {
                expandedContactFp = if (expandedContactFp == contact.peerFingerprint) {
                    null
                } else {
                    contact.peerFingerprint
                }
                renderContactListFromCache()
            }
        }

        // Circular Initial Avatar
        val avatarView = TextView(this).apply {
            text = extractInitial(displayName)
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = circleDrawable(avatarColorFor(contact.peerFingerprint))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                rightMargin = dp(12)
            }
        }

        // Friend Name Column (full width)
        val isPeerMuted = PeerPrefs.isPeerMuted(applicationContext, contact.peerFingerprint)
        val isPeerBlocked = PeerPrefs.isPeerBlocked(applicationContext, contact.peerFingerprint)
        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        val nameTv = TextView(this).apply {
            text = if (isPeerMuted) "$displayName 🔕" else displayName
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        infoCol.addView(nameTv)

        if (isPeerBlocked) {
            val blockedPill = TextView(this).apply {
                text = AppLang.tr("🚫 บล็อกอยู่", "🚫 Blocked")
                textSize = 11f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(Color.WHITE)
                background = pillDrawable(COL_DANGER, COL_DANGER)
                setPadding(dp(8), dp(2), dp(8), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(3) }
            }
            infoCol.addView(blockedPill)
        }

        if (displayName != contact.name && contact.name.isNotBlank()) {
            val origSub = TextView(this).apply {
                text = AppLang.tr("ชื่อเดิม: ${contact.name}", "Original name: ${contact.name}")
                textSize = 11f
                setTextColor(COL_SUBTEXT)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            infoCol.addView(origSub)
        }

        if (unseenMissedCount > 0) {
            val timeStr = if (latestMissedTs != null && latestMissedTs > 0L) {
                SimpleDateFormat("HH:mm", Locale.US).format(Date(latestMissedTs * 1000L))
            } else {
                ""
            }
            val missedSub = TextView(this).apply {
                text = if (timeStr.isNotEmpty()) {
                    AppLang.tr("📵 สายที่ไม่ได้รับ · $timeStr", "📵 Missed call · $timeStr")
                } else {
                    AppLang.tr("📵 สายที่ไม่ได้รับ", "📵 Missed call")
                }
                textSize = 11.5f
                setTextColor(COL_DANGER)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            infoCol.addView(missedSub)
        }

        headerRow.addView(avatarView)
        headerRow.addView(infoCol)

        if (unseenMissedCount > 0) {
            val missedPill = TextView(this).apply {
                text = "📵 $unseenMissedCount"
                textSize = 11f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(Color.WHITE)
                background = pillDrawable(COL_DANGER, COL_DANGER)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(6) }
            }
            headerRow.addView(missedPill)
        }

        if (unreadCount > 0) {
            val unreadPill = TextView(this).apply {
                text = unreadCount.toString()
                textSize = 11f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(COL_BG)
                background = pillDrawable(COL_EMERALD, COL_EMERALD)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(8) }
            }
            headerRow.addView(unreadPill)
        }

        val chevronTv = TextView(this).apply {
            text = if (isExpanded) "▴" else "▾"
            textSize = 16f
            setTextColor(COL_SUBTEXT)
            setPadding(dp(6), dp(4), dp(4), dp(4))
        }
        headerRow.addView(chevronTv)
        card.addView(headerRow)

        // Expandable Row 2: Action buttons
        val actionContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (isExpanded) View.VISIBLE else View.GONE
        }
        val divider = View(this).apply {
            setBackgroundColor(COL_BORDER)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1),
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        }
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Direct 1:1 Chat Button ("💬 แชท" + Unread Badge)
        val chatBtn = Button(this).apply {
            text = if (unreadCount > 0) {
                AppLang.tr("💬 แชท ($unreadCount)", "💬 Chat ($unreadCount)")
            } else {
                AppLang.tr("💬 แชท", "💬 Chat")
            }
            isAllCaps = false
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(if (unreadCount > 0) COL_BG else COL_ACCENT)
            background = if (unreadCount > 0) {
                pillDrawable(COL_ACCENT, COL_ACCENT)
            } else {
                pillDrawable(COL_SURFACE_ALT, COL_ACCENT)
            }
            setPadding(dp(11), dp(9), dp(11), dp(9))
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { rightMargin = dp(8) }
            setOnClickListener { openDirectChat(contact) }
        }

        // Large Green "📞 โทร" Button
        val callBtn = Button(this).apply {
            text = AppLang.tr("📞 โทร", "📞 Call")
            isAllCaps = false
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = pillDrawable(COL_EMERALD, COL_EMERALD)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { rightMargin = dp(6) }
            setOnClickListener { dialContact(contact) }
        }

        // Overflow "⋮" Menu Button
        val moreBtn = Button(this).apply {
            text = "⋮"
            isAllCaps = false
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_SUBTEXT)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            minWidth = dp(36)
            minimumWidth = dp(36)
            minHeight = dp(38)
            minimumHeight = dp(38)
            setOnClickListener { view -> showContactOverflowMenu(view, contact) }
        }

        actionRow.addView(chatBtn)
        actionRow.addView(callBtn)
        actionRow.addView(moreBtn)
        actionContainer.addView(divider)
        actionContainer.addView(actionRow)
        card.addView(actionContainer)
        return card
    }

    private fun showContactOverflowMenu(anchor: View, contact: ContactSummary) {
        val isMuted = PeerPrefs.isPeerMuted(applicationContext, contact.peerFingerprint)
        val isBlocked = PeerPrefs.isPeerBlocked(applicationContext, contact.peerFingerprint)
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, AppLang.tr("✏️ เปลี่ยนชื่อเล่น", "✏️ Rename Nickname"))
        popup.menu.add(
            0,
            7,
            1,
            if (isMuted) {
                AppLang.tr("🔔 เปิดเสียงแจ้งเตือนเพื่อนนี้", "🔔 Unmute notifications")
            } else {
                AppLang.tr("🔕 ปิดเสียงแจ้งเตือนเพื่อนนี้", "🔕 Mute notifications")
            },
        )
        popup.menu.add(
            0,
            8,
            2,
            if (isBlocked) {
                AppLang.tr("✅ ปลดบล็อกเพื่อนนี้", "✅ Unblock peer")
            } else {
                AppLang.tr("🚫 บล็อกเพื่อนนี้", "🚫 Block peer")
            },
        )
        popup.menu.add(0, 2, 3, AppLang.tr("คัดลอก Fingerprint", "Copy Fingerprint"))
        popup.menu.add(0, 4, 4, AppLang.tr("🔐 ตรวจ Safety Number", "🔐 Verify Safety Number"))
        popup.menu.add(0, 5, 5, AppLang.tr("⏱️ ตั้งเวลาลบแชทอัตโนมัติ", "⏱️ Disappearing Messages"))
        popup.menu.add(0, 6, 6, AppLang.tr("🗑️ ล้างประวัติแชท", "🗑️ Clear Chat History"))
        popup.menu.add(0, 3, 7, AppLang.tr("ลบรายชื่อ", "Remove Contact"))
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showEditNicknameDialog(contact)
                2 -> {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(
                        ClipData.newPlainText(
                            "p2pecho fingerprint",
                            formatFingerprint(contact.peerFingerprint)
                        )
                    )
                    toast(AppLang.tr("คัดลอก Fingerprint แล้ว", "Fingerprint copied"))
                }
                3 -> confirmAndRemoveContact(contact)
                4 -> showSafetyNumberDialog(contact)
                5 -> showDisappearingMessagesDialog(contact)
                6 -> confirmAndClearPeerChatHistory(contact)
                7 -> togglePeerMute(contact)
                8 -> confirmAndToggleBlockPeer(contact)
            }
            true
        }
        popup.show()
    }

    private fun togglePeerMute(contact: ContactSummary) {
        val displayName = resolveContactDisplayName(contact)
        val nextMuted = !PeerPrefs.isPeerMuted(applicationContext, contact.peerFingerprint)
        PeerPrefs.setPeerMuted(applicationContext, contact.peerFingerprint, nextMuted)
        renderContactListFromCache()
        if (activeDirectChatContact?.peerFingerprint?.equals(
                contact.peerFingerprint,
                ignoreCase = true,
            ) == true
        ) {
            updateDirectChatSubBadge(contact.peerFingerprint)
        }
        toast(
            if (nextMuted) {
                AppLang.tr("ปิดเสียงแจ้งเตือนจาก $displayName แล้ว", "Muted notifications from $displayName")
            } else {
                AppLang.tr("เปิดเสียงแจ้งเตือนจาก $displayName แล้ว", "Unmuted notifications from $displayName")
            }
        )
    }

    private fun confirmAndToggleBlockPeer(contact: ContactSummary) {
        val displayName = resolveContactDisplayName(contact)
        val currentlyBlocked = PeerPrefs.isPeerBlocked(applicationContext, contact.peerFingerprint)
        if (currentlyBlocked) {
            PeerPrefs.setPeerBlocked(applicationContext, contact.peerFingerprint, false)
            renderContactListFromCache()
            syncDirectChatBlockedBanner()
            toast(AppLang.tr("ปลดบล็อก $displayName แล้ว", "Unblocked $displayName"))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("🚫 บล็อก $displayName?", "🚫 Block $displayName?"))
            .setMessage(
                AppLang.tr(
                    "เมื่อบล็อกแล้ว สายเรียกเข้า สายซ้อน และการแจ้งเตือนข้อความใหม่จาก \"$displayName\" จะถูกปฏิเสธและปิดกั้นโดยอัตโนมัติ",
                    "While blocked, incoming calls, call waiting, and message alerts from \"$displayName\" will be silently rejected and suppressed on this device.",
                )
            )
            .setPositiveButton(AppLang.tr("🚫 บล็อก", "🚫 Block")) { _, _ ->
                PeerPrefs.setPeerBlocked(applicationContext, contact.peerFingerprint, true)
                TalkEngineManager.clearUnread(contact.peerFingerprint)
                MissedCallStore.markSeenForPeer(applicationContext, contact.peerFingerprint)
                CallForegroundService.dismissMissedCallNotification(applicationContext, contact.peerFingerprint)
                refreshMissedCallsBanner()
                renderContactListFromCache()
                syncDirectChatBlockedBanner()
                toast(AppLang.tr("บล็อก $displayName แล้ว", "Blocked $displayName"))
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun showEditNicknameDialog(contact: ContactSummary) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(20), dp(18), dp(20), dp(12))
        }
        val titleTv = TextView(this).apply {
            text = AppLang.tr("✏️ เปลี่ยนชื่อเล่น", "✏️ Rename Nickname")
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            setPadding(0, 0, 0, dp(4))
        }
        val subTv = TextView(this).apply {
            text = AppLang.tr("ชื่อจริงของเพื่อน: ${contact.name}", "Peer's real name: ${contact.name}")
            textSize = 13f
            setTextColor(COL_SUBTEXT)
            setPadding(0, 0, 0, dp(12))
        }
        val input = makeEditText(
            AppLang.tr("พิมพ์ชื่อเล่นใหม่ (เว้นว่างเพื่อใช้ชื่อเดิม)", "Enter nickname (leave blank for original)"),
        ).apply {
            setText(resolveContactDisplayName(contact))
            setSelection(text.length)
        }
        container.addView(titleTv)
        container.addView(subTv)
        container.addView(input)

        val dialog = AlertDialog.Builder(this)
            .setView(container)
            .setPositiveButton(AppLang.tr("บันทึก", "Save")) { _, _ ->
                val newNick = input.text.toString().trim()
                val aliasArg = newNick.ifBlank { null }
                worker.execute {
                    val res = TalkEngineManager.renameContact(contact.peerFingerprint, aliasArg)
                    runOnUiThread {
                        when (res) {
                            is NativeTalkBridge.JniResult.Ok -> {
                                saveNicknameOverride(contact.peerFingerprint, newNick)
                                val updatedContact = res.data
                                if (activeDirectChatContact?.peerFingerprint?.equals(
                                        contact.peerFingerprint,
                                        ignoreCase = true,
                                    ) == true
                                ) {
                                    activeDirectChatContact = updatedContact
                                    directChatPeerTitleText.text = resolveContactDisplayName(updatedContact)
                                }
                                refreshContactsAsync()
                                toast(AppLang.tr("บันทึกชื่อเล่นแล้ว", "Nickname saved"))
                            }
                            is NativeTalkBridge.JniResult.Err -> {
                                toast(
                                    AppLang.tr(
                                        "บันทึกชื่อเล่นไม่สำเร็จ: ${res.error}",
                                        "Failed to rename nickname: ${res.error}",
                                    )
                                )
                            }
                        }
                    }
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawable(cardDrawable(COL_SURFACE, COL_BORDER, 16))
    }

    private fun confirmAndRemoveContact(contact: ContactSummary) {
        val displayName = resolveContactDisplayName(contact)
        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("ลบรายชื่อเพื่อน", "Remove Contact"))
            .setMessage(
                AppLang.tr(
                    "ต้องการลบ \"$displayName\" ออกจากรายชื่อหรือไม่?",
                    "Remove \"$displayName\" from your contacts?",
                )
            )
            .setPositiveButton(AppLang.tr("ลบรายชื่อ", "Remove")) { _, _ ->
                val handle = TalkEngineManager.engineHandle
                if (handle == 0L) return@setPositiveButton
                worker.execute {
                    val res = NativeTalkBridge.parseObjectEnvelope(
                        NativeTalkBridge.nativeRemoveContact(handle, contact.peerFingerprint)
                    )
                    runOnUiThread {
                        when (res) {
                            is NativeTalkBridge.JniResult.Ok -> {
                                saveNicknameOverride(contact.peerFingerprint, "")
                                PeerPrefs.clearForPeer(applicationContext, contact.peerFingerprint)
                                toast(AppLang.tr("ลบ $displayName แล้ว", "Removed $displayName"))
                                refreshContactsAsync()
                            }
                            is NativeTalkBridge.JniResult.Err -> {
                                toast(
                                    AppLang.tr(
                                        "ลบรายชื่อไม่สำเร็จ: ${res.error}",
                                        "Failed to remove contact: ${res.error}",
                                    )
                                )
                            }
                        }
                    }
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    // -------------------------------------------------------------------------
    // Task I3: "+ เพิ่มเพื่อน" Dialog (Camera QR / Gallery QR / Paste ECHO1.)
    // -------------------------------------------------------------------------
    private fun handleIncomingEcho1CodeFromPicker(qrText: String) {
        val dialog = activeAddFriendDialog
        val input = activeDialogEcho1Input
        if (dialog != null && dialog.isShowing && input != null) {
            input.setText(qrText)
            input.setSelection(qrText.length)
        } else {
            showAddFriendDialog(prefillEcho1 = qrText)
        }
    }

    private fun showAddFriendDialog(prefillEcho1: String? = null) {
        activeAddFriendDialog?.dismiss()

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(18), dp(18), dp(18), dp(16))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val titleTv = TextView(this).apply {
            text = AppLang.tr("+ เพิ่มเพื่อน", "+ Add Friend")
            textSize = 19f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeXBtn = Button(this).apply {
            text = "✕"
            isAllCaps = false
            textSize = 15f
            setTextColor(COL_SUBTEXT)
            setBackgroundColor(Color.TRANSPARENT)
            minWidth = dp(36)
            minimumWidth = dp(36)
            minHeight = dp(36)
            minimumHeight = dp(36)
            setOnClickListener { activeAddFriendDialog?.dismiss() }
        }
        headerRow.addView(titleTv)
        headerRow.addView(closeXBtn)
        container.addView(headerRow)

        // 3 Channel Buttons
        val cameraBtn = makeChannelOptionButton(AppLang.tr("📷 สแกน QR ด้วยกล้อง", "📷 Scan QR with Camera")) {
            scanQrLauncher.launch(Intent(this, ScanQrActivity::class.java))
        }
        val galleryBtn = makeChannelOptionButton(AppLang.tr("🖼️ เลือกรูป QR จากเครื่อง", "🖼️ Pick QR from Gallery")) {
            pickGalleryQrLauncher.launch("image/*")
        }
        val pasteBtn = makeChannelOptionButton(AppLang.tr("📋 วางโค้ด ECHO1.", "📋 Paste ECHO1. Code")) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            if (!clipText.isNullOrEmpty()) {
                activeDialogEcho1Input?.setText(clipText)
                activeDialogEcho1Input?.setSelection(clipText.length)
            } else {
                activeDialogEcho1Input?.requestFocus()
                toast(
                    AppLang.tr(
                        "คลิปบอร์ดว่าง — พิมพ์หรือวางโค้ดในช่องด้านล่างได้",
                        "Clipboard is empty — type or paste the code below",
                    )
                )
            }
        }

        container.addView(cameraBtn)
        container.addView(galleryBtn)
        container.addView(pasteBtn)

        // Decoded Peer Preview Banner
        val decodedPreviewTv = TextView(this).apply {
            text = AppLang.tr(
                "เลือกช่องทางด้านบน หรือวางโค้ด ECHO1. ด้านล่าง",
                "Choose an option above or paste an ECHO1. code below",
            )
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_SUBTEXT)
            background = cardDrawable(COL_SURFACE_ALT, COL_BORDER, 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(10)
            }
        }
        container.addView(decodedPreviewTv)

        val echo1Input = makeEditText(AppLang.tr("โค้ด ECHO1.<payload>", "ECHO1.<payload> code")).apply {
            minLines = 2
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        container.addView(echo1Input)

        val aliasInput = makeEditText(AppLang.tr("ชื่อเล่น (ไม่บังคับ)", "Nickname (optional)")).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        container.addView(aliasInput)

        val noteInput = makeEditText(AppLang.tr("ข้อความทักทายสั้นๆ (ไม่บังคับ, ≤120 ตัวอักษร)", "Short greeting note (optional, ≤120 chars)")).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
        }
        container.addView(noteInput)

        val sendPairReqBtn = Button(this).apply {
            text = AppLang.tr("📨 บันทึก & ส่งคำขอจับคู่ 1 ทาง", "📨 Save & Send 1-Way Request")
            isAllCaps = false
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = cardDrawable(COL_ACCENT, COL_ACCENT, 12)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        container.addView(sendPairReqBtn)

        val saveFriendBtn = Button(this).apply {
            text = AppLang.tr("💾 บันทึกเพื่อนอย่างเดียว (QR 2 ทาง)", "💾 Save Contact Only (2-Way QR)")
            isAllCaps = false
            textSize = 13.5f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = cardDrawable(COL_EMERALD, COL_EMERALD, 12)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        container.addView(saveFriendBtn)

        fun updateEcho1Preview(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                decodedPreviewTv.text = AppLang.tr(
                    "เลือกช่องทางด้านบน หรือวางโค้ด ECHO1. ด้านล่าง",
                    "Choose an option above or paste an ECHO1. code below",
                )
                decodedPreviewTv.setTextColor(COL_SUBTEXT)
                decodedPreviewTv.background = cardDrawable(COL_SURFACE_ALT, COL_BORDER, 10)
                return
            }
            val parsed = parseEcho1Preview(trimmed)
            if (parsed != null) {
                val fpShort = if (parsed.fingerprintHex.length >= 16) {
                    "${parsed.fingerprintHex.take(8)}…${parsed.fingerprintHex.takeLast(8)}"
                } else {
                    parsed.fingerprintHex
                }
                decodedPreviewTv.text = AppLang.tr(
                    "✓ พบเพื่อน: ${parsed.name} (FP: $fpShort)",
                    "✓ Found peer: ${parsed.name} (FP: $fpShort)",
                )
                decodedPreviewTv.setTextColor(COL_EMERALD)
                decodedPreviewTv.background = cardDrawable(COL_EMERALD_BG, COL_EMERALD, 10)
            } else if (trimmed.startsWith(ScanQrActivity.TALK1_PREFIX)) {
                decodedPreviewTv.text = AppLang.tr(
                    "⚠️ รูปแบบโค้ด ECHO1. ไม่สมบูรณ์",
                    "⚠️ Incomplete ECHO1. code format",
                )
                decodedPreviewTv.setTextColor(COL_AMBER)
                decodedPreviewTv.background = cardDrawable(COL_SURFACE_ALT, COL_AMBER, 10)
            } else {
                decodedPreviewTv.text = AppLang.tr(
                    "⚠️ โค้ดต้องขึ้นต้นด้วย ECHO1.",
                    "⚠️ Code must start with ECHO1.",
                )
                decodedPreviewTv.setTextColor(COL_DANGER)
                decodedPreviewTv.background = cardDrawable(COL_SURFACE_ALT, COL_DANGER, 10)
            }
        }

        echo1Input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateEcho1Preview(s?.toString().orEmpty())
            }
        })

        if (!prefillEcho1.isNullOrBlank()) {
            echo1Input.setText(prefillEcho1)
            updateEcho1Preview(prefillEcho1)
        }

        scroll.addView(container)

        val dialog = AlertDialog.Builder(this)
            .setView(scroll)
            .create()

        sendPairReqBtn.setOnClickListener {
            val code = echo1Input.text.toString().trim()
            val alias = aliasInput.text.toString().trim().ifEmpty { null }
            val note = noteInput.text.toString().trim().take(120).ifEmpty { null }
            if (code.isEmpty()) {
                toast(AppLang.tr("กรุณาสแกน QR หรือวางโค้ด ECHO1. ก่อน", "Please scan a QR or paste an ECHO1. code first"))
                return@setOnClickListener
            }
            val handle = TalkEngineManager.engineHandle
            if (handle == 0L) {
                toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
                return@setOnClickListener
            }
            sendPairReqBtn.isEnabled = false
            saveFriendBtn.isEnabled = false
            worker.execute {
                val res = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeSendPairRequest(handle, code, alias, note)
                )
                runOnUiThread {
                    sendPairReqBtn.isEnabled = true
                    saveFriendBtn.isEnabled = true
                    when (res) {
                        is NativeTalkBridge.JniResult.Ok -> {
                            val status = res.data.optString("status", "")
                            val sas = res.data.optString("sas", "")
                            val peerName = res.data.optString("peerName", "")
                            if (status == "pending" || status == "already_paired") {
                                dialog.dismiss()
                                refreshContactsAsync()
                                val title = if (status == "already_paired") {
                                    AppLang.tr("จับคู่กันแล้ว · $peerName", "Already Paired · $peerName")
                                } else {
                                    AppLang.tr("ส่งคำขอจับคู่แล้ว · $peerName", "Pair Request Sent · $peerName")
                                }
                                AlertDialog.Builder(this)
                                    .setTitle(title)
                                    .setMessage(
                                        AppLang.tr(
                                            "กรุณาเทียบรหัสยืนยันตัวตน (SAS) กับปลายทางก่อนกดรับ:\n\nSAS: $sas",
                                            "Compare this verification code (SAS) with your peer before they approve:\n\nSAS: $sas",
                                        )
                                    )
                                    .setPositiveButton(AppLang.tr("ตกลง", "OK"), null)
                                    .show()
                            } else {
                                toast(AppLang.tr("ปลายทางกล่องคำขอเต็ม ($status)", "Peer request inbox full ($status)"))
                            }
                        }
                        is NativeTalkBridge.JniResult.Err -> {
                            toast(AppLang.tr("ส่งคำขอไม่สำเร็จ: ${res.error}", "Failed to send request: ${res.error}"))
                        }
                    }
                }
            }
        }

        saveFriendBtn.setOnClickListener {
            val code = echo1Input.text.toString().trim()
            val alias = aliasInput.text.toString().trim().ifEmpty { null }
            if (code.isEmpty()) {
                toast(
                    AppLang.tr(
                        "กรุณาสแกน QR หรือวางโค้ด ECHO1. ก่อน",
                        "Please scan a QR or paste an ECHO1. code first",
                    )
                )
                return@setOnClickListener
            }
            val handle = TalkEngineManager.engineHandle
            if (handle == 0L) {
                toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
                return@setOnClickListener
            }
            saveFriendBtn.isEnabled = false
            worker.execute {
                val res = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativePairAdd(handle, code, alias)
                )
                runOnUiThread {
                    saveFriendBtn.isEnabled = true
                    when (res) {
                        is NativeTalkBridge.JniResult.Ok -> {
                            val added = ContactSummary.fromJson(res.data)
                            if (!alias.isNullOrBlank()) {
                                saveNicknameOverride(added.peerFingerprint, alias)
                            }
                            dialog.dismiss()
                            toast(AppLang.tr("เพิ่มเพื่อน ${added.effectiveName} แล้ว", "Added ${added.effectiveName}"))
                            refreshContactsAsync()
                        }
                        is NativeTalkBridge.JniResult.Err -> {
                            toast(AppLang.tr("เพิ่มเพื่อนไม่สำเร็จ: ${res.error}", "Failed to add friend: ${res.error}"))
                        }
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            if (activeAddFriendDialog === dialog) {
                activeAddFriendDialog = null
                activeDialogEcho1Input = null
                activeDialogAliasInput = null
            }
        }

        activeAddFriendDialog = dialog
        activeDialogEcho1Input = echo1Input
        activeDialogAliasInput = aliasInput

        dialog.show()
        dialog.window?.setBackgroundDrawable(cardDrawable(COL_SURFACE, COL_BORDER, 16))
    }

    private fun makeChannelOptionButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            setOnClickListener { onClick() }
        }

    private fun parseEcho1Preview(encoded: String): DecodedEcho1Preview? {
        val trimmed = encoded.trim()
        if (!trimmed.startsWith(ScanQrActivity.TALK1_PREFIX)) return null
        val payloadB64 = trimmed.removePrefix(ScanQrActivity.TALK1_PREFIX)
        if (payloadB64.isEmpty()) return null
        return try {
            val raw = Base64.decode(
                payloadB64,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            // v(1) + psk(32) + peer_fp(32) + endpoint_id(32) + has_addr(1) + name_len(2) = 100
            if (raw.size < 100) return null
            if (raw[0] != 1.toByte()) return null

            val fpHex = buildString(64) {
                for (i in 33 until 65) {
                    append(String.format(Locale.US, "%02x", raw[i].toInt() and 0xFF))
                }
            }

            var pos = 97
            val hasAddr = raw[pos].toInt() and 0xFF
            pos += 1
            when (hasAddr) {
                0x00 -> Unit
                0x01 -> {
                    if (pos + 2 > raw.size) return null
                    val addrLen = ((raw[pos].toInt() and 0xFF) shl 8) or (raw[pos + 1].toInt() and 0xFF)
                    pos += 2
                    if (addrLen == 0 || pos + addrLen > raw.size) return null
                    pos += addrLen
                }
                else -> return null
            }

            if (pos + 2 > raw.size) return null
            val nameLen = ((raw[pos].toInt() and 0xFF) shl 8) or (raw[pos + 1].toInt() and 0xFF)
            pos += 2
            if (pos + nameLen != raw.size) return null
            val name = String(raw, pos, nameLen, Charsets.UTF_8)
            DecodedEcho1Preview(name = name, fingerprintHex = fpHex)
        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // Tab 1: QR ของฉัน (Clean QR Card + Collapsible Advanced Section)
    // -------------------------------------------------------------------------
    private fun buildMyQrPage(): ScrollView {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }

        // Main Clean QR Card
        val mainQrCard = makeCard().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }

        val yourNameLabel = TextView(this).apply {
            text = AppLang.tr("ชื่อของคุณ", "Your Name")
            textSize = 12f
            setTextColor(COL_SUBTEXT)
            gravity = Gravity.CENTER
        }
        mainQrCard.addView(yourNameLabel)

        meNameText = TextView(this).apply {
            text = AppLang.tr("กำลังโหลด...", "Loading...")
            textSize = 22f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(14))
        }
        mainQrCard.addView(meNameText)

        // Large Crisp QR Frame
        val qrFrame = FrameLayout(this).apply {
            background = cardDrawable(Color.WHITE, COL_BORDER, 16)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(dp(260), dp(260)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        }
        meQrImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = AppLang.tr("QR Code ของฉัน (ECHO1.)", "My QR Code (ECHO1.)")
        }
        qrFrame.addView(meQrImageView)
        mainQrCard.addView(qrFrame)

        val scanHint = TextView(this).apply {
            text = AppLang.tr(
                "ให้เพื่อนสแกน QR นี้ หรือส่งโค้ดเพื่อเชื่อมต่อแบบเข้ารหัส",
                "Have your friend scan this QR or share your code for encrypted pairing",
            )
            textSize = 12f
            setTextColor(COL_SUBTEXT)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        }
        mainQrCard.addView(scanHint)

        // Copy & Share Row
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val copyBtn = makeActionButton(AppLang.tr("📋 คัดลอกโค้ด", "📋 Copy Code"), COL_ACCENT, COL_BG).apply {
            textSize = 14f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
            setOnClickListener {
                val code = currentIdentity?.echo1 ?: return@setOnClickListener
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("p2pecho pairing code", code))
                toast(AppLang.tr("คัดลอกโค้ด ECHO1. แล้ว", "ECHO1. code copied"))
            }
        }
        val shareBtn = makeActionButton(AppLang.tr("📤 แชร์", "📤 Share"), COL_SURFACE_ALT, COL_TEXT).apply {
            textSize = 14f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val code = currentIdentity?.echo1 ?: return@setOnClickListener
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "p2pecho PQ-Hybrid Pairing Code")
                    putExtra(Intent.EXTRA_TEXT, code)
                }
                startActivity(Intent.createChooser(sendIntent, AppLang.tr("แชร์โค้ด ECHO1.", "Share ECHO1. Code")))
            }
        }
        btnRow.addView(copyBtn)
        btnRow.addView(shareBtn)
        mainQrCard.addView(btnRow)
        col.addView(mainQrCard)
        col.addView(buildPairRequestModeCard())

        // Collapsible "🔑 รายละเอียดคีย์ตัวตน (Key Details)" Card (Identity only)
        val keyDetailsCard = makeCard()
        val keyDetailsHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        val keyDetailsTitle = TextView(this).apply {
            text = AppLang.tr("🔑 รายละเอียดคีย์ตัวตน (Key Details)", "🔑 Identity Key Details")
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        keyDetailsChevronText = TextView(this).apply {
            text = "▸"
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_SUBTEXT)
        }
        keyDetailsHeaderRow.addView(keyDetailsTitle)
        keyDetailsHeaderRow.addView(keyDetailsChevronText)
        keyDetailsCard.addView(keyDetailsHeaderRow)

        keyDetailsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(12), 0, 0)
        }

        keyDetailsContainer.addView(makeFieldLabel("Hybrid Fingerprint (Ed25519 + ML-DSA-65)"))
        meFingerprintText = TextView(this).apply {
            text = "--"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_EMERALD)
            setTextIsSelectable(true)
            setPadding(0, dp(2), 0, dp(10))
        }
        keyDetailsContainer.addView(meFingerprintText)

        keyDetailsContainer.addView(makeFieldLabel("iroh Endpoint ID"))
        meEndpointText = TextView(this).apply {
            text = "--"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_SUBTEXT)
            setTextIsSelectable(true)
            setPadding(0, dp(2), 0, dp(10))
        }
        keyDetailsContainer.addView(meEndpointText)

        keyDetailsContainer.addView(makeFieldLabel(AppLang.tr("โค้ด ECHO1. ตัวเต็ม", "Full ECHO1. Code")))
        meEcho1CodeText = TextView(this).apply {
            text = "ECHO1.--"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_TEXT)
            setTextIsSelectable(true)
            background = cardDrawable(COL_SURFACE_ALT, COL_BORDER, 10)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(12)
            }
        }
        keyDetailsContainer.addView(meEcho1CodeText)

        keyDetailsContainer.addView(
            makeFieldLabel(
                AppLang.tr(
                    "เปลี่ยนชื่อและสร้างกุญแจใหม่ (รีเซ็ตตัวตน)",
                    "Change Display Name & Regenerate Key (Resets ID)",
                )
            )
        )
        val renameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        renameInput = makeEditText(AppLang.tr("ชื่อใหม่ (เช่น Sutipong)", "New name (e.g. Alice)")).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        val regenBtn = makeActionButton(AppLang.tr("สร้าง ID ใหม่", "Regenerate ID"), COL_SURFACE_ALT, COL_AMBER).apply {
            setOnClickListener { confirmAndRegenerateIdentity() }
        }
        renameRow.addView(renameInput)
        renameRow.addView(regenBtn)
        keyDetailsContainer.addView(renameRow)

        keyDetailsHeaderRow.setOnClickListener {
            keyDetailsExpanded = !keyDetailsExpanded
            keyDetailsContainer.visibility = if (keyDetailsExpanded) View.VISIBLE else View.GONE
            keyDetailsChevronText.text = if (keyDetailsExpanded) "▾" else "▸"
        }

        keyDetailsCard.addView(keyDetailsContainer)
        col.addView(keyDetailsCard)

        scroll.addView(col)
        return scroll
    }

    // -------------------------------------------------------------------------
    // Tab 2: ตั้งค่า (5-Card Settings with Scope Badges)
    // -------------------------------------------------------------------------
    private fun makeSettingsCard(
        title: String,
        scopeBadgeText: String,
        isProfileScoped: Boolean,
    ): Pair<LinearLayout, TextView> {
        val card = makeCard()
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        val titleTv = TextView(this).apply {
            text = title
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        val badgeTv = TextView(this).apply {
            text = scopeBadgeText
            textSize = 10.5f
            setTypeface(Typeface.DEFAULT_BOLD)
            maxLines = 1
            setPadding(dp(8), dp(3), dp(8), dp(3))
            if (isProfileScoped) {
                background = pillDrawable(COL_EMERALD_BG, COL_EMERALD)
                setTextColor(COL_EMERALD)
            } else {
                background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
                setTextColor(COL_SUBTEXT)
            }
        }
        headerRow.addView(titleTv)
        headerRow.addView(badgeTv)
        card.addView(headerRow)
        return card to titleTv
    }

    private fun updateSettingsProfileScopeLabels() {
        val activeMeta = ProfileStore.getActiveProfile(applicationContext)
        val label = ProfileStore.displayLabel(activeMeta)
        if (::settingsProfileDataTitle.isInitialized) {
            settingsProfileDataTitle.text = AppLang.tr(
                "💾 ข้อมูลและไฟล์สำรอง · $label",
                "💾 Backup & Storage · $label",
            )
        }
        if (::settingsCustomRelayScopeHint.isInitialized) {
            settingsCustomRelayScopeHint.text = AppLang.tr(
                "Custom Relay ผูกเฉพาะโปรไฟล์ \"$label\"",
                "Custom Relay applies only to \"$label\"",
            )
        }
    }

    private fun buildSettingsPage(): ScrollView {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }

        val allProfilesBadge = AppLang.tr("ทั้งเครื่อง", "All Profiles")
        val thisProfileBadge = AppLang.tr("เฉพาะโปรไฟล์นี้", "This Profile")

        // Card 1: ความเป็นส่วนตัวและความปลอดภัย (All Profiles)
        val (privacyCard, _) = makeSettingsCard(
            AppLang.tr("🛡️ ความเป็นส่วนตัวและความปลอดภัย", "🛡️ Privacy & Security"),
            allProfilesBadge,
            isProfileScoped = false,
        )
        appLockSettingBtn = makeActionButton(
            formatAppLockButtonLabel(),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { showAppLockSettingsDialog() }
        }
        privacyCard.addView(appLockSettingBtn)

        screenSecuritySettingBtn = makeActionButton(
            formatScreenSecurityButtonLabel(),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            setOnClickListener { toggleScreenSecuritySetting() }
        }
        privacyCard.addView(screenSecuritySettingBtn)

        stripImageExifSettingBtn = makeActionButton(
            formatStripImageExifButtonLabel(),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            setOnClickListener { toggleStripImageExifSetting() }
        }
        privacyCard.addView(stripImageExifSettingBtn)

        // Card: เสียงเรียกเข้า & เสียงรอสาย (Global / Current Profile)
        val (soundCard, _) = makeSettingsCard(
            AppLang.tr("🔔 เสียงเรียกเข้า & เสียงรอสาย", "🔔 Ringtone & Caller Tune"),
            AppLang.tr("ปรับได้ต่อโปรไฟล์", "Global / Profile"),
            isProfileScoped = false,
        )
        val scopeBtn = makeActionButton("", COL_SURFACE_ALT, COL_ACCENT).apply {
            textSize = 12.5f
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val ringtoneSummary = TextView(this).apply {
            setTextColor(COL_SUBTEXT)
            textSize = 12f
            setPadding(0, dp(8), 0, dp(4))
        }
        val ringtoneRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val pickRtBtn = makeActionButton(
            AppLang.tr("🎵 เลือกเสียงเรียกเข้า", "🎵 Ringtone"),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 12f
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val previewRtBtn = makeActionButton(
            AppLang.tr("▶ ทดลองฟัง", "▶ Preview"),
            COL_SURFACE_ALT,
            COL_TEXT,
        ).apply {
            textSize = 12f
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        ringtoneRow.addView(pickRtBtn)
        ringtoneRow.addView(previewRtBtn)

        val vibBtn = makeActionButton("", COL_SURFACE_ALT, COL_TEXT).apply {
            textSize = 12f
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }

        val ctSummary = TextView(this).apply {
            setTextColor(COL_SUBTEXT)
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        }
        val ctRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val pickCtBtn = makeActionButton(
            AppLang.tr("🎶 เลือกเพลงรอสาย", "🎶 Caller Tune"),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 12f
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val previewCtBtn = makeActionButton(
            AppLang.tr("▶ ฟัง", "▶ Play"),
            COL_SURFACE_ALT,
            COL_TEXT,
        ).apply {
            textSize = 12f
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
        }
        val clearCtBtn = makeActionButton(
            AppLang.tr("ล้าง", "Clear"),
            COL_SURFACE_ALT,
            COL_DANGER,
        ).apply {
            textSize = 12f
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        ctRow.addView(pickCtBtn)
        ctRow.addView(previewCtBtn)
        ctRow.addView(clearCtBtn)

        val rbSummary = TextView(this).apply {
            setTextColor(COL_SUBTEXT)
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        }
        val rbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val pickRbBtn = makeActionButton(
            AppLang.tr("📞 เสียงรอสายเริ่มต้น", "📞 Default Ringback"),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 12f
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val previewRbBtn = makeActionButton(
            AppLang.tr("▶ ทดลองฟัง", "▶ Preview"),
            COL_SURFACE_ALT,
            COL_TEXT,
        ).apply {
            textSize = 12f
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        rbRow.addView(pickRbBtn)
        rbRow.addView(previewRbBtn)

        val remoteCtToggleBtn = makeActionButton("", COL_SURFACE_ALT, COL_TEXT).apply {
            textSize = 12f
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }

        val refreshSoundUi = {
            val scope = soundSettingsScope
            val isGlobal = scope == SoundPrefs.GLOBAL_SCOPE
            scopeBtn.text = if (isGlobal) {
                AppLang.tr("ขอบเขต: ค่ากลางทั้งแอป (แตะเพื่อสลับ)", "Scope: Global (tap to switch)")
            } else {
                AppLang.tr("ขอบเขต: เฉพาะโปรไฟล์ปัจจุบัน (แตะเพื่อสลับ)", "Scope: Current Profile (tap to switch)")
            }
            val rtCfg = SoundPrefs.getRingtoneConfig(applicationContext, scope)
            val rtLabel = when (rtCfg.mode) {
                SoundPrefs.RINGTONE_SYSTEM -> AppLang.tr("เสียงเริ่มต้นของเครื่อง", "System Default")
                SoundPrefs.RINGTONE_SYSTEM_PICKER -> rtCfg.label.ifBlank { AppLang.tr("เสียงจากระบบ", "System Tone") }
                SoundPrefs.RINGTONE_BUILTIN_ECHO -> "Echo Chime"
                SoundPrefs.RINGTONE_BUILTIN_CLASSIC -> "Classic Ring"
                SoundPrefs.RINGTONE_BUILTIN_PULSE -> "Digital Pulse"
                SoundPrefs.RINGTONE_CUSTOM_FILE -> rtCfg.label.ifBlank { AppLang.tr("ไฟล์เสียงกำหนดเอง", "Custom File") }
                SoundPrefs.RINGTONE_SILENT -> AppLang.tr("เงียบ", "Silent")
                else -> rtCfg.mode
            }
            if (isImportingRingtone && importingRingtoneScope == scope) {
                ringtoneSummary.text = AppLang.tr(
                    "⏳ กำลังนำเข้าเสียงเรียกเข้า...",
                    "⏳ Importing ringtone...",
                )
                ringtoneSummary.setTextColor(COL_ACCENT)
                pickRtBtn.isEnabled = false
                previewRtBtn.isEnabled = false
            } else {
                ringtoneSummary.text = AppLang.tr("เสียงเรียกเข้า: $rtLabel", "Ringtone: $rtLabel")
                ringtoneSummary.setTextColor(COL_SUBTEXT)
                pickRtBtn.isEnabled = true
                previewRtBtn.isEnabled = true
            }
            vibBtn.text = if (rtCfg.vibrateEnabled) {
                AppLang.tr("📳 สั่นเมื่อมีสายเข้า: เปิด", "📳 Vibrate on incoming: ON")
            } else {
                AppLang.tr("📳 สั่นเมื่อมีสายเข้า: ปิด", "📳 Vibrate on incoming: OFF")
            }
            val ctCfg = SoundPrefs.getCallerTuneConfig(applicationContext, scope)
            if (isConvertingCallerTune && convertingCallerTuneScope == scope) {
                ctSummary.text = AppLang.tr(
                    "⏳ กำลังแปลงเพลงรอสาย... ${convertingCallerTunePct}% (${convertingCallerTuneSec}s)",
                    "⏳ Converting caller tune... ${convertingCallerTunePct}% (${convertingCallerTuneSec}s)",
                )
                ctSummary.setTextColor(COL_ACCENT)
                pickCtBtn.text = AppLang.tr("⏳ กำลังแปลง...", "⏳ Converting...")
                pickCtBtn.isEnabled = false
                previewCtBtn.isEnabled = false
                clearCtBtn.isEnabled = false
            } else {
                ctSummary.text = if (ctCfg.enabled && ctCfg.pcmPath.isNotBlank()) {
                    AppLang.tr(
                        "เพลงรอสายของคุณ: ${ctCfg.label} (${ctCfg.durationSec}s)",
                        "My Caller Tune: ${ctCfg.label} (${ctCfg.durationSec}s)",
                    )
                } else {
                    AppLang.tr("เพลงรอสายของคุณ: ปิด (ผู้โทรได้ยินเสียงปกติ)", "My Caller Tune: Off (default ringback)")
                }
                ctSummary.setTextColor(COL_SUBTEXT)
                pickCtBtn.text = AppLang.tr("🎶 เลือกเพลงรอสาย", "🎶 Caller Tune")
                pickCtBtn.isEnabled = true
                previewCtBtn.isEnabled = true
                clearCtBtn.isEnabled = true
            }
            val rbMode = SoundPrefs.getRingbackMode(applicationContext, scope)
            val rbLabel = when (rbMode) {
                SoundPrefs.RINGBACK_ECHO_SOFT -> "Echo Soft"
                SoundPrefs.RINGBACK_PULSE -> "Pulse"
                SoundPrefs.RINGBACK_SILENT -> AppLang.tr("เงียบ", "Silent")
                else -> "Classic"
            }
            rbSummary.text = AppLang.tr("เสียงรอสายตอนโทรออก: $rbLabel", "Default Ringback: $rbLabel")
            val playRemote = SoundPrefs.isPlayRemoteCallerTuneEnabledForScope(applicationContext, scope)
            remoteCtToggleBtn.text = if (playRemote) {
                AppLang.tr("🎧 เล่นเพลงรอสายจากปลายทาง: เปิด", "🎧 Play remote caller tune: ON")
            } else {
                AppLang.tr("🎧 เล่นเพลงรอสายจากปลายทาง: ปิด", "🎧 Play remote caller tune: OFF")
            }
            val pk = CallSoundController.currentPreviewKind
            previewRtBtn.text = if (pk == CallSoundController.PreviewKind.RINGTONE) {
                AppLang.tr("⏹ หยุด", "⏹ Stop")
            } else {
                AppLang.tr("▶ ทดลองฟัง", "▶ Preview")
            }
            previewCtBtn.text = if (pk == CallSoundController.PreviewKind.CALLER_TUNE) {
                AppLang.tr("⏹ หยุด", "⏹ Stop")
            } else {
                AppLang.tr("▶ ฟัง", "▶ Play")
            }
            previewRbBtn.text = if (pk == CallSoundController.PreviewKind.RINGBACK) {
                AppLang.tr("⏹ หยุด", "⏹ Stop")
            } else {
                AppLang.tr("▶ ทดลองฟัง", "▶ Preview")
            }
        }
        CallSoundController.onPreviewStateChanged = { _ -> refreshSoundUi() }
        soundCardRefreshFn = refreshSoundUi
        refreshSoundUi()

        scopeBtn.setOnClickListener {
            soundSettingsScope = if (soundSettingsScope == SoundPrefs.GLOBAL_SCOPE) {
                TalkEngineManager.activeProfileId
            } else {
                SoundPrefs.GLOBAL_SCOPE
            }
            refreshSoundUi()
        }
        pickRtBtn.setOnClickListener {
            val labels = arrayOf(
                AppLang.tr("เสียงเริ่มต้นของเครื่อง", "System Default"),
                AppLang.tr("เลือกจากรายการระบบ...", "System Ringtone Picker..."),
                "Built-in: Echo Chime",
                "Built-in: Classic Ring",
                "Built-in: Digital Pulse",
                AppLang.tr("เลือกไฟล์เสียงจากเครื่อง...", "Pick Audio File..."),
                AppLang.tr("เงียบ", "Silent"),
            )
            AlertDialog.Builder(this)
                .setTitle(AppLang.tr("เลือกเสียงเรียกเข้า", "Choose Ringtone"))
                .setItems(labels) { _, which ->
                    val scope = soundSettingsScope
                    when (which) {
                        0 -> {
                            if (scope != SoundPrefs.GLOBAL_SCOPE) SoundPrefs.setProfileOverride(applicationContext, scope, true)
                            SoundPrefs.setRingtoneConfig(applicationContext, scope, SoundPrefs.RINGTONE_SYSTEM)
                            refreshSoundUi()
                        }
                        1 -> {
                            val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
                            }
                            pickSystemRingtoneLauncher.launch(intent)
                        }
                        2 -> {
                            if (scope != SoundPrefs.GLOBAL_SCOPE) SoundPrefs.setProfileOverride(applicationContext, scope, true)
                            SoundPrefs.setRingtoneConfig(applicationContext, scope, SoundPrefs.RINGTONE_BUILTIN_ECHO)
                            refreshSoundUi()
                        }
                        3 -> {
                            if (scope != SoundPrefs.GLOBAL_SCOPE) SoundPrefs.setProfileOverride(applicationContext, scope, true)
                            SoundPrefs.setRingtoneConfig(applicationContext, scope, SoundPrefs.RINGTONE_BUILTIN_CLASSIC)
                            refreshSoundUi()
                        }
                        4 -> {
                            if (scope != SoundPrefs.GLOBAL_SCOPE) SoundPrefs.setProfileOverride(applicationContext, scope, true)
                            SoundPrefs.setRingtoneConfig(applicationContext, scope, SoundPrefs.RINGTONE_BUILTIN_PULSE)
                            refreshSoundUi()
                        }
                        5 -> pickRingtoneFileLauncher.launch(arrayOf("audio/*"))
                        6 -> {
                            if (scope != SoundPrefs.GLOBAL_SCOPE) SoundPrefs.setProfileOverride(applicationContext, scope, true)
                            SoundPrefs.setRingtoneConfig(applicationContext, scope, SoundPrefs.RINGTONE_SILENT)
                            refreshSoundUi()
                        }
                    }
                }
                .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
                .show()
        }
        previewRtBtn.setOnClickListener {
            val cfg = SoundPrefs.getRingtoneConfig(applicationContext, soundSettingsScope)
            if (cfg.mode == SoundPrefs.RINGTONE_SILENT &&
                CallSoundController.currentPreviewKind != CallSoundController.PreviewKind.RINGTONE
            ) {
                toast(AppLang.tr("เสียงเรียกเข้าถูกตั้งเป็นเงียบ", "Ringtone is set to Silent"))
                return@setOnClickListener
            }
            CallSoundController.togglePreviewRingtone(applicationContext, cfg)
            refreshSoundUi()
        }
        vibBtn.setOnClickListener {
            val scope = soundSettingsScope
            val cur = SoundPrefs.getRingtoneConfig(applicationContext, scope).vibrateEnabled
            if (scope != SoundPrefs.GLOBAL_SCOPE) SoundPrefs.setProfileOverride(applicationContext, scope, true)
            SoundPrefs.setVibrateEnabled(applicationContext, scope, !cur)
            refreshSoundUi()
        }
        pickCtBtn.setOnClickListener {
            pickCallerTuneFileLauncher.launch(arrayOf("audio/*"))
        }
        previewCtBtn.setOnClickListener {
            if (isConvertingCallerTune) {
                toast(
                    AppLang.tr(
                        "กำลังแปลงเพลงรอสายอยู่ กรุณารอสักครู่...",
                        "Converting caller tune, please wait...",
                    )
                )
                return@setOnClickListener
            }
            if (CallSoundController.currentPreviewKind == CallSoundController.PreviewKind.CALLER_TUNE) {
                CallSoundController.stopPreview()
                refreshSoundUi()
                return@setOnClickListener
            }
            val cfg = SoundPrefs.getCallerTuneConfig(applicationContext, soundSettingsScope)
            if (cfg.enabled && cfg.pcmPath.isNotBlank()) {
                CallSoundController.togglePreviewCallerTunePcm(cfg.pcmPath)
                refreshSoundUi()
            } else {
                toast(AppLang.tr("ยังไม่ได้ตั้งเพลงรอสาย", "No caller tune set"))
            }
        }
        clearCtBtn.setOnClickListener {
            SoundPrefs.clearCallerTune(applicationContext, soundSettingsScope)
            refreshSoundUi()
            toast(AppLang.tr("ล้างเพลงรอสายแล้ว", "Caller tune cleared"))
        }
        pickRbBtn.setOnClickListener {
            val labels = arrayOf("Classic", "Echo Soft", "Pulse", AppLang.tr("เงียบ", "Silent"))
            val modes = arrayOf(
                SoundPrefs.RINGBACK_CLASSIC,
                SoundPrefs.RINGBACK_ECHO_SOFT,
                SoundPrefs.RINGBACK_PULSE,
                SoundPrefs.RINGBACK_SILENT,
            )
            AlertDialog.Builder(this)
                .setTitle(AppLang.tr("เลือกเสียงรอสายเริ่มต้น", "Default Ringback"))
                .setItems(labels) { _, which ->
                    val scope = soundSettingsScope
                    if (scope != SoundPrefs.GLOBAL_SCOPE) SoundPrefs.setProfileOverride(applicationContext, scope, true)
                    SoundPrefs.setRingbackMode(applicationContext, scope, modes[which])
                    refreshSoundUi()
                }
                .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
                .show()
        }
        previewRbBtn.setOnClickListener {
            val mode = SoundPrefs.getRingbackMode(applicationContext, soundSettingsScope)
            if (mode == SoundPrefs.RINGBACK_SILENT &&
                CallSoundController.currentPreviewKind != CallSoundController.PreviewKind.RINGBACK
            ) {
                toast(AppLang.tr("เสียงรอสายถูกตั้งเป็นเงียบ", "Default ringback is set to Silent"))
                return@setOnClickListener
            }
            CallSoundController.togglePreviewRingback(applicationContext, mode)
            refreshSoundUi()
        }
        remoteCtToggleBtn.setOnClickListener {
            val scope = soundSettingsScope
            val cur = SoundPrefs.isPlayRemoteCallerTuneEnabledForScope(applicationContext, scope)
            if (scope != SoundPrefs.GLOBAL_SCOPE) SoundPrefs.setProfileOverride(applicationContext, scope, true)
            SoundPrefs.setPlayRemoteCallerTuneEnabled(applicationContext, scope, !cur)
            refreshSoundUi()
        }

        soundCard.addView(scopeBtn)
        soundCard.addView(ringtoneSummary)
        soundCard.addView(ringtoneRow)
        soundCard.addView(vibBtn)
        soundCard.addView(ctSummary)
        soundCard.addView(ctRow)
        soundCard.addView(rbSummary)
        soundCard.addView(rbRow)
        soundCard.addView(remoteCtToggleBtn)
        col.addView(soundCard)
        col.addView(buildPairRequestModeCard())
        col.addView(privacyCard)

        // Card 2: การรับสายเบื้องหลังและบูตเครื่อง (All Profiles)
        val (backgroundCard, _) = makeSettingsCard(
            AppLang.tr("🔋 การรับสายเบื้องหลังและบูตเครื่อง", "🔋 Background & Standby"),
            allProfilesBadge,
            isProfileScoped = false,
        )
        val dualStandbyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(COL_SURFACE_ALT, COL_BORDER, 10)
            setPadding(dp(12), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        val dualStandbyCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(10) }
        }
        val dualStandbyTitleTv = TextView(this).apply {
            text = AppLang.tr("📡 เฝ้ารอสายโปรไฟล์รอง (Dual-Standby)", "📡 Dual-Standby Watch")
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
        }
        dualStandbySwitchDesc = TextView(this).apply {
            textSize = 11.5f
            setTextColor(COL_SUBTEXT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
        }
        dualStandbyCol.addView(dualStandbyTitleTv)
        dualStandbyCol.addView(dualStandbySwitchDesc)
        dualStandbySwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (isUpdatingDualStandbySwitch) return@setOnCheckedChangeListener
                if (!isChecked) {
                    stopStandbyWatchAsync()
                } else {
                    isUpdatingDualStandbySwitch = true
                    dualStandbySwitch.isChecked = false
                    isUpdatingDualStandbySwitch = false
                    handleEnableStandbyWatchRequest()
                }
            }
        }
        dualStandbyRow.addView(dualStandbyCol)
        dualStandbyRow.addView(dualStandbySwitch)
        backgroundCard.addView(dualStandbyRow)

        val batteryOptBtn = makeActionButton(
            AppLang.tr("🔋 ตั้งค่าทำงานพื้นหลัง (ไม่จำกัดแบตเตอรี่)", "🔋 Background & Battery Setup"),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { showBackgroundSetupGuideDialog() }
        }
        backgroundCard.addView(batteryOptBtn)

        val initialAutoStart = CallForegroundService.isAutoStartEnabled(applicationContext)
        val autoStartToggleBtn = makeActionButton(
            if (initialAutoStart) {
                AppLang.tr("🚀 เปิดรับสายอัตโนมัติหลังรีบูต: เปิด", "🚀 Auto-start after reboot: ON")
            } else {
                AppLang.tr("🚀 เปิดรับสายอัตโนมัติหลังรีบูต: ปิด", "🚀 Auto-start after reboot: OFF")
            },
            COL_SURFACE_ALT,
            if (initialAutoStart) COL_EMERALD else COL_MUTED,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                val next = !CallForegroundService.isAutoStartEnabled(applicationContext)
                CallForegroundService.setAutoStartEnabled(applicationContext, next)
                text = if (next) {
                    AppLang.tr("🚀 เปิดรับสายอัตโนมัติหลังรีบูต: เปิด", "🚀 Auto-start after reboot: ON")
                } else {
                    AppLang.tr("🚀 เปิดรับสายอัตโนมัติหลังรีบูต: ปิด", "🚀 Auto-start after reboot: OFF")
                }
                setTextColor(if (next) COL_EMERALD else COL_MUTED)
                DebugLogStore.log("BOOT", "autoStart=$next")
                toast(
                    if (next) AppLang.tr("เปิดรับสายอัตโนมัติหลังรีบูตแล้ว", "Auto-start after reboot enabled")
                    else AppLang.tr("ปิดรับสายอัตโนมัติหลังรีบูตแล้ว", "Auto-start after reboot disabled"),
                )
            }
        }
        backgroundCard.addView(autoStartToggleBtn)

        bootStatusText = TextView(this).apply {
            text = AppLang.tr(
                "สถานะบูตล่าสุด: ${CallForegroundService.getLastBootStatus(applicationContext)}",
                "Last boot status: ${CallForegroundService.getLastBootStatus(applicationContext)}",
            )
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_SUBTEXT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        backgroundCard.addView(bootStatusText)
        col.addView(backgroundCard)

        // Card 3: ข้อมูลและไฟล์สำรองของโปรไฟล์ (This Profile)
        val (profileDataCard, profileDataTitleTv) = makeSettingsCard(
            AppLang.tr("💾 ข้อมูลและไฟล์สำรอง", "💾 Backup & Storage"),
            thisProfileBadge,
            isProfileScoped = true,
        )
        settingsProfileDataTitle = profileDataTitleTv

        exportBackupBtn = makeActionButton(
            AppLang.tr(
                "💾 สำรองข้อมูลเข้ารหัส (.p2pecho-backup)",
                "💾 Export Encrypted Backup (.p2pecho-backup)",
            ),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { showExportBackupDialog() }
        }
        profileDataCard.addView(exportBackupBtn)

        importBackupBtn = makeActionButton(
            AppLang.tr(
                "📥 กู้คืนข้อมูลจากไฟล์สำรอง",
                "📥 Restore from Encrypted Backup",
            ),
            COL_SURFACE_ALT,
            COL_AMBER,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            setOnClickListener { showRestoreBackupConfirmDialog() }
        }
        profileDataCard.addView(importBackupBtn)

        // L4: Storage usage & cleanup for received_files
        profileDataCard.addView(
            makeFieldLabel(AppLang.tr("พื้นที่จัดเก็บไฟล์ที่รับมา (received_files)", "Received Files Storage (received_files)")).apply {
                setPadding(0, dp(14), 0, dp(4))
            }
        )
        receivedStorageStatsText = TextView(this).apply {
            text = AppLang.tr("กำลังคำนวณพื้นที่ไฟล์ที่รับมา...", "Calculating received files storage...")
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_TEXT)
            background = cardDrawable(COL_SURFACE_ALT, COL_BORDER, 10)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        profileDataCard.addView(receivedStorageStatsText)

        clearReceivedFilesBtn = makeActionButton(
            AppLang.tr("🧹 ล้างไฟล์ที่รับมา", "🧹 Clear Received Files"),
            COL_SURFACE_ALT,
            COL_DANGER,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { confirmAndClearReceivedFiles() }
        }
        profileDataCard.addView(clearReceivedFilesBtn)
        col.addView(profileDataCard)

        // Card 4: แอปและการอัปเดต (All Profiles)
        val (appUpdatesCard, _) = makeSettingsCard(
            AppLang.tr("🌐 แอปและการอัปเดต", "🌐 App & Updates"),
            allProfilesBadge,
            isProfileScoped = false,
        )
        languageSettingBtn = makeActionButton(
            AppLang.tr(
                "🌐 ภาษา: ${AppLang.modeDisplayLabel(applicationContext)}",
                "🌐 Language: ${AppLang.modeDisplayLabel(applicationContext)}",
            ),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { showLanguagePickerDialog() }
        }
        appUpdatesCard.addView(languageSettingBtn)

        // Opt-in daily GitHub Release auto-check switch (default OFF for privacy)
        val autoUpdateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(COL_SURFACE_ALT, COL_BORDER, 10)
            setPadding(dp(12), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val autoUpdateCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(10) }
        }
        val autoUpdateTitleTv = TextView(this).apply {
            text = AppLang.tr(
                "🔔 ตรวจอัปเดตอัตโนมัติ (วันละ 1 ครั้ง)",
                "🔔 Auto-check for updates (Daily)",
            )
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
        }
        autoUpdateSwitchDesc = TextView(this).apply {
            textSize = 11.5f
            setTextColor(COL_SUBTEXT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
        }
        autoUpdateCol.addView(autoUpdateTitleTv)
        autoUpdateCol.addView(autoUpdateSwitchDesc)
        autoUpdateSwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (isUpdatingAutoUpdateSwitch) return@setOnCheckedChangeListener
                AppUpdater.setAutoCheckEnabled(applicationContext, isChecked)
                refreshAutoUpdateSettingsUi()
                if (isChecked) {
                    maybeRunOptInAutoUpdateCheck()
                }
            }
        }
        autoUpdateRow.addView(autoUpdateCol)
        autoUpdateRow.addView(autoUpdateSwitch)
        if (FlavorPlatform.IS_PLAY_FLAVOR) {
            autoUpdateRow.visibility = View.GONE
        }
        appUpdatesCard.addView(autoUpdateRow)

        // Opt-in GitHub Release update check (FOSS) or Google Play Store link (Play)
        checkUpdateBtn = makeActionButton(
            if (FlavorPlatform.IS_PLAY_FLAVOR) {
                AppLang.tr("🛒 ตรวจอัปเดตบน Google Play", "🛒 Check Updates on Google Play")
            } else {
                AppLang.tr("🔄 ตรวจเวอร์ชันล่าสุด (GitHub)", "🔄 Check for Updates (GitHub)")
            },
            COL_SURFACE_ALT,
            COL_EMERALD,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                if (FlavorPlatform.IS_PLAY_FLAVOR) {
                    if (!FlavorPlatform.openStoreListing(this@MainActivity)) {
                        toast(
                            AppLang.tr(
                                "ไม่สามารถเปิด Google Play Store ได้",
                                "Unable to open Google Play Store",
                            )
                        )
                    }
                } else {
                    checkForLatestReleaseOnGitHub(manual = true)
                }
            }
        }
        appUpdatesCard.addView(checkUpdateBtn)

        appVersionInfoText = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_SUBTEXT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        appUpdatesCard.addView(appVersionInfoText)
        refreshAutoUpdateSettingsUi()
        col.addView(appUpdatesCard)

        // Card 5: ขั้นสูงและการตรวจสอบ (Collapsible, default collapsed)
        val advCard = makeCard()
        val advHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        val advTitle = TextView(this).apply {
            text = AppLang.tr("🔧 ขั้นสูงและการตรวจสอบ", "🔧 Advanced & Diagnostics")
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        advancedChevronText = TextView(this).apply {
            text = "▸"
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_SUBTEXT)
        }
        advHeaderRow.addView(advTitle)
        advHeaderRow.addView(advancedChevronText)
        advCard.addView(advHeaderRow)

        advancedContentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(12), 0, 0)
        }

        settingsCustomRelayScopeHint = TextView(this).apply {
            text = ""
            textSize = 11f
            setTextColor(COL_EMERALD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
        }
        advancedContentContainer.addView(settingsCustomRelayScopeHint)

        // Custom iroh-relay URL configuration
        customRelayBtn = makeActionButton(
            formatCustomRelayButtonLabel(null),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { showCustomRelayDialog() }
        }
        advancedContentContainer.addView(customRelayBtn)

        // Network Health Status & Manual Refresh
        advancedContentContainer.addView(
            makeFieldLabel(AppLang.tr("สถานะเครือข่าย & Relay (Self-Check)", "Network & Relay Status (Self-Check)")).apply {
                setPadding(0, dp(14), 0, dp(4))
            }
        )
        netHealthStatusText = TextView(this).apply {
            text = AppLang.tr("เครือข่าย: กำลังตรวจ...\nRelay: กำลังตรวจ...", "Network: Checking...\nRelay: Checking...")
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_SUBTEXT)
            background = cardDrawable(COL_SURFACE_ALT, COL_BORDER, 10)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        advancedContentContainer.addView(netHealthStatusText)

        val refreshNetBtn = makeActionButton(
            AppLang.tr("🔄 รีเฟรชเครือข่าย & ส่งคิว", "🔄 Refresh Network & Flush Outbox"),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener {
                toast(AppLang.tr("กำลังรีเฟรชการเชื่อมต่อ...", "Refreshing connection..."))
                refreshNetworkHealthAsync(forceNotifyChange = true)
            }
        }
        advancedContentContainer.addView(refreshNetBtn)

        // Toggleable & Shareable Debug Log
        advancedContentContainer.addView(
            makeFieldLabel(AppLang.tr("บันทึกการเชื่อมต่อ (Debug Log)", "Connection Diagnostics (Debug Log)")).apply {
                setPadding(0, dp(14), 0, dp(4))
            }
        )
        debugLogToggleBtn = makeActionButton(
            AppLang.tr("🐞 Debug Log: ปิด (0 บรรทัด)", "🐞 Debug Log: OFF (0 lines)"),
            COL_SURFACE_ALT,
            COL_SUBTEXT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                val nextOn = !DebugLogStore.enabled
                DebugLogStore.setEnabled(applicationContext, nextOn)
                updateNetworkAndDebugUi()
                toast(if (nextOn) AppLang.tr("เปิด Debug Log แล้ว", "Debug Log enabled") else AppLang.tr("ปิด Debug Log แล้ว", "Debug Log disabled"))
            }
        }
        advancedContentContainer.addView(debugLogToggleBtn)

        val debugActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        debugLogShareBtn = makeActionButton(
            AppLang.tr("📤 แชร์ Log", "📤 Share Log"),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 13f
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { rightMargin = dp(8) }
            setOnClickListener { shareDebugLogFile() }
        }
        debugLogClearBtn = makeActionButton(
            AppLang.tr("🗑️ ล้าง Log", "🗑️ Clear Log"),
            COL_SURFACE_ALT,
            COL_SUBTEXT,
        ).apply {
            textSize = 13f
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
            setOnClickListener {
                DebugLogStore.clear()
                updateNetworkAndDebugUi()
                toast(AppLang.tr("ล้าง Debug Log แล้ว", "Debug Log cleared"))
            }
        }
        debugActionsRow.addView(debugLogShareBtn)
        debugActionsRow.addView(debugLogClearBtn)
        advancedContentContainer.addView(debugActionsRow)

        advHeaderRow.setOnClickListener {
            advancedExpanded = !advancedExpanded
            advancedContentContainer.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
            advancedChevronText.text = if (advancedExpanded) "▾" else "▸"
            if (advancedExpanded) {
                refreshReceivedStorageStatsAsync()
            }
        }

        advCard.addView(advancedContentContainer)
        col.addView(advCard)

        updateDualStandbyUi()
        updateSettingsProfileScopeLabels()
        refreshReceivedStorageStatsAsync()
        scroll.addView(col)
        return scroll
    }

    private fun confirmAndRegenerateIdentity() {
        val newName = renameInput.text.toString().trim()
            .ifEmpty { currentIdentity?.displayName.orEmpty().trim() }
        if (newName.isEmpty()) {
            toast(AppLang.tr("กรุณากรอกชื่อแสดงผลก่อน", "Please enter a display name first"))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("ยืนยันการสร้าง ID ใหม่?", "Regenerate PQ-Hybrid ID?"))
            .setMessage(
                AppLang.tr(
                    "ระบบจะสร้างกุญแจ PQ-Hybrid ชุดใหม่ในชื่อ \"$newName\" ซึ่งจะแทนที่ ID เดิมทั้งหมด และเพื่อนที่เคยเพิ่มไว้จะต้องสแกน QR ของคุณใหม่",
                    "A new PQ-Hybrid keypair will be generated for \"$newName\", replacing your current ID. Existing contacts will need to re-scan your new QR code.",
                )
            )
            .setPositiveButton(AppLang.tr("สร้าง ID ใหม่", "Regenerate ID")) { _, _ ->
                val handle = TalkEngineManager.engineHandle
                if (handle == 0L) return@setPositiveButton
                val shouldRestartListen = TalkEngineManager.isListening
                worker.execute {
                    val res = NativeTalkBridge.parseObjectEnvelope(
                        NativeTalkBridge.nativeInitIdentity(handle, newName, null)
                    )
                    var listenRestartErr: String? = null
                    if (res is NativeTalkBridge.JniResult.Ok && shouldRestartListen) {
                        val listenRes = NativeTalkBridge.parseObjectEnvelope(
                            NativeTalkBridge.nativeStartListen(handle)
                        )
                        if (listenRes is NativeTalkBridge.JniResult.Err) {
                            listenRestartErr = listenRes.error
                        }
                    }
                    runOnUiThread {
                        when (res) {
                            is NativeTalkBridge.JniResult.Ok -> {
                                val summary = IdentitySummary.fromJson(res.data)
                                currentIdentity = summary
                                bindIdentityUi(summary)
                                renameInput.setText("")
                                MissedCallStore.clearAll(applicationContext)
                                CallLogStore.clearAll(applicationContext)
                                PeerPrefs.clearAll(applicationContext)
                                updateProfileSwitchPillUi()
                                refreshMissedCallsBanner()
                                if (shouldRestartListen) {
                                    if (listenRestartErr == null) {
                                        TalkEngineManager.isListening = true
                                        CallForegroundService.startStandby(applicationContext)
                                        updateListenBadgeUi()
                                        toast(AppLang.tr("สร้าง PQ-Hybrid ID ใหม่และเริ่มรับสายแล้ว", "New PQ-Hybrid ID created and standby started"))
                                    } else {
                                        TalkEngineManager.isListening = false
                                        CallForegroundService.stopStandby(applicationContext)
                                        updateListenBadgeUi()
                                        toast(
                                            AppLang.tr(
                                                "สร้าง ID ใหม่แล้ว แต่เปิดรับสายไม่สำเร็จ: $listenRestartErr",
                                                "ID regenerated, but standby failed: $listenRestartErr",
                                            )
                                        )
                                    }
                                } else {
                                    TalkEngineManager.isListening = false
                                    updateListenBadgeUi()
                                    toast(AppLang.tr("สร้าง PQ-Hybrid ID ใหม่เรียบร้อย", "New PQ-Hybrid ID generated"))
                                }
                            }
                            is NativeTalkBridge.JniResult.Err -> {
                                toast(AppLang.tr("สร้าง ID ไม่สำเร็จ: ${res.error}", "Failed to regenerate ID: ${res.error}"))
                            }
                        }
                    }
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun bindIdentityUi(id: IdentitySummary) {
        meNameText.text = id.displayName
        meFingerprintText.text = formatFingerprint(id.fingerprint)
        meEndpointText.text = id.endpointId
        meEcho1CodeText.text = id.echo1
        val qrBitmap = renderQrBitmap(id.echo1, 768)
        if (qrBitmap != null) {
            meQrImageView.setImageBitmap(qrBitmap)
        }
    }

    private fun renderQrBitmap(content: String, sizePx: Int): Bitmap? {
        if (content.isBlank()) return null
        return try {
            val hints = mapOf(
                EncodeHintType.MARGIN to 1,
                EncodeHintType.CHARACTER_SET to "UTF-8",
            )
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val w = matrix.width
            val h = matrix.height
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                val rowOffset = y * w
                for (x in 0 until w) {
                    pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, w, 0, 0, w, h)
            }
        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // Task I5: Full-Screen Call Overlay + Collapsible In-Call Chat
    // -------------------------------------------------------------------------
    private fun buildFullScreenCallOverlay(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(COL_BG)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // 1) Incoming Call Pane
        incomingOverlayPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(36), dp(24), dp(32))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val incomingCryptoBadge = TextView(this).apply {
            text = "🔒 PQ-Hybrid E2EE"
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_EMERALD)
            background = pillDrawable(COL_EMERALD_BG, COL_EMERALD)
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        incomingOverlayPane.addView(incomingCryptoBadge)

        val incomingLabel = TextView(this).apply {
            text = AppLang.tr("สายเรียกเข้า", "Incoming Call")
            textSize = 15f
            setTextColor(COL_SUBTEXT)
            setPadding(0, dp(24), 0, dp(16))
        }
        incomingOverlayPane.addView(incomingLabel)

        incomingAvatarText = TextView(this).apply {
            text = "?"
            textSize = 36f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = circleDrawable(COL_ACCENT)
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(92)).apply {
                bottomMargin = dp(16)
            }
        }
        incomingOverlayPane.addView(incomingAvatarText)

        incomingCallerText = TextView(this).apply {
            text = AppLang.tr("สายเข้า", "Caller")
            textSize = 28f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            gravity = Gravity.CENTER
        }
        incomingOverlayPane.addView(incomingCallerText)

        incomingFpText = TextView(this).apply {
            text = "FP: --"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_SUBTEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(16))
        }
        incomingOverlayPane.addView(incomingFpText)

        // Spacer pushing Accept / Reject buttons to comfortable thumb reach
        incomingOverlayPane.addView(
            View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                )
            }
        )

        val incomingBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val rejectBtn = Button(this).apply {
            text = AppLang.tr("วางสาย", "Decline")
            isAllCaps = false
            textSize = 17f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            background = cardDrawable(COL_DANGER, COL_DANGER, 16)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(12) }
            setOnClickListener { rejectIncomingCall() }
        }
        val acceptBtn = Button(this).apply {
            text = AppLang.tr("รับสาย", "Answer")
            isAllCaps = false
            textSize = 17f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = cardDrawable(COL_EMERALD, COL_EMERALD, 16)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { acceptIncomingCall() }
        }
        incomingRejectBtn = rejectBtn
        incomingAcceptBtn = acceptBtn
        incomingBtnRow.addView(rejectBtn)
        incomingBtnRow.addView(acceptBtn)
        incomingOverlayPane.addView(incomingBtnRow)

        overlay.addView(incomingOverlayPane)

        // 2) Active / Dialing Call Pane
        activeCallOverlayPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // Call Waiting Banner (Hidden by default; shown at top of activeCallOverlayPane)
        callWaitingBanner = buildCallWaitingBanner()
        activeCallOverlayPane.addView(callWaitingBanner)

        // Top Bar: Compact Status Badge + Unobtrusive Rekey Button
        val topStatusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        callStatusBadge = TextView(this).apply {
            text = "🔒 PQ · DIRECT · --ms"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_EMERALD)
            background = pillDrawable(COL_EMERALD_BG, COL_EMERALD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        rekeyButton = makeActionButton(AppLang.tr("🔄 หมุนคีย์", "🔄 Rekey"), COL_SURFACE_ALT, COL_ACCENT).apply {
            textSize = 12f
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { triggerRekey() }
        }
        topStatusRow.addView(callStatusBadge)
        topStatusRow.addView(rekeyButton)
        activeCallOverlayPane.addView(topStatusRow)

        // Hero Caller Identity & Live Call Timer
        val heroBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(22), dp(8), dp(14))
        }
        callAvatarText = TextView(this).apply {
            text = "P"
            textSize = 38f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = circleDrawable(COL_ACCENT)
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96)).apply {
                bottomMargin = dp(14)
            }
        }
        callPeerText = TextView(this).apply {
            text = AppLang.tr("คู่สาย", "Peer")
            textSize = 26f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            gravity = Gravity.CENTER
        }
        callTimerText = TextView(this).apply {
            text = "00:00"
            textSize = 22f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_ACCENT)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(2))
        }
        callEpochSubText = TextView(this).apply {
            text = "Epoch 0 · X25519 + ML-KEM-768"
            textSize = 12f
            setTextColor(COL_SUBTEXT)
            gravity = Gravity.CENTER
        }
        heroBox.addView(callAvatarText)
        heroBox.addView(callPeerText)
        heroBox.addView(callTimerText)
        heroBox.addView(callEpochSubText)
        activeCallOverlayPane.addView(heroBox)

        // Spacer so hero & controls are balanced cleanly
        val bottomSpacer = View(this).apply {
            tag = "call_bottom_spacer"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        activeCallOverlayPane.addView(bottomSpacer)

        // Classic Phone-Style Controls: 3 circular buttons (Mute, Speaker, Chat) + centered red Hangup circle
        val controlsWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(18) }
        }

        val (muteCol, muteBtn, muteLbl) = makeCircularCallAction("🎤", AppLang.tr("ปิดไมค์", "Mute"))
        muteButton = muteBtn
        muteLabelText = muteLbl
        muteButton.setOnClickListener {
            val nextMuted = !TalkEngineManager.isMuted
            TalkEngineManager.isMuted = nextMuted
            syncCallControlsUi()
            controlExecutor.execute {
                TalkEngineManager.setMuted(nextMuted)
            }
        }

        val (spkCol, spkBtn, spkLbl) = makeCircularCallAction("🔊", AppLang.tr("ลำโพง", "Speaker"))
        speakerButton = spkBtn
        speakerLabelText = spkLbl
        speakerButton.setOnClickListener {
            val routes = TalkEngineManager.listAudioRoutes()
            if (routes.size > 2) {
                showAudioRoutePickerDialog(routes)
            } else {
                val nextSpeaker = !TalkEngineManager.isSpeakerphoneOn()
                TalkEngineManager.setSpeakerphone(nextSpeaker)
                syncCallControlsUi()
            }
        }

        val (chatCol, chatBtn, chatLbl) = makeCircularCallAction("💬", AppLang.tr("แชท", "Chat"))
        chatToggleButton = chatBtn
        chatLabelText = chatLbl
        chatToggleButton.setOnClickListener {
            openChatFromActiveCall()
        }

        ctrlRow.addView(muteCol)
        ctrlRow.addView(spkCol)
        ctrlRow.addView(chatCol)
        controlsWrapper.addView(ctrlRow)

        val hangupCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        hangupButton = Button(this).apply {
            text = "📞"
            isAllCaps = false
            textSize = 24f
            setTextColor(Color.WHITE)
            background = circleDrawable(COL_DANGER)
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(68), dp(68))
            setOnClickListener {
                hangupRequested = true
                stopRingtoneAndRingback()
                TalkEngineManager.stopCallMedia(applicationContext)
                hideCallOverlay(AppLang.tr("วางสายแล้ว", "Call ended"))
                controlExecutor.execute {
                    val handle = TalkEngineManager.engineHandle
                    if (handle != 0L) {
                        NativeTalkBridge.nativeHangup(handle)
                    }
                }
            }
        }
        val hangupLbl = TextView(this).apply {
            text = AppLang.tr("วางสาย", "Hangup")
            textSize = 12f
            setTextColor(COL_SUBTEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        hangupCol.addView(hangupButton)
        hangupCol.addView(hangupLbl)
        controlsWrapper.addView(hangupCol)

        activeCallOverlayPane.addView(controlsWrapper)

        overlay.addView(activeCallOverlayPane)
        return overlay
    }

    private fun buildCallWaitingBanner(): LinearLayout {
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(0xFF17253D.toInt(), COL_AMBER, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }

        callWaitingTitleText = TextView(this).apply {
            text = AppLang.tr("📞 สายซ้อนจาก คู่สาย", "📞 Call waiting from Peer")
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(8))
        }
        banner.addView(callWaitingTitleText)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val rejectWaitingBtn = Button(this).apply {
            text = AppLang.tr("ปฏิเสธ", "Decline")
            isAllCaps = false
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(0xFFFCA5A5.toInt())
            background = pillDrawable(0xFF2B1722.toInt(), COL_DANGER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
            setOnClickListener { rejectCallWaiting() }
        }

        val acceptSwitchBtn = Button(this).apply {
            text = AppLang.tr("วางสายเดิมและรับ", "End & Accept")
            isAllCaps = false
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = pillDrawable(COL_EMERALD, COL_EMERALD)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f)
            setOnClickListener { acceptCallWaitingAndSwitch() }
        }

        btnRow.addView(rejectWaitingBtn)
        btnRow.addView(acceptSwitchBtn)
        banner.addView(btnRow)
        return banner
    }

    private fun showCallWaitingBanner(rawCallerName: String, fingerprint: String) {
        val displayName = resolveCallerDisplayName(rawCallerName, fingerprint)
        pendingCallWaitingCaller = displayName
        pendingCallWaitingFingerprint = fingerprint

        if (::directChatOverlay.isInitialized && directChatOverlay.visibility == View.VISIBLE) {
            returnToActiveCallFromChat()
        }
        if (::callWaitingTitleText.isInitialized) {
            callWaitingTitleText.text = AppLang.tr(
                "📞 สายซ้อนจาก $displayName",
                "📞 Call waiting from $displayName",
            )
        }
        if (::callWaitingBanner.isInitialized) {
            callWaitingBanner.visibility = View.VISIBLE
        }
        playCallWaitingBeep()
    }

    private fun hideCallWaitingBanner() {
        pendingCallWaitingCaller = null
        pendingCallWaitingFingerprint = null
        if (::callWaitingBanner.isInitialized) {
            callWaitingBanner.visibility = View.GONE
        }
        CallForegroundService.dismissCallWaitingAlert(applicationContext)
    }

    private fun playCallWaitingBeep() {
        try {
            callWaitingTone?.release()
        } catch (_: Exception) {
        }
        callWaitingTone = null
        try {
            val tg = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 75)
            tg.startTone(ToneGenerator.TONE_SUP_CALL_WAITING, 350)
            callWaitingTone = tg
            mainHandler.postDelayed({
                if (callWaitingTone === tg) {
                    try {
                        tg.release()
                    } catch (_: Exception) {
                    }
                    callWaitingTone = null
                }
            }, 500L)
        } catch (_: Exception) {
        }
    }

    private fun rejectCallWaiting() {
        TalkEngineManager.markLocalRejectInitiated()
        hideCallWaitingBanner()
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        controlExecutor.execute {
            NativeTalkBridge.nativeRejectIncoming(handle, "busy")
        }
    }

    private fun acceptCallWaitingAndSwitch() {
        val waitingCaller = pendingCallWaitingCaller ?: return
        val waitingFp = pendingCallWaitingFingerprint.orEmpty()
        hideCallWaitingBanner()
        TalkEngineManager.finalizeActiveCallLog(applicationContext)
        pendingIncomingCaller = waitingCaller
        pendingIncomingFingerprint = waitingFp
        TalkEngineManager.pauseCallAudio()
        stopCallTimer()
        acceptIncomingCall(isCallWaitingSwitch = true)
    }

    private fun makeCircularCallAction(
        icon: String,
        label: String,
    ): Triple<LinearLayout, Button, TextView> {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btn = Button(this).apply {
            text = icon
            isAllCaps = false
            textSize = 22f
            setTextColor(COL_TEXT)
            background = circleButtonDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(60), dp(60))
        }
        val lbl = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(COL_SUBTEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        col.addView(btn)
        col.addView(lbl)
        return Triple(col, btn, lbl)
    }

    private fun circleButtonDrawable(fillColor: Int, strokeColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }

    private fun findActiveCallContact(): ContactSummary? {
        val fp = activeCallPeerFingerprint?.trim().orEmpty()
        if (fp.isNotEmpty()) {
            cachedContacts.firstOrNull {
                it.peerFingerprint.equals(fp, ignoreCase = true)
            }?.let { return it }
        }
        val peerCandidates = listOfNotNull(
            TalkEngineManager.activePeerName?.trim(),
            if (::callPeerText.isInitialized) callPeerText.text?.toString()?.trim() else null,
        ).filter { it.isNotEmpty() }
        for (peer in peerCandidates) {
            cachedContacts.firstOrNull {
                it.name.equals(peer, ignoreCase = true) ||
                    it.effectiveName.equals(peer, ignoreCase = true) ||
                    resolveContactDisplayName(it).equals(peer, ignoreCase = true)
            }?.let { return it }
        }
        return null
    }

    private fun openChatFromActiveCall() {
        if (!TalkEngineManager.inCall) {
            toast(AppLang.tr("กรุณารอเชื่อมต่อสายก่อนเปิดแชท", "Wait for call connection before opening chat"))
            return
        }
        val contact = findActiveCallContact()
        if (contact != null) {
            activeCallPeerFingerprint = contact.peerFingerprint
            callOverlay.visibility = View.GONE
            openDirectChat(contact, openedFromActiveCall = true)
        } else {
            refreshContactsAsync()
            toast(AppLang.tr("ไม่พบข้อมูลคู่สายในรายชื่อ", "Peer not found in contacts"))
        }
    }

    private fun updateChatToggleButton() {
        if (unreadChatCount > 0) {
            chatToggleButton.text = "$unreadChatCount"
            chatToggleButton.background = circleButtonDrawable(COL_EMERALD, COL_EMERALD)
            chatToggleButton.setTextColor(COL_BG)
            chatLabelText.text = AppLang.tr("แชทใหม่", "New Chat")
            chatLabelText.setTextColor(COL_EMERALD)
        } else {
            chatToggleButton.text = "💬"
            chatToggleButton.background = circleButtonDrawable(COL_SURFACE_ALT, COL_BORDER)
            chatToggleButton.setTextColor(COL_TEXT)
            chatLabelText.text = AppLang.tr("แชท", "Chat")
            chatLabelText.setTextColor(COL_SUBTEXT)
        }
    }

    private fun showIncomingOverlay(callerName: String, fingerprint: String) {
        TalkEngineManager.isDialing = false
        isAcceptingIncomingCall = false
        if (::incomingAcceptBtn.isInitialized) incomingAcceptBtn.isEnabled = true
        if (::incomingRejectBtn.isInitialized) incomingRejectBtn.isEnabled = true
        val displayName = resolveCallerDisplayName(callerName, fingerprint)
        pendingIncomingCaller = displayName
        pendingIncomingFingerprint = fingerprint
        hangupRequested = false

        incomingAvatarText.text = extractInitial(displayName)
        incomingAvatarText.background = circleDrawable(avatarColorFor(fingerprint))
        incomingCallerText.text = displayName
        incomingFpText.text = if (fingerprint.length >= 16) {
            "FP: ${fingerprint.take(8)}…${fingerprint.takeLast(8)}"
        } else if (fingerprint.isNotBlank()) {
            "FP: $fingerprint"
        } else {
            AppLang.tr("ยืนยันตัวตน PQ-Hybrid", "PQ-Hybrid Verified")
        }

        incomingOverlayPane.visibility = View.VISIBLE
        activeCallOverlayPane.visibility = View.GONE
        callOverlay.visibility = View.VISIBLE
        if (::appLockOverlay.isInitialized) {
            appLockOverlay.visibility = View.GONE
        }
        startIncomingRingtone()
    }

    private fun showActiveCallOverlay(peerName: String, isDialing: Boolean) {
        callPeerText.text = peerName
        callAvatarText.text = extractInitial(peerName)

        incomingOverlayPane.visibility = View.GONE
        activeCallOverlayPane.visibility = View.VISIBLE
        callOverlay.visibility = View.VISIBLE
        if (::appLockOverlay.isInitialized) {
            appLockOverlay.visibility = View.GONE
        }

        if (isDialing) {
            stopCallTimer()
            callTimerText.text = AppLang.tr("กำลังโทรออก...", "Dialing...")
            callStatusBadge.text = AppLang.tr("🔒 PQ · กำลังเชื่อมต่อ...", "🔒 PQ · Connecting...")
            unreadChatCount = 0
        } else {
            TalkEngineManager.isDialing = false
        }
        syncCallControlsUi()
        syncDirectChatCallStateUi()
    }

    private fun hideCallOverlay(toastMessage: String?) {
        stopRingtoneAndRingback()
        stopCallTimer()
        incomingOverlayPane.visibility = View.GONE
        activeCallOverlayPane.visibility = View.GONE
        callOverlay.visibility = View.GONE
        TalkEngineManager.isDialing = false
        isAcceptingIncomingCall = false
        if (::incomingAcceptBtn.isInitialized) incomingAcceptBtn.isEnabled = true
        if (::incomingRejectBtn.isInitialized) incomingRejectBtn.isEnabled = true
        pendingIncomingCaller = null
        pendingIncomingFingerprint = null
        activeCallPeerFingerprint = null
        openedFromActiveCall = false
        hideCallWaitingBanner()
        currentEpoch = 0
        currentRoute = "IDLE"
        currentCodec = ""
        currentRttMs = null
        unreadChatCount = 0
        updateChatToggleButton()
        syncCallControlsUi()
        if (::directChatActiveCallBanner.isInitialized) {
            directChatActiveCallBanner.visibility = View.GONE
        }
        if (::callFromChatBtn.isInitialized) {
            callFromChatBtn.visibility = View.VISIBLE
        }
        if (!toastMessage.isNullOrBlank()) {
            toast(toastMessage)
        }
        syncAppLockOverlayVisibility(autoPromptBiometric = false)
    }

    private fun startIncomingRingtone() {
        stopRingtoneAndRingback()
        CallSoundController.startIncomingAlert(applicationContext, TalkEngineManager.activeProfileId)
    }

    private fun startOutgoingRingback() {
        stopRingtoneAndRingback()
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            VoiceAudioEngine.applyPreferredCallRoute(am, TalkEngineManager.isSpeakerphoneOn())
        } catch (_: Exception) {
        }
        isDialingRingback = true
        CallSoundController.startLocalRingback(applicationContext, TalkEngineManager.activeProfileId)
    }

    private fun stopRingtoneAndRingback() {
        val wasDialing = isDialingRingback
        isDialingRingback = false
        mainHandler.removeCallbacks(ringbackRunnable)
        CallSoundController.stopIncomingAlert()
        CallSoundController.stopLocalRingback()
        CallSoundController.stopPreview()
        TalkEngineManager.stopEarlyMediaPlayback()
        try {
            activeRingtone?.stop()
        } catch (_: Exception) {
        }
        activeRingtone = null
        try {
            activeVibrator?.cancel()
        } catch (_: Exception) {
        }
        activeVibrator = null
        try {
            ringbackTone?.stopTone()
            ringbackTone?.release()
        } catch (_: Exception) {
        }
        ringbackTone = null
        if (wasDialing && !TalkEngineManager.inCall) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    am.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = false
                }
                am.mode = AudioManager.MODE_NORMAL
            } catch (_: Exception) {
            }
        }
    }

    private fun startCallTimerIfNeeded() {
        if (isCallTimerRunning) return
        callConnectedAtElapsedMs = SystemClock.elapsedRealtime()
        isCallTimerRunning = true
        callTimerText.text = "00:00"
        mainHandler.removeCallbacks(callTimerRunnable)
        mainHandler.postDelayed(callTimerRunnable, TIMER_INTERVAL_MS)
    }

    private fun stopCallTimer() {
        isCallTimerRunning = false
        mainHandler.removeCallbacks(callTimerRunnable)
    }

    private fun formatCallDuration(totalSeconds: Long): String {
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    // -------------------------------------------------------------------------
    // Call Actions (Dial / Accept / Reject / Rekey / Chat)
    // -------------------------------------------------------------------------
    private fun dialContact(contact: ContactSummary) {
        stopAndReleaseAudioPlayer()
        cancelVoiceNoteRecording(silent = true)
        if (!hasMicPermission()) {
            requestRequiredPermissions()
            toast(
                AppLang.tr(
                    "กรุณาอนุญาตไมโครโฟนแล้วกดโทรอีกครั้ง",
                    "Please allow microphone permission and tap Call again",
                )
            )
            return
        }
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) {
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            return
        }

        val displayName = resolveContactDisplayName(contact)
        CallForegroundService.dismissMissedCallNotification(applicationContext, contact.peerFingerprint)
        if (MissedCallStore.markSeenForPeer(applicationContext, contact.peerFingerprint)) {
            refreshMissedCallsBanner()
            renderContactListFromCache()
        }
        activeCallPeerFingerprint = contact.peerFingerprint
        TalkEngineManager.markOutgoingCallContext(contact.peerFingerprint, displayName)
        hangupRequested = false
        TalkEngineManager.isDialing = true
        CallSoundController.stopPreview()
        showActiveCallOverlay(displayName, isDialing = true)
        TalkEngineManager.onDialRingingCallback = { _, remoteEarlyMedia ->
            if (!hangupRequested && !TalkEngineManager.inCall) {
                if (remoteEarlyMedia) {
                    callStatusBadge.text = AppLang.tr("🔒 PQ · ปลายทางกำลังดัง ♪", "🔒 PQ · Ringing ♪")
                    if (SoundPrefs.isPlayRemoteCallerTuneEnabled(applicationContext, TalkEngineManager.activeProfileId)) {
                        CallSoundController.stopLocalRingback()
                        TalkEngineManager.startEarlyMediaPlayback()
                    } else if (!isDialingRingback) {
                        startOutgoingRingback()
                    }
                } else {
                    callStatusBadge.text = AppLang.tr("🔒 PQ · ปลายทางกำลังดัง...", "🔒 PQ · Ringing...")
                    startOutgoingRingback()
                }
            }
        }
        DebugLogStore.log("CALL", "Dialing $displayName (net=$netTransportLabel relay=$relayConnected)")

        worker.execute {
            val res = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeDialContact(handle, contact.name)
            )
            runOnUiThread {
                TalkEngineManager.isDialing = false
                stopRingtoneAndRingback()
                if (hangupRequested) {
                    controlExecutor.execute { NativeTalkBridge.nativeHangup(handle) }
                    return@runOnUiThread
                }
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        DebugLogStore.log("CALL", "Dial connected to $displayName")
                        TalkEngineManager.startCallMedia(applicationContext, displayName)
                        startCallTimerIfNeeded()
                        updateCallStatusBadge()
                        syncCallControlsUi()
                        syncDirectChatCallStateUi()
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        DebugLogStore.log("CALL", "Dial failed to $displayName: ${res.error}")
                        hideCallOverlay(AppLang.tr("โทรไม่สำเร็จ: ${res.error}", "Call failed: ${res.error}"))
                    }
                }
            }
        }
    }

    private fun acceptIncomingCall(
        isCallWaitingSwitch: Boolean = false,
        source: String = "button",
    ) {
        if (isAcceptingIncomingCall || (!isCallWaitingSwitch && TalkEngineManager.inCall)) {
            return
        }
        DebugLogStore.log("CALL", "acceptIncomingCall source=$source cw=$isCallWaitingSwitch")
        stopAndReleaseAudioPlayer()
        cancelVoiceNoteRecording(silent = true)
        stopRingtoneAndRingback()
        CallForegroundService.dismissIncomingCallAlert(applicationContext)
        if (!hasMicPermission()) {
            requestRequiredPermissions()
            if (isCallWaitingSwitch && TalkEngineManager.inCall) {
                TalkEngineManager.resumeCallAudio()
                startCallTimerIfNeeded()
            }
            toast(
                AppLang.tr(
                    "กรุณาอนุญาตไมโครโฟนก่อนรับสาย",
                    "Please allow microphone permission before answering",
                )
            )
            return
        }
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        val caller = pendingIncomingCaller
            ?: TalkEngineManager.pendingIncomingCaller
            ?: AppLang.tr("คู่สาย", "Peer")
        val acceptedFp = (pendingIncomingFingerprint ?: TalkEngineManager.pendingIncomingFingerprint).orEmpty()
        hangupRequested = false
        isAcceptingIncomingCall = true
        if (::incomingAcceptBtn.isInitialized) incomingAcceptBtn.isEnabled = false
        if (::incomingRejectBtn.isInitialized) incomingRejectBtn.isEnabled = false

        worker.execute {
            val res = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeAcceptIncoming(handle)
            )
            runOnUiThread {
                isAcceptingIncomingCall = false
                if (::incomingAcceptBtn.isInitialized) incomingAcceptBtn.isEnabled = true
                if (::incomingRejectBtn.isInitialized) incomingRejectBtn.isEnabled = true
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        DebugLogStore.log("CALL", "nativeAcceptIncoming ok (source=$source caller=$caller)")
                        pendingIncomingCaller = null
                        pendingIncomingFingerprint = null
                        TalkEngineManager.pendingIncomingCaller = null
                        TalkEngineManager.pendingIncomingFingerprint = null
                        if (acceptedFp.isNotBlank()) {
                            activeCallPeerFingerprint = acceptedFp
                        }
                        TalkEngineManager.recordConnectedCallContext(acceptedFp, caller, "in", null, null)
                        if (isCallWaitingSwitch) {
                            currentEpoch = 0
                            currentRoute = "DIRECT"
                            currentRttMs = null
                            unreadChatCount = 0
                        }
                        TalkEngineManager.startCallMedia(applicationContext, caller)
                        showActiveCallOverlay(caller, isDialing = false)
                        startCallTimerIfNeeded()
                        updateCallStatusBadge()
                        syncCallControlsUi()
                        syncDirectChatCallStateUi()
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        DebugLogStore.log("CALL", "nativeAcceptIncoming err (source=$source): ${res.error}")
                        pendingIncomingCaller = null
                        pendingIncomingFingerprint = null
                        if (isCallWaitingSwitch && TalkEngineManager.inCall) {
                            TalkEngineManager.resumeCallAudio()
                            startCallTimerIfNeeded()
                            toast(
                                AppLang.tr(
                                    "สายซ้อนวางสายไปแล้ว — กลับสู่สายเดิม",
                                    "Waiting caller hung up — returned to active call",
                                )
                            )
                        } else {
                            hideCallOverlay(
                                AppLang.tr("รับสายไม่สำเร็จ: ${res.error}", "Answer failed: ${res.error}")
                            )
                        }
                    }
                }
            }
        }
    }

    private fun rejectIncomingCall() {
        TalkEngineManager.markLocalRejectInitiated()
        stopRingtoneAndRingback()
        CallForegroundService.dismissIncomingCallAlert(applicationContext)
        TalkEngineManager.pendingIncomingCaller = null
        TalkEngineManager.pendingIncomingFingerprint = null
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        hideCallOverlay(AppLang.tr("ปฏิเสธสายแล้ว", "Call declined"))
        controlExecutor.execute {
            NativeTalkBridge.nativeRejectIncoming(handle, "declined")
        }
    }

    private fun triggerRekey() {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        rekeyButton.isEnabled = false
        worker.execute {
            val res = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeTriggerRekey(handle)
            )
            runOnUiThread {
                rekeyButton.isEnabled = true
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        val epoch = res.data.optInt("epoch", currentEpoch + 1)
                        currentEpoch = epoch
                        updateCallStatusBadge()
                        toast(AppLang.tr("หมุนคีย์สำเร็จ · E$epoch", "Rekeyed · E$epoch"))
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast(AppLang.tr("หมุนคีย์ไม่สำเร็จ: ${res.error}", "Rekey failed: ${res.error}"))
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Lock-Screen Wakeup & Battery Optimization Helpers
    // -------------------------------------------------------------------------
    private fun clearLockScreenWakeupFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(false)
            setTurnScreenOn(false)
        } else {
            @Suppress("DEPRECATION")
            window.clearFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
    }

    private fun captureIncomingCallIntentExtras(intent: Intent?) {
        if (intent == null) return
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val action = intent.action
        if (action == ACTION_SWITCH_ACCEPT_STANDBY) {
            intent.action = null
            intent.removeExtra(EXTRA_TARGET_PROFILE_ID)
            intent.removeExtra(EXTRA_INCOMING_CALLER)
            intent.removeExtra(EXTRA_INCOMING_FP)
            pendingSwitchAcceptStandby = true
            return
        }
        val targetPid = intent.getStringExtra(EXTRA_TARGET_PROFILE_ID)
        if (action == ACTION_SHOW_INCOMING && !targetPid.isNullOrBlank()) {
            intent.action = null
            intent.removeExtra(EXTRA_TARGET_PROFILE_ID)
            intent.removeExtra(EXTRA_INCOMING_CALLER)
            intent.removeExtra(EXTRA_INCOMING_FP)
            refreshStandbyIncomingBanner()
            return
        }
        val hasIncomingFlag = intent.getBooleanExtra(EXTRA_INCOMING_CALL, false) ||
            action == ACTION_SHOW_INCOMING ||
            action == ACTION_ACCEPT_INCOMING
        if (hasIncomingFlag) {
            val caller = intent.getStringExtra(EXTRA_INCOMING_CALLER).orEmpty()
                .ifBlank { TalkEngineManager.pendingIncomingCaller ?: "Unknown" }
            val fp = intent.getStringExtra(EXTRA_INCOMING_FP).orEmpty()
                .ifBlank { TalkEngineManager.pendingIncomingFingerprint.orEmpty() }
            val autoAccept = action == ACTION_ACCEPT_INCOMING &&
                intent.getBooleanExtra(EXTRA_AUTO_ACCEPT, false)
            intent.action = null
            intent.removeExtra(EXTRA_INCOMING_CALL)
            intent.removeExtra(EXTRA_INCOMING_CALLER)
            intent.removeExtra(EXTRA_INCOMING_FP)
            intent.removeExtra(EXTRA_AUTO_ACCEPT)
            DebugLogStore.log("UI", "incomingIntent action=$action autoAccept=$autoAccept caller=$caller")

            if (::callOverlay.isInitialized && !TalkEngineManager.inCall) {
                showIncomingOverlay(caller, fp)
                if (autoAccept) {
                    if (TalkEngineManager.engineHandle != 0L) {
                        acceptIncomingCall(source = "notif_action")
                    } else {
                        pendingAutoAcceptIncoming = true
                    }
                }
            }
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(packageName) == true
        } catch (_: Exception) {
            false
        }
    }

    private fun showLanguagePickerDialog() {
        val modes = arrayOf(AppLang.MODE_AUTO, AppLang.MODE_TH, AppLang.MODE_EN)
        val labels = arrayOf(
            AppLang.tr("อัตโนมัติตามเครื่อง (Auto)", "System Default (Auto)"),
            "ไทย (TH)",
            "English (EN)",
        )
        val currentMode = AppLang.getMode(applicationContext)
        val checkedIdx = modes.indexOf(currentMode).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("เลือกภาษา / Language", "Language / เลือกภาษา"))
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val selected = modes[which]
                dialog.dismiss()
                if (selected == currentMode) return@setSingleChoiceItems
                AppLang.setMode(applicationContext, selected)
                CallForegroundService.refreshStandbyNotification(applicationContext)
                if (TalkEngineManager.inCall) {
                    if (::langSwitchBadge.isInitialized) {
                        langSwitchBadge.text = "🌐 ${AppLang.shortBadge()}"
                    }
                    if (::languageSettingBtn.isInitialized) {
                        languageSettingBtn.text = AppLang.tr(
                            "🌐 ภาษา: ${AppLang.modeDisplayLabel(applicationContext)}",
                            "🌐 Language: ${AppLang.modeDisplayLabel(applicationContext)}",
                        )
                    }
                    toast(
                        AppLang.tr(
                            "เปลี่ยนภาษาแล้ว จะอัปเดตเต็มหน้าจอหลังวางสาย",
                            "Language updated; full UI refreshes after call ends",
                        )
                    )
                } else {
                    recreate()
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun clearPendingExportBackupState() {
        pendingExportBackupPassphrase?.fill('\u0000')
        pendingExportBackupPassphrase = null
        pendingExportBackupIncludeChats = true
    }

    private fun showExportBackupDialog() {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) {
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        val descText = TextView(this).apply {
            text = AppLang.tr(
                "ตั้งรหัสผ่านอย่างน้อย 8 ตัวอักษรเพื่อเข้ารหัสกุญแจตัวตน รายชื่อเพื่อน และประวัติแชทด้วย scrypt + AES-256-GCM",
                "Set a passphrase of at least 8 characters to encrypt your identity keys, contacts, and chat history with scrypt + AES-256-GCM.",
            )
            textSize = 12.5f
            setTextColor(COL_SUBTEXT)
            setPadding(0, 0, 0, dp(10))
        }
        container.addView(descText)

        val passInput = EditText(this).apply {
            hint = AppLang.tr("รหัสผ่านไฟล์สำรอง (อย่างน้อย 8 ตัวอักษร)", "Backup passphrase (min 8 characters)")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(COL_TEXT)
            setHintTextColor(COL_SUBTEXT)
        }
        container.addView(passInput)

        val confirmInput = EditText(this).apply {
            hint = AppLang.tr("ยืนยันรหัสผ่านอีกครั้ง", "Confirm passphrase")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(COL_TEXT)
            setHintTextColor(COL_SUBTEXT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        container.addView(confirmInput)

        val includeChatsCheck = CheckBox(this).apply {
            text = AppLang.tr(
                "รวมประวัติแชทข้อความ (ไม่รวมไฟล์สื่อใน received_files)",
                "Include text chat history (excludes received media files)",
            )
            isChecked = true
            setTextColor(COL_TEXT)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        container.addView(includeChatsCheck)

        val dialog = AlertDialog.Builder(this)
            .setTitle(AppLang.tr("💾 สำรองข้อมูลเข้ารหัส", "💾 Export Encrypted Backup"))
            .setView(container)
            .setPositiveButton(AppLang.tr("เลือกที่บันทึก...", "Choose Location..."), null)
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel")) { _, _ ->
                passInput.setText("")
                confirmInput.setText("")
                clearPendingExportBackupState()
            }
            .create()

        dialog.setOnShowListener {
            val positiveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positiveBtn.setOnClickListener {
                val p1 = passInput.text?.toString().orEmpty()
                val p2 = confirmInput.text?.toString().orEmpty()
                if (p1.length < 8) {
                    toast(
                        AppLang.tr(
                            "รหัสผ่านต้องมีอย่างน้อย 8 ตัวอักษร",
                            "Passphrase must be at least 8 characters",
                        )
                    )
                    return@setOnClickListener
                }
                if (p1 != p2) {
                    toast(
                        AppLang.tr(
                            "รหัสผ่านทั้งสองช่องไม่ตรงกัน",
                            "Passphrases do not match",
                        )
                    )
                    return@setOnClickListener
                }
                clearPendingExportBackupState()
                pendingExportBackupPassphrase = p1.toCharArray()
                pendingExportBackupIncludeChats = includeChatsCheck.isChecked
                passInput.setText("")
                confirmInput.setText("")
                dialog.dismiss()

                val dateStamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                exportBackupDocLauncher.launch("p2pecho-backup-$dateStamp.p2pecho-backup")
            }
        }
        dialog.show()
    }

    private fun showRestoreBackupConfirmDialog() {
        if (TalkEngineManager.inCall) {
            toast(
                AppLang.tr(
                    "กรุณาวางสายสนทนาก่อนกู้คืนข้อมูลสำรอง",
                    "Please end the active call before restoring a backup",
                )
            )
            return
        }
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) {
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            return
        }

        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("📥 กู้คืนข้อมูลจากไฟล์สำรอง?", "📥 Restore from Encrypted Backup?"))
            .setMessage(
                AppLang.tr(
                    "คำเตือน: การกู้คืนจะเขียนทับ Identity (กุญแจตัวตน), รายชื่อเพื่อน และประวัติแชทในเครื่องนี้ด้วยข้อมูลจากไฟล์สำรอง .p2pecho-backup\n\nหากรหัสผ่านไม่ถูกต้องหรือไฟล์เสียหาย ข้อมูลเดิมในเครื่องจะไม่ถูกเปลี่ยนแปลง",
                    "Warning: Restoring will overwrite your Identity keys, contacts, and chat history on this device with data from the .p2pecho-backup file.\n\nIf the passphrase is wrong or the file is corrupted, your existing local data remains untouched.",
                )
            )
            .setPositiveButton(AppLang.tr("เลือกไฟล์สำรอง...", "Select Backup File...")) { _, _ ->
                importBackupDocLauncher.launch(arrayOf("*/*"))
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun showRestoreBackupPassphraseDialog(tempBackupFile: File) {
        if (TalkEngineManager.inCall) {
            tempBackupFile.delete()
            toast(
                AppLang.tr(
                    "กรุณาวางสายสนทนาก่อนกู้คืนข้อมูลสำรอง",
                    "Please end the active call before restoring a backup",
                )
            )
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        val promptText = TextView(this).apply {
            text = AppLang.tr(
                "กรอกรหัสผ่านที่ใช้เข้ารหัสไฟล์สำรอง .p2pecho-backup นี้",
                "Enter the passphrase used to encrypt this .p2pecho-backup file.",
            )
            textSize = 13f
            setTextColor(COL_SUBTEXT)
            setPadding(0, 0, 0, dp(10))
        }
        container.addView(promptText)

        val passInput = EditText(this).apply {
            hint = AppLang.tr("รหัสผ่านไฟล์สำรอง", "Backup passphrase")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(COL_TEXT)
            setHintTextColor(COL_SUBTEXT)
        }
        container.addView(passInput)

        val dialog = AlertDialog.Builder(this)
            .setTitle(AppLang.tr("🔐 ยืนยันรหัสผ่านไฟล์สำรอง", "🔐 Enter Backup Passphrase"))
            .setView(container)
            .setCancelable(false)
            .setPositiveButton(AppLang.tr("กู้คืนข้อมูล", "Restore"), null)
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel")) { _, _ ->
                passInput.setText("")
                tempBackupFile.delete()
            }
            .create()

        dialog.setOnShowListener {
            val positiveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positiveBtn.setOnClickListener {
                val rawPass = passInput.text?.toString().orEmpty()
                if (rawPass.isEmpty()) {
                    toast(AppLang.tr("กรุณากรอกรหัสผ่าน", "Please enter a passphrase"))
                    return@setOnClickListener
                }
                val passChars = rawPass.toCharArray()
                passInput.setText("")
                dialog.dismiss()
                executeRestoreBackupAsync(tempBackupFile, passChars)
            }
        }
        dialog.show()
    }

    private fun executeRestoreBackupAsync(tempBackupFile: File, passChars: CharArray) {
        toast(AppLang.tr("กำลังถอดรหัสและกู้คืนข้อมูล...", "Decrypting and restoring backup..."))
        worker.execute {
            try {
                val res = try {
                    TalkEngineManager.importBackupFromFile(
                        tempBackupFile.absolutePath,
                        String(passChars),
                    )
                } finally {
                    passChars.fill('\u0000')
                }

                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        val summary = res.data
                        val handle = TalkEngineManager.engineHandle
                        val standbyDesired = CallForegroundService.isStandbyDesired(applicationContext)
                        var listenErr: String? = null
                        if (handle != 0L && standbyDesired) {
                            val listenRes = NativeTalkBridge.parseObjectEnvelope(
                                NativeTalkBridge.nativeStartListen(handle)
                            )
                            when (listenRes) {
                                is NativeTalkBridge.JniResult.Ok -> {
                                    TalkEngineManager.isListening = true
                                }
                                is NativeTalkBridge.JniResult.Err -> {
                                    TalkEngineManager.isListening = false
                                    listenErr = listenRes.error
                                }
                            }
                        } else {
                            TalkEngineManager.isListening = false
                        }

                        runOnUiThread {
                            if (isDestroyed) return@runOnUiThread
                            // Clear stale chat & contact UI state
                            stopAndReleaseAudioPlayer()
                            cancelVoiceNoteRecording(silent = true)
                            activeDirectChatContact = null
                            directChatRecords.clear()
                            audioRowBindings.clear()
                            expandedContactFp = null
                            MissedCallStore.clearAll(applicationContext)
                            CallLogStore.clearAll(applicationContext)
                            PeerPrefs.clearAll(applicationContext)
                            updateProfileSwitchPillUi()
                            refreshMissedCallsBanner()
                            if (::directChatOverlay.isInitialized) {
                                directChatOverlay.visibility = View.GONE
                            }

                            refreshIdentityAndContactsAsync()
                            if (standbyDesired && listenErr == null) {
                                CallForegroundService.startStandby(applicationContext)
                            } else if (!standbyDesired) {
                                CallForegroundService.stopStandby(applicationContext)
                            }
                            updateListenBadgeUi()

                            if (listenErr != null) {
                                toast(
                                    AppLang.tr(
                                        "กู้คืนสำเร็จ แต่เริ่มรับสายไม่สำเร็จ: $listenErr",
                                        "Restored, but standby failed: $listenErr",
                                    )
                                )
                            }
                            showBackupSummaryDialog(isRestore = true, summary = summary)
                        }
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        runOnUiThread {
                            if (!isDestroyed) {
                                toast(
                                    AppLang.tr(
                                        "กู้คืนข้อมูลไม่สำเร็จ: ${res.error}",
                                        "Backup restore failed: ${res.error}",
                                    )
                                )
                            }
                        }
                    }
                }
            } finally {
                tempBackupFile.delete()
            }
        }
    }

    private fun refreshIdentityAndContactsAsync() {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        worker.execute {
            val whoamiRes = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeWhoamiJson(handle)
            )
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (whoamiRes is NativeTalkBridge.JniResult.Ok) {
                    val id = IdentitySummary.fromJson(whoamiRes.data)
                    currentIdentity = id
                    bindIdentityUi(id)
                }
                refreshContactsAsync()
                refreshNetworkHealthAsync(forceNotifyChange = false)
            }
        }
    }

    private fun showBackupSummaryDialog(isRestore: Boolean, summary: JSONObject) {
        val displayName = summary.optString("displayName", "-")
        val fp = summary.optString("fingerprint", "")
        val shortFp = if (fp.length > 16) "${fp.take(8)}…${fp.takeLast(8)}" else fp
        val contactCount = summary.optInt("contactCount", 0)
        val chatPeerCount = summary.optInt("chatPeerCount", 0)

        val title = if (isRestore) {
            AppLang.tr("✅ กู้คืนข้อมูลสำเร็จ", "✅ Backup Restored")
        } else {
            AppLang.tr("✅ สำรองข้อมูลเข้ารหัสสำเร็จ", "✅ Encrypted Backup Saved")
        }
        val msg = if (isRestore) {
            AppLang.tr(
                "กู้คืนข้อมูลเรียบร้อยแล้ว:\n• ชื่อตัวตน: $displayName\n• Fingerprint: $shortFp\n• รายชื่อเพื่อน: $contactCount รายการ\n• ประวัติแชท: $chatPeerCount คู่สนทนา",
                "Backup restored successfully:\n• Identity: $displayName\n• Fingerprint: $shortFp\n• Contacts: $contactCount\n• Chat histories: $chatPeerCount peer(s)",
            )
        } else {
            AppLang.tr(
                "บันทึกไฟล์สำรองเข้ารหัสเรียบร้อยแล้ว:\n• ชื่อตัวตน: $displayName\n• Fingerprint: $shortFp\n• รายชื่อเพื่อน: $contactCount รายการ\n• ประวัติแชท: $chatPeerCount คู่สนทนา",
                "Encrypted backup saved successfully:\n• Identity: $displayName\n• Fingerprint: $shortFp\n• Contacts: $contactCount\n• Chat histories: $chatPeerCount peer(s)",
            )
        }

        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton(AppLang.tr("ตกลง", "OK"), null)
            .show()
    }

    private fun isRestrictiveOemManufacturer(): Boolean {
        val mfr = Build.MANUFACTURER.orEmpty().lowercase(Locale.US)
        val brand = Build.BRAND.orEmpty().lowercase(Locale.US)
        val restrictive = setOf(
            "realme",
            "oppo",
            "oneplus",
            "xiaomi",
            "redmi",
            "poco",
            "vivo",
            "iqoo",
            "huawei",
            "honor",
            "samsung",
            "asus",
        )
        return restrictive.any { key -> mfr.contains(key) || brand.contains(key) }
    }

    private fun refreshBackgroundSetupBanner() {
        if (!::backgroundSetupBanner.isInitialized) return
        val batteryMissing = !isIgnoringBatteryOptimizations()
        val notifMissing = !NotificationManagerCompat.from(this).areNotificationsEnabled()
        val oemPending =
            isRestrictiveOemManufacturer() && !CallForegroundService.isOemAutostartConfirmed(applicationContext)
        val shouldShow =
            (batteryMissing || notifMissing || detectedMissedBootThisLaunch || oemPending) &&
                !bannerDismissedForSession

        if (!shouldShow) {
            backgroundSetupBanner.visibility = View.GONE
            return
        }

        backgroundSetupBanner.visibility = View.VISIBLE
        backgroundSetupBannerTitle.text = if (detectedMissedBootThisLaunch) {
            AppLang.tr(
                "⚠️ รีบูตล่าสุด p2pecho ไม่เปิดอัตโนมัติ — แตะเพื่อตั้งค่า Auto-launch",
                "⚠️ p2pecho did not auto-start after reboot — tap to configure Auto-launch",
            )
        } else {
            AppLang.tr(
                "⚠️ ตั้งค่าการทำงานพื้นหลังเพื่อให้รับสายได้ตลอด (แม้ปิดจอ/รีบูต)",
                "⚠️ Configure background execution to receive calls reliably",
            )
        }

        val missingParts = mutableListOf<String>()
        if (batteryMissing) missingParts.add(AppLang.tr("ไม่จำกัดแบตเตอรี่", "Unrestricted battery"))
        if (notifMissing) missingParts.add(AppLang.tr("สิทธิ์แจ้งเตือน", "Notification permission"))
        if (oemPending || detectedMissedBootThisLaunch) {
            val mfrLabel = Build.MANUFACTURER?.takeIf { it.isNotBlank() } ?: AppLang.tr("รุ่นมือถือ", "Device")
            missingParts.add("Auto-launch ($mfrLabel)")
        }
        backgroundSetupBannerDesc.text = AppLang.tr(
            "รายการที่ควรเปิด: ${missingParts.joinToString(" · ")}",
            "Recommended: ${missingParts.joinToString(" · ")}",
        )
    }

    private fun getOemAutostartGuidePair(): Pair<String, String> {
        val mfr = Build.MANUFACTURER.orEmpty().lowercase(Locale.US)
        val brand = Build.BRAND.orEmpty().lowercase(Locale.US)
        val model = Build.MODEL.orEmpty().ifBlank { Build.MANUFACTURER.orEmpty() }
        return when {
            mfr.contains("realme") || brand.contains("realme") ||
                mfr.contains("oppo") || brand.contains("oppo") ||
                mfr.contains("oneplus") || brand.contains("oneplus") -> {
                "Realme / OPPO / OnePlus (ColorOS · $model)" to
                    AppLang.tr(
                        "ข้อมูลแอป → การใช้แบตเตอรี่ (Battery usage) → เปิด \"Allow background activity\" และ \"Allow auto launch\"",
                        "App info → Battery usage → Enable \"Allow background activity\" and \"Allow auto launch\"",
                    )
            }
            mfr.contains("xiaomi") || brand.contains("xiaomi") ||
                mfr.contains("redmi") || brand.contains("redmi") ||
                mfr.contains("poco") || brand.contains("poco") -> {
                "Xiaomi / Redmi / Poco (MIUI / HyperOS · $model)" to
                    AppLang.tr(
                        "ข้อมูลแอป → เปิดใช้งานอัตโนมัติ (Autostart) และ ประหยัดแบตเตอรี่ → ไม่มีข้อจำกัด",
                        "App info → Autostart (ON) and Battery saver → No restrictions",
                    )
            }
            mfr.contains("vivo") || brand.contains("vivo") ||
                mfr.contains("iqoo") || brand.contains("iqoo") -> {
                "Vivo / iQOO ($model)" to
                    AppLang.tr(
                        "ข้อมูลแอป → แบตเตอรี่ → อนุญาตการใช้พลังงานพื้นหลังสูง และเปิด Autostart",
                        "App info → Battery → Allow high background power usage and enable Autostart",
                    )
            }
            mfr.contains("samsung") || brand.contains("samsung") -> {
                "Samsung (One UI · $model)" to
                    AppLang.tr(
                        "ข้อมูลแอป → แบตเตอรี่ → ไม่จำกัด (Unrestricted) และนำออกจาก Deep sleeping apps",
                        "App info → Battery → Unrestricted and remove from Deep sleeping apps",
                    )
            }
            else -> {
                AppLang.tr("รุ่นอื่นๆ ($model)", "Other devices ($model)") to
                    AppLang.tr(
                        "ข้อมูลแอป → แบตเตอรี่ → ไม่จำกัด (Unrestricted)",
                        "App info → Battery → Unrestricted",
                    )
            }
        }
    }

    private fun showBackgroundSetupGuideDialog() {
        val batteryOk = isIgnoringBatteryOptimizations()
        val notifOk = NotificationManagerCompat.from(this).areNotificationsEnabled()
        val oemConfirmed = CallForegroundService.isOemAutostartConfirmed(applicationContext)
        val oemOk = !isRestrictiveOemManufacturer() || (oemConfirmed && !detectedMissedBootThisLaunch)
        val (oemHeading, oemSteps) = getOemAutostartGuidePair()

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(12))
        }

        fun makeChecklistCard(statusEmoji: String, title: String, detail: String, ok: Boolean): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = cardDrawable(COL_SURFACE_ALT, if (ok) COL_EMERALD else COL_AMBER, 10)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(10) }

                addView(
                    TextView(this@MainActivity).apply {
                        text = "$statusEmoji $title"
                        textSize = 13f
                        setTypeface(Typeface.DEFAULT_BOLD)
                        setTextColor(if (ok) COL_EMERALD else COL_AMBER)
                    }
                )
                addView(
                    TextView(this@MainActivity).apply {
                        text = detail
                        textSize = 12f
                        setTextColor(COL_TEXT)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(4) }
                    }
                )
            }
        }

        body.addView(
            makeChecklistCard(
                if (batteryOk) "✅" else "⚠️",
                AppLang.tr("1. ไม่จำกัดแบตเตอรี่ (Battery Optimization)", "1. Unrestricted Battery (Battery Optimization)"),
                if (batteryOk) {
                    AppLang.tr(
                        "อนุญาตให้ทำงานพื้นหลังแบบไม่จำกัดแบตเตอรี่แล้ว",
                        "Background execution is unrestricted",
                    )
                } else {
                    AppLang.tr(
                        "ยังถูกจำกัดแบตเตอรี่ — ระบบอาจหยุดการทำงานเมื่อล็อกหน้าจอ",
                        "Battery restricted — OS may stop standby when screen locks",
                    )
                },
                batteryOk,
            )
        )
        body.addView(
            makeChecklistCard(
                if (notifOk) "✅" else "⚠️",
                AppLang.tr("2. สิทธิ์การแจ้งเตือนสายเข้า (Notifications)", "2. Call & Message Notifications"),
                if (notifOk) {
                    AppLang.tr(
                        "เปิดสิทธิ์การแจ้งเตือนสายเรียกเข้าและข้อความแล้ว",
                        "Incoming call and message notifications are enabled",
                    )
                } else {
                    AppLang.tr(
                        "ปิดการแจ้งเตือนอยู่ — จะไม่เห็นสายเรียกเข้าและแถบสถานะ Standby",
                        "Notifications disabled — incoming calls and standby alerts will not appear",
                    )
                },
                notifOk,
            )
        )
        body.addView(
            makeChecklistCard(
                if (oemOk) "✅" else "⚠️",
                AppLang.tr("3. เปิดใช้งานอัตโนมัติเฉพาะรุ่น · $oemHeading", "3. Device Auto-Launch · $oemHeading"),
                oemSteps,
                oemOk,
            )
        )

        var dialogRef: AlertDialog? = null

        val batteryBtn = makeActionButton(
            AppLang.tr("🔋 ตั้งค่าไม่จำกัดแบตเตอรี่", "🔋 Configure Unrestricted Battery"),
            COL_SURFACE_ALT,
            COL_ACCENT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
            setOnClickListener { openBatteryOptimizationSettings() }
        }
        body.addView(batteryBtn)

        if (!notifOk) {
            val notifBtn = makeActionButton(
                AppLang.tr("🔔 เปิดตั้งค่าการแจ้งเตือน", "🔔 Open Notification Settings"),
                COL_SURFACE_ALT,
                COL_AMBER,
            ).apply {
                textSize = 13f
                setPadding(dp(12), dp(11), dp(12), dp(11))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) }
                setOnClickListener {
                    try {
                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        }
                        startActivity(intent)
                    } catch (_: Exception) {
                        try {
                            startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", packageName, null),
                                )
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            body.addView(notifBtn)
        }

        val appInfoBtn = makeActionButton(
            AppLang.tr("⚙️ เปิดหน้าข้อมูลแอป (App Info)", "⚙️ Open App Info"),
            COL_SURFACE_ALT,
            COL_TEXT,
        ).apply {
            textSize = 13f
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null),
                        )
                    )
                } catch (_: Exception) {
                    toast(AppLang.tr("ไม่สามารถเปิดหน้าข้อมูลแอปได้", "Unable to open App Info"))
                }
            }
        }
        body.addView(appInfoBtn)

        val confirmBtn = makeActionButton(
            AppLang.tr("✅ ตั้งค่าเรียบร้อยแล้ว", "✅ Setup Completed"),
            COL_EMERALD,
            COL_BG,
        ).apply {
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
            setOnClickListener {
                CallForegroundService.setOemAutostartConfirmed(applicationContext, true)
                detectedMissedBootThisLaunch = false
                dialogRef?.dismiss()
                refreshBackgroundSetupBanner()
                toast(AppLang.tr("บันทึกสถานะการตั้งค่าพื้นหลังแล้ว", "Background setup status saved"))
            }
        }
        body.addView(confirmBtn)

        scroll.addView(body)
        dialogRef = AlertDialog.Builder(this)
            .setTitle(AppLang.tr("ตั้งค่ารับสายพื้นหลัง & Auto-launch", "Background Standby & Auto-Launch"))
            .setView(scroll)
            .setNegativeButton(AppLang.tr("ปิด", "Close"), null)
            .create()
        dialogRef.show()
    }

    private fun maybePromptBatteryOptimizationOnce() {
        if (isIgnoringBatteryOptimizations()) return
        val prefs = getSharedPreferences("p2pecho_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("battery_opt_prompted_v1", false)) return
        prefs.edit().putBoolean("battery_opt_prompted_v1", true).apply()

        showBackgroundSetupGuideDialog()
    }

    private fun openBatteryOptimizationSettings() {
        if (isIgnoringBatteryOptimizations()) {
            toast(
                AppLang.tr(
                    "✅ ตั้งค่าไม่จำกัดแบตเตอรี่ไว้แล้ว (เปิดหน้าข้อมูลแอปเพื่อตรวจ Autostart)",
                    "✅ Unrestricted battery already enabled (opening App Info to check Autostart)",
                )
            )
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null),
                    )
                )
            } catch (_: Exception) {
            }
            return
        }
        if (FlavorPlatform.tryDirectBatteryOptimizationPrompt(this)) {
            return
        }
        try {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            startActivity(intent)
        } catch (_: Exception) {
            try {
                val fallback = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null),
                )
                startActivity(fallback)
            } catch (_: Exception) {
                toast(
                    AppLang.tr(
                        "ไม่สามารถเปิดหน้าตั้งค่าแบตเตอรี่อัตโนมัติได้ กรุณาตั้งค่าในเมนู แอป > แบตเตอรี่ > ไม่จำกัด",
                        "Unable to open battery settings automatically. Please set App > Battery > Unrestricted manually.",
                    )
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // Engine UI Event Dispatcher (Fed by CallForegroundService / TalkEngineManager)
    // -------------------------------------------------------------------------
    private fun handleEngineEventOnUi(ev: JSONObject) {
        when (ev.optString("type", "")) {
            "IncomingCall" -> {
                TalkEngineManager.clearLocalRejectInitiated()
                val caller = ev.optString("callerName", "Unknown")
                val fp = ev.optString("fingerprint", "")
                showIncomingOverlay(caller, fp)
            }
            "CallWaiting" -> {
                TalkEngineManager.clearLocalRejectInitiated()
                val caller = ev.optString("callerName", "Unknown")
                val fp = ev.optString("fingerprint", "")
                showCallWaitingBanner(caller, fp)
            }
            "CallWaitingEnded" -> {
                val reason = ev.optString("reason", "")
                val waitingCaller = pendingCallWaitingCaller ?: TalkEngineManager.pendingCallWaitingCaller
                val waitingFp = pendingCallWaitingFingerprint
                    ?: TalkEngineManager.pendingCallWaitingFingerprint.orEmpty()
                TalkEngineManager.pendingCallWaitingCaller = null
                TalkEngineManager.pendingCallWaitingFingerprint = null
                hideCallWaitingBanner()
                val wasLocalReject = TalkEngineManager.consumeLocalRejectInitiated()
                if (reason.equals("caller cancelled", ignoreCase = true) &&
                    !wasLocalReject &&
                    (!waitingCaller.isNullOrBlank() || waitingFp.isNotBlank())
                ) {
                    val missedName = resolveCallerDisplayName(waitingCaller.orEmpty(), waitingFp)
                    CallForegroundService.showMissedCallNotification(applicationContext, missedName, waitingFp)
                }
            }
            "Connected" -> {
                TalkEngineManager.clearLocalRejectInitiated()
                stopAndReleaseAudioPlayer()
                cancelVoiceNoteRecording(silent = true)
                stopRingtoneAndRingback()
                CallForegroundService.dismissIncomingCallAlert(applicationContext)
                hideCallWaitingBanner()
                if (hangupRequested) return
                val rawPeerName = ev.optString("peerName", AppLang.tr("คู่สาย", "Peer"))
                val resolvedFp = ev.optString("fingerprint", "")
                    .ifBlank {
                        pendingIncomingFingerprint
                            ?: TalkEngineManager.pendingIncomingFingerprint.orEmpty()
                    }
                val peerName = resolveCallerDisplayName(
                    rawPeerName,
                    resolvedFp
                )
                if (resolvedFp.isNotBlank()) {
                    activeCallPeerFingerprint = resolvedFp
                }
                val connDirection = if (
                    !pendingIncomingFingerprint.isNullOrBlank() ||
                    !pendingIncomingCaller.isNullOrBlank() ||
                    !TalkEngineManager.pendingIncomingFingerprint.isNullOrBlank() ||
                    !TalkEngineManager.pendingIncomingCaller.isNullOrBlank()
                ) {
                    "in"
                } else {
                    TalkEngineManager.activeCallDirection ?: "out"
                }
                currentRoute = ev.optString("route", "DIRECT").uppercase(Locale.US)
                val rawCodec = ev.optString("codec", "").lowercase(Locale.US)
                currentCodec = when {
                    rawCodec.contains("opus") -> "OPUS"
                    rawCodec.contains("pcm16") -> "PCM16"
                    rawCodec.isNotBlank() -> rawCodec.uppercase(Locale.US)
                    else -> ""
                }
                currentRttMs = if (ev.isNull("rttMs")) null else ev.optDouble("rttMs")
                currentEpoch = ev.optInt("epoch", 1)

                TalkEngineManager.recordConnectedCallContext(
                    peerFingerprint = resolvedFp,
                    peerName = peerName,
                    direction = connDirection,
                    codec = currentCodec,
                    route = currentRoute,
                )

                pendingIncomingCaller = null
                pendingIncomingFingerprint = null
                TalkEngineManager.pendingIncomingCaller = null
                TalkEngineManager.pendingIncomingFingerprint = null

                if (!TalkEngineManager.inCall) {
                    TalkEngineManager.startCallMedia(applicationContext, peerName)
                } else {
                    TalkEngineManager.activePeerName = peerName
                    CallForegroundService.updateCall(
                        applicationContext,
                        peerName,
                        buildTelemetrySummary(),
                    )
                }
                if (!::directChatOverlay.isInitialized || directChatOverlay.visibility != View.VISIBLE) {
                    showActiveCallOverlay(peerName, isDialing = false)
                } else {
                    syncDirectChatCallStateUi()
                }
                startCallTimerIfNeeded()
                updateCallStatusBadge()
            }
            "Chat" -> {
                val text = ev.optString("text", "")
                toast(AppLang.tr("ข้อความจากเวอร์ชันเก่า: $text", "Legacy message: $text"))
            }
            "DirectMessage" -> {
                val id = ev.optString("id", "")
                val peerFp = ev.optString("peerFingerprint", "")
                if (PeerPrefs.isPeerBlocked(applicationContext, peerFp)) {
                    return
                }
                val peerName = ev.optString("peerName", AppLang.tr("เพื่อน", "Friend"))
                val text = ev.optString("text", "")
                val ts = ev.optLong("ts", System.currentTimeMillis() / 1000L)
                val replyToId = if (ev.isNull("replyToId")) null else ev.optString("replyToId", "").takeIf { it.isNotBlank() }
                val replyToPreview = if (ev.isNull("replyToPreview")) null else ev.optString("replyToPreview", "").takeIf { it.isNotBlank() }
                if (callOverlay.visibility == View.VISIBLE) {
                    unreadChatCount += 1
                    updateChatToggleButton()
                }
                val record = ChatRecordItem(
                    id = id,
                    peerFingerprint = peerFp,
                    direction = "in",
                    kind = "text",
                    text = text,
                    fileName = null,
                    filePath = null,
                    fileSize = null,
                    sha256 = null,
                    ts = ts,
                    status = "received",
                    replyToId = replyToId,
                    replyToPreview = replyToPreview,
                )
                handleIncomingDirectRecord(peerFp, peerName, record)
            }
            "DirectFileReceived" -> {
                val id = ev.optString("id", "")
                val peerFp = ev.optString("peerFingerprint", "")
                if (PeerPrefs.isPeerBlocked(applicationContext, peerFp)) {
                    return
                }
                val peerName = ev.optString("peerName", AppLang.tr("เพื่อน", "Friend"))
                val fileName = ev.optString("fileName", "file.bin")
                val filePath = ev.optString("filePath", "")
                val fileSize = ev.optLong("fileSize", 0L)
                val sha256 = ev.optString("sha256", "")
                val ts = ev.optLong("ts", System.currentTimeMillis() / 1000L)
                if (callOverlay.visibility == View.VISIBLE) {
                    unreadChatCount += 1
                    updateChatToggleButton()
                }
                val record = ChatRecordItem(
                    id = id,
                    peerFingerprint = peerFp,
                    direction = "in",
                    kind = "file",
                    text = null,
                    fileName = fileName,
                    filePath = filePath,
                    fileSize = fileSize,
                    sha256 = sha256,
                    ts = ts,
                    status = "received",
                )
                handleIncomingDirectRecord(peerFp, peerName, record)
            }
            "Rekeyed" -> {
                currentEpoch = ev.optInt("epoch", currentEpoch + 1)
                updateCallStatusBadge()
                toast(
                    AppLang.tr(
                        "คู่สายหมุนคีย์ PQ-Hybrid แล้ว (Epoch $currentEpoch)",
                        "Peer rotated PQ-Hybrid keys (Epoch $currentEpoch)",
                    )
                )
                TalkEngineManager.activePeerName?.let { peer ->
                    CallForegroundService.updateCall(
                        applicationContext,
                        peer,
                        buildTelemetrySummary(),
                    )
                }
            }
            "Muted" -> {
                val peerMuted = ev.optBoolean("muted", false)
                toast(
                    if (peerMuted) AppLang.tr("คู่สายปิดไมโครโฟน", "Peer muted microphone")
                    else AppLang.tr("คู่สายเปิดไมโครโฟน", "Peer unmuted microphone"),
                )
            }
            "Hangup" -> {
                val hadPendingIncoming =
                    !pendingIncomingCaller.isNullOrBlank() ||
                        !pendingIncomingFingerprint.isNullOrBlank() ||
                        !TalkEngineManager.pendingIncomingCaller.isNullOrBlank() ||
                        !TalkEngineManager.pendingIncomingFingerprint.isNullOrBlank()
                val missedRawCaller = pendingIncomingCaller
                    ?: TalkEngineManager.pendingIncomingCaller.orEmpty()
                val missedFp = pendingIncomingFingerprint
                    ?: TalkEngineManager.pendingIncomingFingerprint.orEmpty()
                val wasLocalReject = TalkEngineManager.consumeLocalRejectInitiated()
                CallForegroundService.dismissIncomingCallAlert(applicationContext)
                TalkEngineManager.pendingIncomingCaller = null
                TalkEngineManager.pendingIncomingFingerprint = null
                if (!TalkEngineManager.inCall && hadPendingIncoming && !wasLocalReject) {
                    val missedName = resolveCallerDisplayName(missedRawCaller, missedFp)
                    CallForegroundService.showMissedCallNotification(applicationContext, missedName, missedFp)
                }
                if (TalkEngineManager.inCall) {
                    TalkEngineManager.stopCallMedia(applicationContext)
                }
                val reason = ev.optString("reason", "")
                val msg = if (reason.isNotBlank()) {
                    AppLang.tr("จบการสนทนา ($reason)", "Call ended ($reason)")
                } else {
                    AppLang.tr("จบการสนทนา", "Call ended")
                }
                hideCallOverlay(msg)
            }
            "Error" -> {
                val msg = ev.optString("message", AppLang.tr("เกิดข้อผิดพลาด", "Unknown error"))
                toast(AppLang.tr("แจ้งเตือนระบบ: $msg", "System alert: $msg"))
                if (::callOverlay.isInitialized &&
                    callOverlay.visibility == View.VISIBLE &&
                    !TalkEngineManager.inCall &&
                    !TalkEngineManager.isDialing &&
                    pendingIncomingCaller.isNullOrBlank()
                ) {
                    hideCallOverlay(null)
                }
            }
        }
    }

    private fun buildTelemetrySummary(): String {
        val rttPart = currentRttMs?.let { "${it.roundToInt()}ms" } ?: "--ms"
        val codecPart = if (currentCodec.isNotBlank()) " · $currentCodec" else ""
        return "PQ$codecPart · $currentRoute · $rttPart · E$currentEpoch"
    }

    private fun updateCallStatusBadge() {
        val rttPart = currentRttMs?.let { "${it.roundToInt()}ms" } ?: "--ms"
        val routeLabel = if (currentRoute == "IDLE") "DIRECT" else currentRoute
        val codecPart = if (currentCodec.isNotBlank()) " · $currentCodec" else ""
        callStatusBadge.text = "🔒 PQ$codecPart · $routeLabel · $rttPart"
        callEpochSubText.text = if (TalkEngineManager.isAudioFocusInterrupted) {
            AppLang.tr(
                "⏸ พักเสียงชั่วคราว (มีสาย/แอปอื่นใช้เสียง)",
                "⏸ Audio paused (another call/app active)",
            )
        } else {
            "Epoch $currentEpoch · X25519 + ML-KEM-768"
        }
    }

    private fun syncCallControlsUi() {
        val muted = TalkEngineManager.isMuted
        muteButton.text = if (muted) "🔇" else "🎤"
        muteButton.background = circleButtonDrawable(
            if (muted) COL_AMBER else COL_SURFACE_ALT,
            if (muted) COL_AMBER else COL_BORDER,
        )
        muteButton.setTextColor(if (muted) COL_BG else COL_TEXT)
        muteLabelText.text = if (muted) {
            AppLang.tr("ปิดไมค์อยู่", "Muted")
        } else {
            AppLang.tr("ปิดไมค์", "Mute")
        }
        muteLabelText.setTextColor(if (muted) COL_AMBER else COL_SUBTEXT)

        val spk = TalkEngineManager.isSpeakerphoneOn()
        val (routeIcon, routeLabel) = TalkEngineManager.getActiveAudioRouteLabel()
        val isHeadsetActive = routeIcon == "🎧"
        val highlight = spk || isHeadsetActive
        speakerButton.text = routeIcon
        speakerButton.background = circleButtonDrawable(
            if (highlight) COL_ACCENT else COL_SURFACE_ALT,
            if (highlight) COL_ACCENT else COL_BORDER,
        )
        speakerButton.setTextColor(if (highlight) COL_BG else COL_TEXT)
        speakerLabelText.text = routeLabel
        speakerLabelText.setTextColor(if (highlight) COL_ACCENT else COL_SUBTEXT)

        updateChatToggleButton()
    }

    private fun showAudioRoutePickerDialog(routes: List<AudioRouteOption>) {
        val labels = routes.map { opt ->
            val mark = if (opt.isSelected) " ✓" else ""
            "${opt.icon} ${opt.label}$mark"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("เลือกอุปกรณ์เสียงและไมค์", "Select Audio Output & Mic"))
            .setItems(labels) { _, which ->
                val chosen = routes.getOrNull(which) ?: return@setItems
                TalkEngineManager.selectAudioRoute(chosen)
                syncCallControlsUi()
                toast(AppLang.tr("สลับเสียง/ไมค์ไปที่ ${chosen.label}", "Audio switched to ${chosen.label}"))
            }
            .setNegativeButton(AppLang.tr("ปิด", "Close"), null)
            .show()
    }

    // -------------------------------------------------------------------------
    // Task J2.2 / J2.4 / J2.5: Dedicated 1:1 Direct Chat Screen, File Attach,
    // Emoji Picker Grid & Incoming Message Notification
    // -------------------------------------------------------------------------
    private fun createMessageNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                MESSAGE_CHANNEL_ID,
                "p2pecho Direct Messages & Files",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = AppLang.tr(
                    "แจ้งเตือนข้อความและไฟล์เข้ารหัส PQ-Hybrid 1:1 ที่ส่งเข้ามาใหม่",
                    "Alerts for new encrypted 1:1 PQ-Hybrid messages and files",
                )
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 220, 120, 220)
                setShowBadge(true)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun captureChatIntentExtras(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        val fp = intent.getStringExtra(EXTRA_OPEN_CHAT_PEER_FP)?.trim()
        val name = intent.getStringExtra(EXTRA_OPEN_CHAT_PEER_NAME)?.trim()
        if (action == ACTION_SWITCH_TO_PROFILE) {
            val targetProfile = intent.getStringExtra(EXTRA_TARGET_PROFILE_ID)?.trim()
            if (!targetProfile.isNullOrEmpty()) {
                pendingSwitchProfileId = targetProfile
            }
            if (!fp.isNullOrEmpty() || !name.isNullOrEmpty()) {
                pendingOpenChatPeerFp = fp
                pendingOpenChatPeerName = name
            }
            intent.action = null
            intent.removeExtra(EXTRA_TARGET_PROFILE_ID)
            intent.removeExtra(EXTRA_OPEN_CHAT_PEER_FP)
            intent.removeExtra(EXTRA_OPEN_CHAT_PEER_NAME)
            return
        }
        if (action == ACTION_CALLBACK_PEER && (!fp.isNullOrEmpty() || !name.isNullOrEmpty())) {
            pendingCallbackPeerFp = fp
            pendingCallbackPeerName = name
            intent.removeExtra(EXTRA_OPEN_CHAT_PEER_FP)
            intent.removeExtra(EXTRA_OPEN_CHAT_PEER_NAME)
            if (intent.action == ACTION_CALLBACK_PEER) {
                intent.action = null
            }
            return
        }
        if (!fp.isNullOrEmpty() || !name.isNullOrEmpty()) {
            pendingOpenChatPeerFp = fp
            pendingOpenChatPeerName = name
            intent.removeExtra(EXTRA_OPEN_CHAT_PEER_FP)
            intent.removeExtra(EXTRA_OPEN_CHAT_PEER_NAME)
            if (intent.action == ACTION_OPEN_CHAT) {
                intent.action = null
            }
        }
    }

    private fun isAppCurrentlyLocked(): Boolean =
        ::appLockOverlay.isInitialized && appLockOverlay.visibility == View.VISIBLE

    private fun tryConsumePendingNavigationIntents() {
        if (isAppCurrentlyLocked()) return
        if (pendingSwitchAcceptStandby) {
            pendingSwitchAcceptStandby = false
            performSwitchAndAcceptStandbyCall()
            return
        }
        val targetPid = pendingSwitchProfileId
        if (!targetPid.isNullOrEmpty()) {
            pendingSwitchProfileId = null
            if (targetPid != ProfileStore.getActiveProfileId(applicationContext)) {
                val isProtected = ProfileStore.isIdentityPassphraseProtected(
                    ProfileStore.getStateDir(applicationContext, targetPid)
                )
                val inStandby = targetPid == TalkEngineManager.standbyProfileId
                if (isProtected && !inStandby) {
                    showUnlockProfileDialog(targetPid, isColdStart = false)
                    return
                }
                performProfileSwitch(targetPid, null)
                return
            }
        }
        tryOpenPendingDirectChatFromIntent()
        tryOpenPendingCallbackFromIntent()
    }

    private fun tryOpenPendingCallbackFromIntent() {
        if (isAppCurrentlyLocked()) return
        val targetFp = pendingCallbackPeerFp
        val targetName = pendingCallbackPeerName
        if (targetFp.isNullOrEmpty() && targetName.isNullOrEmpty()) return

        if (!targetFp.isNullOrEmpty()) {
            CallForegroundService.dismissMissedCallNotification(applicationContext, targetFp)
        }

        val matched = when {
            !targetFp.isNullOrEmpty() -> cachedContacts.firstOrNull {
                it.peerFingerprint.equals(targetFp, ignoreCase = true)
            }
            !targetName.isNullOrEmpty() -> cachedContacts.firstOrNull {
                it.name.equals(targetName, ignoreCase = true) ||
                    it.effectiveName.equals(targetName, ignoreCase = true)
            }
            else -> null
        }

        if (matched != null) {
            pendingCallbackPeerFp = null
            pendingCallbackPeerName = null
            dialContact(matched)
        } else if (!targetName.isNullOrEmpty() && TalkEngineManager.engineHandle != 0L) {
            pendingCallbackPeerFp = null
            pendingCallbackPeerName = null
            dialContact(
                ContactSummary(
                    name = targetName,
                    alias = null,
                    peerFingerprint = targetFp.orEmpty(),
                    endpointId = "",
                    directAddr = null,
                    addedAt = 0L,
                )
            )
        }
    }

    private fun tryOpenPendingDirectChatFromIntent() {
        if (isAppCurrentlyLocked()) return
        val targetFp = pendingOpenChatPeerFp
        val targetName = pendingOpenChatPeerName
        if (targetFp.isNullOrEmpty() && targetName.isNullOrEmpty()) return

        if (!targetFp.isNullOrEmpty()) {
            CallForegroundService.dismissMissedCallNotification(applicationContext, targetFp)
        }

        val matched = when {
            !targetFp.isNullOrEmpty() -> cachedContacts.firstOrNull {
                it.peerFingerprint.equals(targetFp, ignoreCase = true)
            }
            !targetName.isNullOrEmpty() -> cachedContacts.firstOrNull {
                it.name.equals(targetName, ignoreCase = true) ||
                    it.effectiveName.equals(targetName, ignoreCase = true)
            }
            else -> null
        }
        if (matched != null) {
            pendingOpenChatPeerFp = null
            pendingOpenChatPeerName = null
            openDirectChat(matched)
        }
    }

    private fun buildDirectChatOverlay(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_BG)
            setPadding(0, 0, 0, 0)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // Flat Top Bar: [‹] [Name + 🔒 PQ-Hybrid] [🔄 ส่งคิว] [📞]
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(6), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val backBtn = Button(this).apply {
            text = "‹"
            isAllCaps = false
            textSize = 26f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(4), 0, dp(4), dp(2))
            minWidth = dp(40)
            minimumWidth = dp(40)
            minHeight = dp(40)
            minimumHeight = dp(40)
            setOnClickListener { closeDirectChatOverlay() }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply {
                    leftMargin = dp(4)
                    rightMargin = dp(6)
                }
        }
        directChatPeerTitleText = TextView(this).apply {
            text = AppLang.tr("เพื่อน", "Friend")
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        directChatSubBadgeText = TextView(this).apply {
            text = "🔒 PQ-Hybrid"
            textSize = 11f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_EMERALD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(directChatPeerTitleText)
        titleCol.addView(directChatSubBadgeText)

        directChatFlushBtn = makeActionButton(AppLang.tr("🔄 ส่งคิว", "🔄 Flush"), COL_SURFACE_ALT, COL_AMBER).apply {
            textSize = 11f
            setPadding(dp(9), dp(6), dp(9), dp(6))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) }
            setOnClickListener { flushDirectOutboxForActivePeer() }
        }

        directChatSearchToggleBtn = Button(this).apply {
            text = "🔍"
            isAllCaps = false
            textSize = 16f
            setTextColor(COL_TEXT)
            background = circleDrawable(COL_SURFACE_ALT)
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { setChatSearchVisible(!isChatSearchOpen) }
        }

        callFromChatBtn = Button(this).apply {
            text = "📞"
            isAllCaps = false
            textSize = 17f
            setTextColor(COL_EMERALD)
            background = circleDrawable(COL_SURFACE_ALT)
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener {
                val target = activeDirectChatContact ?: return@setOnClickListener
                setEmojiPickerVisible(false)
                setAttachTrayVisible(false)
                hideKeyboard(directChatInput)
                dialContact(target)
            }
        }

        topBar.addView(backBtn)
        topBar.addView(titleCol)
        topBar.addView(directChatFlushBtn)
        topBar.addView(directChatSearchToggleBtn)
        topBar.addView(callFromChatBtn)

        directChatMoreBtn = Button(this).apply {
            text = "⋮"
            isAllCaps = false
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            background = circleDrawable(COL_SURFACE_ALT)
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                leftMargin = dp(6)
            }
            setOnClickListener { anchor ->
                val target = activeDirectChatContact ?: return@setOnClickListener
                val isMuted = PeerPrefs.isPeerMuted(applicationContext, target.peerFingerprint)
                val isBlocked = PeerPrefs.isPeerBlocked(applicationContext, target.peerFingerprint)
                val popup = PopupMenu(this@MainActivity, anchor)
                popup.menu.add(0, 4, 0, AppLang.tr("✏️ เปลี่ยนชื่อเล่น", "✏️ Rename Nickname"))
                popup.menu.add(
                    0,
                    5,
                    1,
                    if (isMuted) {
                        AppLang.tr("🔔 เปิดเสียงแจ้งเตือนเพื่อนนี้", "🔔 Unmute notifications")
                    } else {
                        AppLang.tr("🔕 ปิดเสียงแจ้งเตือนเพื่อนนี้", "🔕 Mute notifications")
                    },
                )
                popup.menu.add(
                    0,
                    6,
                    2,
                    if (isBlocked) {
                        AppLang.tr("✅ ปลดบล็อกเพื่อนนี้", "✅ Unblock peer")
                    } else {
                        AppLang.tr("🚫 บล็อกเพื่อนนี้", "🚫 Block peer")
                    },
                )
                popup.menu.add(0, 1, 3, AppLang.tr("🔐 ตรวจ Safety Number", "🔐 Verify Safety Number"))
                popup.menu.add(0, 2, 4, AppLang.tr("⏱️ ตั้งเวลาลบแชทอัตโนมัติ", "⏱️ Disappearing Messages"))
                popup.menu.add(0, 3, 5, AppLang.tr("🗑️ ล้างประวัติแชท", "🗑️ Clear Chat History"))
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> showSafetyNumberDialog(target)
                        2 -> showDisappearingMessagesDialog(target)
                        3 -> confirmAndClearPeerChatHistory(target)
                        4 -> showEditNicknameDialog(target)
                        5 -> togglePeerMute(target)
                        6 -> confirmAndToggleBlockPeer(target)
                    }
                    true
                }
                popup.show()
            }
        }
        topBar.addView(directChatMoreBtn)
        root.addView(topBar)

        root.addView(
            View(this).apply {
                setBackgroundColor(COL_BORDER)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(1),
                )
            }
        )

        // Collapsible Inline Local Search Bar
        chatSearchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        chatSearchInput = makeEditText(AppLang.tr("ค้นหาข้อความในห้องแชท...", "Search in chat...")).apply {
            textSize = 13.5f
            maxLines = 1
            isSingleLine = true
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    chatSearchQuery = s?.toString().orEmpty().trim()
                    renderDirectChatMessages()
                }
            })
        }
        chatSearchCountText = TextView(this).apply {
            text = ""
            textSize = 11.5f
            setTextColor(COL_SUBTEXT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) }
        }
        val closeSearchBtn = Button(this).apply {
            text = "✕"
            isAllCaps = false
            textSize = 14f
            setTextColor(COL_SUBTEXT)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            minWidth = dp(32)
            minimumWidth = dp(32)
            minHeight = dp(32)
            minimumHeight = dp(32)
            setOnClickListener { setChatSearchVisible(false) }
        }
        chatSearchBar.addView(chatSearchInput)
        chatSearchBar.addView(chatSearchCountText)
        chatSearchBar.addView(closeSearchBtn)
        root.addView(chatSearchBar)

        // Blocked Peer Warning Banner with 1-tap Unblock
        directChatBlockedBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(0xFF29151B.toInt(), COL_DANGER, 10)
            setPadding(dp(12), dp(8), dp(10), dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                leftMargin = dp(10)
                rightMargin = dp(10)
                topMargin = dp(8)
                bottomMargin = dp(2)
            }
        }
        val blockedWarnTv = TextView(this).apply {
            text = AppLang.tr(
                "🚫 คุณกำลังบล็อกเพื่อนคนนี้อยู่ (สายและข้อความถูกปิดกั้น)",
                "🚫 You blocked this peer (calls & messages are blocked)",
            )
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        val unblockNowBtn = makeActionButton(AppLang.tr("ปลดบล็อก", "Unblock"), COL_DANGER, Color.WHITE).apply {
            textSize = 11.5f
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                val target = activeDirectChatContact ?: return@setOnClickListener
                confirmAndToggleBlockPeer(target)
            }
        }
        directChatBlockedBanner.addView(blockedWarnTv)
        directChatBlockedBanner.addView(unblockNowBtn)
        root.addView(directChatBlockedBanner)

        directChatActiveCallBanner = TextView(this).apply {
            text = AppLang.tr(
                "📞 กำลังสนทนากับ คู่สาย · 00:00 · แตะเพื่อกลับหน้าโทร",
                "📞 In call with Peer · 00:00 · Tap to return",
            )
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_EMERALD)
            background = cardDrawable(COL_EMERALD_BG, COL_EMERALD, 10)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                leftMargin = dp(10)
                rightMargin = dp(10)
                topMargin = dp(8)
                bottomMargin = dp(4)
            }
            setOnClickListener {
                returnToActiveCallFromChat()
            }
        }
        root.addView(directChatActiveCallBanner)

        // Full-bleed Message List Scroll Area
        directChatScrollView = ScrollView(this).apply {
            setBackgroundColor(COL_BG)
            isFillViewport = true
            clipToPadding = false
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
                if (bottom < oldBottom) {
                    post { fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
        directChatMessagesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        directChatScrollView.addView(directChatMessagesContainer)
        root.addView(directChatScrollView)

        root.addView(
            View(this).apply {
                setBackgroundColor(COL_BORDER)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(1),
                )
            }
        )

        // Bottom Smart Composer Bar (Reply Preview Bar + Normal Input / Recording Bar)
        val bottomBarOuter = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        replyPreviewBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(COL_SURFACE_ALT, COL_ACCENT, 10)
            setPadding(dp(10), dp(6), dp(8), dp(6))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
        }
        replyPreviewText = TextView(this).apply {
            text = ""
            textSize = 12.5f
            setTextColor(COL_TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        val cancelReplyBtn = Button(this).apply {
            text = "✕"
            isAllCaps = false
            textSize = 13f
            setTextColor(COL_SUBTEXT)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(4), dp(2), dp(4), dp(2))
            minWidth = dp(28)
            minimumWidth = dp(28)
            minHeight = dp(28)
            minimumHeight = dp(28)
            setOnClickListener { setPendingReplyTarget(null) }
        }
        replyPreviewBar.addView(replyPreviewText)
        replyPreviewBar.addView(cancelReplyBtn)
        bottomBarOuter.addView(replyPreviewBar)

        val bottomBarHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        directChatNormalInputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        directChatAttachBtn = Button(this).apply {
            text = "+"
            isAllCaps = false
            textSize = 22f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener {
                setAttachTrayVisible(!isAttachTrayOpen)
            }
        }

        directChatCameraBtn = Button(this).apply {
            text = "📷"
            isAllCaps = false
            textSize = 18f
            setTextColor(COL_TEXT)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener {
                setEmojiPickerVisible(false)
                setAttachTrayVisible(false)
                requestCameraAndTakeDirectPhoto()
            }
        }

        directChatGalleryBtn = Button(this).apply {
            text = "🖼️"
            isAllCaps = false
            textSize = 18f
            setTextColor(COL_TEXT)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener {
                setEmojiPickerVisible(false)
                setAttachTrayVisible(false)
                pickDirectFileLauncher.launch("image/*")
            }
        }

        directChatExpandToolsBtn = Button(this).apply {
            text = "›"
            isAllCaps = false
            textSize = 22f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_SUBTEXT)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, dp(2))
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(36))
            setOnClickListener {
                isComposerToolsExpanded = true
                updateDirectChatComposerState()
            }
        }

        val inputPillWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(dp(12), dp(2), dp(4), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply {
                    leftMargin = dp(4)
                    rightMargin = dp(6)
                }
        }

        directChatInput = EditText(this).apply {
            hint = AppLang.tr("พิมพ์ข้อความ...", "Type a message...")
            textSize = 15f
            setTextColor(COL_TEXT)
            setHintTextColor(COL_SUBTEXT)
            background = null
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setPadding(0, dp(7), dp(4), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val hasText = !s.isNullOrBlank()
                    if (hasText) {
                        isComposerToolsExpanded = false
                    } else if (!hasFocus()) {
                        isComposerToolsExpanded = true
                    }
                    updateDirectChatComposerState()
                }
            })
            setOnClickListener {
                if (isEmojiPickerOpen) setEmojiPickerVisible(false)
                if (isAttachTrayOpen) setAttachTrayVisible(false)
                isComposerToolsExpanded = false
                updateDirectChatComposerState()
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    if (isEmojiPickerOpen) setEmojiPickerVisible(false)
                    if (isAttachTrayOpen) setAttachTrayVisible(false)
                    isComposerToolsExpanded = false
                    updateDirectChatComposerState()
                }
            }
        }

        directChatEmojiToggleBtn = Button(this).apply {
            text = "😊"
            isAllCaps = false
            textSize = 18f
            setTextColor(COL_TEXT)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener {
                setEmojiPickerVisible(!isEmojiPickerOpen)
            }
        }

        inputPillWrapper.addView(directChatInput)
        inputPillWrapper.addView(directChatEmojiToggleBtn)

        directChatVoiceBtn = Button(this).apply {
            text = "🎙️"
            isAllCaps = false
            textSize = 19f
            setTextColor(COL_TEXT)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener {
                setEmojiPickerVisible(false)
                setAttachTrayVisible(false)
                startVoiceNoteRecording()
            }
        }

        directChatSendBtn = Button(this).apply {
            text = "➤"
            isAllCaps = false
            textSize = 17f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = circleDrawable(COL_ACCENT)
            setPadding(dp(2), 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener { sendDirectTextMessage() }
        }

        directChatNormalInputRow.addView(directChatAttachBtn)
        directChatNormalInputRow.addView(directChatCameraBtn)
        directChatNormalInputRow.addView(directChatGalleryBtn)
        directChatNormalInputRow.addView(directChatExpandToolsBtn)
        directChatNormalInputRow.addView(inputPillWrapper)
        directChatNormalInputRow.addView(directChatVoiceBtn)
        directChatNormalInputRow.addView(directChatSendBtn)

        // L3: Voice Recording Bar (Hidden until user taps 🎙️)
        directChatRecordingBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        directChatRecordSendPill = Button(this).apply {
            text = AppLang.tr(
                "🔴 กำลังอัด 00:00 · แตะเพื่อส่ง",
                "🔴 Recording 00:00 · Tap to send",
            )
            isAllCaps = false
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            background = pillDrawable(0xFF2D1219.toInt(), COL_DANGER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
            setOnClickListener { finishAndSendVoiceNote() }
        }

        directChatRecordCancelBtn = makeActionButton(AppLang.tr("✕ ยกเลิก", "✕ Cancel"), COL_SURFACE_ALT, COL_SUBTEXT).apply {
            textSize = 13f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { cancelVoiceNoteRecording(silent = false) }
        }

        directChatRecordingBar.addView(directChatRecordSendPill)
        directChatRecordingBar.addView(directChatRecordCancelBtn)

        bottomBarHost.addView(directChatNormalInputRow)
        bottomBarHost.addView(directChatRecordingBar)
        bottomBarOuter.addView(bottomBarHost)
        root.addView(bottomBarOuter)

        // Collapsible Emoji Picker Grid BELOW Composer Bar
        directChatEmojiGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(10), dp(10), dp(10), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val columns = 5
        val rows = (QUICK_EMOJIS.size + columns - 1) / columns
        for (r in 0 until rows) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (r < rows - 1) bottomMargin = dp(4)
                }
            }
            for (c in 0 until columns) {
                val idx = r * columns + c
                if (idx < QUICK_EMOJIS.size) {
                    val emoji = QUICK_EMOJIS[idx]
                    val emojiBtn = Button(this).apply {
                        text = emoji
                        isAllCaps = false
                        textSize = 20f
                        setBackgroundColor(COL_SURFACE_ALT)
                        setPadding(0, dp(4), 0, dp(4))
                        minWidth = 0
                        minimumWidth = 0
                        minHeight = 0
                        minimumHeight = 0
                        layoutParams = LinearLayout.LayoutParams(
                            0,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            1f,
                        ).apply {
                            if (c < columns - 1) rightMargin = dp(4)
                        }
                        setOnClickListener { insertEmojiAtCursor(emoji) }
                    }
                    rowLayout.addView(emojiBtn)
                } else {
                    rowLayout.addView(
                        View(this).apply {
                            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                        }
                    )
                }
            }
            directChatEmojiGrid.addView(rowLayout)
        }
        root.addView(directChatEmojiGrid)

        // Collapsible "+" Attach Tray BELOW Composer Bar
        directChatAttachTray = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(12), dp(12), dp(12), dp(14))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        directChatAttachTray.addView(
            buildTrayActionTile(AppLang.tr("🖼️\nรูปภาพ", "🖼️\nPhoto")) {
                setAttachTrayVisible(false)
                pickDirectFileLauncher.launch("image/*")
            }
        )
        directChatAttachTray.addView(
            buildTrayActionTile(AppLang.tr("📷\nถ่ายรูป", "📷\nCamera")) {
                setAttachTrayVisible(false)
                requestCameraAndTakeDirectPhoto()
            }
        )
        directChatAttachTray.addView(
            buildTrayActionTile(AppLang.tr("📁\nไฟล์", "📁\nFile")) {
                setAttachTrayVisible(false)
                pickDirectFileLauncher.launch("*/*")
            }
        )
        directChatAttachTray.addView(
            buildTrayActionTile(AppLang.tr("🎙️\nอัดเสียง", "🎙️\nVoice"), isLast = true) {
                setAttachTrayVisible(false)
                startVoiceNoteRecording()
            }
        )
        root.addView(directChatAttachTray)

        return root
    }

    private fun buildTrayActionTile(
        label: String,
        isLast: Boolean = false,
        onClick: () -> Unit,
    ): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            gravity = Gravity.CENTER
            background = cardDrawable(COL_SURFACE_ALT, COL_BORDER, 12)
            setPadding(dp(6), dp(12), dp(6), dp(12))
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.MATCH_PARENT,
                1f,
            ).apply {
                if (!isLast) rightMargin = dp(8)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun openDirectChat(contact: ContactSummary, openedFromActiveCall: Boolean = false) {
        this.openedFromActiveCall = openedFromActiveCall
        activeDirectChatContact = contact
        val key = contact.peerFingerprint.lowercase(Locale.US)
        CallForegroundService.dismissMissedCallNotification(applicationContext, contact.peerFingerprint)
        val unreadCleared = TalkEngineManager.clearUnread(contact.peerFingerprint)
        val missedMarkedSeen = MissedCallStore.markSeenForPeer(applicationContext, contact.peerFingerprint)
        refreshMissedCallsBanner()
        if (unreadCleared || missedMarkedSeen) {
            renderContactListFromCache()
        }
        unreadChatCount = 0
        updateChatToggleButton()
        NotificationManagerCompat.from(this).cancel(key.hashCode())

        directChatPeerTitleText.text = resolveContactDisplayName(contact)
        updateDirectChatSubBadge(contact.peerFingerprint)
        syncDirectChatBlockedBanner()
        setPendingReplyTarget(null)
        setChatSearchVisible(false)
        setEmojiPickerVisible(false)
        setAttachTrayVisible(false)
        isComposerToolsExpanded = directChatInput.text.isNullOrBlank()
        updateDirectChatComposerState()
        syncDirectChatCallStateUi()
        directChatOverlay.visibility = View.VISIBLE
        val ttlSec = PrivacyPrefs.getDisappearTtlSeconds(applicationContext, contact.peerFingerprint)
        if (ttlSec > 0L) {
            worker.execute {
                MissedCallStore.pruneForPeer(applicationContext, contact.peerFingerprint, ttlSec)
                CallLogStore.pruneForPeer(applicationContext, contact.peerFingerprint, ttlSec)
                val prunedRes = TalkEngineManager.pruneChatHistory(contact.peerFingerprint, ttlSec)
                runOnUiThread {
                    if (!isDestroyed &&
                        activeDirectChatContact?.peerFingerprint?.equals(
                            contact.peerFingerprint,
                            ignoreCase = true,
                        ) == true
                    ) {
                        loadDirectChatHistoryAsync(contact)
                    }
                    if (prunedRes is NativeTalkBridge.JniResult.Ok && prunedRes.data > 0) {
                        refreshReceivedStorageStatsAsync()
                    }
                }
            }
        } else {
            loadDirectChatHistoryAsync(contact)
        }
    }

    private fun closeDirectChatOverlay() {
        val shouldReturnToCall = openedFromActiveCall
        openedFromActiveCall = false
        stopAndReleaseAudioPlayer()
        cancelVoiceNoteRecording(silent = true)
        setPendingReplyTarget(null)
        setChatSearchVisible(false)
        setEmojiPickerVisible(false)
        setAttachTrayVisible(false)
        isComposerToolsExpanded = true
        updateDirectChatComposerState()
        hideKeyboard(directChatInput)
        activeDirectChatContact = null
        directChatRecords.clear()
        audioRowBindings.clear()
        directChatOverlay.visibility = View.GONE
        renderContactListFromCache()
        if (shouldReturnToCall && (TalkEngineManager.inCall || currentRoute != "IDLE")) {
            incomingOverlayPane.visibility = View.GONE
            activeCallOverlayPane.visibility = View.VISIBLE
            callOverlay.visibility = View.VISIBLE
            syncCallControlsUi()
        }
        syncAppLockOverlayVisibility(autoPromptBiometric = false)
    }

    private fun setPendingReplyTarget(target: Pair<String, String>?) {
        pendingReplyTarget = target
        if (!::replyPreviewBar.isInitialized) return
        if (target == null) {
            replyPreviewBar.visibility = View.GONE
            replyPreviewText.text = ""
        } else {
            replyPreviewText.text = AppLang.tr(
                "↩ ตอบกลับ: ${target.second}",
                "↩ Replying to: ${target.second}",
            )
            replyPreviewBar.visibility = View.VISIBLE
        }
    }

    private fun setChatSearchVisible(visible: Boolean) {
        isChatSearchOpen = visible
        if (!::chatSearchBar.isInitialized) return
        if (visible) {
            chatSearchBar.visibility = View.VISIBLE
            chatSearchInput.requestFocus()
        } else {
            chatSearchBar.visibility = View.GONE
            chatSearchQuery = ""
            if (::chatSearchInput.isInitialized && !chatSearchInput.text.isNullOrEmpty()) {
                chatSearchInput.setText("")
            }
            if (::chatSearchCountText.isInitialized) {
                chatSearchCountText.text = ""
            }
            hideKeyboard(chatSearchInput)
            renderDirectChatMessages()
        }
    }

    private fun syncDirectChatBlockedBanner() {
        if (!::directChatBlockedBanner.isInitialized) return
        val fp = activeDirectChatContact?.peerFingerprint.orEmpty()
        val blocked = fp.isNotEmpty() && PeerPrefs.isPeerBlocked(applicationContext, fp)
        directChatBlockedBanner.visibility = if (blocked) View.VISIBLE else View.GONE
    }

    private fun returnToActiveCallFromChat() {
        openedFromActiveCall = true
        closeDirectChatOverlay()
    }

    private fun syncDirectChatCallStateUi() {
        val inCall = TalkEngineManager.inCall
        if (::callFromChatBtn.isInitialized) {
            callFromChatBtn.visibility = if (inCall) View.GONE else View.VISIBLE
        }
        updateDirectChatActiveCallBanner()
    }

    private fun updateDirectChatActiveCallBanner() {
        if (!::directChatActiveCallBanner.isInitialized) return
        if (!TalkEngineManager.inCall) {
            directChatActiveCallBanner.visibility = View.GONE
            return
        }
        val peer = TalkEngineManager.activePeerName
            ?.takeIf { it.isNotBlank() }
            ?: activeDirectChatContact?.let { resolveContactDisplayName(it) }
            ?: AppLang.tr("คู่สาย", "Peer")
        val elapsedSec = if (isCallTimerRunning && callConnectedAtElapsedMs > 0L) {
            ((SystemClock.elapsedRealtime() - callConnectedAtElapsedMs) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val durationStr = formatCallDuration(elapsedSec)
        directChatActiveCallBanner.text = AppLang.tr(
            "📞 กำลังสนทนากับ $peer · $durationStr · แตะเพื่อกลับหน้าโทร",
            "📞 In call with $peer · $durationStr · Tap to return",
        )
        directChatActiveCallBanner.visibility = View.VISIBLE
    }

    private fun setEmojiPickerVisible(visible: Boolean) {
        isEmojiPickerOpen = visible
        if (visible && isAttachTrayOpen) {
            setAttachTrayVisible(false)
        }
        if (::directChatEmojiGrid.isInitialized) {
            directChatEmojiGrid.visibility = if (visible) View.VISIBLE else View.GONE
        }
        if (::directChatEmojiToggleBtn.isInitialized) {
            directChatEmojiToggleBtn.background = if (visible) {
                circleDrawable(COL_SURFACE)
            } else {
                null
            }
            if (!visible) {
                directChatEmojiToggleBtn.setBackgroundColor(Color.TRANSPARENT)
            }
        }
        if (visible) {
            hideKeyboard(directChatInput)
        }
    }

    private fun setAttachTrayVisible(visible: Boolean) {
        isAttachTrayOpen = visible
        if (visible && isEmojiPickerOpen) {
            setEmojiPickerVisible(false)
        }
        if (::directChatAttachTray.isInitialized) {
            directChatAttachTray.visibility = if (visible) View.VISIBLE else View.GONE
        }
        if (visible) {
            isComposerToolsExpanded = true
            hideKeyboard(directChatInput)
        }
        updateDirectChatComposerState()
    }

    private fun updateDirectChatComposerState() {
        if (!::directChatInput.isInitialized) return
        val hasText = !directChatInput.text.isNullOrBlank()
        if (::directChatSendBtn.isInitialized && ::directChatVoiceBtn.isInitialized) {
            directChatSendBtn.visibility = if (hasText) View.VISIBLE else View.GONE
            directChatVoiceBtn.visibility = if (hasText) View.GONE else View.VISIBLE
        }
        val showTools = isComposerToolsExpanded || isAttachTrayOpen
        if (::directChatAttachBtn.isInitialized) {
            directChatAttachBtn.visibility = if (showTools) View.VISIBLE else View.GONE
            directChatAttachBtn.text = if (isAttachTrayOpen) "✕" else "+"
        }
        if (::directChatCameraBtn.isInitialized) {
            directChatCameraBtn.visibility = if (showTools) View.VISIBLE else View.GONE
        }
        if (::directChatGalleryBtn.isInitialized) {
            directChatGalleryBtn.visibility = if (showTools) View.VISIBLE else View.GONE
        }
        if (::directChatExpandToolsBtn.isInitialized) {
            directChatExpandToolsBtn.visibility = if (showTools) View.GONE else View.VISIBLE
        }
    }

    private fun insertEmojiAtCursor(emoji: String) {
        val editable = directChatInput.text ?: return
        val start = directChatInput.selectionStart.coerceAtLeast(0)
        val end = directChatInput.selectionEnd.coerceAtLeast(0)
        val lo = minOf(start, end)
        val hi = maxOf(start, end)
        editable.replace(lo, hi, emoji)
        directChatInput.setSelection((lo + emoji.length).coerceAtMost(editable.length))
    }

    private fun hideKeyboard(target: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(target.windowToken, 0)
    }

    private fun loadDirectChatHistoryAsync(contact: ContactSummary) {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        val peerFp = contact.peerFingerprint
        worker.execute {
            val raw = NativeTalkBridge.nativeGetChatHistoryJson(handle, peerFp, 100)
            val parsed = NativeTalkBridge.parseArrayEnvelope(raw)
            runOnUiThread {
                if (activeDirectChatContact?.peerFingerprint?.equals(peerFp, ignoreCase = true) != true) {
                    return@runOnUiThread
                }
                when (parsed) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        val items = mutableListOf<ChatRecordItem>()
                        val arr = parsed.data
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            items.add(ChatRecordItem.fromJson(obj))
                        }
                        directChatRecords = items
                        renderDirectChatMessages()
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast(AppLang.tr("โหลดประวัติแชทไม่สำเร็จ: ${parsed.error}", "Failed to load chat history: ${parsed.error}"))
                    }
                }
            }
        }
    }

    private fun renderDirectChatMessages() {
        if (!::directChatMessagesContainer.isInitialized) return
        directChatMessagesContainer.removeAllViews()
        audioRowBindings.clear()

        val pendingCount = directChatRecords.count { it.direction == "out" && it.status == "pending" }
        directChatFlushBtn.visibility = if (pendingCount > 0) View.VISIBLE else View.GONE
        if (pendingCount > 0) {
            directChatFlushBtn.text = AppLang.tr("🔄 ส่งคิว ($pendingCount)", "🔄 Flush ($pendingCount)")
        }

        val activePeerFp = activeDirectChatContact?.peerFingerprint
        val missedItems = if (!activePeerFp.isNullOrBlank()) {
            MissedCallStore.listForPeer(applicationContext, activePeerFp).map { entry ->
                ChatRecordItem(
                    id = entry.id,
                    peerFingerprint = entry.peerFingerprint,
                    direction = "in",
                    kind = "call_missed",
                    text = entry.callerName,
                    fileName = null,
                    filePath = null,
                    fileSize = null,
                    sha256 = null,
                    ts = entry.ts,
                    status = "missed",
                )
            }
        } else {
            emptyList()
        }
        val callLogItems = if (!activePeerFp.isNullOrBlank()) {
            CallLogStore.listForPeer(applicationContext, activePeerFp).map { entry ->
                ChatRecordItem(
                    id = entry.id,
                    peerFingerprint = entry.peerFingerprint,
                    direction = entry.direction,
                    kind = "call_log",
                    text = "${entry.durationSec}|${entry.codec}|${entry.route}",
                    fileName = null,
                    filePath = null,
                    fileSize = null,
                    sha256 = null,
                    ts = entry.startedTs,
                    status = "completed",
                )
            }
        } else {
            emptyList()
        }
        val timelineRecords = (directChatRecords + missedItems + callLogItems).sortedBy { it.ts }
        val activeQuery = chatSearchQuery.trim()
        val displayRecords = if (activeQuery.isEmpty()) {
            if (::chatSearchCountText.isInitialized) {
                chatSearchCountText.text = ""
            }
            timelineRecords
        } else {
            val matched = timelineRecords.filter { rec ->
                rec.text?.contains(activeQuery, ignoreCase = true) == true ||
                    rec.fileName?.contains(activeQuery, ignoreCase = true) == true ||
                    rec.replyToPreview?.contains(activeQuery, ignoreCase = true) == true
            }
            if (::chatSearchCountText.isInitialized) {
                chatSearchCountText.text = AppLang.tr(
                    "พบ ${matched.size} รายการ",
                    "${matched.size} matches",
                )
            }
            matched
        }

        if (displayRecords.isEmpty()) {
            val emptyBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(16), dp(36), dp(16), dp(36))
            }
            val emptyTitle = TextView(this).apply {
                text = if (activeQuery.isNotEmpty()) {
                    AppLang.tr("ไม่พบข้อความที่ตรงกับ \"$activeQuery\"", "No messages matching \"$activeQuery\"")
                } else {
                    AppLang.tr("เริ่มแชทแบบเข้ารหัส PQ-Hybrid 1:1", "Start an encrypted 1:1 PQ-Hybrid chat")
                }
                textSize = 15f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(COL_TEXT)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(4))
            }
            val emptySub = TextView(this).apply {
                text = if (activeQuery.isNotEmpty()) {
                    AppLang.tr(
                        "ลองค้นหาด้วยคำอื่น หรือกด ✕ เพื่อกลับไปดูข้อความทั้งหมด",
                        "Try another keyword or tap ✕ to show all messages",
                    )
                } else {
                    AppLang.tr(
                        "พิมพ์ข้อความ หรือกด + / 📷 / 🖼️ / 🎙️ ด้านล่างเพื่อส่งรูป ไฟล์ และข้อความเสียงได้ทันที",
                        "Type a message or tap + / 📷 / 🖼️ / 🎙️ below to send photos, files, and voice notes",
                    )
                }
                textSize = 12f
                setTextColor(COL_SUBTEXT)
                gravity = Gravity.CENTER
            }
            emptyBox.addView(emptyTitle)
            emptyBox.addView(emptySub)
            directChatMessagesContainer.addView(emptyBox)
            return
        }

        val todayCal = Calendar.getInstance()
        val yesterdayCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val msgCal = Calendar.getInstance()
        var lastDayKey: String? = null

        for (rec in displayRecords) {
            msgCal.timeInMillis = rec.ts * 1000L
            val dayKey = "${msgCal.get(Calendar.YEAR)}-${msgCal.get(Calendar.DAY_OF_YEAR)}"
            if (dayKey != lastDayKey) {
                lastDayKey = dayKey
                val label = when {
                    msgCal.get(Calendar.YEAR) == todayCal.get(Calendar.YEAR) &&
                        msgCal.get(Calendar.DAY_OF_YEAR) == todayCal.get(Calendar.DAY_OF_YEAR) ->
                        AppLang.tr("วันนี้", "Today")
                    msgCal.get(Calendar.YEAR) == yesterdayCal.get(Calendar.YEAR) &&
                        msgCal.get(Calendar.DAY_OF_YEAR) == yesterdayCal.get(Calendar.DAY_OF_YEAR) ->
                        AppLang.tr("เมื่อวาน", "Yesterday")
                    msgCal.get(Calendar.YEAR) == todayCal.get(Calendar.YEAR) ->
                        SimpleDateFormat("d MMM", if (AppLang.isThai()) Locale("th", "TH") else Locale.US).format(msgCal.time)
                    else ->
                        SimpleDateFormat("d MMM yyyy", if (AppLang.isThai()) Locale("th", "TH") else Locale.US).format(msgCal.time)
                }
                directChatMessagesContainer.addView(buildDateSeparatorPill(label))
            }

            when (rec.kind) {
                "call_missed" -> directChatMessagesContainer.addView(buildMissedCallChatPillView(rec))
                "call_log" -> directChatMessagesContainer.addView(buildCallLogChatPillView(rec))
                "file" -> directChatMessagesContainer.addView(buildDirectFileCardView(rec))
                else -> directChatMessagesContainer.addView(buildDirectTextBubbleView(rec))
            }
        }
        directChatScrollView.post { directChatScrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun buildMissedCallChatPillView(rec: ChatRecordItem): View {
        val timeStr = SimpleDateFormat("HH:mm", Locale.US).format(Date(rec.ts * 1000L))
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(0xFF29151B.toInt(), COL_DANGER, 14)
            setPadding(dp(12), dp(7), dp(10), dp(7))
        }
        val labelTv = TextView(this).apply {
            text = AppLang.tr("📵 สายที่ไม่ได้รับ · $timeStr", "📵 Missed call · $timeStr")
            textSize = 12.5f
            setTextColor(COL_TEXT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(10) }
        }
        val callBackChip = TextView(this).apply {
            text = AppLang.tr("📞 โทรกลับ", "📞 Call back")
            textSize = 11.5f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            background = pillDrawable(COL_DANGER, COL_DANGER)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val target = activeDirectChatContact ?: return@setOnClickListener
                setEmojiPickerVisible(false)
                setAttachTrayVisible(false)
                hideKeyboard(directChatInput)
                dialContact(target)
            }
        }
        pill.addView(labelTv)
        pill.addView(callBackChip)
        wrapper.addView(pill)
        return wrapper
    }

    private fun buildCallLogChatPillView(rec: ChatRecordItem): View {
        val parts = rec.text.orEmpty().split("|")
        val durationSec = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val rawCodec = parts.getOrNull(1).orEmpty().trim().uppercase(Locale.US)
        val durationStr = CallLogStore.formatDuration(durationSec)
        val timeStr = SimpleDateFormat("HH:mm", Locale.US).format(Date(rec.ts * 1000L))
        val isOutgoing = rec.direction == "out"

        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(0xFF102420.toInt(), COL_EMERALD, 14)
            setPadding(dp(12), dp(7), dp(10), dp(7))
        }
        val summaryText = if (isOutgoing) {
            AppLang.tr(
                "📞 โทรออก · $durationStr · $timeStr",
                "📞 Outgoing call · $durationStr · $timeStr",
            )
        } else {
            AppLang.tr(
                "📲 รับสาย · $durationStr · $timeStr",
                "📲 Incoming call · $durationStr · $timeStr",
            )
        }
        val labelTv = TextView(this).apply {
            text = summaryText
            textSize = 12.5f
            setTextColor(COL_TEXT)
        }
        pill.addView(labelTv)

        if (rawCodec.contains("OPUS")) {
            val codecChip = TextView(this).apply {
                text = "OPUS"
                textSize = 10.5f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(COL_EMERALD)
                background = pillDrawable(COL_SURFACE_ALT, COL_EMERALD)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = dp(8) }
            }
            pill.addView(codecChip)
        }
        wrapper.addView(pill)
        return wrapper
    }

    private fun buildDateSeparatorPill(label: String): View {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        }
        val pill = TextView(this).apply {
            text = label
            textSize = 11f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_SUBTEXT)
            background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        wrapper.addView(pill)
        return wrapper
    }

    private fun formatRecordStatusLabel(status: String): Pair<String, Int> = when (status.lowercase(Locale.US)) {
        "sent" -> AppLang.tr("✓ ส่งแล้ว", "✓ Sent") to COL_EMERALD
        "pending" -> AppLang.tr("⏳ รอส่ง", "⏳ Queued") to COL_AMBER
        "failed" -> AppLang.tr("✗ ล้มเหลว", "✗ Failed") to COL_DANGER
        "received" -> AppLang.tr("✓ รับแล้ว", "✓ Received") to COL_EMERALD
        else -> status to COL_SUBTEXT
    }

    private fun formatFileSizeHuman(bytes: Long?): String {
        val b = (bytes ?: 0L).coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0))
            b >= 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    private fun fileIconForName(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic" -> "🖼️"
            "mp3", "wav", "ogg", "m4a", "aac", "flac", "opus" -> "🎵"
            else -> "📄"
        }
    }

    private fun buildChatBubbleDrawable(bgColor: Int, radiusDp: Int = 16): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(bgColor)
        }
    }

    private fun buildExternalMetaColumn(
        isMine: Boolean,
        rec: ChatRecordItem,
        timeStr: String,
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (isMine) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (isMine) rightMargin = dp(6) else leftMargin = dp(6)
                bottomMargin = dp(2)
            }
            if (isMine) {
                val (statusText, statusColor) = when (rec.status.lowercase(Locale.US)) {
                    "sent" -> AppLang.tr("ส่งแล้ว", "Sent") to COL_SUBTEXT
                    "pending" -> AppLang.tr("รอส่ง", "Queued") to COL_AMBER
                    "failed" -> AppLang.tr("ล้มเหลว", "Failed") to COL_DANGER
                    else -> rec.status to COL_SUBTEXT
                }
                addView(
                    TextView(this@MainActivity).apply {
                        text = statusText
                        textSize = 10f
                        setTextColor(statusColor)
                    }
                )
            }
            addView(
                TextView(this@MainActivity).apply {
                    text = timeStr
                    textSize = 10f
                    setTextColor(COL_SUBTEXT)
                }
            )
        }
    }

    private fun buildDirectTextBubbleView(rec: ChatRecordItem): View {
        val isMine = rec.direction == "out"
        val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(rec.ts * 1000L))
        val maxBubbleWidth = (resources.displayMetrics.widthPixels * 0.72f).roundToInt()

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isMine) (Gravity.END or Gravity.BOTTOM) else (Gravity.START or Gravity.BOTTOM)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(3)
                bottomMargin = dp(3)
            }
        }

        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = buildChatBubbleDrawable(
                if (isMine) 0xFF1D4E89.toInt() else COL_SURFACE_ALT,
                16,
            )
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnLongClickListener {
                showChatRecordActionDialog(rec)
                true
            }
        }

        val quoteSnippet = rec.replyToPreview?.trim().orEmpty()
        if (quoteSnippet.isNotEmpty()) {
            val quoteBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardDrawable(0x33000000, 0x33FFFFFF, 8)
                setPadding(dp(8), dp(5), dp(8), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) }
            }
            val accentStripe = View(this).apply {
                setBackgroundColor(COL_ACCENT)
                layoutParams = LinearLayout.LayoutParams(dp(3), dp(22)).apply {
                    rightMargin = dp(7)
                }
            }
            val quoteTv = TextView(this).apply {
                text = "↩ $quoteSnippet"
                textSize = 12f
                setTextColor(COL_SUBTEXT)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = (maxBubbleWidth - dp(28)).coerceAtLeast(dp(120))
            }
            quoteBox.addView(accentStripe)
            quoteBox.addView(quoteTv)
            bubble.addView(quoteBox)
        }

        val bodyTv = TextView(this).apply {
            text = rec.text.orEmpty()
            textSize = 15f
            setTextColor(COL_TEXT)
            setTextIsSelectable(true)
            maxWidth = maxBubbleWidth
            setOnLongClickListener {
                showChatRecordActionDialog(rec)
                true
            }
        }
        bubble.addView(bodyTv)

        val metaCol = buildExternalMetaColumn(isMine, rec, timeStr)
        if (isMine) {
            row.addView(metaCol)
            row.addView(bubble)
        } else {
            row.addView(bubble)
            row.addView(metaCol)
        }
        return row
    }

    private fun buildDirectFileCardView(rec: ChatRecordItem): View {
        val isMine = rec.direction == "out"
        val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(rec.ts * 1000L))
        val displayFileName = rec.fileName?.takeIf { it.isNotBlank() } ?: "file.bin"
        val sizeLabel = formatFileSizeHuman(rec.fileSize)
        val hasSha = !rec.sha256.isNullOrBlank()
        val ext = displayFileName.substringAfterLast('.', "").lowercase(Locale.US)
        val rawPath = rec.filePath?.trim().orEmpty()
        val localFile = rawPath.takeIf { it.isNotEmpty() }?.let { File(it) }
            ?.takeIf { it.exists() && it.isFile && it.length() > 0L }
        val isInlineImage = localFile != null && ext in IMAGE_EXTENSIONS
        val isInlineAudio = localFile != null && ext in AUDIO_EXTENSIONS
        val screenW = resources.displayMetrics.widthPixels

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isMine) (Gravity.END or Gravity.BOTTOM) else (Gravity.START or Gravity.BOTTOM)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
        }

        // Case 1: Borderless Rounded Image + Circular Share Button + External Meta
        if (isInlineImage && localFile != null) {
            val maxImgW = (screenW * 0.64f).roundToInt()
            val previewImage = ImageView(this).apply {
                adjustViewBounds = true
                maxWidth = maxImgW
                maxHeight = dp(280)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(COL_SURFACE)
                contentDescription = AppLang.tr("รูปภาพ $displayFileName", "Image $displayFileName")
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(14).toFloat())
                    }
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                setOnClickListener { openInAppImageViewer(localFile, displayFileName) }
                setOnLongClickListener {
                    showChatRecordActionDialog(rec)
                    true
                }
            }
            loadInlineImageThumbnailAsync(localFile, previewImage)

            val sideCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (isMine) Gravity.END else Gravity.START
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (isMine) rightMargin = dp(8) else leftMargin = dp(8)
                    bottomMargin = dp(2)
                }
            }
            val quickShareBtn = Button(this).apply {
                text = "↗"
                isAllCaps = false
                textSize = 15f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(COL_TEXT)
                background = circleDrawable(COL_SURFACE_ALT)
                setPadding(0, 0, 0, 0)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                    bottomMargin = dp(6)
                }
                setOnClickListener { openOrShareChatFile(rec, shareOnly = true) }
            }
            sideCol.addView(quickShareBtn)
            val metaCol = buildExternalMetaColumn(isMine, rec, timeStr).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            sideCol.addView(metaCol)

            if (isMine) {
                row.addView(sideCol)
                row.addView(previewImage)
            } else {
                row.addView(previewImage)
                row.addView(sideCol)
            }
            return row
        }

        // Case 2: Compact Audio / Voice Note Bubble + External Meta
        if (isInlineAudio && localFile != null) {
            val audioWidth = (screenW * 0.72f).roundToInt()
            val audioKey = rec.id.ifBlank { "${localFile.absolutePath}_${rec.ts}" }
            val audioCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = buildChatBubbleDrawable(
                    if (isMine) 0xFF1D4E89.toInt() else COL_SURFACE_ALT,
                    16,
                )
                setPadding(dp(11), dp(9), dp(11), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    audioWidth,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                setOnLongClickListener {
                    showChatRecordActionDialog(rec)
                    true
                }
            }

            val isVoiceNote = displayFileName.startsWith("voice_", ignoreCase = true)
            val titleTv = TextView(this).apply {
                text = if (isVoiceNote) AppLang.tr("🎙️ ข้อความเสียง", "🎙️ Voice Note") else "🎵 $displayFileName"
                textSize = 13f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(COL_TEXT)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(0, 0, 0, dp(6))
            }
            audioCard.addView(titleTv)

            val audioBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val playPauseBtn = makeActionButton(AppLang.tr("▶ เล่น", "▶ Play"), COL_EMERALD, COL_BG).apply {
                textSize = 11f
                setPadding(dp(10), dp(5), dp(10), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(8) }
            }

            val trackCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val timeTv = TextView(this).apply {
                text = "00:00 / --:--"
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(COL_TEXT)
                setPadding(0, 0, 0, dp(4))
            }

            val progressBar = ProgressBar(
                this,
                null,
                android.R.attr.progressBarStyleHorizontal,
            ).apply {
                max = 1000
                progress = 0
                progressDrawable = createAudioProgressDrawable()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(6),
                )
            }

            trackCol.addView(timeTv)
            trackCol.addView(progressBar)
            audioBar.addView(playPauseBtn)
            audioBar.addView(trackCol)
            audioCard.addView(audioBar)

            val binding = AudioPlayerRowUi(
                playButton = playPauseBtn,
                timeText = timeTv,
                progressBar = progressBar,
                filePath = localFile.absolutePath,
            )
            audioRowBindings[audioKey] = binding

            if (activeAudioKey == audioKey && activeAudioPlayer != null) {
                val posMs = try {
                    activeAudioPlayer?.currentPosition?.coerceAtLeast(0) ?: 0
                } catch (_: Exception) {
                    0
                }
                updateAudioRowProgressUi(audioKey, posMs, activeAudioDurationMs, isAudioPlaying)
            } else {
                val cachedDur = audioDurationCache[localFile.absolutePath]
                if (cachedDur != null && cachedDur > 0) {
                    timeTv.text = "00:00 / ${formatShortDurationMs(cachedDur)}"
                } else {
                    probeAudioDurationAsync(audioKey, localFile)
                }
            }

            playPauseBtn.setOnClickListener {
                toggleAudioPlayback(audioKey, localFile)
            }

            val metaCol = buildExternalMetaColumn(isMine, rec, timeStr)
            if (isMine) {
                row.addView(metaCol)
                row.addView(audioCard)
            } else {
                row.addView(audioCard)
                row.addView(metaCol)
            }
            return row
        }

        // Case 3: Generic Document / File Card + External Meta
        val fileCardWidth = (screenW * 0.74f).roundToInt()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = buildChatBubbleDrawable(
                if (isMine) 0xFF1D4E89.toInt() else COL_SURFACE_ALT,
                14,
            )
            setPadding(dp(11), dp(9), dp(11), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                fileCardWidth,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { openOrShareChatFile(rec, shareOnly = false) }
            setOnLongClickListener {
                showChatRecordActionDialog(rec)
                true
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }

        val iconTv = TextView(this).apply {
            text = fileIconForName(displayFileName)
            textSize = 24f
            setPadding(0, 0, dp(10), 0)
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameTv = TextView(this).apply {
            text = displayFileName
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val metaText = buildString {
            append(sizeLabel)
            if (hasSha) {
                append(" · SHA-256 ✓")
            }
        }
        val metaTv = TextView(this).apply {
            text = metaText
            textSize = 11f
            setTextColor(if (hasSha) COL_EMERALD else COL_SUBTEXT)
            setPadding(0, dp(2), 0, 0)
        }
        infoCol.addView(nameTv)
        infoCol.addView(metaTv)

        topRow.addView(iconTv)
        topRow.addView(infoCol)
        card.addView(topRow)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val openBtn = makeActionButton(AppLang.tr("เปิดดู", "Open"), COL_ACCENT, COL_BG).apply {
            textSize = 11f
            setPadding(dp(11), dp(5), dp(11), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(6) }
            setOnClickListener { openOrShareChatFile(rec, shareOnly = false) }
        }
        val shareBtn = makeActionButton(AppLang.tr("แชร์ต่อ", "Share"), COL_SURFACE, COL_TEXT).apply {
            textSize = 11f
            setPadding(dp(11), dp(5), dp(11), dp(5))
            setOnClickListener { openOrShareChatFile(rec, shareOnly = true) }
        }
        actionRow.addView(openBtn)
        actionRow.addView(shareBtn)
        card.addView(actionRow)

        val metaCol = buildExternalMetaColumn(isMine, rec, timeStr)
        if (isMine) {
            row.addView(metaCol)
            row.addView(card)
        } else {
            row.addView(card)
            row.addView(metaCol)
        }
        return row
    }

    private fun showChatRecordActionDialog(rec: ChatRecordItem) {
        if (rec.kind != "text" && rec.kind != "file") return
        val contact = activeDirectChatContact ?: return

        val actionLabels = mutableListOf<String>()
        val actionIds = mutableListOf<String>()

        actionLabels.add(AppLang.tr("↩ ตอบกลับ", "↩ Reply"))
        actionIds.add("reply")

        if (rec.kind == "text" && !rec.text.isNullOrBlank()) {
            actionLabels.add(AppLang.tr("📋 คัดลอกข้อความ", "📋 Copy text"))
            actionIds.add("copy")
        }
        if (rec.kind == "file") {
            actionLabels.add(AppLang.tr("📤 แชร์ไฟล์", "📤 Share file"))
            actionIds.add("share")
        }
        if (rec.id.isNotBlank()) {
            actionLabels.add(AppLang.tr("🗑️ ลบข้อความนี้", "🗑️ Delete message"))
            actionIds.add("delete")
        }

        AlertDialog.Builder(this)
            .setItems(actionLabels.toTypedArray()) { _, which ->
                when (actionIds.getOrNull(which)) {
                    "reply" -> {
                        val preview = if (rec.kind == "file") {
                            "📎 ${rec.fileName?.takeIf { it.isNotBlank() } ?: "file.bin"}"
                        } else {
                            rec.text.orEmpty()
                                .replace('\n', ' ')
                                .replace('\r', ' ')
                                .trim()
                                .take(100)
                        }
                        if (rec.id.isNotBlank() && preview.isNotEmpty()) {
                            setPendingReplyTarget(rec.id to preview)
                            directChatInput.requestFocus()
                        }
                    }
                    "copy" -> {
                        val body = rec.text.orEmpty()
                        if (body.isNotEmpty()) {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("p2pecho message", body))
                            toast(AppLang.tr("คัดลอกข้อความแล้ว", "Message copied"))
                        }
                    }
                    "share" -> {
                        openOrShareChatFile(rec, shareOnly = true)
                    }
                    "delete" -> {
                        confirmAndDeleteSingleMessage(contact, rec)
                    }
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun confirmAndDeleteSingleMessage(contact: ContactSummary, rec: ChatRecordItem) {
        if (rec.id.isBlank()) return
        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("🗑️ ลบข้อความนี้?", "🗑️ Delete this message?"))
            .setMessage(
                AppLang.tr(
                    "ต้องการลบรายการนี้ออกจากประวัติแชทบนเครื่องนี้หรือไม่?",
                    "Delete this item from your local chat history on this device?",
                )
            )
            .setPositiveButton(AppLang.tr("ลบ", "Delete")) { _, _ ->
                worker.execute {
                    val res = TalkEngineManager.deleteChatMessage(contact.peerFingerprint, rec.id)
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        when (res) {
                            is NativeTalkBridge.JniResult.Ok -> {
                                directChatRecords.removeAll { it.id == rec.id }
                                if (pendingReplyTarget?.first == rec.id) {
                                    setPendingReplyTarget(null)
                                }
                                renderDirectChatMessages()
                                if (rec.kind == "file") {
                                    refreshReceivedStorageStatsAsync()
                                }
                                toast(AppLang.tr("ลบข้อความแล้ว", "Message deleted"))
                            }
                            is NativeTalkBridge.JniResult.Err -> {
                                toast(
                                    AppLang.tr(
                                        "ลบข้อความไม่สำเร็จ: ${res.error}",
                                        "Failed to delete message: ${res.error}",
                                    )
                                )
                            }
                        }
                    }
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun openInAppImageViewer(file: File, displayName: String) {
        if (!file.exists() || !file.isFile) {
            toast(AppLang.tr("ไม่พบไฟล์รูปภาพในเครื่อง", "Image file not found on device"))
            return
        }
        stopAndReleaseAudioPlayer()
        cancelVoiceNoteRecording(silent = true)
        imageViewerLauncher.launch(
            ImageViewerActivity.createIntent(this, file.absolutePath, displayName)
        )
    }

    private fun sendAnnotatedImageReply(annotatedPath: String) {
        val tempFile = File(annotatedPath)
        val target = activeDirectChatContact
        val handle = TalkEngineManager.engineHandle
        if (!tempFile.exists() || !tempFile.isFile || tempFile.length() <= 0L) {
            tempFile.delete()
            toast(AppLang.tr("ไม่พบไฟล์รูปภาพที่วาดไว้", "Annotated image file not found"))
            return
        }
        if (target == null || handle == 0L) {
            tempFile.delete()
            toast(AppLang.tr("ไม่พบห้องแชทที่เปิดอยู่", "No active chat room"))
            return
        }

        toast(AppLang.tr("กำลังส่งรูปที่วาดกลับ...", "Sending annotated image..."))
        worker.execute {
            val raw = try {
                NativeTalkBridge.nativeSendDirectFile(handle, target.name, tempFile.absolutePath)
            } finally {
                tempFile.delete()
            }
            val parsed = NativeTalkBridge.parseObjectEnvelope(raw)
            runOnUiThread {
                when (parsed) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        toast(AppLang.tr("ส่งรูปที่วาดกลับแล้ว", "Annotated image sent"))
                        if (activeDirectChatContact?.peerFingerprint?.equals(
                                target.peerFingerprint,
                                ignoreCase = true,
                            ) == true
                        ) {
                            loadDirectChatHistoryAsync(target)
                        }
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast(AppLang.tr("ส่งรูปไม่สำเร็จ: ${parsed.error}", "Failed to send photo: ${parsed.error}"))
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // L1: Async Downsampled Image Preview + LRU Cache (<= 480px)
    // -------------------------------------------------------------------------
    private fun loadInlineImageThumbnailAsync(file: File, imageView: ImageView) {
        val cacheKey = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
        imageView.tag = cacheKey
        val cached = imagePreviewCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            return
        }

        mediaExecutor.execute {
            val bitmap = decodeDownsampledBitmap(file, MAX_IMAGE_PREVIEW_DIM_PX) ?: return@execute
            imagePreviewCache.put(cacheKey, bitmap)
            runOnUiThread {
                if (!isDestroyed && imageView.tag == cacheKey && !bitmap.isRecycled) {
                    imageView.setImageBitmap(bitmap)
                }
            }
        }
    }

    private fun decodeDownsampledBitmap(file: File, maxDimPx: Int): Bitmap? {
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
            applyExifOrientationIfNeeded(file, decoded)
        } catch (_: OutOfMemoryError) {
            imagePreviewCache.evictAll()
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun applyExifOrientationIfNeeded(file: File, source: Bitmap): Bitmap {
        return try {
            val exif = ExifInterface(file.absolutePath)
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
            val degrees = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (degrees == 0f) {
                source
            } else {
                val matrix = Matrix().apply { postRotate(degrees) }
                val rotated = Bitmap.createBitmap(
                    source,
                    0,
                    0,
                    source.width,
                    source.height,
                    matrix,
                    true,
                )
                if (rotated !== source) {
                    source.recycle()
                }
                rotated
            }
        } catch (_: Exception) {
            source
        }
    }

    // -------------------------------------------------------------------------
    // L2: Shared Single-Instance Inline Audio / MP3 Player
    // -------------------------------------------------------------------------
    private fun createAudioProgressDrawable(): LayerDrawable {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(4).toFloat()
            setColor(COL_BORDER)
        }
        val fgShape = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(4).toFloat()
            setColor(COL_ACCENT)
        }
        val clip = ClipDrawable(fgShape, Gravity.START, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(bg, clip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    private fun probeAudioDurationAsync(audioKey: String, file: File) {
        mediaExecutor.execute {
            val durationMs = try {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toIntOrNull()
                        ?.coerceAtLeast(0)
                        ?: 0
                } finally {
                    retriever.release()
                }
            } catch (_: Exception) {
                0
            }
            if (durationMs > 0) {
                audioDurationCache[file.absolutePath] = durationMs
                runOnUiThread {
                    if (activeAudioKey != audioKey) {
                        val binding = audioRowBindings[audioKey] ?: return@runOnUiThread
                        binding.timeText.text = "00:00 / ${formatShortDurationMs(durationMs)}"
                    }
                }
            }
        }
    }

    private fun toggleAudioPlayback(audioKey: String, file: File) {
        if (TalkEngineManager.inCall) {
            toast(
                AppLang.tr(
                    "ไม่สามารถอัดหรือเล่นข้อความเสียงระหว่างกำลังโทรได้",
                    "Cannot record or play voice notes during an active call",
                )
            )
            return
        }
        if (!file.exists() || !file.isFile) {
            toast(AppLang.tr("ไม่พบไฟล์เสียงในเครื่อง", "Audio file not found on device"))
            return
        }

        // Toggle pause/resume on the currently loaded track
        if (activeAudioKey == audioKey && activeAudioPlayer != null) {
            val player = activeAudioPlayer ?: return
            try {
                if (isAudioPlaying) {
                    player.pause()
                    isAudioPlaying = false
                    mainHandler.removeCallbacks(audioProgressRunnable)
                    val posMs = player.currentPosition.coerceAtLeast(0)
                    updateAudioRowProgressUi(audioKey, posMs, activeAudioDurationMs, playing = false)
                } else {
                    player.start()
                    isAudioPlaying = true
                    val posMs = player.currentPosition.coerceAtLeast(0)
                    updateAudioRowProgressUi(audioKey, posMs, activeAudioDurationMs, playing = true)
                    mainHandler.removeCallbacks(audioProgressRunnable)
                    mainHandler.post(audioProgressRunnable)
                }
            } catch (_: Exception) {
                stopAndReleaseAudioPlayer()
            }
            return
        }

        // Stop and release any previous MediaPlayer before starting a new track
        stopAndReleaseAudioPlayer()

        try {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(file.absolutePath)
                prepare()
            }
            val durationMs = player.duration.coerceAtLeast(0)
            if (durationMs > 0) {
                audioDurationCache[file.absolutePath] = durationMs
            }

            player.setOnCompletionListener {
                stopAndReleaseAudioPlayer()
            }
            player.setOnErrorListener { _, _, _ ->
                stopAndReleaseAudioPlayer()
                toast(AppLang.tr("เกิดข้อผิดพลาดระหว่างเล่นไฟล์เสียง", "Error playing audio file"))
                true
            }

            activeAudioPlayer = player
            activeAudioKey = audioKey
            activeAudioFilePath = file.absolutePath
            activeAudioDurationMs = durationMs
            isAudioPlaying = true

            player.start()
            updateAudioRowProgressUi(audioKey, 0, durationMs, playing = true)
            mainHandler.removeCallbacks(audioProgressRunnable)
            mainHandler.post(audioProgressRunnable)
        } catch (e: Exception) {
            stopAndReleaseAudioPlayer()
            toast(AppLang.tr("ไม่สามารถเล่นไฟล์เสียงนี้ได้: ${e.message}", "Unable to play audio file: ${e.message}"))
        }
    }

    private fun stopAndReleaseAudioPlayer() {
        mainHandler.removeCallbacks(audioProgressRunnable)
        val prevKey = activeAudioKey
        val prevDuration = activeAudioDurationMs
        val prevPath = activeAudioFilePath

        val player = activeAudioPlayer
        activeAudioPlayer = null
        activeAudioKey = null
        activeAudioFilePath = null
        activeAudioDurationMs = 0
        isAudioPlaying = false

        if (player != null) {
            try {
                if (player.isPlaying) {
                    player.stop()
                }
            } catch (_: Exception) {
            }
            try {
                player.reset()
                player.release()
            } catch (_: Exception) {
            }
        }

        if (prevKey != null) {
            val dur = if (prevDuration > 0) {
                prevDuration
            } else {
                prevPath?.let { audioDurationCache[it] } ?: 0
            }
            updateAudioRowProgressUi(prevKey, 0, dur, playing = false)
        }
    }

    private fun updateAudioRowProgressUi(
        audioKey: String,
        posMs: Int,
        durationMs: Int,
        playing: Boolean,
    ) {
        val binding = audioRowBindings[audioKey] ?: return
        if (playing) {
            binding.playButton.text = AppLang.tr("⏸ หยุด", "⏸ Pause")
            binding.playButton.background = pillDrawable(COL_AMBER, COL_AMBER)
            binding.playButton.setTextColor(COL_BG)
        } else {
            binding.playButton.text = AppLang.tr("▶ เล่น", "▶ Play")
            binding.playButton.background = pillDrawable(COL_EMERALD, COL_EMERALD)
            binding.playButton.setTextColor(COL_BG)
        }

        val totalLabel = if (durationMs > 0) formatShortDurationMs(durationMs) else "--:--"
        binding.timeText.text = "${formatShortDurationMs(posMs)} / $totalLabel"
        binding.progressBar.progress = if (durationMs > 0) {
            ((posMs.toLong() * 1000L) / durationMs.toLong()).toInt().coerceIn(0, 1000)
        } else {
            0
        }
    }

    private fun formatShortDurationMs(ms: Int): String =
        formatShortDurationSec((ms.coerceAtLeast(0) / 1000L))

    private fun formatShortDurationSec(totalSeconds: Long): String {
        val sec = totalSeconds.coerceAtLeast(0L)
        val hours = sec / 3600L
        val minutes = (sec % 3600L) / 60L
        val seconds = sec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    // -------------------------------------------------------------------------
    // L3: Voice Note Recorder (🎙️) in 1:1 Direct Chat
    // -------------------------------------------------------------------------
    private fun startVoiceNoteRecording() {
        if (isRecordingVoiceNote) {
            finishAndSendVoiceNote()
            return
        }
        val target = activeDirectChatContact ?: return
        if (TalkEngineManager.engineHandle == 0L) {
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            return
        }
        if (TalkEngineManager.inCall) {
            toast(
                AppLang.tr(
                    "ไม่สามารถอัดหรือเล่นข้อความเสียงระหว่างกำลังโทรได้",
                    "Cannot record or play voice notes during an active call",
                )
            )
            return
        }
        if (!hasMicPermission()) {
            requestRequiredPermissions()
            toast(
                AppLang.tr(
                    "กรุณาอนุญาตไมโครโฟนเพื่อบันทึกข้อความเสียง",
                    "Please allow microphone permission to record voice notes",
                )
            )
            return
        }

        stopAndReleaseAudioPlayer()
        setEmojiPickerVisible(false)
        hideKeyboard(directChatInput)

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outFile = File(cacheDir, "voice_$stamp.m4a")

        val recorder = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
        } catch (e: Exception) {
            toast(
                AppLang.tr(
                    "ไม่สามารถเตรียมตัวบันทึกเสียงได้: ${e.message}",
                    "Failed to prepare voice recorder: ${e.message}",
                )
            )
            return
        }

        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioEncodingBitRate(64_000)
            recorder.setAudioSamplingRate(24_000)
            recorder.setOutputFile(outFile.absolutePath)
            recorder.prepare()
            recorder.start()
        } catch (e: Exception) {
            try {
                recorder.reset()
                recorder.release()
            } catch (_: Exception) {
            }
            outFile.delete()
            toast(
                AppLang.tr(
                    "เริ่มบันทึกเสียงไม่สำเร็จ: ${e.message}",
                    "Failed to start voice recording: ${e.message}",
                )
            )
            return
        }

        activeVoiceRecorder = recorder
        activeVoiceRecordFile = outFile
        isRecordingVoiceNote = true
        voiceNoteStartedAtElapsedMs = SystemClock.elapsedRealtime()

        directChatNormalInputRow.visibility = View.GONE
        directChatRecordingBar.visibility = View.VISIBLE
        directChatRecordSendPill.text = AppLang.tr(
            "🔴 กำลังอัด 00:00 · แตะเพื่อส่ง",
            "🔴 Recording 00:00 · Tap to send",
        )
        mainHandler.removeCallbacks(voiceNoteTimerRunnable)
        mainHandler.postDelayed(voiceNoteTimerRunnable, TIMER_INTERVAL_MS)
        // Keep target referenced cleanly
        if (target.name.isBlank()) {
            cancelVoiceNoteRecording(silent = true)
        }
    }

    private fun finishAndSendVoiceNote() {
        if (!isRecordingVoiceNote) return
        mainHandler.removeCallbacks(voiceNoteTimerRunnable)
        isRecordingVoiceNote = false

        val recorder = activeVoiceRecorder
        val recordedFile = activeVoiceRecordFile
        activeVoiceRecorder = null
        activeVoiceRecordFile = null

        directChatRecordingBar.visibility = View.GONE
        directChatNormalInputRow.visibility = View.VISIBLE

        if (recorder != null) {
            try {
                recorder.stop()
            } catch (_: Exception) {
            }
            try {
                recorder.reset()
                recorder.release()
            } catch (_: Exception) {
            }
        }

        val target = activeDirectChatContact
        val handle = TalkEngineManager.engineHandle
        if (recordedFile == null || !recordedFile.exists() || recordedFile.length() <= 0L) {
            recordedFile?.delete()
            toast(AppLang.tr("บันทึกเสียงสั้นเกินไป", "Voice recording is too short"))
            return
        }
        if (target == null || handle == 0L) {
            recordedFile.delete()
            return
        }

        directChatVoiceBtn.isEnabled = false
        toast(AppLang.tr("กำลังส่งข้อความเสียง...", "Sending voice note..."))

        worker.execute {
            val raw = try {
                NativeTalkBridge.nativeSendDirectFile(handle, target.name, recordedFile.absolutePath)
            } finally {
                recordedFile.delete()
            }
            val parsed = NativeTalkBridge.parseObjectEnvelope(raw)

            runOnUiThread {
                directChatVoiceBtn.isEnabled = true
                when (parsed) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        toast(AppLang.tr("ส่งข้อความเสียงแล้ว", "Voice note sent"))
                        if (activeDirectChatContact?.peerFingerprint?.equals(
                                target.peerFingerprint,
                                ignoreCase = true,
                            ) == true
                        ) {
                            loadDirectChatHistoryAsync(target)
                        }
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast(
                            AppLang.tr(
                                "ส่งข้อความเสียงไม่สำเร็จ: ${parsed.error}",
                                "Failed to send voice note: ${parsed.error}",
                            )
                        )
                    }
                }
            }
        }
    }

    private fun cancelVoiceNoteRecording(silent: Boolean = false) {
        mainHandler.removeCallbacks(voiceNoteTimerRunnable)
        val wasRecording = isRecordingVoiceNote || activeVoiceRecorder != null
        isRecordingVoiceNote = false

        val recorder = activeVoiceRecorder
        val recordedFile = activeVoiceRecordFile
        activeVoiceRecorder = null
        activeVoiceRecordFile = null

        if (recorder != null) {
            try {
                recorder.stop()
            } catch (_: Exception) {
            }
            try {
                recorder.reset()
                recorder.release()
            } catch (_: Exception) {
            }
        }
        recordedFile?.delete()

        if (::directChatRecordingBar.isInitialized) {
            directChatRecordingBar.visibility = View.GONE
        }
        if (::directChatNormalInputRow.isInitialized) {
            directChatNormalInputRow.visibility = View.VISIBLE
        }
        if (wasRecording && !silent) {
            toast(AppLang.tr("ยกเลิกการบันทึกเสียงแล้ว", "Voice recording cancelled"))
        }
    }

    // -------------------------------------------------------------------------
    // L4: Received Files Storage Usage & Safe Cleanup
    // -------------------------------------------------------------------------
    private fun getReceivedFilesDir(): File =
        File(ProfileStore.getActiveStateDir(applicationContext), "received_files")

    private fun computeReceivedFilesStats(): Pair<Int, Long> {
        val dir = getReceivedFilesDir()
        if (!dir.exists() || !dir.isDirectory) return 0 to 0L
        var count = 0
        var totalBytes = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) {
                count += 1
                totalBytes += f.length().coerceAtLeast(0L)
            }
        }
        return count to totalBytes
    }

    private fun formatMegabytes(bytes: Long): String {
        val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.2f MB", mb)
    }

    private fun refreshReceivedStorageStatsAsync() {
        if (!::receivedStorageStatsText.isInitialized) return
        mediaExecutor.execute {
            val (fileCount, totalBytes) = computeReceivedFilesStats()
            runOnUiThread {
                if (isDestroyed || !::receivedStorageStatsText.isInitialized) return@runOnUiThread
                receivedStorageStatsText.text = AppLang.tr(
                    "ไฟล์ที่รับมา: $fileCount ไฟล์ (${formatMegabytes(totalBytes)})",
                    "Received files: $fileCount files (${formatMegabytes(totalBytes)})",
                )
                if (::clearReceivedFilesBtn.isInitialized) {
                    clearReceivedFilesBtn.isEnabled = fileCount > 0
                }
            }
        }
    }

    private fun confirmAndClearReceivedFiles() {
        mediaExecutor.execute {
            val (fileCount, totalBytes) = computeReceivedFilesStats()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (fileCount == 0) {
                    toast(AppLang.tr("ไม่มีไฟล์ที่รับมาให้ล้าง", "No received files to clear"))
                    refreshReceivedStorageStatsAsync()
                    return@runOnUiThread
                }
                AlertDialog.Builder(this)
                    .setTitle(AppLang.tr("ยืนยันการล้างไฟล์ที่รับมา?", "Clear received files?"))
                    .setMessage(
                        AppLang.tr(
                            "ต้องการลบไฟล์ทั้งหมดใน received_files ($fileCount ไฟล์, ${formatMegabytes(totalBytes)}) หรือไม่?\n\nประวัติแชท รายชื่อเพื่อน และกุญแจตัวตนจะยังคงอยู่ครบถ้วน",
                            "Delete all files in received_files ($fileCount files, ${formatMegabytes(totalBytes)})?\n\nChat history, contacts, and your identity keys remain intact.",
                        )
                    )
                    .setPositiveButton(AppLang.tr("ล้างไฟล์", "Clear Files")) { _, _ ->
                        executeClearReceivedFilesAsync()
                    }
                    .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
                    .show()
            }
        }
    }

    private fun executeClearReceivedFilesAsync() {
        if (::clearReceivedFilesBtn.isInitialized) {
            clearReceivedFilesBtn.isEnabled = false
        }
        mediaExecutor.execute {
            val stateRoot = ProfileStore.getActiveStateDir(applicationContext).canonicalFile
            val receivedDir = File(stateRoot, "received_files").canonicalFile
            var deletedFiles = 0
            if (receivedDir.parentFile == stateRoot && receivedDir.exists() && receivedDir.isDirectory) {
                val children = receivedDir.listFiles().orEmpty()
                for (child in children) {
                    val countBefore = if (child.isFile) {
                        1
                    } else {
                        child.walkTopDown().count { it.isFile }
                    }
                    if (child.deleteRecursively()) {
                        deletedFiles += countBefore
                    }
                }
            }
            val (remainingCount, remainingBytes) = computeReceivedFilesStats()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val playingPath = activeAudioFilePath
                if (playingPath != null && !File(playingPath).exists()) {
                    stopAndReleaseAudioPlayer()
                }
                imagePreviewCache.evictAll()
                audioDurationCache.clear()
                if (::receivedStorageStatsText.isInitialized) {
                    receivedStorageStatsText.text = AppLang.tr(
                        "ไฟล์ที่รับมา: $remainingCount ไฟล์ (${formatMegabytes(remainingBytes)})",
                        "Received files: $remainingCount files (${formatMegabytes(remainingBytes)})",
                    )
                }
                if (::clearReceivedFilesBtn.isInitialized) {
                    clearReceivedFilesBtn.isEnabled = remainingCount > 0
                }
                if (::directChatOverlay.isInitialized && directChatOverlay.visibility == View.VISIBLE) {
                    renderDirectChatMessages()
                }
                toast(
                    AppLang.tr(
                        "ล้างไฟล์ที่รับมาแล้ว ($deletedFiles ไฟล์)",
                        "Cleared $deletedFiles received file(s)",
                    )
                )
            }
        }
    }

    private fun openOrShareChatFile(rec: ChatRecordItem, shareOnly: Boolean) {
        val rawPath = rec.filePath?.trim().orEmpty()
        if (rawPath.isEmpty()) {
            toast(AppLang.tr("ไม่พบเส้นทางไฟล์ในเครื่อง", "File path not found on device"))
            return
        }
        val file = File(rawPath)
        if (!file.exists() || !file.isFile) {
            toast(
                AppLang.tr(
                    "ไม่พบไฟล์ในเครื่อง (อาจถูกย้ายหรือลบแล้ว)",
                    "File not found on device (may have been moved or deleted)",
                )
            )
            return
        }

        val displayName = rec.fileName?.takeIf { it.isNotBlank() } ?: file.name
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
        val mimeType = if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        } else {
            "application/octet-stream"
        }

        try {
            val uri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                file,
            )
            if (shareOnly) {
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = mimeType
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, displayName)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(
                    Intent.createChooser(
                        shareIntent,
                        AppLang.tr("แชร์ไฟล์ $displayName", "Share file $displayName"),
                    )
                )
            } else {
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mimeType)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(
                    Intent.createChooser(
                        viewIntent,
                        AppLang.tr("เปิดไฟล์ $displayName", "Open file $displayName"),
                    )
                )
            }
        } catch (e: Exception) {
            toast(AppLang.tr("ไม่สามารถเปิดไฟล์นี้ได้: ${e.message}", "Unable to open file: ${e.message}"))
        }
    }

    private fun sendDirectTextMessage() {
        val target = activeDirectChatContact ?: return
        val text = directChatInput.text.toString().trim()
        if (text.isEmpty()) return
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) {
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            return
        }

        val replyTarget = pendingReplyTarget
        setPendingReplyTarget(null)
        directChatInput.setText("")
        setEmojiPickerVisible(false)
        directChatSendBtn.isEnabled = false

        worker.execute {
            val raw = if (replyTarget != null) {
                NativeTalkBridge.nativeSendDirectTextReply(
                    handle,
                    target.name,
                    text,
                    replyTarget.first,
                    replyTarget.second,
                )
            } else {
                NativeTalkBridge.nativeSendDirectText(handle, target.name, text)
            }
            val parsed = NativeTalkBridge.parseObjectEnvelope(raw)
            runOnUiThread {
                directChatSendBtn.isEnabled = true
                when (parsed) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        val rec = ChatRecordItem.fromJson(parsed.data)
                        DebugLogStore.log("CHAT", "sendDirectText -> status=${rec.status} (net=$netTransportLabel relay=$relayConnected)")
                        if (activeDirectChatContact?.peerFingerprint?.equals(
                                target.peerFingerprint,
                                ignoreCase = true,
                            ) == true
                        ) {
                            directChatRecords.add(rec)
                            renderDirectChatMessages()
                        }
                        if (rec.status == "pending") {
                            toast(
                                AppLang.tr(
                                    "เพื่อนออฟไลน์ — บันทึกข้อความลงคิวรอส่งแล้ว",
                                    "Peer offline — message queued for delivery",
                                )
                            )
                        }
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        DebugLogStore.log("CHAT", "sendDirectText error: ${parsed.error}")
                        toast(
                            AppLang.tr(
                                "ส่งข้อความไม่สำเร็จ: ${parsed.error}",
                                "Failed to send message: ${parsed.error}",
                            )
                        )
                    }
                }
            }
        }
    }

    private fun resolvePickedDisplayName(uri: Uri): String {
        var name: String? = null
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            name = cursor.getString(idx)
                        }
                    }
                }
        } catch (_: Exception) {
        }
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "attachment.bin"
        val rawName = name?.takeIf { it.isNotBlank() } ?: fallback
        val sanitized = rawName.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").trim()
        return sanitized.ifEmpty { "attachment.bin" }
    }

    private fun sendPickedDirectFile(contact: ContactSummary, uri: Uri) {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) {
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            return
        }
        toast(AppLang.tr("กำลังเตรียมและส่งไฟล์...", "Preparing and sending file..."))
        directChatAttachBtn.isEnabled = false

        worker.execute {
            val originalName = resolvePickedDisplayName(uri)
            val tempDir = File(cacheDir, "direct_upload_${System.nanoTime()}").apply { mkdirs() }
            val tempFile = File(tempDir, originalName)
            var copyError: String? = null
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                        }
                        output.flush()
                    }
                } ?: run {
                    copyError = AppLang.tr("ไม่สามารถอ่านไฟล์จากตัวเลือกได้", "Unable to read picked file")
                }
            } catch (e: Exception) {
                copyError = e.message ?: AppLang.tr("คัดลอกไฟล์ชั่วคราวไม่สำเร็จ", "Failed to copy temporary file")
            }

            if (copyError != null || !tempFile.exists()) {
                tempFile.delete()
                tempDir.delete()
                runOnUiThread {
                    directChatAttachBtn.isEnabled = true
                    val errFallback = AppLang.tr("ไม่พบไฟล์", "file not found")
                    toast(
                        AppLang.tr(
                            "แนบไฟล์ไม่สำเร็จ: ${copyError ?: errFallback}",
                            "Failed to attach file: ${copyError ?: errFallback}",
                        )
                    )
                }
                return@execute
            }

            val stripEnabled = PrivacyPrefs.isStripImageExifEnabled(applicationContext)
            val cleanSubDir = if (stripEnabled) {
                File(tempDir, "clean").apply { mkdirs() }
            } else {
                null
            }
            var fileToSend = tempFile
            val raw = try {
                if (cleanSubDir != null) {
                    val stripResult = ImagePrivacyHelper.stripMetadataIfRasterImage(tempFile, cleanSubDir)
                    fileToSend = stripResult.file
                }
                NativeTalkBridge.nativeSendDirectFile(handle, contact.name, fileToSend.absolutePath)
            } finally {
                if (fileToSend.absolutePath != tempFile.absolutePath) {
                    fileToSend.delete()
                }
                cleanSubDir?.deleteRecursively()
                tempFile.delete()
                tempDir.delete()
            }
            val parsed = NativeTalkBridge.parseObjectEnvelope(raw)

            runOnUiThread {
                directChatAttachBtn.isEnabled = true
                when (parsed) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        DebugLogStore.log("FILE", "sendPickedDirectFile ok ($originalName)")
                        toast(AppLang.tr("ส่งไฟล์ \"$originalName\" สำเร็จ", "Sent \"$originalName\""))
                        if (activeDirectChatContact?.peerFingerprint?.equals(
                                contact.peerFingerprint,
                                ignoreCase = true,
                            ) == true
                        ) {
                            loadDirectChatHistoryAsync(contact)
                        }
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        DebugLogStore.log("FILE", "sendPickedDirectFile error: ${parsed.error}")
                        toast(AppLang.tr("ส่งไฟล์ไม่สำเร็จ: ${parsed.error}", "Failed to send file: ${parsed.error}"))
                    }
                }
            }
        }
    }

    private fun flushDirectOutboxForActivePeer() {
        val target = activeDirectChatContact ?: return
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return

        directChatFlushBtn.isEnabled = false
        worker.execute {
            val raw = NativeTalkBridge.nativeFlushOutbox(handle, target.name)
            val parsed = NativeTalkBridge.parseObjectEnvelope(raw)
            runOnUiThread {
                directChatFlushBtn.isEnabled = true
                when (parsed) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        val sentCount = parsed.data.optInt("sentCount", 0)
                        if (sentCount > 0) {
                            toast(
                                AppLang.tr(
                                    "ส่งข้อความค้างส่งสำเร็จ $sentCount รายการ",
                                    "Sent $sentCount queued message(s)",
                                )
                            )
                        } else {
                            toast(
                                AppLang.tr(
                                    "เพื่อนยังออฟไลน์ หรือไม่มีข้อความค้างส่ง",
                                    "Peer is still offline or no queued messages",
                                )
                            )
                        }
                        if (activeDirectChatContact?.peerFingerprint?.equals(
                                target.peerFingerprint,
                                ignoreCase = true,
                            ) == true
                        ) {
                            loadDirectChatHistoryAsync(target)
                        }
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast(AppLang.tr("ส่งคิวไม่สำเร็จ: ${parsed.error}", "Failed to flush queue: ${parsed.error}"))
                    }
                }
            }
        }
    }

    private fun handleIncomingDirectRecord(
        peerFingerprint: String,
        fallbackPeerName: String,
        record: ChatRecordItem,
    ) {
        if (record.kind == "file") {
            refreshReceivedStorageStatsAsync()
        }
        val key = peerFingerprint.lowercase(Locale.US)
        val isViewingThisPeer = ::directChatOverlay.isInitialized &&
            directChatOverlay.visibility == View.VISIBLE &&
            activeDirectChatContact?.peerFingerprint?.equals(peerFingerprint, ignoreCase = true) == true

        if (isViewingThisPeer) {
            if (record.id.isBlank() || directChatRecords.none { it.id == record.id }) {
                directChatRecords.add(record)
                renderDirectChatMessages()
            }
            return
        }

        if (key.isNotEmpty()) {
            TalkEngineManager.incrementUnread(peerFingerprint)
            renderContactListFromCache()
        }

        val displayPeer = resolveCallerDisplayName(fallbackPeerName, peerFingerprint)
        val bodyPreview = if (record.kind == "file") {
            AppLang.tr(
                "📎 ส่งไฟล์: ${record.fileName ?: "file.bin"} (${formatFileSizeHuman(record.fileSize)})",
                "📎 Sent file: ${record.fileName ?: "file.bin"} (${formatFileSizeHuman(record.fileSize)})",
            )
        } else {
            record.text.orEmpty().ifBlank { AppLang.tr("ข้อความใหม่", "New message") }
        }
        postIncomingDirectNotification(peerFingerprint, displayPeer, bodyPreview)
    }

    private fun postIncomingDirectNotification(
        peerFingerprint: String,
        displayPeerName: String,
        bodyText: String,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_CHAT_PEER_FP, peerFingerprint)
            putExtra(EXTRA_OPEN_CHAT_PEER_NAME, displayPeerName)
        }
        val reqCode = (peerFingerprint.ifEmpty { displayPeerName }.hashCode() and 0x7FFFFFFF)
        val pendingIntent = PendingIntent.getActivity(
            this,
            reqCode,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notif = NotificationCompat.Builder(this, MESSAGE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("💬 $displayPeerName")
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        try {
            val notifId = peerFingerprint.lowercase(Locale.US).ifEmpty { displayPeerName }.hashCode()
            NotificationManagerCompat.from(this).notify(notifId, notif)
        } catch (_: SecurityException) {
        }
    }

    // -------------------------------------------------------------------------
    // Nickname & Contact Display Helpers
    // -------------------------------------------------------------------------
    private fun getNicknameOverride(fingerprint: String): String? {
        if (fingerprint.isBlank()) return null
        val key = fingerprint.lowercase(Locale.US)
        val scoped = ProfileStore.getActiveProfilePrefs(applicationContext)
        scoped.getString("contact_nick_$key", null)?.takeIf { it.isNotBlank() }?.let { return it }
        if (ProfileStore.getActiveProfileId(applicationContext) == ProfileStore.DEFAULT_PROFILE_ID) {
            val legacy = getSharedPreferences(PREFS_NICKNAMES, Context.MODE_PRIVATE)
            return legacy.getString(key, null)?.takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun saveNicknameOverride(fingerprint: String, nickname: String) {
        if (fingerprint.isBlank()) return
        val key = fingerprint.lowercase(Locale.US)
        val scoped = ProfileStore.getActiveProfilePrefs(applicationContext)
        if (nickname.isBlank()) {
            scoped.edit().remove("contact_nick_$key").apply()
            if (ProfileStore.getActiveProfileId(applicationContext) == ProfileStore.DEFAULT_PROFILE_ID) {
                getSharedPreferences(PREFS_NICKNAMES, Context.MODE_PRIVATE).edit().remove(key).apply()
            }
        } else {
            scoped.edit().putString("contact_nick_$key", nickname.trim()).apply()
            if (ProfileStore.getActiveProfileId(applicationContext) == ProfileStore.DEFAULT_PROFILE_ID) {
                getSharedPreferences(PREFS_NICKNAMES, Context.MODE_PRIVATE)
                    .edit()
                    .putString(key, nickname.trim())
                    .apply()
            }
        }
    }

    private fun resolveContactDisplayName(contact: ContactSummary): String =
        getNicknameOverride(contact.peerFingerprint) ?: contact.effectiveName

    private fun resolveCallerDisplayName(callerName: String, fingerprint: String): String {
        if (fingerprint.isNotBlank()) {
            getNicknameOverride(fingerprint)?.let { return it }
            cachedContacts.firstOrNull {
                it.peerFingerprint.equals(fingerprint, ignoreCase = true)
            }?.let { return resolveContactDisplayName(it) }
        }
        cachedContacts.firstOrNull {
            it.name.equals(callerName, ignoreCase = true) ||
                it.effectiveName.equals(callerName, ignoreCase = true)
        }?.let { return resolveContactDisplayName(it) }
        return callerName.ifBlank { AppLang.tr("คู่สาย", "Peer") }
    }

    private fun extractInitial(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "?"
        val firstCodePoint = trimmed.codePointAt(0)
        return String(Character.toChars(firstCodePoint)).uppercase(Locale.getDefault())
    }

    private fun avatarColorFor(seed: String): Int {
        if (seed.isEmpty()) return AVATAR_COLORS[0]
        val idx = (seed.hashCode() and 0x7FFFFFFF) % AVATAR_COLORS.size
        return AVATAR_COLORS[idx]
    }

    private fun formatFingerprint(hex: String): String =
        hex.chunked(8).joinToString(" ")

    // -------------------------------------------------------------------------
    // Programmatic View Helpers
    // -------------------------------------------------------------------------
    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = cardDrawable(COL_SURFACE, COL_BORDER, 14)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
    }

    private fun makeSectionTitle(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        setTypeface(Typeface.DEFAULT_BOLD)
        letterSpacing = 0.04f
        setTextColor(COL_ACCENT)
    }

    private fun makeFieldLabel(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 11f
        setTextColor(COL_SUBTEXT)
    }

    private fun makeEditText(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        setHintTextColor(COL_SUBTEXT)
        setTextColor(COL_TEXT)
        textSize = 13f
        background = cardDrawable(COL_SURFACE_ALT, COL_BORDER, 10)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun makeActionButton(label: String, bgColor: Int, fgColor: Int): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(fgColor)
            background = pillDrawable(bgColor, COL_BORDER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minHeight = 0
            minimumHeight = 0
        }

    private fun makeTabButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTypeface(Typeface.DEFAULT_BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(6), dp(9), dp(6), dp(9))
            setOnClickListener { onClick() }
        }

    private fun styleTabButton(btn: Button, selected: Boolean) {
        if (selected) {
            btn.background = cardDrawable(COL_ACCENT, COL_ACCENT, 10)
            btn.setTextColor(COL_BG)
        } else {
            btn.setBackgroundColor(Color.TRANSPARENT)
            btn.setTextColor(COL_SUBTEXT)
        }
    }

    private fun cardDrawable(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun pillDrawable(fill: Int, stroke: Int): GradientDrawable =
        cardDrawable(fill, stroke, 12)

    private fun circleDrawable(fill: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
        }

    private fun buildAppLockOverlay(): LinearLayout {
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(COL_BG)
            setPadding(dp(28), dp(32), dp(28), dp(32))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val lockBadge = TextView(this).apply {
            text = "🔒"
            textSize = 44f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        }
        overlay.addView(lockBadge)

        val titleTv = TextView(this).apply {
            text = AppLang.tr("🔒 p2pecho ถูกล็อกไว้", "🔒 p2pecho is Locked")
            textSize = 20f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        overlay.addView(titleTv)

        val subTv = TextView(this).apply {
            text = AppLang.tr(
                "ยืนยันตัวตนด้วยลายนิ้วมือ ใบหน้า หรือ PIN ของอุปกรณ์เพื่อเข้าถึงรายชื่อและแชท",
                "Authenticate with fingerprint, face, or device PIN to access contacts and chats.",
            )
            textSize = 13f
            setTextColor(COL_SUBTEXT)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        }
        overlay.addView(subTv)

        val unlockBtn = Button(this).apply {
            text = AppLang.tr("🔓 ปลดล็อกด้วยลายนิ้วมือ / PIN", "🔓 Unlock with Biometric / PIN")
            isAllCaps = false
            textSize = 15f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = pillDrawable(COL_ACCENT, COL_ACCENT)
            setPadding(dp(20), dp(13), dp(20), dp(13))
            setOnClickListener {
                authenticateWithBiometricOrCredential {
                    PrivacyPrefs.markUnlocked()
                    syncAppLockOverlayVisibility(autoPromptBiometric = false)
                }
            }
        }
        overlay.addView(unlockBtn)

        return overlay
    }

    private fun isCallInProgressOrRinging(): Boolean =
        TalkEngineManager.inCall ||
            !TalkEngineManager.pendingIncomingCaller.isNullOrBlank() ||
            !pendingIncomingCaller.isNullOrBlank() ||
            (::callOverlay.isInitialized && callOverlay.visibility == View.VISIBLE)

    private fun syncAppLockOverlayVisibility(autoPromptBiometric: Boolean = false) {
        if (!::appLockOverlay.isInitialized) return
        if (isCallInProgressOrRinging()) {
            appLockOverlay.visibility = View.GONE
            return
        }
        val shouldLock = PrivacyPrefs.shouldRequireUnlock(applicationContext)
        appLockOverlay.visibility = if (shouldLock) View.VISIBLE else View.GONE
        if (shouldLock && autoPromptBiometric && !isBiometricPromptShowing) {
            authenticateWithBiometricOrCredential {
                PrivacyPrefs.markUnlocked()
                syncAppLockOverlayVisibility(autoPromptBiometric = false)
                tryConsumePendingNavigationIntents()
            }
        } else if (!shouldLock) {
            tryConsumePendingNavigationIntents()
            refreshUpdateAvailableBanner()
            maybeRunOptInAutoUpdateCheck()
        }
    }

    private fun canAuthenticateDeviceSecurity(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isDeviceSecure == true) {
            return true
        }
        return try {
            val bm = BiometricManager.from(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val auth = BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
                bm.canAuthenticate(auth) == BiometricManager.BIOMETRIC_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun authenticateWithBiometricOrCredential(onSuccess: () -> Unit) {
        if (isBiometricPromptShowing) return
        if (!canAuthenticateDeviceSecurity()) {
            toast(
                AppLang.tr(
                    "อุปกรณ์นี้ยังไม่ได้ตั้งค่าล็อกหน้าจอ (PIN/รหัสผ่าน/ลายนิ้วมือ)",
                    "No screen lock (PIN/password/biometric) is configured on this device",
                )
            )
            return
        }
        isBiometricPromptShowing = true
        try {
            val executor = ContextCompat.getMainExecutor(this)
            val prompt = BiometricPrompt(
                this,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        super.onAuthenticationSucceeded(result)
                        isBiometricPromptShowing = false
                        onSuccess()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        super.onAuthenticationError(errorCode, errString)
                        isBiometricPromptShowing = false
                        val ignored = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                            errorCode == BiometricPrompt.ERROR_CANCELED ||
                            errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                        if (!ignored && errString.isNotBlank()) {
                            toast(
                                AppLang.tr(
                                    "การยืนยันตัวตนถูกยกเลิก: $errString",
                                    "Authentication cancelled: $errString",
                                )
                            )
                        }
                    }

                    override fun onAuthenticationFailed() {
                        super.onAuthenticationFailed()
                    }
                },
            )

            val builder = BiometricPrompt.PromptInfo.Builder()
                .setTitle(AppLang.tr("ปลดล็อก p2pecho", "Unlock p2pecho"))
                .setSubtitle(
                    AppLang.tr(
                        "ยืนยันตัวตนด้วยลายนิ้วมือ ใบหน้า หรือ PIN ของเครื่อง",
                        "Authenticate with fingerprint, face, or device PIN",
                    )
                )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
            } else {
                @Suppress("DEPRECATION")
                builder.setDeviceCredentialAllowed(true)
            }

            prompt.authenticate(builder.build())
        } catch (e: Exception) {
            isBiometricPromptShowing = false
            toast(
                AppLang.tr(
                    "ไม่สามารถเปิดหน้าต่างยืนยันตัวตนได้: ${e.message}",
                    "Unable to start authentication prompt: ${e.message}",
                )
            )
        }
    }

    private fun formatAppLockButtonLabel(): String {
        val enabled = PrivacyPrefs.isAppLockEnabled(applicationContext)
        return if (!enabled) {
            AppLang.tr(
                "🔐 ล็อกแอปด้วยลายนิ้วมือ / PIN: ปิด",
                "🔐 Biometric / PIN App Lock: OFF",
            )
        } else {
            val timeoutLabel = PrivacyPrefs.appLockTimeoutLabel(
                PrivacyPrefs.getAppLockTimeoutSeconds(applicationContext)
            )
            AppLang.tr(
                "🔐 ล็อกแอปด้วยลายนิ้วมือ / PIN: เปิด · $timeoutLabel",
                "🔐 Biometric / PIN App Lock: ON · $timeoutLabel",
            )
        }
    }

    private fun formatScreenSecurityButtonLabel(): String {
        val enabled = PrivacyPrefs.isScreenSecurityEnabled(applicationContext)
        return if (enabled) {
            AppLang.tr(
                "🛡️ ป้องกันแคปหน้าจอ (FLAG_SECURE): เปิด",
                "🛡️ Screen Security (FLAG_SECURE): ON",
            )
        } else {
            AppLang.tr(
                "🛡️ ป้องกันแคปหน้าจอ (FLAG_SECURE): ปิด",
                "🛡️ Screen Security (FLAG_SECURE): OFF",
            )
        }
    }

    private fun formatStripImageExifButtonLabel(): String {
        val enabled = PrivacyPrefs.isStripImageExifEnabled(applicationContext)
        return if (enabled) {
            AppLang.tr(
                "🧼 ล้างข้อมูล EXIF (GPS/รุ่นเครื่อง) ก่อนส่งรูป: เปิด",
                "🧼 Strip Photo EXIF (GPS/Device) Before Send: ON",
            )
        } else {
            AppLang.tr(
                "🧼 ล้างข้อมูล EXIF (GPS/รุ่นเครื่อง) ก่อนส่งรูป: ปิด",
                "🧼 Strip Photo EXIF (GPS/Device) Before Send: OFF",
            )
        }
    }

    private fun updateQuickLockBadgeVisibility() {
        if (!::quickLockBadge.isInitialized) return
        quickLockBadge.visibility =
            if (PrivacyPrefs.isAppLockEnabled(applicationContext)) View.VISIBLE else View.GONE
    }

    private fun updatePrivacySettingsButtonsUi() {
        if (::appLockSettingBtn.isInitialized) {
            appLockSettingBtn.text = formatAppLockButtonLabel()
        }
        if (::screenSecuritySettingBtn.isInitialized) {
            screenSecuritySettingBtn.text = formatScreenSecurityButtonLabel()
        }
        if (::stripImageExifSettingBtn.isInitialized) {
            stripImageExifSettingBtn.text = formatStripImageExifButtonLabel()
        }
        updateQuickLockBadgeVisibility()
    }

    private fun toggleStripImageExifSetting() {
        val next = !PrivacyPrefs.isStripImageExifEnabled(applicationContext)
        PrivacyPrefs.setStripImageExifEnabled(applicationContext, next)
        updatePrivacySettingsButtonsUi()
        toast(
            if (next) {
                AppLang.tr(
                    "เปิดการล้างข้อมูล EXIF (GPS/รุ่นเครื่อง) ก่อนส่งรูปแล้ว",
                    "Auto EXIF metadata strip enabled before sending photos",
                )
            } else {
                AppLang.tr(
                    "ปิดการล้างข้อมูล EXIF ก่อนส่งรูปแล้ว",
                    "Auto EXIF metadata strip disabled",
                )
            }
        )
    }

    private fun toggleScreenSecuritySetting() {
        val next = !PrivacyPrefs.isScreenSecurityEnabled(applicationContext)
        PrivacyPrefs.setScreenSecurityEnabled(applicationContext, next)
        PrivacyPrefs.applyScreenSecurity(this)
        updatePrivacySettingsButtonsUi()
        toast(
            if (next) {
                AppLang.tr(
                    "เปิดการป้องกันแคปหน้าจอ (FLAG_SECURE) แล้ว",
                    "Screen security (FLAG_SECURE) enabled",
                )
            } else {
                AppLang.tr(
                    "ปิดการป้องกันแคปหน้าจอ (FLAG_SECURE) แล้ว",
                    "Screen security (FLAG_SECURE) disabled",
                )
            }
        )
    }

    private fun showAppLockSettingsDialog() {
        val currentlyEnabled = PrivacyPrefs.isAppLockEnabled(applicationContext)
        if (!currentlyEnabled && !canAuthenticateDeviceSecurity()) {
            AlertDialog.Builder(this)
                .setTitle(AppLang.tr("ยังไม่ตั้งค่าล็อกหน้าจออุปกรณ์", "Device Screen Lock Required"))
                .setMessage(
                    AppLang.tr(
                        "กรุณาตั้งค่า PIN, รูปแบบ (Pattern), รหัสผ่าน หรือลายนิ้วมือในการตั้งค่าของ Android ก่อนเปิดใช้งานการล็อกแอป p2pecho",
                        "Please configure a device PIN, pattern, password, or biometric in Android Settings before enabling p2pecho App Lock.",
                    )
                )
                .setPositiveButton(AppLang.tr("ตกลง", "OK"), null)
                .show()
            return
        }

        val optionsSec = intArrayOf(-1, 0, 30, 60, 300)
        val labels = arrayOf(
            AppLang.tr("ปิดการล็อกแอป", "Off (Disable App Lock)"),
            AppLang.tr("เปิด · ล็อกทันทีเมื่อออกจากแอป", "On · Lock Immediately"),
            AppLang.tr("เปิด · ล็อกหลัง 30 วินาที", "On · Lock after 30s"),
            AppLang.tr("เปิด · ล็อกหลัง 1 นาที", "On · Lock after 1m"),
            AppLang.tr("เปิด · ล็อกหลัง 5 นาที", "On · Lock after 5m"),
        )
        val curTimeout = PrivacyPrefs.getAppLockTimeoutSeconds(applicationContext)
        val checkedIdx = if (!currentlyEnabled) {
            0
        } else {
            optionsSec.indexOf(curTimeout).takeIf { it >= 1 } ?: 1
        }

        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("🔐 ล็อกแอปด้วยลายนิ้วมือ / PIN", "🔐 Biometric / PIN App Lock"))
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                dialog.dismiss()
                val chosen = optionsSec[which]
                if (chosen == -1) {
                    if (!currentlyEnabled) return@setSingleChoiceItems
                    authenticateWithBiometricOrCredential {
                        PrivacyPrefs.setAppLockEnabled(applicationContext, false)
                        updatePrivacySettingsButtonsUi()
                        syncAppLockOverlayVisibility(autoPromptBiometric = false)
                        toast(AppLang.tr("ปิดการล็อกแอปแล้ว", "App Lock disabled"))
                    }
                } else {
                    if (!currentlyEnabled) {
                        authenticateWithBiometricOrCredential {
                            PrivacyPrefs.setAppLockTimeoutSeconds(applicationContext, chosen)
                            PrivacyPrefs.setAppLockEnabled(applicationContext, true)
                            updatePrivacySettingsButtonsUi()
                            toast(
                                AppLang.tr(
                                    "เปิดการล็อกแอปแล้ว (${PrivacyPrefs.appLockTimeoutLabel(chosen)})",
                                    "App Lock enabled (${PrivacyPrefs.appLockTimeoutLabel(chosen)})",
                                )
                            )
                        }
                    } else {
                        PrivacyPrefs.setAppLockTimeoutSeconds(applicationContext, chosen)
                        updatePrivacySettingsButtonsUi()
                        toast(
                            AppLang.tr(
                                "อัปเดตเวลาล็อกแอปเป็น ${PrivacyPrefs.appLockTimeoutLabel(chosen)}",
                                "App Lock timeout updated to ${PrivacyPrefs.appLockTimeoutLabel(chosen)}",
                            )
                        )
                    }
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun computeJointSafetyNumber(myFpHex: String, peerFpHex: String): String {
        val a = myFpHex.trim().lowercase(Locale.US)
        val b = peerFpHex.trim().lowercase(Locale.US)
        val (low, high) = if (a <= b) a to b else b to a
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("p2pecho-safety-v1:$low:$high".toByteArray(Charsets.UTF_8))
        val hex48 = digest.take(24).joinToString("") { byte ->
            String.format(Locale.US, "%02X", byte.toInt() and 0xFF)
        }
        val groups = hex48.chunked(4)
        return groups.chunked(4).joinToString("\n") { row -> row.joinToString(" ") }
    }

    private fun showSafetyNumberDialog(contact: ContactSummary) {
        val myFp = currentIdentity?.fingerprint.orEmpty()
        if (myFp.isBlank()) {
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            return
        }
        val displayName = resolveContactDisplayName(contact)
        val safetyCode = computeJointSafetyNumber(myFp, contact.peerFingerprint)
        val myShort = formatFingerprint(myFp)
        val peerShort = formatFingerprint(contact.peerFingerprint)

        val message = AppLang.tr(
            "ตรวจสอบรหัส Safety Number ด้านล่างกับ \"$displayName\" (ควรตรงกันทั้งสองเครื่อง 100%):\n\n$safetyCode\n\n• Fingerprint ของคุณ:\n$myShort\n\n• Fingerprint ของ $displayName:\n$peerShort",
            "Verify the Safety Number below with \"$displayName\" (both devices must show the exact same code):\n\n$safetyCode\n\n• Your Fingerprint:\n$myShort\n\n• $displayName's Fingerprint:\n$peerShort",
        )

        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("🔐 Safety Number · $displayName", "🔐 Safety Number · $displayName"))
            .setMessage(message)
            .setPositiveButton(AppLang.tr("คัดลอกโค้ด", "Copy Code")) { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("p2pecho safety number", safetyCode))
                toast(AppLang.tr("คัดลอก Safety Number แล้ว", "Safety Number copied"))
            }
            .setNegativeButton(AppLang.tr("ปิด", "Close"), null)
            .show()
    }

    private fun updateDirectChatSubBadge(peerFingerprint: String) {
        if (!::directChatSubBadgeText.isInitialized) return
        val ttl = PrivacyPrefs.getDisappearTtlSeconds(applicationContext, peerFingerprint)
        val muted = PeerPrefs.isPeerMuted(applicationContext, peerFingerprint)
        val parts = mutableListOf("🔒 PQ-Hybrid")
        if (ttl > 0L) {
            parts.add("⏱️ ${PrivacyPrefs.ttlLabel(ttl)}")
        }
        if (muted) {
            parts.add("🔕")
        }
        directChatSubBadgeText.text = parts.joinToString(" · ")
    }

    private fun showDisappearingMessagesDialog(contact: ContactSummary) {
        val displayName = resolveContactDisplayName(contact)
        val ttlValues = longArrayOf(0L, 3600L, 86400L, 604800L, 2592000L)
        val labels = arrayOf(
            AppLang.tr("ปิด (เก็บข้อความไว้ตลอด)", "Off (Keep messages)"),
            AppLang.tr("1 ชั่วโมง", "1 hour"),
            AppLang.tr("24 ชั่วโมง", "24 hours"),
            AppLang.tr("7 วัน", "7 days"),
            AppLang.tr("30 วัน", "30 days"),
        )
        val currentTtl = PrivacyPrefs.getDisappearTtlSeconds(applicationContext, contact.peerFingerprint)
        val checkedIdx = ttlValues.indexOf(currentTtl).takeIf { it >= 0 } ?: 0

        AlertDialog.Builder(this)
            .setTitle(
                AppLang.tr(
                    "⏱️ ตั้งเวลาลบแชทอัตโนมัติ · $displayName",
                    "⏱️ Disappearing Messages · $displayName",
                )
            )
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                dialog.dismiss()
                val chosenTtl = ttlValues[which]
                PrivacyPrefs.setDisappearTtlSeconds(
                    applicationContext,
                    contact.peerFingerprint,
                    chosenTtl,
                )
                if (activeDirectChatContact?.peerFingerprint?.equals(
                        contact.peerFingerprint,
                        ignoreCase = true,
                    ) == true
                ) {
                    updateDirectChatSubBadge(contact.peerFingerprint)
                }
                if (chosenTtl > 0L) {
                    worker.execute {
                        val missedPruned = MissedCallStore.pruneForPeer(
                            applicationContext,
                            contact.peerFingerprint,
                            chosenTtl,
                        )
                        val callLogPruned = CallLogStore.pruneForPeer(
                            applicationContext,
                            contact.peerFingerprint,
                            chosenTtl,
                        )
                        val prunedRes = TalkEngineManager.pruneChatHistory(
                            contact.peerFingerprint,
                            chosenTtl,
                        )
                        runOnUiThread {
                            if (isDestroyed) return@runOnUiThread
                            if (missedPruned > 0 || callLogPruned > 0) {
                                refreshMissedCallsBanner()
                                renderContactListFromCache()
                            }
                            if (activeDirectChatContact?.peerFingerprint?.equals(
                                    contact.peerFingerprint,
                                    ignoreCase = true,
                                ) == true
                            ) {
                                loadDirectChatHistoryAsync(contact)
                            }
                            if (prunedRes is NativeTalkBridge.JniResult.Ok && prunedRes.data > 0) {
                                refreshReceivedStorageStatsAsync()
                            }
                            toast(
                                AppLang.tr(
                                    "ตั้งเวลาลบแชทบนเครื่องนี้เป็น ${PrivacyPrefs.ttlLabel(chosenTtl)} แล้ว (ลบอัตโนมัติเฉพาะบนอุปกรณ์นี้)",
                                    "Disappearing messages set to ${PrivacyPrefs.ttlLabel(chosenTtl)} (local device pruning)",
                                )
                            )
                        }
                    }
                } else {
                    toast(
                        AppLang.tr(
                            "ปิดการลบแชทอัตโนมัติสำหรับ $displayName แล้ว",
                            "Disappearing messages turned off for $displayName",
                        )
                    )
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun confirmAndClearPeerChatHistory(contact: ContactSummary) {
        val displayName = resolveContactDisplayName(contact)
        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("🗑️ ล้างประวัติแชท?", "🗑️ Clear Chat History?"))
            .setMessage(
                AppLang.tr(
                    "ต้องการลบข้อความและไฟล์ที่รับมาทั้งหมดในห้องแชทกับ \"$displayName\" บนเครื่องนี้หรือไม่?\n\nรายชื่อเพื่อนและกุญแจเชื่อมต่อจะยังคงอยู่ตามปกติ",
                    "Delete all messages and received files in your chat with \"$displayName\" on this device?\n\nYour contact entry and pairing keys will remain intact.",
                )
            )
            .setPositiveButton(AppLang.tr("ล้างประวัติแชท", "Clear History")) { _, _ ->
                worker.execute {
                    val res = TalkEngineManager.clearChatHistory(contact.peerFingerprint)
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        when (res) {
                            is NativeTalkBridge.JniResult.Ok -> {
                                TalkEngineManager.clearUnread(contact.peerFingerprint)
                                MissedCallStore.clearForPeer(applicationContext, contact.peerFingerprint)
                                CallLogStore.clearForPeer(applicationContext, contact.peerFingerprint)
                                refreshMissedCallsBanner()
                                renderContactListFromCache()
                                refreshReceivedStorageStatsAsync()
                                if (activeDirectChatContact?.peerFingerprint?.equals(
                                        contact.peerFingerprint,
                                        ignoreCase = true,
                                    ) == true
                                ) {
                                    stopAndReleaseAudioPlayer()
                                    directChatRecords.clear()
                                    audioRowBindings.clear()
                                    renderDirectChatMessages()
                                }
                                toast(
                                    AppLang.tr(
                                        "ล้างประวัติแชทแล้ว (${res.data} รายการ)",
                                        "Cleared chat history (${res.data} item(s))",
                                    )
                                )
                            }
                            is NativeTalkBridge.JniResult.Err -> {
                                toast(
                                    AppLang.tr(
                                        "ล้างประวัติแชทไม่สำเร็จ: ${res.error}",
                                        "Failed to clear chat history: ${res.error}",
                                    )
                                )
                            }
                        }
                    }
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun formatCustomRelayButtonLabel(relayUrl: String?): String {
        val clean = relayUrl?.trim().orEmpty()
        if (clean.isEmpty()) {
            return AppLang.tr(
                "🌐 Relay Server: ค่าเริ่มต้น (n0)",
                "🌐 Relay Server: Default (n0)",
            )
        }
        val hostLabel = try {
            val uri = Uri.parse(clean)
            val h = uri.host?.takeIf { it.isNotBlank() }
            val p = if (uri.port > 0) ":${uri.port}" else ""
            if (h != null) "$h$p" else clean
        } catch (_: Exception) {
            clean
        }
        return AppLang.tr(
            "🌐 Relay: $hostLabel",
            "🌐 Relay: $hostLabel",
        )
    }

    private fun refreshCustomRelayLabelAsync() {
        if (!::customRelayBtn.isInitialized) return
        if (TalkEngineManager.engineHandle == 0L) return
        controlExecutor.execute {
            val res = TalkEngineManager.getCustomRelayUrl()
            if (res is NativeTalkBridge.JniResult.Ok) {
                runOnUiThread {
                    if (!isDestroyed && ::customRelayBtn.isInitialized) {
                        customRelayBtn.text = formatCustomRelayButtonLabel(res.data)
                    }
                }
            }
        }
    }

    private fun showCustomRelayDialog() {
        if (TalkEngineManager.inCall) {
            toast(
                AppLang.tr(
                    "ไม่สามารถเปลี่ยน Relay Server ระหว่างที่กำลังสนทนาอยู่ได้",
                    "Cannot change Relay Server during an active call",
                )
            )
            return
        }
        if (TalkEngineManager.engineHandle == 0L) {
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_SURFACE)
            setPadding(dp(20), dp(18), dp(20), dp(12))
        }
        val titleTv = TextView(this).apply {
            text = AppLang.tr("ตั้งค่า Custom iroh-relay", "Custom iroh-relay Server")
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            setPadding(0, 0, 0, dp(6))
        }
        val descTv = TextView(this).apply {
            text = AppLang.tr(
                "สำหรับผู้ที่รัน iroh-relay ของตัวเองเพื่อลดการพึ่งพา public relay ของ n0 (รองรับ http:// หรือ https:// เว้นว่างเพื่อกลับเป็นค่าเริ่มต้น n0)",
                "For self-hosted iroh-relay instances to reduce reliance on n0 public relays (http:// or https://; leave blank for default n0)",
            )
            textSize = 12f
            setTextColor(COL_SUBTEXT)
            setPadding(0, 0, 0, dp(12))
        }
        val urlInput = makeEditText("https://relay.example.com").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        container.addView(titleTv)
        container.addView(descTv)
        container.addView(urlInput)

        controlExecutor.execute {
            val current = TalkEngineManager.getCustomRelayUrl()
            val initialUrl = if (current is NativeTalkBridge.JniResult.Ok) current.data.orEmpty() else ""
            runOnUiThread {
                if (!isDestroyed) {
                    urlInput.setText(initialUrl)
                    urlInput.setSelection(initialUrl.length)
                }
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setView(container)
            .setPositiveButton(
                AppLang.tr("บันทึกและเชื่อมต่อใหม่", "Save & Reconnect"),
            ) { _, _ ->
                val rawInput = urlInput.text.toString().trim()
                applyCustomRelayUrlAsync(if (rawInput.isEmpty()) null else rawInput)
            }
            .setNeutralButton(
                AppLang.tr("รีเซ็ตเป็นค่าเริ่มต้น (n0)", "Reset to Default (n0)"),
            ) { _, _ ->
                applyCustomRelayUrlAsync(null)
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .create()
        dialog.show()
        dialog.window?.setBackgroundDrawable(cardDrawable(COL_SURFACE, COL_BORDER, 16))
    }

    private fun applyCustomRelayUrlAsync(urlOrNull: String?) {
        toast(
            AppLang.tr(
                "กำลังอัปเดต Relay Server...",
                "Updating Relay Server...",
            )
        )
        worker.execute {
            val res = TalkEngineManager.setCustomRelayUrl(urlOrNull)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        val activeUrl = res.data
                        if (::customRelayBtn.isInitialized) {
                            customRelayBtn.text = formatCustomRelayButtonLabel(activeUrl)
                        }
                        DebugLogStore.log("RELAY", "customRelayUrl=${activeUrl ?: "default(n0)"}")
                        toast(
                            if (activeUrl != null) {
                                AppLang.tr(
                                    "บันทึก Relay Server แล้ว: $activeUrl",
                                    "Relay Server updated: $activeUrl",
                                )
                            } else {
                                AppLang.tr(
                                    "รีเซ็ตกลับเป็น Relay ค่าเริ่มต้น (n0) แล้ว",
                                    "Reset to default Relay Server (n0)",
                                )
                            }
                        )
                        refreshNetworkHealthAsync(forceNotifyChange = true)
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast(
                            AppLang.tr(
                                "ตั้งค่า Relay ไม่สำเร็จ: ${res.error}",
                                "Failed to set Relay URL: ${res.error}",
                            )
                        )
                    }
                }
            }
        }
    }

    private fun refreshUpdateAvailableBanner() {
        if (!::updateAvailableBanner.isInitialized) return
        if (FlavorPlatform.IS_PLAY_FLAVOR) {
            updateAvailableBanner.visibility = View.GONE
            return
        }
        if (::appLockOverlay.isInitialized && appLockOverlay.visibility == View.VISIBLE) {
            updateAvailableBanner.visibility = View.GONE
            return
        }
        val (localVersion, _) = AppUpdater.getInstalledVersionInfo(applicationContext)
        val pending = AppUpdater.getPendingUpdateIfAvailable(applicationContext, localVersion)
        if (pending == null) {
            updateAvailableBanner.visibility = View.GONE
            return
        }
        updateAvailableBannerTitle.text = AppLang.tr(
            "🆕 มีเวอร์ชันใหม่ ${pending.tagName} พร้อมอัปเดต",
            "🆕 Update available: ${pending.tagName}",
        )
        updateAvailableBannerDesc.text = AppLang.tr(
            "รองรับการตรวจ SHA-256 และใบรับรอง Release ก่อนติดตั้งอัตโนมัติ",
            "Verifies SHA-256 checksum and Release signing certificate before installing",
        )
        updateAvailableBanner.visibility = View.VISIBLE
    }

    private fun refreshAutoUpdateSettingsUi() {
        if (!::autoUpdateSwitch.isInitialized || !::autoUpdateSwitchDesc.isInitialized) return
        val enabled = AppUpdater.isAutoCheckEnabled(applicationContext)
        isUpdatingAutoUpdateSwitch = true
        autoUpdateSwitch.isChecked = enabled
        isUpdatingAutoUpdateSwitch = false

        val lastMs = AppUpdater.getLastCheckMs(applicationContext)
        val lastText = if (lastMs > 0L) {
            val formatted = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(lastMs))
            AppLang.tr("ตรวจล่าสุด: $formatted", "Last checked: $formatted")
        } else {
            AppLang.tr("ยังไม่เคยตรวจสอบ", "Never checked")
        }
        autoUpdateSwitchDesc.text = AppLang.tr(
            "ปิดไว้เป็นค่าเริ่มต้น · เมื่อเปิด แอปจะเชื่อมต่อ GitHub วันละ 1 ครั้งตอนเปิดแอปเท่านั้น (GitHub จะเห็น IP และเวลาที่เช็ก; ไม่เช็กขณะอยู่ในสาย)\n$lastText",
            "OFF by default · When enabled, checks GitHub once daily on app launch only (GitHub sees your IP and check time; never checks during a call)\n$lastText",
        )

        if (::appVersionInfoText.isInitialized) {
            val (verName, verCode) = AppUpdater.getInstalledVersionInfo(applicationContext)
            val verLabel = verName.ifBlank { AppLang.tr("ไม่ทราบ", "unknown") }
            val sigLabel = if (FlavorPlatform.IS_PLAY_FLAVOR) {
                FlavorPlatform.distributionLabel()
            } else if (AppUpdater.isOfficialReleaseBuild(applicationContext)) {
                AppLang.tr("ลายเซ็น Release อย่างเป็นทางการ", "Official Release signature")
            } else {
                AppLang.tr("บิลด์ Debug / Custom Signing", "Debug / Custom Signing build")
            }
            appVersionInfoText.text = AppLang.tr(
                "เวอร์ชันที่ติดตั้ง: v$verLabel (build $verCode) · $sigLabel",
                "Installed version: v$verLabel (build $verCode) · $sigLabel",
            )
        }
    }

    private fun maybeRunOptInAutoUpdateCheck() {
        if (FlavorPlatform.IS_PLAY_FLAVOR) return
        if (!AppUpdater.isAutoCheckEnabled(applicationContext)) return
        if (isCallInProgressOrRinging()) return
        if (PrivacyPrefs.shouldRequireUnlock(applicationContext)) return
        if (!AppUpdater.isCheckDue(applicationContext)) return
        if (!isUpdateCheckInFlight.compareAndSet(false, true)) return

        updateExecutor.execute {
            try {
                AppUpdater.fetchLatestRelease(applicationContext)
            } finally {
                isUpdateCheckInFlight.set(false)
                runOnUiThread {
                    if (!isDestroyed) {
                        refreshUpdateAvailableBanner()
                        refreshAutoUpdateSettingsUi()
                    }
                }
            }
        }
    }

    private fun checkForLatestReleaseOnGitHub(manual: Boolean = true) {
        if (!isUpdateCheckInFlight.compareAndSet(false, true)) {
            if (manual) {
                toast(
                    AppLang.tr(
                        "กำลังตรวจสอบเวอร์ชันล่าสุดอยู่ กรุณารอสักครู่...",
                        "Update check is already in progress...",
                    )
                )
            }
            return
        }
        val (localVersion, _) = AppUpdater.getInstalledVersionInfo(applicationContext)
        if (manual) {
            toast(
                AppLang.tr(
                    "กำลังตรวจสอบ Release ล่าสุดจาก GitHub...",
                    "Checking latest release on GitHub...",
                )
            )
        }
        updateExecutor.execute {
            val result = try {
                AppUpdater.fetchLatestRelease(applicationContext)
            } finally {
                isUpdateCheckInFlight.set(false)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.fold(
                    onSuccess = { info ->
                        if (manual) {
                            AppUpdater.clearSkippedVersion(applicationContext)
                        }
                        refreshUpdateAvailableBanner()
                        refreshAutoUpdateSettingsUi()
                        if (manual) {
                            val hasUpdate = AppUpdater.isRemoteVersionNewer(info.tagName, localVersion)
                            showUpdateDetailsDialog(info, isUpToDate = !hasUpdate)
                        }
                    },
                    onFailure = { err ->
                        if (manual) {
                            toast(
                                AppLang.tr(
                                    "ตรวจเวอร์ชันไม่สำเร็จ: ${err.message}",
                                    "Update check failed: ${err.message}",
                                )
                            )
                        }
                    },
                )
            }
        }
    }

    private fun showUpdateDetailsDialog(info: AppUpdater.ReleaseInfo, isUpToDate: Boolean) {
        val (localVersion, _) = AppUpdater.getInstalledVersionInfo(applicationContext)
        val localLabel = localVersion.ifBlank { AppLang.tr("ไม่ทราบ", "unknown") }
        val remoteLabel = info.tagName.ifBlank { AppLang.tr("ไม่ทราบ", "unknown") }
        val title = if (!isUpToDate) {
            AppLang.tr(
                "🆕 พบเวอร์ชันใหม่: $remoteLabel",
                "🆕 Update Available: $remoteLabel",
            )
        } else {
            AppLang.tr(
                "✅ คุณใช้เวอร์ชันล่าสุดแล้ว ($localLabel)",
                "✅ You are up to date ($localLabel)",
            )
        }

        val sizeLine = if (info.apkSizeBytes > 0L) {
            val mb = info.apkSizeBytes.toDouble() / (1024.0 * 1024.0)
            AppLang.tr(
                "ขนาด APK: %.1f MiB".format(Locale.US, mb),
                "APK size: %.1f MiB".format(Locale.US, mb),
            )
        } else {
            AppLang.tr("ขนาด APK: ไม่ระบุ", "APK size: unknown")
        }

        val notesText = info.releaseNotes.ifBlank {
            AppLang.tr("ไม่มีบันทึกรุ่น (Release Notes)", "No release notes provided.")
        }

        val bodyText = AppLang.tr(
            "เวอร์ชันปัจจุบัน: $localLabel\nเวอร์ชันล่าสุดบน GitHub: $remoteLabel\n$sizeLine\n\nการป้องกันความปลอดภัย: แอปจะตรวจสอบทั้ง SHA256SUMS.txt และใบรับรอง Release อย่างเป็นทางการ (4e403797...) อัตโนมัติก่อนเปิดติดตั้ง\n\nบันทึกการเปลี่ยนแปลง:\n$notesText",
            "Installed version: $localLabel\nLatest GitHub release: $remoteLabel\n$sizeLine\n\nSecurity guarantee: The app automatically verifies SHA256SUMS.txt and the official Release signing certificate (4e403797...) before launching the installer.\n\nRelease notes:\n$notesText",
        )

        val scroll = ScrollView(this)
        val tv = TextView(this).apply {
            text = bodyText
            textSize = 13f
            setTextColor(COL_TEXT)
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        scroll.addView(tv)

        val openGitHub: () -> Unit = {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.htmlUrl)))
            } catch (e: Exception) {
                toast(
                    AppLang.tr(
                        "เปิดเบราว์เซอร์ไม่สำเร็จ: ${e.message}",
                        "Unable to open browser: ${e.message}",
                    )
                )
            }
        }

        val canInAppDownload = !isUpToDate &&
            !info.apkDownloadUrl.isNullOrBlank() &&
            !info.sha256SumsUrl.isNullOrBlank()

        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)

        if (canInAppDownload) {
            builder
                .setPositiveButton(AppLang.tr("⬇️ ดาวน์โหลดและติดตั้ง", "⬇️ Download & Install")) { _, _ ->
                    if (isCallInProgressOrRinging()) {
                        toast(
                            AppLang.tr(
                                "กรุณาวางสายสนทนาก่อนเริ่มอัปเดตแอป",
                                "Please end the active call before updating the app",
                            )
                        )
                    } else {
                        startVerifiedApkDownloadAndInstall(info)
                    }
                }
                .setNeutralButton(AppLang.tr("เปิดหน้า GitHub", "Open GitHub")) { _, _ ->
                    openGitHub()
                }
                .setNegativeButton(AppLang.tr("ปิด", "Close"), null)
        } else {
            builder
                .setPositiveButton(AppLang.tr("เปิดหน้า Release", "Open Release Page")) { _, _ ->
                    openGitHub()
                }
                .setNegativeButton(AppLang.tr("ปิด", "Close"), null)
        }

        val dialog = builder.create()
        dialog.show()
        dialog.window?.setBackgroundDrawable(cardDrawable(COL_SURFACE, COL_BORDER, 16))
    }

    private fun startVerifiedApkDownloadAndInstall(info: AppUpdater.ReleaseInfo) {
        val cancelFlag = AtomicBoolean(false)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }
        val statusTv = TextView(this).apply {
            text = AppLang.tr("กำลังเตรียมดาวน์โหลด...", "Preparing download...")
            textSize = 13f
            setTextColor(COL_TEXT)
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        container.addView(statusTv)
        container.addView(progressBar)

        val progressDialog = AlertDialog.Builder(this)
            .setTitle(AppLang.tr("กำลังอัปเดต ${info.tagName}", "Updating to ${info.tagName}"))
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel")) { _, _ ->
                cancelFlag.set(true)
            }
            .create()
        progressDialog.show()
        progressDialog.window?.setBackgroundDrawable(cardDrawable(COL_SURFACE, COL_BORDER, 16))

        val openReleaseUrl: () -> Unit = {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.htmlUrl)))
            } catch (e: Exception) {
                toast(
                    AppLang.tr(
                        "เปิดเบราว์เซอร์ไม่สำเร็จ: ${e.message}",
                        "Unable to open browser: ${e.message}",
                    )
                )
            }
        }

        updateExecutor.execute {
            val result = AppUpdater.downloadAndVerifyRelease(
                context = applicationContext,
                release = info,
                cancelFlag = cancelFlag,
            ) { stage ->
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    when (stage) {
                        is AppUpdater.DownloadStage.DownloadingSha -> {
                            progressBar.isIndeterminate = true
                            statusTv.text = AppLang.tr(
                                "กำลังดาวน์โหลด SHA256SUMS.txt...",
                                "Downloading SHA256SUMS.txt...",
                            )
                        }
                        is AppUpdater.DownloadStage.DownloadingApk -> {
                            val dlMb = stage.downloadedBytes.toDouble() / (1024.0 * 1024.0)
                            if (stage.totalBytes > 0L) {
                                val pct = ((stage.downloadedBytes * 100L) / stage.totalBytes).toInt().coerceIn(0, 100)
                                val totMb = stage.totalBytes.toDouble() / (1024.0 * 1024.0)
                                progressBar.isIndeterminate = false
                                progressBar.progress = pct
                                statusTv.text = AppLang.tr(
                                    "กำลังดาวน์โหลด APK... %d%% (%.1f / %.1f MiB)".format(Locale.US, pct, dlMb, totMb),
                                    "Downloading APK... %d%% (%.1f / %.1f MiB)".format(Locale.US, pct, dlMb, totMb),
                                )
                            } else {
                                progressBar.isIndeterminate = true
                                statusTv.text = AppLang.tr(
                                    "กำลังดาวน์โหลด APK... %.1f MiB".format(Locale.US, dlMb),
                                    "Downloading APK... %.1f MiB".format(Locale.US, dlMb),
                                )
                            }
                        }
                        is AppUpdater.DownloadStage.Verifying -> {
                            progressBar.isIndeterminate = true
                            statusTv.text = AppLang.tr(
                                "กำลังตรวจสอบ SHA-256 และลายเซ็น Release...",
                                "Verifying SHA-256 and Release certificate...",
                            )
                        }
                    }
                }
            }

            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                try {
                    progressDialog.dismiss()
                } catch (_: Exception) {
                }
                when (result) {
                    is AppUpdater.VerifyInstallResult.ReadyToInstall -> {
                        launchVerifiedApkInstaller(result.apkFile)
                    }
                    is AppUpdater.VerifyInstallResult.DebugBuildSignatureMismatch -> {
                        val msg = AppLang.tr(
                            "ดาวน์โหลดและตรวจสอบผ่านครบถ้วนแล้ว!\n• SHA-256: ${result.sha256Hex.take(16)}...\n• ลายเซ็น Release: 4e403797... (ตรงกัน)\n\nอย่างไรก็ตาม เครื่องนี้ติดตั้ง Debug / Custom-signed build อยู่ Android จึงไม่อนุญาตให้อัปเดตทับโดยตรง\n\nขั้นตอนแนะนำ:\n1. สำรองข้อมูล (.p2pecho-backup)\n2. ถอนการติดตั้งแอปเดิม\n3. ดาวน์โหลดและติดตั้ง ${result.remoteTag} จากหน้า GitHub Release",
                            "Download and verification succeeded!\n• SHA-256: ${result.sha256Hex.take(16)}...\n• Release cert: 4e403797... (verified)\n\nHowever, this device currently has a Debug / Custom-signed build installed, so Android blocks in-place upgrade.\n\nRecommended steps:\n1. Export your backup (.p2pecho-backup)\n2. Uninstall the current app\n3. Install ${result.remoteTag} from the GitHub Release page",
                        )
                        val dlg = AlertDialog.Builder(this)
                            .setTitle(AppLang.tr("ไม่สามารถอัปเดตทับ Debug build ได้", "Cannot Upgrade Debug Build In-Place"))
                            .setMessage(msg)
                            .setPositiveButton(AppLang.tr("เปิดหน้า GitHub Release", "Open GitHub Release")) { _, _ ->
                                openReleaseUrl()
                            }
                            .setNegativeButton(AppLang.tr("ปิด", "Close"), null)
                            .create()
                        dlg.show()
                        dlg.window?.setBackgroundDrawable(cardDrawable(COL_SURFACE, COL_BORDER, 16))
                    }
                    is AppUpdater.VerifyInstallResult.Cancelled -> {
                        toast(AppLang.tr("ยกเลิกการอัปเดตแล้ว", "Update cancelled"))
                    }
                    is AppUpdater.VerifyInstallResult.Failed -> {
                        val dlg = AlertDialog.Builder(this)
                            .setTitle(AppLang.tr("อัปเดตไม่สำเร็จ", "Update Failed"))
                            .setMessage(result.reason)
                            .setNeutralButton(AppLang.tr("เปิดหน้า GitHub", "Open GitHub")) { _, _ ->
                                openReleaseUrl()
                            }
                            .setPositiveButton(AppLang.tr("ปิด", "Close"), null)
                            .create()
                        dlg.show()
                        dlg.window?.setBackgroundDrawable(cardDrawable(COL_SURFACE, COL_BORDER, 16))
                    }
                }
            }
        }
    }

    private fun launchVerifiedApkInstaller(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingVerifiedInstallApkPath = apkFile.absolutePath
            val dlg = AlertDialog.Builder(this)
                .setTitle(AppLang.tr("ต้องอนุญาตติดตั้งแอปจากแหล่งนี้", "Allow Unknown App Installs"))
                .setMessage(
                    AppLang.tr(
                        "ไฟล์ APK ผ่านการตรวจสอบ SHA-256 และลายเซ็น Release แล้ว กรุณาเปิดสิทธิ์ \"ติดตั้งแอปที่ไม่รู้จัก\" สำหรับ p2pecho ในหน้าการตั้งค่า แล้วระบบจะดำเนินการติดตั้งต่อทันที",
                        "The APK passed SHA-256 and Release certificate verification. Please enable \"Install unknown apps\" for p2pecho in Settings to continue.",
                    )
                )
                .setPositiveButton(AppLang.tr("เปิดการตั้งค่า", "Open Settings")) { _, _ ->
                    try {
                        val settingsIntent = Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName"),
                        )
                        unknownSourcesLauncher.launch(settingsIntent)
                    } catch (e: Exception) {
                        toast(
                            AppLang.tr(
                                "เปิดหน้าการตั้งค่าไม่สำเร็จ: ${e.message}",
                                "Unable to open Settings: ${e.message}",
                            )
                        )
                    }
                }
                .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel")) { _, _ ->
                    pendingVerifiedInstallApkPath = null
                }
                .create()
            dlg.show()
            dlg.window?.setBackgroundDrawable(cardDrawable(COL_SURFACE, COL_BORDER, 16))
            return
        }
        try {
            startActivity(AppUpdater.buildInstallIntent(this, apkFile))
        } catch (e: Exception) {
            toast(
                AppLang.tr(
                    "เปิดโปรแกรมติดตั้งไม่สำเร็จ: ${e.message}",
                    "Failed to launch installer: ${e.message}",
                )
            )
        }
    }

    private fun pruneAllDisappearingChatsAsync() {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        val contactsSnapshot = cachedContacts.toList()
        if (contactsSnapshot.isEmpty()) return
        worker.execute {
            var totalPruned = 0
            val activePeerFp = activeDirectChatContact?.peerFingerprint
            var activePeerPruned = false
            for (c in contactsSnapshot) {
                val ttl = PrivacyPrefs.getDisappearTtlSeconds(applicationContext, c.peerFingerprint)
                if (ttl > 0L) {
                    val missedPruned = MissedCallStore.pruneForPeer(applicationContext, c.peerFingerprint, ttl)
                    val callLogPruned = CallLogStore.pruneForPeer(applicationContext, c.peerFingerprint, ttl)
                    val res = TalkEngineManager.pruneChatHistory(c.peerFingerprint, ttl)
                    val chatPruned = if (res is NativeTalkBridge.JniResult.Ok) res.data else 0
                    if (missedPruned > 0 || callLogPruned > 0 || chatPruned > 0) {
                        totalPruned += missedPruned + callLogPruned + chatPruned
                        if (activePeerFp != null &&
                            activePeerFp.equals(c.peerFingerprint, ignoreCase = true)
                        ) {
                            activePeerPruned = true
                        }
                    }
                }
            }
            if (totalPruned > 0) {
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    refreshReceivedStorageStatsAsync()
                    refreshMissedCallsBanner()
                    renderContactListFromCache()
                    val currentPeer = activeDirectChatContact
                    if (activePeerPruned && currentPeer != null) {
                        loadDirectChatHistoryAsync(currentPeer)
                    }
                }
            }
        }
    }

    private fun resolveContactForMissedEntry(entry: MissedCallEntry?): ContactSummary? {
        if (entry == null) return null
        if (entry.peerFingerprint.isNotBlank()) {
            cachedContacts.firstOrNull {
                it.peerFingerprint.equals(entry.peerFingerprint, ignoreCase = true)
            }?.let { return it }
        }
        if (entry.callerName.isNotBlank()) {
            cachedContacts.firstOrNull {
                it.effectiveName.equals(entry.callerName, ignoreCase = true) ||
                    it.name.equals(entry.callerName, ignoreCase = true)
            }?.let { return it }
        }
        return null
    }

    private fun refreshMissedCallsBanner() {
        if (!::missedCallsBanner.isInitialized) return
        val unseen = MissedCallStore.listUnseen(applicationContext)
        if (unseen.isEmpty()) {
            latestMissedBannerEntry = null
            missedCallsBanner.visibility = View.GONE
            return
        }
        val latest = unseen.first()
        latestMissedBannerEntry = latest
        val matched = resolveContactForMissedEntry(latest)
        val displayName = matched?.let { resolveContactDisplayName(it) }
            ?: resolveCallerDisplayName(latest.callerName, latest.peerFingerprint)
        val timeStr = SimpleDateFormat("HH:mm", Locale.US).format(Date(latest.ts * 1000L))
        missedCallsBannerTitle.text = AppLang.tr(
            "📵 สายที่ไม่ได้รับ (${unseen.size})",
            "📵 Missed calls (${unseen.size})",
        )
        missedCallsBannerDesc.text = if (unseen.size > 1) {
            AppLang.tr(
                "$displayName · $timeStr (และอีก ${unseen.size - 1} สาย)",
                "$displayName · $timeStr (+${unseen.size - 1} more)",
            )
        } else {
            "$displayName · $timeStr"
        }
        missedCallsBanner.visibility = View.VISIBLE
    }

    // -------------------------------------------------------------------------
    // AA1: Private Profiles ("Virtual Crypto SIM") UI & Lifecycle
    // -------------------------------------------------------------------------
    private fun updateProfileSwitchPillUi() {
        if (!::profileSwitchPill.isInitialized) return
        val active = ProfileStore.getActiveProfile(applicationContext)
        val label = ProfileStore.displayLabel(active)
        val isLocked = ProfileStore.isIdentityPassphraseProtected(
            ProfileStore.getStateDir(applicationContext, active.id)
        )
        val lockBadge = if (isLocked) " 🔐" else ""
        profileSwitchPill.text = AppLang.tr(
            "${active.icon} $label$lockBadge · สลับ ▾",
            "${active.icon} $label$lockBadge · Switch ▾",
        )
        updateDualStandbyUi()
        updateSettingsProfileScopeLabels()
    }

    private fun updateDualStandbyUi() {
        val profiles = ProfileStore.listProfiles(applicationContext)
        val sProfileId = TalkEngineManager.standbyProfileId
        val standbyMeta = if (!sProfileId.isNullOrBlank()) {
            profiles.firstOrNull { it.id == sProfileId }
        } else {
            null
        }
        if (::standbyWatchPill.isInitialized) {
            if (standbyMeta != null) {
                val standbyLabel = ProfileStore.displayLabel(standbyMeta)
                standbyWatchPill.text = AppLang.tr("📡 เฝ้า: $standbyLabel", "📡 Watch: $standbyLabel")
                standbyWatchPill.setTextColor(COL_EMERALD)
                standbyWatchPill.background = pillDrawable(COL_EMERALD_BG, COL_EMERALD)
            } else {
                standbyWatchPill.text = AppLang.tr("📡 เฝ้า: ปิด", "📡 Watch: OFF")
                standbyWatchPill.setTextColor(COL_SUBTEXT)
                standbyWatchPill.background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            }
        }
        if (::dualStandbySwitch.isInitialized && ::dualStandbySwitchDesc.isInitialized) {
            isUpdatingDualStandbySwitch = true
            dualStandbySwitch.isChecked = (standbyMeta != null)
            isUpdatingDualStandbySwitch = false
            if (standbyMeta != null) {
                val standbyLabel = ProfileStore.displayLabel(standbyMeta)
                dualStandbySwitchDesc.setTextColor(COL_EMERALD)
                dualStandbySwitchDesc.text = AppLang.tr(
                    "กำลังเฝ้า: ${standbyMeta.icon} $standbyLabel (แยกอิสระจากซิมหลัก)",
                    "Watching: ${standbyMeta.icon} $standbyLabel (independent from active SIM)",
                )
            } else if (profiles.size > 1) {
                dualStandbySwitchDesc.setTextColor(COL_SUBTEXT)
                dualStandbySwitchDesc.text = AppLang.tr(
                    "ปิดอยู่ · เปิดสวิตช์เพื่อรับสาย/แชทจากโปรไฟล์รองพร้อมกัน",
                    "OFF · Turn on to stay reachable on a 2nd profile",
                )
            } else {
                dualStandbySwitchDesc.setTextColor(COL_SUBTEXT)
                dualStandbySwitchDesc.text = AppLang.tr(
                    "ต้องสร้างโปรไฟล์ที่ 2 ก่อนใช้งาน",
                    "Create a 2nd profile first to enable",
                )
            }
        }
    }

    private fun stopStandbyWatchAsync() {
        worker.execute {
            TalkEngineManager.stopStandbyWatch(applicationContext)
            runOnUiThread {
                updateProfileSwitchPillUi()
                refreshStandbyIncomingBanner()
                toast(AppLang.tr("ปิดการเฝ้ารอสายสำรองแล้ว", "Standby watch stopped"))
            }
        }
    }

    private fun handleEnableStandbyWatchRequest() {
        if (TalkEngineManager.inCall) {
            toast(
                AppLang.tr(
                    "ไม่สามารถเปลี่ยนการเฝ้ารอสายขณะกำลังโทรได้",
                    "Cannot change standby watch during a call",
                )
            )
            return
        }
        val activeId = ProfileStore.getActiveProfileId(applicationContext)
        val others = ProfileStore.listProfiles(applicationContext).filter { it.id != activeId }
        if (others.isEmpty()) {
            toast(
                AppLang.tr(
                    "สร้างโปรไฟล์ที่ 2 ก่อนเปิดโหมดเฝ้ารอสาย (Dual-Standby)",
                    "Create a 2nd profile first to enable Dual-Standby",
                )
            )
            showProfileManagerDialog()
            return
        }
        if (others.size == 1) {
            confirmEnableStandbyWatch(others[0])
            return
        }
        val labels = others.map { "${it.icon} ${ProfileStore.displayLabel(it)}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("เลือกโปรไฟล์ที่จะเฝ้ารอสาย", "Choose Profile to Watch"))
            .setItems(labels) { _, which ->
                if (which in others.indices) {
                    confirmEnableStandbyWatch(others[which])
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun refreshStandbyIncomingBanner() {
        if (!::standbyIncomingBanner.isInitialized) return
        val caller = TalkEngineManager.standbyPendingIncomingCaller
        val sProfileId = TalkEngineManager.standbyProfileId
        if (!caller.isNullOrBlank() && !sProfileId.isNullOrBlank()) {
            val standbyLabel = ProfileStore.listProfiles(applicationContext)
                .firstOrNull { it.id == sProfileId }
                ?.let { ProfileStore.displayLabel(it) }
                ?: sProfileId
            standbyIncomingBannerText.text = AppLang.tr(
                "📡 [$standbyLabel] สายเรียกเข้า: $caller",
                "📡 [$standbyLabel] Incoming: $caller",
            )
            standbyIncomingBanner.visibility = View.VISIBLE
        } else {
            standbyIncomingBanner.visibility = View.GONE
        }
    }

    private fun performSwitchAndAcceptStandbyCall() {
        stopAndReleaseAudioPlayer()
        cancelVoiceNoteRecording(silent = true)
        CallForegroundService.dismissStandbyIncomingCallAlert(applicationContext)
        if (!hasMicPermission()) {
            requestRequiredPermissions()
            toast(
                AppLang.tr(
                    "กรุณาอนุญาตไมโครโฟนก่อนรับสาย",
                    "Please allow microphone permission before answering",
                )
            )
            return
        }
        if (TalkEngineManager.inCall) {
            toast(
                AppLang.tr(
                    "กำลังสนทนาอยู่ ไม่สามารถสลับไปรับสายสำรองได้",
                    "Cannot answer standby call during an active call",
                )
            )
            return
        }
        val caller = TalkEngineManager.standbyPendingIncomingCaller ?: AppLang.tr("คู่สาย", "Peer")
        val acceptedFp = TalkEngineManager.standbyPendingIncomingFingerprint.orEmpty()
        worker.execute {
            when (val res = TalkEngineManager.acceptStandbyIncomingCall(applicationContext)) {
                is TalkEngineManager.ProfileInitResult.Unlocked -> {
                    runOnUiThread {
                        cachedContacts = emptyList()
                        directChatRecords.clear()
                        imagePreviewCache.evictAll()
                        closeDirectChatOverlay()
                        hangupRequested = false
                        activeCallPeerFingerprint = acceptedFp.ifBlank { null }
                        currentEpoch = 0
                        currentRoute = "DIRECT"
                        currentRttMs = null
                        unreadChatCount = 0
                        currentIdentity = res.summary
                        bindIdentityUi(res.summary)
                        updateProfileSwitchPillUi()
                        refreshStandbyIncomingBanner()
                        updateListenBadgeUi()
                        updateNetworkAndDebugUi()
                        refreshContactsAsync()
                        refreshMissedCallsBanner()
                        refreshReceivedStorageStatsAsync()
                        refreshCustomRelayLabelAsync()
                        showActiveCallOverlay(caller, isDialing = false)
                        startCallTimerIfNeeded()
                        updateCallStatusBadge()
                        syncCallControlsUi()
                        syncDirectChatCallStateUi()
                    }
                }
                is TalkEngineManager.ProfileInitResult.Error -> runOnUiThread {
                    refreshStandbyIncomingBanner()
                    toast(
                        AppLang.tr(
                            "สลับไปรับสายไม่สำเร็จ: ${res.message}",
                            "Failed to switch and answer: ${res.message}",
                        )
                    )
                }
                is TalkEngineManager.ProfileInitResult.PassphraseRequired -> runOnUiThread {
                    refreshStandbyIncomingBanner()
                }
            }
        }
    }

    private fun showProfileManagerDialog() {
        val profiles = ProfileStore.listProfiles(applicationContext)
        val activeId = ProfileStore.getActiveProfileId(applicationContext)

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }

        val hint = TextView(this).apply {
            val baseHint = AppLang.tr(
                "แต่ละโปรไฟล์มีคีย์ตัวตน รายชื่อเพื่อน แชท และไฟล์แยกขาดจากกัน (สูงสุด ${ProfileStore.MAX_PROFILES} โปรไฟล์)",
                "Each profile has isolated identity keys, contacts, chats, and files (up to ${ProfileStore.MAX_PROFILES} profiles).",
            )
            text = if (profiles.size > 1) {
                baseHint + "\n" + AppLang.tr(
                    "เปิดเฝ้ารอสายพร้อมกันได้สูงสุด 1 โปรไฟล์สำรอง (Dual-Standby)",
                    "You can watch up to 1 extra profile in Dual-Standby at a time.",
                )
            } else {
                baseHint
            }
            textSize = 12f
            setTextColor(COL_MUTED)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        container.addView(hint)

        var dialogRef: AlertDialog? = null
        for (meta in profiles) {
            val isActive = meta.id == activeId
            val isProtected = ProfileStore.isIdentityPassphraseProtected(
                ProfileStore.getStateDir(applicationContext, meta.id)
            )
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardDrawable(
                    if (isActive) COL_SURFACE_ALT else COL_SURFACE,
                    if (isActive) COL_ACCENT else COL_BORDER,
                    12,
                )
                setPadding(dp(12), dp(10), dp(8), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    if (isActive) {
                        dialogRef?.dismiss()
                        return@setOnClickListener
                    }
                    if (TalkEngineManager.inCall) {
                        toast(
                            AppLang.tr(
                                "ไม่สามารถสลับโปรไฟล์ขณะกำลังโทรได้",
                                "Cannot switch profile during an active call",
                            )
                        )
                        return@setOnClickListener
                    }
                    dialogRef?.dismiss()
                    if (isProtected && meta.id != TalkEngineManager.standbyProfileId) {
                        showUnlockProfileDialog(meta.id, isColdStart = false)
                    } else {
                        performProfileSwitch(meta.id, null)
                    }
                }
            }

            val nameCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val lockTxt = if (isProtected) " 🔐" else ""
            val titleTv = TextView(this).apply {
                text = "${meta.icon} ${ProfileStore.displayLabel(meta)}$lockTxt"
                textSize = 14f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(COL_TEXT)
            }
            nameCol.addView(titleTv)
            if (isActive) {
                val activeTv = TextView(this).apply {
                    text = AppLang.tr("🟢 ใช้งานอยู่", "🟢 Active")
                    textSize = 11f
                    setTextColor(COL_ACCENT)
                }
                nameCol.addView(activeTv)
            }
            row.addView(nameCol)

            if (!isActive) {
                val isStandby = meta.id == TalkEngineManager.standbyProfileId
                val standbyBtn = TextView(this).apply {
                    text = if (isStandby) {
                        AppLang.tr("📡 กำลังเฝ้า (ปิด)", "📡 Watching (Off)")
                    } else {
                        AppLang.tr("📡 เฝ้ารอสาย", "📡 Standby")
                    }
                    textSize = 11f
                    setTypeface(Typeface.DEFAULT_BOLD)
                    setTextColor(if (isStandby) COL_EMERALD else COL_ACCENT)
                    background = pillDrawable(
                        if (isStandby) COL_EMERALD_BG else COL_SURFACE_ALT,
                        if (isStandby) COL_EMERALD else COL_BORDER,
                    )
                    maxLines = 1
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(4) }
                    setOnClickListener {
                        dialogRef?.dismiss()
                        if (isStandby) {
                            worker.execute {
                                TalkEngineManager.stopStandbyWatch(applicationContext)
                                runOnUiThread {
                                    updateProfileSwitchPillUi()
                                    refreshStandbyIncomingBanner()
                                    toast(AppLang.tr("ปิดการเฝ้ารอสายสำรองแล้ว", "Standby watch stopped"))
                                }
                            }
                        } else {
                            confirmEnableStandbyWatch(meta)
                        }
                    }
                }
                row.addView(standbyBtn)
            }

            val editBtn = TextView(this).apply {
                text = "✏️"
                textSize = 15f
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setOnClickListener {
                    dialogRef?.dismiss()
                    showRenameProfileDialog(meta)
                }
            }
            row.addView(editBtn)

            if (meta.id != ProfileStore.DEFAULT_PROFILE_ID) {
                val delBtn = TextView(this).apply {
                    text = "🗑️"
                    textSize = 15f
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    setOnClickListener {
                        dialogRef?.dismiss()
                        confirmDeleteProfile(meta)
                    }
                }
                row.addView(delBtn)
            }

            container.addView(row)
        }

        if (profiles.size < ProfileStore.MAX_PROFILES) {
            val createBtn = Button(this).apply {
                text = AppLang.tr(
                    "+ สร้างโปรไฟล์ใหม่ (Virtual SIM)",
                    "+ New Private Profile",
                )
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = pillDrawable(COL_ACCENT, COL_ACCENT)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(4) }
                setOnClickListener {
                    dialogRef?.dismiss()
                    showCreateProfileDialog()
                }
            }
            container.addView(createBtn)
        }

        scroll.addView(container)
        val dialog = AlertDialog.Builder(this)
            .setTitle(AppLang.tr("จัดการโปรไฟล์ส่วนตัว", "Private Profiles"))
            .setView(scroll)
            .setNegativeButton(AppLang.tr("ปิด", "Close"), null)
            .create()
        dialogRef = dialog
        dialog.show()
    }

    private fun showCreateProfileDialog() {
        if (TalkEngineManager.inCall) {
            toast(
                AppLang.tr(
                    "ไม่สามารถสร้างโปรไฟล์ขณะกำลังโทรได้",
                    "Cannot create profile during an active call",
                )
            )
            return
        }
        val icons = listOf("🪪", "💼", "🏠", "🛡️", "🕶️", "✈️")
        var selectedIcon = icons[1]

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(4))
        }

        val labelInput = EditText(this).apply {
            hint = AppLang.tr("ชื่อโปรไฟล์ (เช่น งาน, ครอบครัว)", "Profile label (e.g. Work, Family)")
            isSingleLine = true
        }
        val displayNameInput = EditText(this).apply {
            hint = AppLang.tr("ชื่อที่เพื่อนเห็น (เว้นว่างได้)", "Display name for peers (optional)")
            isSingleLine = true
        }

        val iconLabel = TextView(this).apply {
            text = AppLang.tr("เลือกไอคอน:", "Icon:")
            textSize = 12f
            setTextColor(COL_MUTED)
            setPadding(0, dp(8), 0, dp(4))
        }
        val iconRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iconButtons = mutableListOf<TextView>()
        for (ic in icons) {
            val tv = TextView(this).apply {
                text = ic
                textSize = 20f
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = pillDrawable(
                    if (ic == selectedIcon) COL_SURFACE_ALT else Color.TRANSPARENT,
                    if (ic == selectedIcon) COL_ACCENT else Color.TRANSPARENT,
                )
                setOnClickListener {
                    selectedIcon = ic
                    for ((idx, b) in iconButtons.withIndex()) {
                        val active = icons[idx] == selectedIcon
                        b.background = pillDrawable(
                            if (active) COL_SURFACE_ALT else Color.TRANSPARENT,
                            if (active) COL_ACCENT else Color.TRANSPARENT,
                        )
                    }
                }
            }
            iconButtons.add(tv)
            iconRow.addView(tv)
        }

        val pwCheckbox = CheckBox(this).apply {
            text = AppLang.tr(
                "🔐 ล็อกโปรไฟล์นี้ด้วยรหัสผ่านแยก (ไม่บังคับ)",
                "🔐 Lock this profile with its own passphrase (optional)",
            )
            textSize = 13f
            setPadding(0, dp(8), 0, dp(4))
        }
        val pwInput = EditText(this).apply {
            hint = AppLang.tr("รหัสผ่าน (อย่างน้อย 6 ตัวอักษร)", "Passphrase (min 6 chars)")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            visibility = View.GONE
        }
        val pwConfirmInput = EditText(this).apply {
            hint = AppLang.tr("ยืนยันรหัสผ่าน", "Confirm passphrase")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            visibility = View.GONE
        }
        pwCheckbox.setOnCheckedChangeListener { _, checked ->
            val v = if (checked) View.VISIBLE else View.GONE
            pwInput.visibility = v
            pwConfirmInput.visibility = v
        }

        root.addView(labelInput)
        root.addView(displayNameInput)
        root.addView(iconLabel)
        root.addView(iconRow)
        root.addView(pwCheckbox)
        root.addView(pwInput)
        root.addView(pwConfirmInput)

        val dialog = AlertDialog.Builder(this)
            .setTitle(AppLang.tr("สร้างโปรไฟล์ใหม่", "New Private Profile"))
            .setView(root)
            .setPositiveButton(AppLang.tr("สร้าง", "Create"), null)
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val label = labelInput.text.toString().trim()
                if (label.isEmpty()) {
                    toast(AppLang.tr("กรุณากรอกชื่อโปรไฟล์", "Please enter a profile label"))
                    return@setOnClickListener
                }
                val displayName = displayNameInput.text.toString().trim().ifBlank { label }
                val pw: String? = if (pwCheckbox.isChecked) {
                    val p1 = pwInput.text.toString()
                    val p2 = pwConfirmInput.text.toString()
                    if (p1.length < 6) {
                        toast(AppLang.tr("รหัสผ่านต้องมีอย่างน้อย 6 ตัวอักษร", "Passphrase must be at least 6 characters"))
                        return@setOnClickListener
                    }
                    if (p1 != p2) {
                        toast(AppLang.tr("รหัสผ่านทั้งสองช่องไม่ตรงกัน", "Passphrases do not match"))
                        return@setOnClickListener
                    }
                    p1
                } else {
                    null
                }
                dialog.dismiss()
                listenStatusBadge.text = AppLang.tr("กำลังสร้างโปรไฟล์...", "Creating...")
                worker.execute {
                    when (
                        val res = TalkEngineManager.createAndSwitchProfile(
                            applicationContext,
                            label,
                            selectedIcon,
                            displayName,
                            pw,
                        )
                    ) {
                        is TalkEngineManager.ProfileInitResult.Unlocked -> onProfileActivated(res.summary)
                        is TalkEngineManager.ProfileInitResult.Error -> runOnUiThread {
                            updateListenBadgeUi()
                            updateProfileSwitchPillUi()
                            toast(AppLang.tr("สร้างโปรไฟล์ไม่สำเร็จ: ${res.message}", "Failed to create profile: ${res.message}"))
                        }
                        is TalkEngineManager.ProfileInitResult.PassphraseRequired -> runOnUiThread {
                            updateListenBadgeUi()
                            updateProfileSwitchPillUi()
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showRenameProfileDialog(meta: ProfileMeta) {
        val icons = listOf("🪪", "💼", "🏠", "🛡️", "🕶️", "✈️")
        var selectedIcon = if (meta.icon in icons) meta.icon else icons[0]
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(4))
        }
        val labelInput = EditText(this).apply {
            setText(meta.label)
            hint = AppLang.tr("ชื่อโปรไฟล์", "Profile label")
            isSingleLine = true
        }
        val iconRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val iconButtons = mutableListOf<TextView>()
        for (ic in icons) {
            val tv = TextView(this).apply {
                text = ic
                textSize = 20f
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = pillDrawable(
                    if (ic == selectedIcon) COL_SURFACE_ALT else Color.TRANSPARENT,
                    if (ic == selectedIcon) COL_ACCENT else Color.TRANSPARENT,
                )
                setOnClickListener {
                    selectedIcon = ic
                    for ((idx, b) in iconButtons.withIndex()) {
                        val active = icons[idx] == selectedIcon
                        b.background = pillDrawable(
                            if (active) COL_SURFACE_ALT else Color.TRANSPARENT,
                            if (active) COL_ACCENT else Color.TRANSPARENT,
                        )
                    }
                }
            }
            iconButtons.add(tv)
            iconRow.addView(tv)
        }
        root.addView(labelInput)
        root.addView(iconRow)

        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("แก้ไขโปรไฟล์", "Edit Profile"))
            .setView(root)
            .setPositiveButton(AppLang.tr("บันทึก", "Save")) { _, _ ->
                ProfileStore.renameProfileMeta(
                    applicationContext,
                    meta.id,
                    labelInput.text.toString(),
                    selectedIcon,
                )
                updateProfileSwitchPillUi()
                CallForegroundService.refreshStandbyNotification(applicationContext)
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun confirmDeleteProfile(meta: ProfileMeta) {
        if (meta.id == ProfileStore.DEFAULT_PROFILE_ID) return
        val label = ProfileStore.displayLabel(meta)
        AlertDialog.Builder(this)
            .setTitle(AppLang.tr("ลบโปรไฟล์ \"$label\"?", "Delete profile \"$label\"?"))
            .setMessage(
                AppLang.tr(
                    "คีย์ตัวตน รายชื่อเพื่อน ประวัติแชท และไฟล์ทั้งหมดในโปรไฟล์นี้จะถูกลบถาวร ไม่สามารถกู้คืนได้",
                    "Identity keys, contacts, chat history, and files in this profile will be permanently deleted.",
                )
            )
            .setPositiveButton(AppLang.tr("ลบถาวร", "Delete")) { _, _ ->
                val wasActive = ProfileStore.getActiveProfileId(applicationContext) == meta.id
                if (wasActive) {
                    if (TalkEngineManager.inCall) {
                        toast(
                            AppLang.tr(
                                "ไม่สามารถลบโปรไฟล์ที่กำลังใช้งานระหว่างโทรได้",
                                "Cannot delete active profile during a call",
                            )
                        )
                        return@setPositiveButton
                    }
                    worker.execute {
                        val sw = TalkEngineManager.switchProfile(
                            applicationContext,
                            ProfileStore.DEFAULT_PROFILE_ID,
                            null,
                        )
                        if (sw is TalkEngineManager.ProfileInitResult.Unlocked) {
                            SoundPrefs.cleanupProfileSounds(applicationContext, meta.id)
ProfileStore.deleteProfileData(applicationContext, meta.id)
                            onProfileActivated(sw.summary)
                        } else {
                            runOnUiThread {
                                toast(
                                    AppLang.tr(
                                        "สลับกลับซิมหลักไม่สำเร็จ",
                                        "Failed to switch back to Default profile",
                                    )
                                )
                            }
                        }
                    }
                } else {
                    worker.execute {
                        TalkEngineManager.stopStandbyIfMatching(applicationContext, meta.id)
                        SoundPrefs.cleanupProfileSounds(applicationContext, meta.id)
ProfileStore.deleteProfileData(applicationContext, meta.id)
                        runOnUiThread {
                            updateProfileSwitchPillUi()
                            refreshStandbyIncomingBanner()
                            toast(AppLang.tr("ลบโปรไฟล์แล้ว", "Profile deleted"))
                        }
                    }
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun confirmEnableStandbyWatch(meta: ProfileMeta) {
        val label = ProfileStore.displayLabel(meta)
        AlertDialog.Builder(this)
            .setTitle(
                AppLang.tr(
                    "เปิดเฝ้ารอสายพร้อมกัน (Dual-Standby)?",
                    "Enable Dual-Standby Watch?",
                )
            )
            .setMessage(
                AppLang.tr(
                    "โปรไฟล์ \"$label\" จะเปิดรับสายควบคู่กับโปรไฟล์ปัจจุบัน โดยโปรดทราบ:\n\n" +
                        "1. ทั้งสองโปรไฟล์จะใช้ IP และเครือข่ายเดียวกันขณะเปิดโหมดนี้ (ผู้ให้บริการ/Relay อาจเชื่อมโยงช่วงเวลาออนไลน์ของทั้งสองโปรไฟล์ได้)\n" +
                        "2. การเปิดฟัง QUIC 2 ตัวพร้อมกันใช้แบตเตอรี่เพิ่มขึ้นเล็กน้อย\n" +
                        "3. โหมดนี้ทำงานเฉพาะรอบปัจจุบันเท่านั้น (Session-only) และจะปิดอัตโนมัติหลังรีสตาร์ตเครื่อง",
                    "Profile \"$label\" will stay reachable alongside your active profile. Please note:\n\n" +
                        "1. Both profiles share the same IP and network while enabled (observers/relays may correlate their online timing).\n" +
                        "2. Running two QUIC listeners uses slightly more battery.\n" +
                        "3. Session-only: Dual-Standby turns off automatically after reboot.",
                )
            )
            .setPositiveButton(AppLang.tr("เปิดเฝ้ารอสาย", "Enable Watch")) { _, _ ->
                val stateDir = ProfileStore.getStateDir(applicationContext, meta.id)
                val idFile = File(stateDir, "identity.enc")
                if (!idFile.isFile) {
                    toast(
                        AppLang.tr(
                            "โปรไฟล์นี้ยังไม่ได้สร้างคีย์ กรุณาสลับเข้าไปใช้งาน 1 ครั้งก่อน",
                            "Profile not initialized yet — switch to it once first",
                        )
                    )
                    return@setPositiveButton
                }
                if (ProfileStore.isIdentityPassphraseProtected(stateDir)) {
                    showUnlockStandbyProfileDialog(meta)
                } else {
                    worker.execute {
                        when (val res = TalkEngineManager.startStandbyWatch(applicationContext, meta.id, null)) {
                            is TalkEngineManager.ProfileInitResult.Unlocked -> runOnUiThread {
                                updateProfileSwitchPillUi()
                                toast(
                                    AppLang.tr(
                                        "เปิดเฝ้ารอสาย \"$label\" แล้ว",
                                        "Standby watch enabled for \"$label\"",
                                    )
                                )
                            }
                            is TalkEngineManager.ProfileInitResult.PassphraseRequired -> runOnUiThread {
                                showUnlockStandbyProfileDialog(meta)
                            }
                            is TalkEngineManager.ProfileInitResult.Error -> runOnUiThread {
                                toast(
                                    AppLang.tr(
                                        "เปิดเฝ้ารอสายไม่สำเร็จ: ${res.message}",
                                        "Failed to start standby watch: ${res.message}",
                                    )
                                )
                            }
                        }
                    }
                }
            }
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .show()
    }

    private fun showUnlockStandbyProfileDialog(meta: ProfileMeta) {
        val label = ProfileStore.displayLabel(meta)
        val pwInput = EditText(this).apply {
            hint = AppLang.tr("รหัสผ่านโปรไฟล์", "Profile passphrase")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(4))
            addView(pwInput)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(AppLang.tr("🔐 ปลดล็อกเพื่อเฝ้ารอสาย · $label", "🔐 Unlock for Standby · $label"))
            .setMessage(
                AppLang.tr(
                    "กรุณากรอกรหัสผ่านของโปรไฟล์ \"$label\" (ไม่บันทึกรหัสผ่านลงเครื่อง)",
                    "Enter passphrase for \"$label\" (never saved to disk).",
                )
            )
            .setView(wrap)
            .setPositiveButton(AppLang.tr("เปิดเฝ้ารอสาย", "Enable Watch"), null)
            .setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pw = pwInput.text.toString()
                if (pw.isEmpty()) {
                    toast(AppLang.tr("กรุณากรอกรหัสผ่าน", "Please enter passphrase"))
                    return@setOnClickListener
                }
                dialog.dismiss()
                worker.execute {
                    when (val res = TalkEngineManager.startStandbyWatch(applicationContext, meta.id, pw)) {
                        is TalkEngineManager.ProfileInitResult.Unlocked -> runOnUiThread {
                            updateProfileSwitchPillUi()
                            toast(
                                AppLang.tr(
                                    "เปิดเฝ้ารอสาย \"$label\" แล้ว",
                                    "Standby watch enabled for \"$label\"",
                                )
                            )
                        }
                        is TalkEngineManager.ProfileInitResult.PassphraseRequired -> runOnUiThread {
                            toast(AppLang.tr("รหัสผ่านไม่ถูกต้อง", "Incorrect passphrase"))
                            showUnlockStandbyProfileDialog(meta)
                        }
                        is TalkEngineManager.ProfileInitResult.Error -> runOnUiThread {
                            toast(
                                AppLang.tr(
                                    "เปิดเฝ้ารอสายไม่สำเร็จ: ${res.message}",
                                    "Failed to start standby watch: ${res.message}",
                                )
                            )
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showUnlockProfileDialog(profileId: String, isColdStart: Boolean) {
        val meta = ProfileStore.listProfiles(applicationContext).firstOrNull { it.id == profileId }
        val label = if (meta != null) ProfileStore.displayLabel(meta) else profileId
        val pwInput = EditText(this).apply {
            hint = AppLang.tr("รหัสผ่านโปรไฟล์", "Profile passphrase")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(4))
            addView(pwInput)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(AppLang.tr("🔐 ปลดล็อกโปรไฟล์ · $label", "🔐 Unlock Profile · $label"))
            .setMessage(
                AppLang.tr(
                    "กรุณากรอกรหัสผ่านเพื่อเข้าถึงโปรไฟล์นี้",
                    "Enter the passphrase to unlock this profile.",
                )
            )
            .setView(wrap)
            .setCancelable(!isColdStart)
            .setPositiveButton(AppLang.tr("🔓 ปลดล็อก", "🔓 Unlock"), null)

        if (profileId != ProfileStore.DEFAULT_PROFILE_ID) {
            builder.setNeutralButton(AppLang.tr("🪪 กลับซิมหลัก", "🪪 Switch to Default")) { _, _ ->
                performProfileSwitch(ProfileStore.DEFAULT_PROFILE_ID, null)
            }
        }
        if (!isColdStart) {
            builder.setNegativeButton(AppLang.tr("ยกเลิก", "Cancel"), null)
        }

        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pw = pwInput.text.toString()
                if (pw.isEmpty()) {
                    toast(AppLang.tr("กรุณากรอกรหัสผ่าน", "Please enter passphrase"))
                    return@setOnClickListener
                }
                dialog.dismiss()
                if (isColdStart) {
                    worker.execute {
                        when (val res = TalkEngineManager.ensureProfileInitialized(applicationContext, profileId, pw)) {
                            is TalkEngineManager.ProfileInitResult.Unlocked -> onProfileActivated(res.summary)
                            is TalkEngineManager.ProfileInitResult.PassphraseRequired -> runOnUiThread {
                                toast(AppLang.tr("รหัสผ่านไม่ถูกต้อง", "Incorrect passphrase"))
                                showUnlockProfileDialog(profileId, isColdStart = true)
                            }
                            is TalkEngineManager.ProfileInitResult.Error -> runOnUiThread {
                                toast(AppLang.tr("ปลดล็อกไม่สำเร็จ: ${res.message}", "Unlock failed: ${res.message}"))
                                showUnlockProfileDialog(profileId, isColdStart = true)
                            }
                        }
                    }
                } else {
                    performProfileSwitch(profileId, pw)
                }
            }
        }
        dialog.show()
    }

    private fun performProfileSwitch(targetProfileId: String, passphrase: String?) {
        listenStatusBadge.text = AppLang.tr("กำลังสลับโปรไฟล์...", "Switching...")
        worker.execute {
            when (val res = TalkEngineManager.switchProfile(applicationContext, targetProfileId, passphrase)) {
                is TalkEngineManager.ProfileInitResult.Unlocked -> onProfileActivated(res.summary)
                is TalkEngineManager.ProfileInitResult.PassphraseRequired -> runOnUiThread {
                    updateListenBadgeUi()
                    updateProfileSwitchPillUi()
                    toast(AppLang.tr("รหัสผ่านไม่ถูกต้อง", "Incorrect passphrase"))
                    showUnlockProfileDialog(targetProfileId, isColdStart = false)
                }
                is TalkEngineManager.ProfileInitResult.Error -> runOnUiThread {
                    updateListenBadgeUi()
                    updateProfileSwitchPillUi()
                    toast(AppLang.tr("สลับโปรไฟล์ไม่สำเร็จ: ${res.message}", "Switch failed: ${res.message}"))
                }
            }
        }
    }

    private fun onProfileActivated(id: IdentitySummary) {
        val handle = TalkEngineManager.engineHandle
        if (handle != 0L && !TalkEngineManager.isListening) {
            val listenRes = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeStartListen(handle)
            )
            if (listenRes is NativeTalkBridge.JniResult.Ok) {
                TalkEngineManager.isListening = true
                CallForegroundService.startStandby(applicationContext)
            }
        }
        runOnUiThread {
            cachedContacts = emptyList()
            directChatRecords.clear()
            imagePreviewCache.evictAll()
            closeDirectChatOverlay()
            currentIdentity = id
            bindIdentityUi(id)
            updateProfileSwitchPillUi()
            updateListenBadgeUi()
            updateNetworkAndDebugUi()
            refreshContactsAsync()
            refreshMissedCallsBanner()
            refreshReceivedStorageStatsAsync()
            refreshCustomRelayLabelAsync()
            CallForegroundService.refreshStandbyNotification(applicationContext)
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
