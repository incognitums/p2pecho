package com.incognitums.p2pecho

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Dedicated lock-screen Activity for incoming and active PQ-Hybrid voice calls.
 * Keeps `MainActivity` from unconditionally occluding the Keyguard (`mKeyguardOccluded=true`),
 * allowing system BiometricPrompt, pickers, and unlocked actions to work cleanly.
 */
class IncomingCallActivity : AppCompatActivity() {

    private companion object {
        val COL_BG = Color.parseColor("#0B1220")
        val COL_CARD = Color.parseColor("#131C2E")
        val COL_EMERALD = Color.parseColor("#10B981")
        val COL_EMERALD_BG = Color.parseColor("#064E3B")
        val COL_DANGER = Color.parseColor("#EF4444")
        val COL_ACCENT = Color.parseColor("#38BDF8")
        val COL_TEXT = Color.parseColor("#E2E8F0")
        val COL_SUBTEXT = Color.parseColor("#94A3B8")
        val COL_BORDER = Color.parseColor("#24324A")
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var ringingPane: LinearLayout
    private lateinit var activePane: LinearLayout
    private lateinit var ringingAvatarTv: TextView
    private lateinit var ringingCallerTv: TextView
    private lateinit var ringingFpTv: TextView
    private lateinit var declineBtn: Button
    private lateinit var answerBtn: Button

    private lateinit var activeAvatarTv: TextView
    private lateinit var activeCallerTv: TextView
    private lateinit var activeTimerTv: TextView
    private lateinit var activeSubTv: TextView
    private lateinit var muteBtn: Button
    private lateinit var speakerBtn: Button
    private lateinit var hangupBtn: Button
    private lateinit var unlockChatBtn: Button

    private var currentCaller: String = ""
    private var currentFp: String = ""
    private var currentRoute: String = "DIRECT"
    private var currentCodec: String = ""
    private var currentEpoch: Int = 0
    private var isAccepting: Boolean = false
    private var isMuted: Boolean = false
    private var callStartElapsedMs: Long = 0L
    private var timerRunning: Boolean = false

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (!timerRunning) return
            val secs = ((System.currentTimeMillis() - callStartElapsedMs) / 1000L).coerceAtLeast(0L)
            val m = secs / 60L
            val s = secs % 60L
            activeTimerTv.text = String.format(Locale.US, "%02d:%02d", m, s)
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val callEventListener: (JSONObject) -> Unit = { ev ->
        handleCallEvent(ev)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLang.init(applicationContext)
        PrivacyPrefs.applyScreenSecurity(this)
        applyLockScreenWakeup()

        buildUi()
        TalkEngineManager.attachLockScreenCallListener(callEventListener)

        val resolved = resolveIntentData(intent)
        if (!resolved && !TalkEngineManager.inCall && TalkEngineManager.pendingIncomingCaller.isNullOrBlank()) {
            finishSafely()
            return
        }

        if (TalkEngineManager.inCall) {
            currentCaller = TalkEngineManager.activePeerName
                ?: currentCaller.ifBlank { AppLang.tr("คู่สาย", "Peer") }
            currentRoute = TalkEngineManager.activeCallRoute.ifBlank { currentRoute }
            currentCodec = TalkEngineManager.activeCallCodec.ifBlank { currentCodec }
            showActivePane()
            startTimerIfNeeded()
        } else {
            showRingingPane()
            if (intent?.getBooleanExtra(MainActivity.EXTRA_AUTO_ACCEPT, false) == true ||
                intent?.action == MainActivity.ACTION_ACCEPT_INCOMING
            ) {
                acceptCall()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        TalkEngineManager.attachLockScreenCallListener(callEventListener)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyLockScreenWakeup()
        resolveIntentData(intent)
        if (TalkEngineManager.inCall) {
            showActivePane()
            startTimerIfNeeded()
        } else {
            showRingingPane()
            if (intent.getBooleanExtra(MainActivity.EXTRA_AUTO_ACCEPT, false) ||
                intent.action == MainActivity.ACTION_ACCEPT_INCOMING
            ) {
                acceptCall()
            }
        }
    }

    override fun onDestroy() {
        stopTimer()
        TalkEngineManager.detachLockScreenCallListener(callEventListener)
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun applyLockScreenWakeup() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
    }

    private fun resolveIntentData(src: Intent?): Boolean {
        val caller = src?.getStringExtra(MainActivity.EXTRA_INCOMING_CALLER).orEmpty()
            .ifBlank { TalkEngineManager.pendingIncomingCaller.orEmpty() }
            .ifBlank { TalkEngineManager.activePeerName.orEmpty() }
        val fp = src?.getStringExtra(MainActivity.EXTRA_INCOMING_FP).orEmpty()
            .ifBlank { TalkEngineManager.pendingIncomingFingerprint.orEmpty() }
        if (caller.isNotBlank()) {
            currentCaller = caller
        }
        if (fp.isNotBlank()) {
            currentFp = fp
        }
        return caller.isNotBlank() || fp.isNotBlank()
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(COL_BG)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // 1) Ringing Pane
        ringingPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(48), dp(24), dp(40))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        ringingPane.addView(makeCryptoBadge())
        ringingPane.addView(
            TextView(this).apply {
                text = AppLang.tr("สายเรียกเข้า", "Incoming Call")
                textSize = 15f
                setTextColor(COL_SUBTEXT)
                setPadding(0, dp(20), 0, dp(24))
            }
        )
        ringingAvatarTv = makeAvatarCircle()
        ringingPane.addView(ringingAvatarTv)
        ringingCallerTv = TextView(this).apply {
            textSize = 28f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(20), 0, dp(6))
        }
        ringingPane.addView(ringingCallerTv)
        ringingFpTv = TextView(this).apply {
            textSize = 12.5f
            setTypeface(Typeface.MONOSPACE)
            setTextColor(COL_SUBTEXT)
            gravity = Gravity.CENTER
        }
        ringingPane.addView(ringingFpTv)
        ringingPane.addView(
            View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                )
            }
        )

        val ringBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        declineBtn = Button(this).apply {
            text = AppLang.tr("วางสาย", "Decline")
            isAllCaps = false
            textSize = 17f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            background = cardDrawable(COL_DANGER, COL_DANGER, 16)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
            setOnClickListener { declineCall() }
        }
        answerBtn = Button(this).apply {
            text = AppLang.tr("รับสาย", "Answer")
            isAllCaps = false
            textSize = 17f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_BG)
            background = cardDrawable(COL_EMERALD, COL_EMERALD, 16)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { acceptCall() }
        }
        ringBtnRow.addView(declineBtn)
        ringBtnRow.addView(answerBtn)
        ringingPane.addView(ringBtnRow)
        root.addView(ringingPane)

        // 2) Active Call Pane
        activePane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(dp(24), dp(48), dp(24), dp(36))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        activePane.addView(makeCryptoBadge())
        activePane.addView(
            View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(28),
                )
            }
        )
        activeAvatarTv = makeAvatarCircle()
        activePane.addView(activeAvatarTv)
        activeCallerTv = TextView(this).apply {
            textSize = 26f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(6))
        }
        activePane.addView(activeCallerTv)
        activeTimerTv = TextView(this).apply {
            text = "00:00"
            textSize = 22f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(COL_EMERALD)
            gravity = Gravity.CENTER
        }
        activePane.addView(activeTimerTv)
        activeSubTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(COL_SUBTEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        activePane.addView(activeSubTv)
        activePane.addView(
            View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                )
            }
        )

        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(16) }
        }
        muteBtn = Button(this).apply {
            isAllCaps = false
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            background = cardDrawable(COL_CARD, COL_BORDER, 14)
            setPadding(dp(8), dp(14), dp(8), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val target = !isMuted
                val res = TalkEngineManager.setMuted(target)
                if (res is NativeTalkBridge.JniResult.Ok) {
                    isMuted = target
                    syncControlButtons()
                }
            }
        }
        speakerBtn = Button(this).apply {
            isAllCaps = false
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            background = cardDrawable(COL_CARD, COL_BORDER, 14)
            setPadding(dp(8), dp(14), dp(8), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                val next = !TalkEngineManager.isSpeakerphoneOn()
                TalkEngineManager.setSpeakerphone(next)
                syncControlButtons()
            }
        }
        hangupBtn = Button(this).apply {
            text = AppLang.tr("วางสาย", "Hang Up")
            isAllCaps = false
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            background = cardDrawable(COL_DANGER, COL_DANGER, 14)
            setPadding(dp(8), dp(14), dp(8), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { hangupCall() }
        }
        ctrlRow.addView(muteBtn)
        ctrlRow.addView(speakerBtn)
        ctrlRow.addView(hangupBtn)
        activePane.addView(ctrlRow)

        unlockChatBtn = Button(this).apply {
            text = AppLang.tr("🔓 ปลดล็อกเพื่อเปิดแชท", "🔓 Unlock to Open Chat")
            isAllCaps = false
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_ACCENT)
            background = cardDrawable(COL_CARD, COL_ACCENT, 12)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnClickListener { unlockAndOpenMainActivity() }
        }
        activePane.addView(unlockChatBtn)
        root.addView(activePane)

        setContentView(root)
    }

    private fun showRingingPane() {
        val display = currentCaller.ifBlank { AppLang.tr("คู่สาย", "Peer") }
        ringingAvatarTv.text = display.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        ringingCallerTv.text = display
        ringingFpTv.text = if (currentFp.length >= 16) {
            "FP: ${currentFp.take(8)}…${currentFp.takeLast(8)}"
        } else if (currentFp.isNotBlank()) {
            "FP: $currentFp"
        } else {
            AppLang.tr("ยืนยันตัวตน PQ-Hybrid", "PQ-Hybrid Verified")
        }
        answerBtn.isEnabled = !isAccepting
        declineBtn.isEnabled = !isAccepting
        ringingPane.visibility = View.VISIBLE
        activePane.visibility = View.GONE
    }

    private fun showActivePane() {
        val display = currentCaller.ifBlank { AppLang.tr("คู่สาย", "Peer") }
        activeAvatarTv.text = display.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        activeCallerTv.text = display
        isMuted = TalkEngineManager.isMuted
        updateActiveSubtitle()
        syncControlButtons()
        ringingPane.visibility = View.GONE
        activePane.visibility = View.VISIBLE
    }

    private fun updateActiveSubtitle() {
        val parts = mutableListOf<String>()
        if (currentRoute.isNotBlank()) parts.add(currentRoute)
        if (currentCodec.isNotBlank()) parts.add(currentCodec.uppercase(Locale.US))
        if (currentEpoch > 0) parts.add("Epoch #$currentEpoch")
        activeSubTv.text = if (parts.isNotEmpty()) {
            parts.joinToString(" · ")
        } else {
            AppLang.tr("กำลังเชื่อมต่อเสียงเข้ารหัส...", "Encrypted voice connected")
        }
    }

    private fun syncControlButtons() {
        muteBtn.text = if (isMuted) {
            AppLang.tr("🔇 เปิดไมค์", "🔇 Unmute")
        } else {
            AppLang.tr("🎙️ ปิดไมค์", "🎙️ Mute")
        }
        muteBtn.background = cardDrawable(
            if (isMuted) COL_ACCENT else COL_CARD,
            if (isMuted) COL_ACCENT else COL_BORDER,
            14,
        )
        muteBtn.setTextColor(if (isMuted) COL_BG else COL_TEXT)

        val spk = TalkEngineManager.isSpeakerphoneOn()
        speakerBtn.text = if (spk) {
            AppLang.tr("🔊 ลำโพง", "🔊 Speaker")
        } else {
            AppLang.tr("📱 แนบหู", "📱 Earpiece")
        }
        speakerBtn.background = cardDrawable(
            if (spk) COL_ACCENT else COL_CARD,
            if (spk) COL_ACCENT else COL_BORDER,
            14,
        )
        speakerBtn.setTextColor(if (spk) COL_BG else COL_TEXT)
    }

    private fun acceptCall() {
        if (isAccepting || TalkEngineManager.inCall) return
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            toast(
                AppLang.tr(
                    "กรุณาอนุญาตไมโครโฟนก่อนรับสาย",
                    "Please allow microphone permission before answering",
                )
            )
            unlockAndOpenMainActivity()
            return
        }
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) {
            toast(AppLang.tr("ระบบยังไม่พร้อมใช้งาน", "Engine not ready yet"))
            finishSafely()
            return
        }

        isAccepting = true
        answerBtn.isEnabled = false
        declineBtn.isEnabled = false
        CallSoundController.stopIncomingAlert()
        CallForegroundService.dismissIncomingCallAlert(applicationContext)

        val caller = currentCaller.ifBlank {
            TalkEngineManager.pendingIncomingCaller ?: AppLang.tr("คู่สาย", "Peer")
        }
        val fp = currentFp.ifBlank { TalkEngineManager.pendingIncomingFingerprint.orEmpty() }

        worker.execute {
            val res = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeAcceptIncoming(handle)
            )
            mainHandler.post {
                isAccepting = false
                if (isFinishing || isDestroyed) return@post
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        TalkEngineManager.pendingIncomingCaller = null
                        TalkEngineManager.pendingIncomingFingerprint = null
                        TalkEngineManager.recordConnectedCallContext(fp, caller, "in", null, null)
                        TalkEngineManager.startCallMedia(applicationContext, caller)
                        currentCaller = caller
                        showActivePane()
                        startTimerIfNeeded()
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast(AppLang.tr("รับสายไม่สำเร็จ: ${res.error}", "Answer failed: ${res.error}"))
                        finishSafely()
                    }
                }
            }
        }
    }

    private fun declineCall() {
        if (isAccepting) return
        declineBtn.isEnabled = false
        answerBtn.isEnabled = false
        TalkEngineManager.markLocalRejectInitiated()
        CallSoundController.stopIncomingAlert()
        CallForegroundService.dismissIncomingCallAlert(applicationContext)
        TalkEngineManager.pendingIncomingCaller = null
        TalkEngineManager.pendingIncomingFingerprint = null
        val handle = TalkEngineManager.engineHandle
        if (handle != 0L) {
            worker.execute {
                try {
                    NativeTalkBridge.nativeRejectIncoming(handle, "declined")
                } catch (_: Exception) {
                }
            }
        }
        finishSafely()
    }

    private fun hangupCall() {
        stopTimer()
        TalkEngineManager.hangupActiveCall(applicationContext)
        finishSafely()
    }

    private fun unlockAndOpenMainActivity() {
        val openMain = {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            startActivity(intent)
            finishSafely()
        }
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && km.isKeyguardLocked) {
            km.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        openMain()
                    }

                    override fun onDismissError() {
                        toast(AppLang.tr("ไม่สามารถปลดล็อกหน้าจอได้", "Could not dismiss lock screen"))
                    }
                },
            )
        } else {
            openMain()
        }
    }

    private fun handleCallEvent(ev: JSONObject) {
        when (ev.optString("type", "")) {
            "Connected" -> {
                val peerName = ev.optString("peerName", "")
                if (peerName.isNotBlank()) currentCaller = peerName
                val route = ev.optString("route", "")
                if (route.isNotBlank()) currentRoute = route
                val codec = ev.optString("codec", "")
                if (codec.isNotBlank()) currentCodec = codec
                val epoch = ev.optInt("epoch", 0)
                if (epoch > 0) currentEpoch = epoch
                showActivePane()
                startTimerIfNeeded()
            }
            "Rekeyed" -> {
                val epoch = ev.optInt("epoch", 0)
                if (epoch > 0) {
                    currentEpoch = epoch
                    updateActiveSubtitle()
                }
            }
            "Hangup", "Error" -> {
                stopTimer()
                CallSoundController.stopIncomingAlert()
                finishSafely()
            }
        }
    }

    private fun startTimerIfNeeded() {
        if (timerRunning) return
        callStartElapsedMs = System.currentTimeMillis()
        timerRunning = true
        mainHandler.removeCallbacks(timerRunnable)
        mainHandler.post(timerRunnable)
    }

    private fun stopTimer() {
        timerRunning = false
        mainHandler.removeCallbacks(timerRunnable)
    }

    private fun finishSafely() {
        stopTimer()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            finishAndRemoveTask()
        } else {
            finish()
        }
    }

    private fun makeCryptoBadge(): TextView = TextView(this).apply {
        text = "🔒 PQ-Hybrid E2EE"
        textSize = 13f
        setTypeface(Typeface.DEFAULT_BOLD)
        setTextColor(COL_EMERALD)
        background = cardDrawable(COL_EMERALD_BG, COL_EMERALD, 14)
        setPadding(dp(14), dp(6), dp(14), dp(6))
    }

    private fun makeAvatarCircle(): TextView = TextView(this).apply {
        textSize = 38f
        setTypeface(Typeface.DEFAULT_BOLD)
        setTextColor(COL_BG)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COL_ACCENT)
        }
        layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
    }

    private fun cardDrawable(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()

    private fun toast(msg: String) {
        Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
    }
}
