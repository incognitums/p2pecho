package com.incognitums.p2ptalk

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val POLL_INTERVAL_MS = 150L

        // Dark-Navy palette
        private const val COL_BG = 0xFF0B0F1A.toInt()
        private const val COL_SURFACE = 0xFF0F172A.toInt()
        private const val COL_SURFACE_ALT = 0xFF162036.toInt()
        private const val COL_BORDER = 0xFF24324D.toInt()
        private const val COL_ACCENT = 0xFF38BDF8.toInt()
        private const val COL_EMERALD = 0xFF10B981.toInt()
        private const val COL_DANGER = 0xFFEF4444.toInt()
        private const val COL_AMBER = 0xFFF59E0B.toInt()
        private const val COL_TEXT = 0xFFF1F5F9.toInt()
        private const val COL_SUBTEXT = 0xFF94A3B8.toInt()
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeTab = 0
    private lateinit var tabBtnMe: Button
    private lateinit var tabBtnContacts: Button
    private lateinit var tabBtnCall: Button
    private lateinit var pageMe: ScrollView
    private lateinit var pageContacts: ScrollView
    private lateinit var pageCall: LinearLayout
    private lateinit var headerStatusBadge: TextView

    // Tab 1: Me / Pair
    private lateinit var meNameText: TextView
    private lateinit var meFingerprintText: TextView
    private lateinit var meEndpointText: TextView
    private lateinit var meTalk1CodeText: TextView
    private lateinit var meQrImageView: ImageView
    private lateinit var renameInput: EditText
    private var currentIdentity: IdentitySummary? = null

    // Tab 2: Contacts
    private lateinit var listenSwitch: SwitchMaterial
    private lateinit var listenStatusText: TextView
    private lateinit var talk1Input: EditText
    private lateinit var aliasInput: EditText
    private lateinit var contactsListContainer: LinearLayout
    private var suppressSwitchEvent = false

    // Tab 3: Call & Chat
    private lateinit var incomingBannerCard: LinearLayout
    private lateinit var incomingCallerText: TextView
    private lateinit var incomingFpText: TextView
    private lateinit var callPeerText: TextView
    private lateinit var callCryptoBadge: TextView
    private lateinit var callRouteText: TextView
    private lateinit var muteButton: Button
    private lateinit var speakerButton: Button
    private lateinit var rekeyButton: Button
    private lateinit var hangupButton: Button
    private lateinit var chatScrollView: ScrollView
    private lateinit var chatContainer: LinearLayout
    private lateinit var chatInput: EditText
    private lateinit var sendChatButton: Button

    private var currentEpoch: Int = 1
    private var currentRoute: String = "IDLE"
    private var currentRttMs: Double? = null
    private var currentTransportMode: String = "none"
    private var pendingIncomingCaller: String? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO]
            ?: hasMicPermission()
        if (!micGranted) {
            toast("Microphone permission is required for voice calls")
        }
    }

    private val eventPoller = object : Runnable {
        override fun run() {
            pollEngineEvents()
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildDarkNavyUi()
        requestRequiredPermissions()

        TalkEngineManager.onExternalHangupCallback = {
            runOnUiThread {
                resetCallUiState("Ended from notification")
            }
        }

        initializeEngineAsync()
    }

    override fun onResume() {
        super.onResume()
        mainHandler.removeCallbacks(eventPoller)
        mainHandler.post(eventPoller)
        syncButtonsFromState()
    }

    override fun onPause() {
        mainHandler.removeCallbacks(eventPoller)
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(eventPoller)
        TalkEngineManager.onExternalHangupCallback = null
        worker.shutdown()
        super.onDestroy()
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

    private fun initializeEngineAsync() {
        headerStatusBadge.text = "Initializing PQ Core..."
        worker.execute {
            val res = TalkEngineManager.ensureInitialized(applicationContext)
            runOnUiThread {
                res.onSuccess { id ->
                    currentIdentity = id
                    bindIdentityUi(id)
                    headerStatusBadge.text = "PQ Core Ready"
                    headerStatusBadge.setTextColor(COL_EMERALD)
                    refreshContactsAsync()
                }.onFailure { err ->
                    headerStatusBadge.text = "Init Error"
                    headerStatusBadge.setTextColor(COL_DANGER)
                    toast("Engine init failed: ${err.message}")
                }
            }
        }
    }

    private fun buildDarkNavyUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COL_BG)
            setPadding(dp(14), dp(14), dp(14), dp(10))
        }

        // Top Header
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(10))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val appTitle = TextView(this).apply {
            text = "p2ptalk"
            textSize = 22f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
        }
        val appSub = TextView(this).apply {
            text = "Post-Quantum Hybrid 1:1 Voice & Chat"
            textSize = 12f
            setTextColor(COL_SUBTEXT)
        }
        titleCol.addView(appTitle)
        titleCol.addView(appSub)

        headerStatusBadge = TextView(this).apply {
            text = "Loading..."
            textSize = 11f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_ACCENT)
            background = pillDrawable(COL_SURFACE_ALT, COL_BORDER)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        headerRow.addView(titleCol)
        headerRow.addView(headerStatusBadge)
        root.addView(headerRow)

        // 3-Tab Navigation Bar
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = cardDrawable(COL_SURFACE, COL_BORDER, 12)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        tabBtnMe = makeTabButton("Me / Pair") { selectTab(0) }
        tabBtnContacts = makeTabButton("Contacts") { selectTab(1) }
        tabBtnCall = makeTabButton("Call & Chat") { selectTab(2) }
        tabBar.addView(tabBtnMe)
        tabBar.addView(tabBtnContacts)
        tabBar.addView(tabBtnCall)
        root.addView(tabBar)

        // Content Frame
        val contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        pageMe = buildMePairPage()
        pageContacts = buildContactsPage()
        pageCall = buildCallChatPage()

        contentHost.addView(pageMe)
        contentHost.addView(pageContacts)
        contentHost.addView(pageCall)
        root.addView(contentHost)

        setContentView(root)
        selectTab(0)
    }

    private fun selectTab(index: Int) {
        activeTab = index
        pageMe.visibility = if (index == 0) View.VISIBLE else View.GONE
        pageContacts.visibility = if (index == 1) View.VISIBLE else View.GONE
        pageCall.visibility = if (index == 2) View.VISIBLE else View.GONE

        styleTabButton(tabBtnMe, index == 0)
        styleTabButton(tabBtnContacts, index == 1)
        styleTabButton(tabBtnCall, index == 2)
    }

    // -------------------------------------------------------------------------
    // Tab 1: Me / Pair
    // -------------------------------------------------------------------------
    private fun buildMePairPage(): ScrollView {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }

        // Identity Card
        val idCard = makeCard()
        idCard.addView(makeSectionTitle("LOCAL HYBRID IDENTITY"))

        meNameText = TextView(this).apply {
            text = "Loading identity..."
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            setPadding(0, dp(4), 0, dp(6))
        }
        idCard.addView(meNameText)

        idCard.addView(makeFieldLabel("Hybrid Fingerprint (Ed25519 + ML-DSA-65)"))
        meFingerprintText = TextView(this).apply {
            text = "--"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_EMERALD)
            setTextIsSelectable(true)
            setPadding(0, dp(2), 0, dp(8))
        }
        idCard.addView(meFingerprintText)

        idCard.addView(makeFieldLabel("iroh Endpoint ID"))
        meEndpointText = TextView(this).apply {
            text = "--"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_SUBTEXT)
            setTextIsSelectable(true)
            setPadding(0, dp(2), 0, dp(10))
        }
        idCard.addView(meEndpointText)

        val renameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        renameInput = makeEditText("Display name (e.g. Sutipong)").apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        val regenBtn = makeActionButton("New ID", COL_SURFACE_ALT, COL_ACCENT)
        regenBtn.setOnClickListener {
            val newName = renameInput.text.toString().trim()
            if (newName.isEmpty()) {
                toast("Enter a display name first")
                return@setOnClickListener
            }
            val handle = TalkEngineManager.engineHandle
            if (handle == 0L) return@setOnClickListener
            worker.execute {
                val res = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeInitIdentity(handle, newName, null)
                )
                runOnUiThread {
                    when (res) {
                        is NativeTalkBridge.JniResult.Ok -> {
                            val summary = IdentitySummary.fromJson(res.data)
                            currentIdentity = summary
                            bindIdentityUi(summary)
                            renameInput.setText("")
                            toast("Generated new PQ-Hybrid identity")
                        }
                        is NativeTalkBridge.JniResult.Err -> toast("Error: ${res.error}")
                    }
                }
            }
        }
        renameRow.addView(renameInput)
        renameRow.addView(regenBtn)
        idCard.addView(renameRow)
        col.addView(idCard)

        // Pairing Code & QR Card
        val pairCard = makeCard()
        pairCard.addView(makeSectionTitle("OUT-OF-BAND PAIRING (TALK1.)"))

        val qrFrame = FrameLayout(this).apply {
            background = cardDrawable(0xFFFFFFFF.toInt(), COL_BORDER, 14)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(220), dp(220)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(10)
                bottomMargin = dp(12)
            }
        }
        meQrImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "TALK1 Pairing QR Code"
        }
        qrFrame.addView(meQrImageView)
        pairCard.addView(qrFrame)

        meTalk1CodeText = TextView(this).apply {
            text = "TALK1.--"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_TEXT)
            setTextIsSelectable(true)
            background = cardDrawable(COL_SURFACE_ALT, COL_BORDER, 10)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        pairCard.addView(meTalk1CodeText)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val copyBtn = makeActionButton("Copy TALK1.", COL_ACCENT, COL_BG).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        copyBtn.setOnClickListener {
            val code = currentIdentity?.talk1 ?: return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("p2ptalk pairing code", code))
            toast("Copied TALK1. code to clipboard")
        }

        val shareBtn = makeActionButton("Share", COL_SURFACE_ALT, COL_TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        shareBtn.setOnClickListener {
            val code = currentIdentity?.talk1 ?: return@setOnClickListener
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "p2ptalk PQ-Hybrid Pairing Code")
                putExtra(Intent.EXTRA_TEXT, code)
            }
            startActivity(Intent.createChooser(sendIntent, "Share TALK1. Pairing Code"))
        }
        btnRow.addView(copyBtn)
        btnRow.addView(shareBtn)
        pairCard.addView(btnRow)
        col.addView(pairCard)

        scroll.addView(col)
        return scroll
    }

    private fun bindIdentityUi(id: IdentitySummary) {
        meNameText.text = id.displayName
        meFingerprintText.text = formatFingerprint(id.fingerprint)
        meEndpointText.text = id.endpointId
        meTalk1CodeText.text = id.talk1
        val qrBitmap = renderQrBitmap(id.talk1, 512)
        if (qrBitmap != null) {
            meQrImageView.setImageBitmap(qrBitmap)
        }
    }

    private fun formatFingerprint(hex: String): String =
        hex.chunked(8).joinToString(" ")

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
    // Tab 2: Contacts
    // -------------------------------------------------------------------------
    private fun buildContactsPage(): ScrollView {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }

        // Incoming Listener Card
        val listenCard = makeCard()
        val listenRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val listenTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val listenTitle = TextView(this).apply {
            text = "Listen for Incoming Calls"
            textSize = 15f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
        }
        listenStatusText = TextView(this).apply {
            text = "Off · Tap switch to accept incoming calls"
            textSize = 12f
            setTextColor(COL_SUBTEXT)
        }
        listenTextCol.addView(listenTitle)
        listenTextCol.addView(listenStatusText)

        listenSwitch = SwitchMaterial(this).apply {
            isChecked = TalkEngineManager.isListening
            setOnCheckedChangeListener { _, isChecked ->
                if (suppressSwitchEvent) return@setOnCheckedChangeListener
                toggleListenState(isChecked)
            }
        }
        listenRow.addView(listenTextCol)
        listenRow.addView(listenSwitch)
        listenCard.addView(listenRow)
        col.addView(listenCard)

        // Paste TALK1. & Add Contact Card
        val addCard = makeCard()
        addCard.addView(makeSectionTitle("ADD CONTACT"))

        talk1Input = makeEditText("Paste TALK1.<payload> code here").apply {
            minLines = 2
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        }
        addCard.addView(talk1Input)

        aliasInput = makeEditText("Optional alias (e.g. Lab Desktop)").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        addCard.addView(aliasInput)

        val addBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val pasteBtn = makeActionButton("Paste", COL_SURFACE_ALT, COL_ACCENT).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        pasteBtn.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            if (!clipText.isNullOrEmpty()) {
                talk1Input.setText(clipText)
            } else {
                toast("Clipboard is empty")
            }
        }

        val addBtn = makeActionButton("Add Contact", COL_EMERALD, COL_BG).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f)
        }
        addBtn.setOnClickListener {
            val code = talk1Input.text.toString().trim()
            val alias = aliasInput.text.toString().trim().ifEmpty { null }
            if (code.isEmpty()) {
                toast("Paste a TALK1. pairing code first")
                return@setOnClickListener
            }
            val handle = TalkEngineManager.engineHandle
            if (handle == 0L) return@setOnClickListener
            worker.execute {
                val res = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativePairAdd(handle, code, alias)
                )
                runOnUiThread {
                    when (res) {
                        is NativeTalkBridge.JniResult.Ok -> {
                            val added = ContactSummary.fromJson(res.data)
                            talk1Input.setText("")
                            aliasInput.setText("")
                            toast("Added ${added.effectiveName}")
                            refreshContactsAsync()
                        }
                        is NativeTalkBridge.JniResult.Err -> toast("Pair failed: ${res.error}")
                    }
                }
            }
        }
        addBtnRow.addView(pasteBtn)
        addBtnRow.addView(addBtn)
        addCard.addView(addBtnRow)
        col.addView(addCard)

        // Paired Contacts List Card
        val listHeader = makeSectionTitle("PAIRED CONTACTS").apply {
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        col.addView(listHeader)

        contactsListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        col.addView(contactsListContainer)

        scroll.addView(col)
        return scroll
    }

    private fun toggleListenState(enable: Boolean) {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        if (enable && !hasMicPermission()) {
            requestRequiredPermissions()
        }
        worker.execute {
            val raw = if (enable) {
                NativeTalkBridge.nativeStartListen(handle)
            } else {
                NativeTalkBridge.nativeStopListen(handle)
            }
            val parsed = NativeTalkBridge.parseObjectEnvelope(raw)
            runOnUiThread {
                when (parsed) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        TalkEngineManager.isListening = enable
                        listenStatusText.text = if (enable) {
                            "Listening on iroh QUIC (ALPN p2ptalk/1)"
                        } else {
                            "Off · Tap switch to accept incoming calls"
                        }
                        listenStatusText.setTextColor(if (enable) COL_EMERALD else COL_SUBTEXT)
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        suppressSwitchEvent = true
                        listenSwitch.isChecked = !enable
                        suppressSwitchEvent = false
                        toast("Listen error: ${parsed.error}")
                    }
                }
            }
        }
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
                        if (arr.length() == 0) {
                            val empty = TextView(this).apply {
                                text = "No paired contacts yet. Paste a TALK1. code above to pair."
                                textSize = 13f
                                setTextColor(COL_SUBTEXT)
                                background = cardDrawable(COL_SURFACE, COL_BORDER, 12)
                                setPadding(dp(14), dp(16), dp(14), dp(16))
                            }
                            contactsListContainer.addView(empty)
                        } else {
                            for (i in 0 until arr.length()) {
                                val obj = arr.optJSONObject(i) ?: continue
                                contactsListContainer.addView(buildContactCard(ContactSummary.fromJson(obj)))
                            }
                        }
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast("Contacts error: ${res.error}")
                    }
                }
            }
        }
    }

    private fun buildContactCard(contact: ContactSummary): View {
        val card = makeCard()
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        val title = TextView(this).apply {
            text = if (!contact.alias.isNullOrBlank() && contact.alias != contact.name) {
                "${contact.alias} (${contact.name})"
            } else {
                contact.name
            }
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
        }
        val fpShort = if (contact.peerFingerprint.length >= 16) {
            "${contact.peerFingerprint.take(8)}…${contact.peerFingerprint.takeLast(8)}"
        } else {
            contact.peerFingerprint
        }
        val sub = TextView(this).apply {
            text = buildString {
                append("FP: $fpShort")
                if (!contact.directAddr.isNullOrBlank()) {
                    append(" · ${contact.directAddr}")
                }
            }
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_SUBTEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        infoCol.addView(title)
        infoCol.addView(sub)

        val callBtn = makeActionButton("Call", COL_EMERALD, COL_BG).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) }
        }
        callBtn.setOnClickListener {
            dialContact(contact)
        }

        val delBtn = makeActionButton("Delete", COL_SURFACE_ALT, COL_DANGER)
        delBtn.setOnClickListener {
            val handle = TalkEngineManager.engineHandle
            if (handle == 0L) return@setOnClickListener
            worker.execute {
                val res = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeRemoveContact(handle, contact.peerFingerprint)
                )
                runOnUiThread {
                    when (res) {
                        is NativeTalkBridge.JniResult.Ok -> {
                            toast("Removed ${contact.effectiveName}")
                            refreshContactsAsync()
                        }
                        is NativeTalkBridge.JniResult.Err -> toast("Delete failed: ${res.error}")
                    }
                }
            }
        }

        topRow.addView(infoCol)
        topRow.addView(callBtn)
        topRow.addView(delBtn)
        card.addView(topRow)
        return card
    }

    private fun dialContact(contact: ContactSummary) {
        if (!hasMicPermission()) {
            requestRequiredPermissions()
            toast("Grant microphone permission and tap Call again")
            return
        }
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return

        selectTab(2)
        callPeerText.text = "Dialing ${contact.effectiveName}..."
        callRouteText.text = "CONNECTING · Handshaking X25519 + ML-KEM-768..."

        worker.execute {
            val res = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeDialContact(handle, contact.name)
            )
            runOnUiThread {
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        TalkEngineManager.startCallMedia(applicationContext, contact.effectiveName)
                        appendSystemMessage("Connected to ${contact.effectiveName}")
                        syncButtonsFromState()
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        callPeerText.text = "No Active Call"
                        callRouteText.text = "IDLE · Ready"
                        toast("Call failed: ${res.error}")
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Tab 3: Call & Chat
    // -------------------------------------------------------------------------
    private fun buildCallChatPage(): LinearLayout {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Incoming Call Banner (hidden until IncomingCall event arrives)
        incomingBannerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(0xFF132A2E.toInt(), COL_EMERALD, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        incomingCallerText = TextView(this).apply {
            text = "Incoming Call"
            textSize = 16f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
        }
        incomingFpText = TextView(this).apply {
            text = "FP: --"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_EMERALD)
            setPadding(0, dp(2), 0, dp(10))
        }
        val incomingBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val acceptBtn = makeActionButton("Accept", COL_EMERALD, COL_BG).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        acceptBtn.setOnClickListener { acceptIncomingCall() }

        val rejectBtn = makeActionButton("Reject", COL_DANGER, COL_TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        rejectBtn.setOnClickListener { rejectIncomingCall() }

        incomingBtnRow.addView(acceptBtn)
        incomingBtnRow.addView(rejectBtn)
        incomingBannerCard.addView(incomingCallerText)
        incomingBannerCard.addView(incomingFpText)
        incomingBannerCard.addView(incomingBtnRow)
        layout.addView(incomingBannerCard)

        // Active Call Telemetry Card
        val statusCard = makeCard()
        val peerHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        callPeerText = TextView(this).apply {
            text = "No Active Call"
            textSize = 17f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_TEXT)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        callCryptoBadge = TextView(this).apply {
            text = "🔒 X25519+ML-KEM-768"
            textSize = 11f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(COL_EMERALD)
            background = pillDrawable(COL_SURFACE_ALT, COL_EMERALD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        peerHeaderRow.addView(callPeerText)
        peerHeaderRow.addView(callCryptoBadge)
        statusCard.addView(peerHeaderRow)

        callRouteText = TextView(this).apply {
            text = "Epoch 1 · IDLE · RTT --"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(COL_ACCENT)
            setPadding(0, dp(6), 0, dp(10))
        }
        statusCard.addView(callRouteText)

        // Controls: Mute | Speaker | Rekey | Hangup
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        muteButton = makeActionButton("Mute", COL_SURFACE_ALT, COL_TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(6) }
        }
        muteButton.setOnClickListener {
            val nextMuted = !TalkEngineManager.isMuted
            worker.execute {
                val res = TalkEngineManager.setMuted(nextMuted)
                runOnUiThread {
                    when (res) {
                        is NativeTalkBridge.JniResult.Ok -> syncButtonsFromState()
                        is NativeTalkBridge.JniResult.Err -> toast("Mute failed: ${res.error}")
                    }
                }
            }
        }

        speakerButton = makeActionButton("Speaker", COL_SURFACE_ALT, COL_TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(6) }
        }
        speakerButton.setOnClickListener {
            val nextSpeaker = !TalkEngineManager.isSpeakerphoneOn()
            TalkEngineManager.setSpeakerphone(nextSpeaker)
            syncButtonsFromState()
        }

        rekeyButton = makeActionButton("Rekey", COL_SURFACE_ALT, COL_ACCENT).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(6) }
        }
        rekeyButton.setOnClickListener {
            val handle = TalkEngineManager.engineHandle
            if (handle == 0L) return@setOnClickListener
            worker.execute {
                val res = NativeTalkBridge.parseObjectEnvelope(
                    NativeTalkBridge.nativeTriggerRekey(handle)
                )
                runOnUiThread {
                    when (res) {
                        is NativeTalkBridge.JniResult.Ok -> {
                            val epoch = res.data.optInt("epoch", currentEpoch + 1)
                            currentEpoch = epoch
                            updateCallTelemetryLine()
                            appendSystemMessage("PQ-Hybrid rekey complete -> Epoch $epoch")
                        }
                        is NativeTalkBridge.JniResult.Err -> toast("Rekey failed: ${res.error}")
                    }
                }
            }
        }

        hangupButton = makeActionButton("Hangup", COL_DANGER, COL_TEXT).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        hangupButton.setOnClickListener {
            worker.execute {
                TalkEngineManager.hangupActiveCall(applicationContext)
                runOnUiThread {
                    resetCallUiState("Call hung up")
                }
            }
        }

        ctrlRow.addView(muteButton)
        ctrlRow.addView(speakerButton)
        ctrlRow.addView(rekeyButton)
        ctrlRow.addView(hangupButton)
        statusCard.addView(ctrlRow)
        layout.addView(statusCard)

        // In-Call Encrypted UTF-8 Chat Area
        val chatLabel = makeSectionTitle("ENCRYPTED IN-CALL CHAT (UTF-8)").apply {
            setPadding(dp(4), dp(2), dp(4), dp(6))
        }
        layout.addView(chatLabel)

        chatScrollView = ScrollView(this).apply {
            background = cardDrawable(COL_SURFACE, COL_BORDER, 12)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { bottomMargin = dp(8) }
        }
        chatContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        chatScrollView.addView(chatContainer)
        layout.addView(chatScrollView)

        // Chat Input Row
        val sendRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chatInput = makeEditText("พิมพ์ข้อความเข้ารหัส UTF-8...").apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { rightMargin = dp(8) }
        }
        sendChatButton = makeActionButton("Send", COL_ACCENT, COL_BG)
        sendChatButton.setOnClickListener { sendChatMessage() }

        sendRow.addView(chatInput)
        sendRow.addView(sendChatButton)
        layout.addView(sendRow)

        return layout
    }

    private fun acceptIncomingCall() {
        if (!hasMicPermission()) {
            requestRequiredPermissions()
            toast("Grant microphone permission first")
            return
        }
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        val caller = pendingIncomingCaller ?: "Peer"
        incomingBannerCard.visibility = View.GONE

        worker.execute {
            val res = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeAcceptIncoming(handle)
            )
            runOnUiThread {
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        pendingIncomingCaller = null
                        TalkEngineManager.startCallMedia(applicationContext, caller)
                        appendSystemMessage("Accepted call from $caller")
                        syncButtonsFromState()
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast("Accept failed: ${res.error}")
                    }
                }
            }
        }
    }

    private fun rejectIncomingCall() {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return
        incomingBannerCard.visibility = View.GONE
        pendingIncomingCaller = null
        worker.execute {
            NativeTalkBridge.nativeRejectIncoming(handle, "declined")
            runOnUiThread {
                appendSystemMessage("Declined incoming call")
            }
        }
    }

    private fun sendChatMessage() {
        val msg = chatInput.text.toString().trim()
        if (msg.isEmpty()) return
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return

        chatInput.setText("")
        worker.execute {
            val res = NativeTalkBridge.parseObjectEnvelope(
                NativeTalkBridge.nativeSendChat(handle, msg)
            )
            runOnUiThread {
                when (res) {
                    is NativeTalkBridge.JniResult.Ok -> {
                        appendChatBubble("You", msg, System.currentTimeMillis() / 1000L, isMine = true)
                    }
                    is NativeTalkBridge.JniResult.Err -> {
                        toast("Send failed: ${res.error}")
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Event Polling (150 ms)
    // -------------------------------------------------------------------------
    private fun pollEngineEvents() {
        val handle = TalkEngineManager.engineHandle
        if (handle == 0L) return

        val raw = NativeTalkBridge.nativePollEventsJson(handle)
        val parsed = NativeTalkBridge.parseArrayEnvelope(raw)
        if (parsed !is NativeTalkBridge.JniResult.Ok) return

        val events: JSONArray = parsed.data
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            when (ev.optString("type", "")) {
                "IncomingCall" -> {
                    val caller = ev.optString("callerName", "Unknown")
                    val fp = ev.optString("fingerprint", "")
                    pendingIncomingCaller = caller
                    incomingCallerText.text = "Incoming Call from $caller"
                    incomingFpText.text = "FP: ${fp.take(16)}…${fp.takeLast(8)}"
                    incomingBannerCard.visibility = View.VISIBLE
                    selectTab(2)
                }
                "Connected" -> {
                    val peerName = ev.optString("peerName", "Peer")
                    currentRoute = ev.optString("route", "DIRECT").uppercase(Locale.US)
                    currentRttMs = if (ev.isNull("rttMs")) null else ev.optDouble("rttMs")
                    currentTransportMode = ev.optString("mode", "datagram")
                    currentEpoch = ev.optInt("epoch", 1)

                    incomingBannerCard.visibility = View.GONE
                    pendingIncomingCaller = null
                    callPeerText.text = peerName
                    updateCallTelemetryLine()

                    if (!TalkEngineManager.inCall) {
                        TalkEngineManager.startCallMedia(applicationContext, peerName)
                    } else {
                        CallForegroundService.updateCall(
                            applicationContext,
                            peerName,
                            buildTelemetrySummary(),
                        )
                    }
                    syncButtonsFromState()
                }
                "Chat" -> {
                    val text = ev.optString("text", "")
                    val ts = ev.optLong("ts", System.currentTimeMillis() / 1000L)
                    val sender = TalkEngineManager.activePeerName ?: "Peer"
                    appendChatBubble(sender, text, ts, isMine = false)
                }
                "Rekeyed" -> {
                    currentEpoch = ev.optInt("epoch", currentEpoch + 1)
                    updateCallTelemetryLine()
                    appendSystemMessage("Peer completed PQ-Hybrid rekey -> Epoch $currentEpoch")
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
                    appendSystemMessage(if (peerMuted) "Peer muted microphone" else "Peer unmuted microphone")
                }
                "Hangup" -> {
                    val reason = ev.optString("reason", "peer hung up")
                    TalkEngineManager.stopCallMedia(applicationContext)
                    resetCallUiState("Call ended ($reason)")
                }
                "Error" -> {
                    val msg = ev.optString("message", "unknown engine error")
                    appendSystemMessage("Engine warning: $msg")
                }
            }
        }
    }

    private fun buildTelemetrySummary(): String {
        val rttPart = currentRttMs?.let { String.format(Locale.US, "%.1f ms", it) } ?: "-- ms"
        return "Epoch $currentEpoch · $currentRoute · RTT $rttPart"
    }

    private fun updateCallTelemetryLine() {
        val rttPart = currentRttMs?.let { String.format(Locale.US, "%.1f ms", it) } ?: "--"
        callRouteText.text = "Epoch $currentEpoch · $currentRoute ($currentTransportMode) · RTT $rttPart"
    }

    private fun resetCallUiState(statusMessage: String) {
        incomingBannerCard.visibility = View.GONE
        pendingIncomingCaller = null
        currentEpoch = 1
        currentRoute = "IDLE"
        currentRttMs = null
        callPeerText.text = "No Active Call"
        callRouteText.text = "Epoch 1 · IDLE · RTT --"
        appendSystemMessage(statusMessage)
        syncButtonsFromState()
    }

    private fun syncButtonsFromState() {
        val muted = TalkEngineManager.isMuted
        muteButton.text = if (muted) "Unmute" else "Mute"
        muteButton.background = pillDrawable(
            if (muted) COL_AMBER else COL_SURFACE_ALT,
            if (muted) COL_AMBER else COL_BORDER
        )
        muteButton.setTextColor(if (muted) COL_BG else COL_TEXT)

        val spk = TalkEngineManager.isSpeakerphoneOn()
        speakerButton.text = if (spk) "Speaker On" else "Speaker"
        speakerButton.background = pillDrawable(
            if (spk) COL_ACCENT else COL_SURFACE_ALT,
            if (spk) COL_ACCENT else COL_BORDER
        )
        speakerButton.setTextColor(if (spk) COL_BG else COL_TEXT)
    }

    private fun appendSystemMessage(text: String) {
        val tv = TextView(this).apply {
            this.text = "• $text"
            textSize = 12f
            setTextColor(COL_SUBTEXT)
            setPadding(dp(4), dp(3), dp(4), dp(3))
        }
        chatContainer.addView(tv)
        chatScrollView.post { chatScrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun appendChatBubble(sender: String, body: String, tsSec: Long, isMine: Boolean) {
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(tsSec * 1000L))
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(
                if (isMine) 0xFF15324B.toInt() else COL_SURFACE_ALT,
                if (isMine) COL_ACCENT else COL_BORDER,
                10
            )
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
                if (isMine) leftMargin = dp(28) else rightMargin = dp(28)
            }
        }
        val meta = TextView(this).apply {
            text = "$sender · $timeStr"
            textSize = 10f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(if (isMine) COL_ACCENT else COL_EMERALD)
        }
        val msgView = TextView(this).apply {
            text = body
            textSize = 14f
            setTextColor(COL_TEXT)
            setTextIsSelectable(true)
        }
        bubble.addView(meta)
        bubble.addView(msgView)
        chatContainer.addView(bubble)
        chatScrollView.post { chatScrollView.fullScroll(View.FOCUS_DOWN) }
    }

    // -------------------------------------------------------------------------
    // Programmatic View Helpers
    // -------------------------------------------------------------------------
    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = cardDrawable(COL_SURFACE, COL_BORDER, 14)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun makeSectionTitle(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 11f
        setTypeface(Typeface.DEFAULT_BOLD)
        letterSpacing = 0.08f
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
            setTypeface(Typeface.DEFAULT_BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(6), dp(8), dp(6), dp(8))
            setOnClickListener { onClick() }
        }

    private fun styleTabButton(btn: Button, selected: Boolean) {
        if (selected) {
            btn.background = cardDrawable(COL_ACCENT, COL_ACCENT, 9)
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
        cardDrawable(fill, stroke, 10)

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
