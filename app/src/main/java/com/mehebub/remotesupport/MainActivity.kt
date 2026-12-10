package com.mehebub.remotesupport

import android.Manifest
import android.app.Activity
import android.animation.ObjectAnimator
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * CTH Remote Support v3.2.1 Pro (all features free) — one APK, two modes, elderly-simple easy mode.
 * Host (home phone): explicit MediaProjection consent, visible foreground
 * service notification, optional auto-minimize to Home after Start.
 * Controller (Mehebub's phone): fullscreen live screen, camera view,
 * notifications panel, full toolbar, file transfer, chat, device info.
 * Nothing is hidden: launcher icon, session notification and Android
 * screen-capture/camera indicators always remain visible.
 * Developer: MEHEBUB HASAN SHIMUL
 */
class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    // v3.2.1: CTH Host factory preset for one-tap connect. Kept in code
    // only — never shown in UI/README/version notes or saved to prefs.
    private val cthHostPresetCode = "731946"
    private val cthHostPresetPin = "5824"
    private var useCthHostPreset = false
    private fun effectiveCode(): String =
        if (useCthHostPreset) cthHostPresetCode else codeField.text.toString().trim()
    private fun effectivePin(): String =
        if (useCthHostPreset) cthHostPresetPin else passwordField.text.toString()
    // v3.2.0: 70s connect timeout for Render cold-start (was 10s default,
    // which failed every server wake-up = apparent constant disconnects).
    private val client = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(70, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val wakeClient = OkHttpClient.Builder()
        .connectTimeout(70, TimeUnit.SECONDS)
        .readTimeout(70, TimeUnit.SECONDS)
        .build()

    // Views
    private lateinit var codeField: EditText
    private lateinit var passwordField: EditText
    private lateinit var ctrlCodeField: EditText
    private lateinit var ctrlPinField: EditText
    private var easyHostPanel: LinearLayout? = null
    private var easyCodeView: TextView? = null
    private var easyPinView: TextView? = null
    private var easyQrView: ImageView? = null
    private lateinit var profileNameField: EditText
    private lateinit var fpsField: EditText
    private lateinit var qualityField: EditText
    private lateinit var reconnectField: EditText
    private lateinit var chatField: EditText
    private lateinit var statusView: TextView
    private lateinit var statsView: TextView
    private lateinit var infoView: TextView
    private lateinit var notifView: TextView
    private lateinit var screenView: ImageView
    private lateinit var cameraView: ImageView
    private lateinit var screenFrame: FrameLayout
    private lateinit var exitFsButton: Button
    private lateinit var resolutionButton: Button
    private lateinit var accentButton: Button
    private var dashboardSections = mutableListOf<View>()
    private var controllerCard: LinearLayout? = null
    private var screenFrameIndex = -1
    private var keepAwakeSwitch: Switch? = null
    private var autoMinimizeSwitch: Switch? = null
    private var confirmControlSwitch: Switch? = null
    private var forwardNotifSwitch: Switch? = null
    private var bootAutoSwitch: Switch? = null
    private var currentTab = 0
    private val tabSections = mutableMapOf<Int, MutableList<View>>()
    private val tabButtons = mutableListOf<Button>()
    private var statusPill: TextView? = null
    // v3.0.0 pro state
    private var dashboardView: TextView? = null
    private var healthView: TextView? = null
    private var jobView: TextView? = null
    private var latencyGraph: BarGraphView? = null
    private var annotationView: AnnotationView? = null
    private var annotateButton: Button? = null
    private var rateField: EditText? = null
    private var jobNotesField: EditText? = null
    private var controllerNameField: EditText? = null
    private var sessionBytesTotal = 0L
    private var sessionStatsCounted = false
    private var sessionAccountedSec = 0L
    private var sessionAccountedBytes = 0L
    private var lastStatsCheckpointMs = 0L
    private var lastPongMs = 0L
    private var statsTick = 0
    private var lastActivityMs = System.currentTimeMillis()
    private val latencyHistory = mutableListOf<Float>()
    private var reconnectDeadlineMs = 0L
    private var qualityStep = 1 // 0 low, 1 balanced, 2 high, 3 ultra
    private var lastAutoQualityMs = 0L
    private var pingTestRemaining = 0
    private val pingTestResults = mutableListOf<Long>()
    private var pendingUpdateDownloadId = -1L
    private var idleButton: Button? = null
    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (id == pendingUpdateDownloadId && id != -1L) installDownloadedApk(id)
        }
    }

    // Controller state
    @Volatile private var controllerWanted = false
    @Volatile private var controllerSocket: WebSocket? = null
    @Volatile private var controllerConnecting = false
    @Volatile private var controllerAuthFailed = false
    private var controllerReconnectScheduled = false
    private var controllerReconnectRunnable: Runnable? = null
    private var controllerAttempt = 0
    private var controllerGeneration = 0
    @Volatile private var lastBitmap: Bitmap? = null
    // Latest-frame-only decode pipeline: JPEG decoding runs on a single
    // background thread; while it is busy, newer frames replace the
    // pending one instead of queueing stale video.
    private val frameExecutor = Executors.newSingleThreadExecutor()
    private val frameLock = Any()
    private var pendingFrame: Pair<Byte, ByteArray>? = null
    private var frameWorkerRunning = false
    private var hostPresent = false
    private var controlConfirmed = false
    private var sessionStartMs = 0L
    private var framesThisSecond = 0
    private var bytesThisSecond = 0L
    private var latencyMs = -1L
    private var fullscreen = false
    private var torchOn = false
    private var cameraMode = "off" // off | front | back
    @Volatile private var lastAuthOkMs = 0L
    @Volatile private var wakingServer = false
    private var reconnectCount = 0
    private var droppedFramesLocal = 0L
    private var hostDroppedFrames = 0L
    private var hudView: TextView? = null
    private var diagnosticsView: TextView? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var zoomScale = 1f
    private var permissionRows: MutableList<Pair<TextView, () -> Boolean>>? = null
    private var panX = 0f
    private var panY = 0f

    // Controller incoming file
    private var incomingFileId: String? = null
    private var incomingFileName = ""
    private val incomingChunks = mutableMapOf<Int, ByteArray>()
    private var incomingExpected = 0
    // Controller outgoing file
    private var outgoingFileId: String? = null
    private var outgoingBytes: ByteArray? = null
    private var outgoingName = ""

    private val statsTicker = object : Runnable {
        override fun run() {
            updateStats()
            statsTick++
            // Ping every 2s, only with a live host and an uncongested
            // socket, so latency measures the network — not a frame queue.
            if (controllerWanted && hostPresent && statsTick % 2 == 0 &&
                (controllerSocket?.queueSize() ?: Long.MAX_VALUE) < 64 * 1024L
            ) {
                sendRaw(JSONObject().put("type", "ping").put("t", System.currentTimeMillis())
                    .put("rtt", latencyMs))
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        loadSettings()
        requestNotificationPermission()
        HostService.statusListener = { text -> runOnUiThread { setStatus(text) } }
        HostService.chatListener = { msg -> runOnUiThread { addLog("Chat from controller: $msg") } }
        HostService.fileOfferListener = { name, size ->
            runOnUiThread { showHostFileOfferDialog(name, size) }
        }
        mainHandler.post(statsTicker)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(downloadReceiver,
                    IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                    Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(downloadReceiver,
                    IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))
            }
        } catch (e: Exception) { /* ignore */ }
        HostService.approvalListener = { name ->
            runOnUiThread { showApprovalDialog(name) }
        }
        registerNetworkCallback()
        // First launch: ask for ALL permissions up front (checklist).
        if (!prefs().getBoolean("perm_setup_seen", false)) {
            mainHandler.postDelayed({ showPermissionChecklist(firstLaunch = true) }, 700L)
        }
        maybeGrantConsent(intent)
        checkForUpdate(manual = false)
    }

    override fun onResume() {
        super.onResume()
        // Returning from a settings page: refresh live permission status.
        refreshPermissionRows()
        refreshHealthChecklist()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        maybeGrantConsent(intent)
    }

    /** Net back / Wi-Fi<->mobile: reconnect immediately, skip backoff. */
    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    runOnUiThread {
                        if (controllerWanted && !controllerAuthFailed &&
                            controllerSocket == null && !controllerConnecting
                        ) {
                            cancelControllerReconnect()
                            controllerAttempt = 0
                            openControllerSocket()
                        }
                    }
                }
                override fun onLost(network: Network) {
                    runOnUiThread {
                        if (controllerWanted) setStatus(t(
                            "ইন্টারনেট কেটে গেছে। নেট ফিরলেই নিজে কানেক্ট হবে…",
                            "Internet lost. Will reconnect as soon as it returns…"))
                    }
                }
            }
            networkCallback = callback
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(), callback
            )
        } catch (e: Exception) { /* timer reconnect still covers it */ }
    }

    private fun maybeGrantConsent(intent: Intent?) {
        if (intent?.getBooleanExtra("grant_consent", false) == true &&
            prefs().getBoolean("host_enabled", false)
        ) {
            intent.removeExtra("grant_consent")
            mainHandler.postDelayed({ startHost() }, 400L)
        }
    }

    override fun onDestroy() {
        try {
            networkCallback?.let {
                getSystemService(ConnectivityManager::class.java)
                    .unregisterNetworkCallback(it)
            }
        } catch (e: Exception) { /* ignore */ }
        networkCallback = null
        HostService.statusListener = null
        HostService.chatListener = null
        HostService.fileOfferListener = null
        mainHandler.removeCallbacks(statsTicker)
        HostService.approvalListener = null
        try { unregisterReceiver(downloadReceiver) } catch (e: Exception) { /* ignore */ }
        cancelControllerReconnect()
        frameExecutor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Language (BN/EN for main labels) + accent
    // ------------------------------------------------------------------

    private fun lang(): String = prefs().getString("lang", "bn") ?: "bn"
    private fun t(bn: String, en: String): String = if (lang() == "en") en else bn

    private fun accentColor(): Int =
        prefs().getInt("accent", Color.parseColor("#00E5A0"))

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#16183A"))
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.parseColor("#2A2D5C"))
        }
        setPadding(dp(16), dp(12), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(0, dp(6), 0, dp(6))
        }
    }

    private fun label(text: String, size: Float = 15f, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(Color.WHITE)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
        }

    private fun smallLabel(text: String): TextView = label(text, 13f).apply {
        setTextColor(Color.parseColor("#B9BDE0"))
    }

    private fun field(hint: String, inputType: Int = InputType.TYPE_CLASS_TEXT): EditText =
        EditText(this).apply {
            this.hint = hint
            this.inputType = inputType
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8A8FB3"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F2148"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(4), 0, dp(4)) }
        }

    private fun button(text: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            background = GradientDrawable().apply {
                setColor(if (primary) accentColor() else Color.parseColor("#26295C"))
                cornerRadius = dp(12).toFloat()
            }
            setTextColor(if (primary) Color.parseColor("#06130D") else Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(4), 0, dp(4)) }
            setOnClickListener { onClick() }
        }

    private fun hugeButton(text: String, onClick: () -> Unit): Button =
        button(text, true, onClick).apply {
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(76)
            layoutParams = LinearLayout.LayoutParams(-1, dp(76)).apply {
                setMargins(0, dp(6), 0, dp(6))
            }
        }

    private fun rowButton(text: String, onClick: () -> Unit): Button =
        button(text, false, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2), dp(3), dp(2), dp(3)) }
            textSize = 13f
        }

    private fun buttonRow(vararg buttons: Button): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            for (b in buttons) addView(b)
        }

    private fun switchRow(text: String, initial: Boolean, onChange: (Boolean) -> Unit): Switch =
        Switch(this).apply {
            this.text = text
            isChecked = initial
            setTextColor(Color.WHITE)
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }

    // ------------------------------------------------------------------
    // Dashboard UI
    // ------------------------------------------------------------------

    private fun buildUi() {
        dashboardSections.clear()
        tabSections.clear()
        tabButtons.clear()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(24))
            setBackgroundColor(Color.parseColor("#0D0E26"))
        }
        fun section(view: View, tab: Int = 0): View {
            dashboardSections.add(view)
            tabSections.getOrPut(tab) { mutableListOf() }.add(view)
            root.addView(view)
            return view
        }

        // Header
        val header = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.logo_badge)
            contentDescription = "CTH Remote Support logo"
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58)).apply { setMargins(0, 0, dp(12), 0) }
        })
        val titleBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBox.addView(label("CTH Remote Support", 24f, true).apply { setPadding(0, 0, 0, 0) })
        titleBox.addView(smallLabel("v3.2.1 Pro • সব ফিচার ফ্রি • Developer: MEHEBUB HASAN SHIMUL").apply { setPadding(0, dp(2), 0, 0) })
        titleRow.addView(titleBox)
        header.addView(titleRow)
        header.addView(
            smallLabel(
                t(
                    "সহজ নিয়ম: বাসার ফোনে বড় সবুজ বাটনে চাপ দিন, কোড আর PIN দেখাবে। অন্য ফোনে ওই কোড আর PIN দিয়ে ঢুকুন।",
                    "Easy: tap the big green button on the home phone to see its code and PIN, then enter them on the other phone."
                )
            )
        )
        section(header)

        // EASY MODE — two huge buttons only. No typing on the host phone.
        val easyCard = card()
        easyCard.addView(hugeButton(t("🏠 এই ফোনে সাহায্য নিন (Host)", "🏠 Get help on this phone (Host)")) {
            showEasyHost()
        })
        easyCard.addView(hugeButton(t("🎮 অন্য ফোনে ঢুকুন (Controller)", "🎮 Enter another phone (Controller)")) {
            selectTab(1)
            setStatus(t("কোড আর PIN দিয়ে বড় Connect বাটনে চাপ দিন।",
                "Enter the code and PIN, then tap the big Connect button."))
        })
        easyHostPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        easyHostPanel!!.addView(label(t("এই নম্বর দুটো অন্য ফোনে দিন:", "Give these two numbers to the other phone:"), 18f, true))
        easyCodeView = label("", 40f, true).apply { gravity = Gravity.CENTER }
        easyPinView = label("", 40f, true).apply { gravity = Gravity.CENTER }
        easyHostPanel!!.addView(easyCodeView)
        easyHostPanel!!.addView(easyPinView)
        easyQrView = ImageView(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(280), dp(280)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(8), 0, dp(8))
            }
            contentDescription = "Pairing QR code"
        }
        easyHostPanel!!.addView(easyQrView)
        easyHostPanel!!.addView(smallLabel(t(
            "অথবা অন্য ফোনে ‘QR স্ক্যান করুন’ চেপে এই QR স্ক্যান করলেই কানেক্ট হবে।",
            "Or tap ‘Scan QR’ on the other phone and scan this QR to connect."
        )).apply { gravity = Gravity.CENTER })
        easyHostPanel!!.addView(hugeButton(t("▶ শুরু করুন", "▶ Start")) { startHost() })
        easyHostPanel!!.addView(smallLabel(t(
            "শুরু চাপলে অনুমতি চাইবে — ‘Start now / এখনই শুরু’ চাপুন। তারপর অ্যাপ নিজে পেছনে চলে যাবে।",
            "Tap Start, then allow screen sharing. The app then moves to the background by itself."
        )))
        easyHostPanel!!.addView(button(t("🔐 নতুন কোড/PIN বানান (পুরোনো QR বাতিল হবে)", "🔐 New code/PIN (old QR stops working)")) {
            rotatePin()
        })
        easyCard.addView(easyHostPanel)
        section(easyCard)

        // Status card
        val statusCard = card()
        statusCard.addView(label(t("📡 স্ট্যাটাস", "📡 Status"), 17f, true))
        statusPill = TextView(this).apply {
            text = "● " + t("প্রস্তুত", "Ready")
            textSize = 13f
            setTextColor(Color.parseColor("#06130D"))
            setPadding(dp(12), dp(7), dp(12), dp(7))
            isSingleLine = false
            maxLines = 3
            ellipsize = null
            background = GradientDrawable().apply {
                setColor(accentColor()); cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(2), 0, dp(6)) }
        }
        statusCard.addView(statusPill)
        // Animated live indicator (gentle pulse).
        ObjectAnimator.ofFloat(statusPill, "alpha", 1f, 0.55f, 1f).apply {
            duration = 1600L
            repeatCount = ObjectAnimator.INFINITE
            start()
        }
        statusView = label(t("প্রস্তুত।", "Ready."), 14f)
        statusCard.addView(statusView)
        statsView = smallLabel("")
        statusCard.addView(statsView)
        section(statusCard)

        // PRO DASHBOARD (v3.0.0, free)
        val proCard = card()
        proCard.addView(label(t("📊 Pro Dashboard", "📊 Pro Dashboard"), 17f, true))
        dashboardView = smallLabel("")
        proCard.addView(dashboardView)
        proCard.addView(smallLabel(t("Latency graph (সর্বশেষ ৩০ সেকেন্ড)", "Latency graph (last 30s)")))
        latencyGraph = BarGraphView(this).apply {
            barColor = accentColor()
            layoutParams = LinearLayout.LayoutParams(-1, dp(56)).apply { setMargins(0, dp(4), 0, dp(4)) }
            setBackgroundColor(Color.parseColor("#1F2148"))
        }
        proCard.addView(latencyGraph)
        proCard.addView(buttonRow(
            rowButton(t("🏓 Ping টেস্ট", "🏓 Ping test")) { startPingTest() },
            rowButton(t("🔄 আপডেট চেক করুন", "🔄 Check update")) { checkForUpdate(manual = true) }
        ))
        section(proCard)

        // HOST HEALTH CHECKLIST (v3.0.0)
        val healthCard = card()
        healthCard.addView(label(t("🩺 Host প্রস্তুতি চেকলিস্ট", "🩺 Host readiness checklist"), 17f, true))
        healthView = smallLabel("")
        healthCard.addView(healthView)
        healthCard.addView(buttonRow(
            rowButton("Accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            rowButton(t("Battery", "Battery")) { requestBatteryUnrestricted() },
            rowButton(t("Autostart", "Autostart")) { openAutostartSettings() }
        ))
        healthCard.addView(buttonRow(
            rowButton(t("📷 Camera", "📷 Camera")) { requestCameraPermission() },
            rowButton(t("🔔 Notification", "🔔 Notification")) { openNotificationAccess() },
            rowButton(t("🔐 Permission", "🔐 Permissions")) { showPermissionChecklist() }
        ))
        section(healthCard)

        // Connection / saved devices card
        val connCard = card()
        connCard.addView(label(t("🔗 কানেকশন ও সেভ করা ডিভাইস", "🔗 Connection & Saved Devices"), 17f, true))
        connCard.addView(smallLabel(t("কোড (৬ সংখ্যা)", "Code (6 digits)")))
        codeField = field("123456", InputType.TYPE_CLASS_NUMBER).apply { textSize = 22f }
        connCard.addView(codeField)
        connCard.addView(smallLabel(t("PIN (৪ সংখ্যা)", "PIN (4 digits)")))
        passwordField = field(
            "1234",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        ).apply { textSize = 22f }
        connCard.addView(passwordField)
        profileNameField = field(t("ডিভাইসের নাম (যেমন: বাসার ফোন)", "Device name (e.g. Home phone)"))
        connCard.addView(profileNameField)
        connCard.addView(
            buttonRow(
                rowButton(t("💾 ডিভাইস সেভ", "💾 Save device")) { saveProfile() },
                rowButton(t("📂 সেভ করা ডিভাইস", "📂 Saved devices")) { showProfiles() }
            )
        )
        connCard.addView(button(t("📖 Device Book — খুঁজুন / প্রিয় / এক-ট্যাপে কানেক্ট", "📖 Device Book — search / favorite / one-tap connect")) {
            showDeviceBook()
        })
        section(connCard)

        // Host card
        val hostCard = card()
        hostCard.addView(label(t("🏠 HOST — বাসার ফোনে", "🏠 HOST — home phone"), 17f, true))
        hostCard.addView(button(t("▶ Start Host (consent আসবে)", "▶ Start Host (consent will appear)"), true) { startHost() })
        hostCard.addView(button(t("⏹ Stop Host", "⏹ Stop Host")) {
            prefs().edit().putBoolean("host_enabled", false).apply()
            HostService.stop(this)
            setStatus(t("Host বন্ধ করা হয়েছে।", "Host stopped."))
            addLog("Host stopped")
        })
        hostCard.addView(
            buttonRow(
                rowButton("Accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                rowButton(t("Battery Unrestricted", "Battery Unrestricted")) { requestBatteryUnrestricted() }
            )
        )
        hostCard.addView(
            buttonRow(
                rowButton(t("MIUI Autostart", "MIUI Autostart")) { openAutostartSettings() },
                rowButton(t("📷 Camera permission", "📷 Camera permission")) { requestCameraPermission() }
            )
        )
        hostCard.addView(
            buttonRow(
                rowButton(t("🔔 Notification access", "🔔 Notification access")) { openNotificationAccess() },
                rowButton(t("📁 ফাইল পাঠাও (Host→Controller)", "📁 Send file (Host→Controller)")) { pickFile(REQUEST_FILE_HOST) }
            )
        )
        hostCard.addView(
            smallLabel(
                t(
                    "নোটিফিকেশন ফরওয়ার্ড: Android Settings-এ Notification access দিতে হবে এবং নিচের সেটিং ON করতে হবে (ডিফল্ট OFF)। ON থাকলে এই ফোনের নোটিফিকেশনের অ্যাপ/টাইটেল/টেক্সট/সময় Controller-এ যাবে।",
                    "Notification forwarding: enable Notification access in Android Settings AND the setting below (default OFF). When ON, this phone's notification app/title/text/time go to the controller."
                )
            )
        )
        section(hostCard)

        // Controller card
        val ctrlCard = card()
        controllerCard = ctrlCard
        ctrlCard.addView(label(t("🎮 অন্য ফোনে ঢুকুন", "🎮 Enter another phone"), 20f, true))
        ctrlCard.addView(hugeButton(t("🏠 CTH Host-এ কানেক্ট করুন", "🏠 Connect to CTH Host")) { connectToCthHost() })
        ctrlCard.addView(smallLabel(t(
            "বাসার ফোনে CTH Host অ্যাপ চালু থাকলে এই এক চাপেই কানেক্ট হবে। কোড/PIN বদলে থাকলে নিচে হাতে লিখুন বা QR স্ক্যান করুন।",
            "One tap connects if the CTH Host app is running on the home phone. If its code/PIN was changed, type them below or scan QR."
        )))
        ctrlCard.addView(smallLabel(t("বাসার ফোনের কোড (৬ সংখ্যা)", "Home phone code (6 digits)")))
        ctrlCodeField = field("123456", InputType.TYPE_CLASS_NUMBER).apply { textSize = 26f }
        ctrlCard.addView(ctrlCodeField)
        ctrlCard.addView(smallLabel(t("PIN (৪ সংখ্যা)", "PIN (4 digits)")))
        ctrlPinField = field(
            "1234",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        ).apply { textSize = 26f }
        ctrlCard.addView(ctrlPinField)
        ctrlCard.addView(hugeButton(t("📷 QR স্ক্যান করুন", "📷 Scan QR")) { startQrScan() })
        ctrlCard.addView(smallLabel(t(
            "QR স্ক্যান করলেই কোড/PIN নিজে বসে কানেক্ট হবে। না হলে নিচে হাতে লিখুন।",
            "Scanning fills the code/PIN and connects automatically. Or type them below."
        )))
        ctrlCard.addView(hugeButton(t("▶ Connect — কানেক্ট করুন", "▶ Connect")) { connectController() })
        ctrlCard.addView(hugeButton(t("🔄 আবার কানেক্ট করুন (Reconnect)", "🔄 Reconnect now")) {
            reconnectControllerNow()
        })
        ctrlCard.addView(button(t("⏹ Disconnect — বন্ধ করুন", "⏹ Disconnect")) { disconnectController() })
        diagnosticsView = smallLabel(t(
            "Diagnostics: এখনো কানেক্ট হয়নি।",
            "Diagnostics: not connected yet."))
        ctrlCard.addView(diagnosticsView)

        screenFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(-1, dp(460))
        }
        screenView = ImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        cameraView = ImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            visibility = View.GONE
        }
        exitFsButton = Button(this).apply {
            text = "✕"
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(52), dp(52), Gravity.TOP or Gravity.END)
            setOnClickListener { setFullscreen(false) }
        }
        screenFrame.addView(screenView)
        screenFrame.addView(cameraView)
        hudView = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#AA000000"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START)
        }
        screenFrame.addView(hudView)
        annotationView = AnnotationView(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        screenFrame.addView(annotationView)
        screenFrame.addView(exitFsButton)
        screenFrameIndex = ctrlCard.childCount
        ctrlCard.addView(screenFrame)
        attachTouchControl()

        // Toolbar rows
        ctrlCard.addView(buttonRow(
            rowButton("◀ Back") { sendGlobal("back") },
            rowButton("● Home") { sendGlobal("home") },
            rowButton("■ Recents") { sendGlobal("recents") },
            rowButton("🔔 Notify") { sendGlobal("notifications") }
        ))
        ctrlCard.addView(buttonRow(
            rowButton("⚙ Quick") { sendGlobal("quick_settings") },
            rowButton("🔒 Lock") { sendGlobal("lock") },
            rowButton("⏻ Power") { sendGlobal("power") },
            rowButton("⛶ Full") { setFullscreen(true) }
        ))
        ctrlCard.addView(buttonRow(
            rowButton("🔉 Vol-") { sendControlAction("volume", JSONObject().put("dir", -1)) },
            rowButton("🔊 Vol+") { sendControlAction("volume", JSONObject().put("dir", 1)) },
            rowButton(t("☀ Wake", "☀ Wake")) { sendControlAction("wake", JSONObject()) },
            rowButton("🔦 Torch") {
                torchOn = !torchOn
                sendControlAction("torch", JSONObject().put("on", torchOn))
            }
        ))
        ctrlCard.addView(buttonRow(
            rowButton(t("🔇 Mute/Unmute", "🔇 Mute/Unmute")) {
                sendControlAction("volume_mute", JSONObject())
            },
            rowButton(t("🔆 Brightness", "🔆 Brightness")) {
                sendControlAction("brightness", JSONObject())
            },
            rowButton(t("⌨️ লেখা পাঠাও", "⌨️ Type text")) { showTypeTextDialog() },
            rowButton(t("🔍 Zoom reset", "🔍 Zoom reset")) { resetZoom() }
        ))
        ctrlCard.addView(smallLabel(t(
            "স্ক্রিনে: ট্যাপ, লং-প্রেস, ড্র্যাগ/সোয়াইপ, দুই আঙুলে pinch zoom ও scroll।",
            "On screen: tap, long-press, drag/swipe, two-finger pinch zoom and scroll.")))
        ctrlCard.addView(buttonRow(
            rowButton(t("📷 Front cam", "📷 Front cam")) { setCameraMode("front") },
            rowButton(t("📷 Back cam", "📷 Back cam")) { setCameraMode("back") },
            rowButton(t("📷 Cam off", "📷 Cam off")) { setCameraMode("off") },
            rowButton(t("🖥 Screen", "🖥 Screen")) { showCameraView(false) }
        ))
        ctrlCard.addView(buttonRow(
            rowButton(t("📸 Screenshot", "📸 Screenshot")) { saveScreenshot() },
            rowButton(t("↻ Rotate?", "↻ Rotate?")) {
                sendControlAction("rotate_hint", JSONObject())
                setStatus(t(
                    "স্ক্রিন ঘোরানো বাসার ফোনের Auto-rotate-এর উপর নির্ভর করে — ওই ফোন ঘোরালে এখানেও ঘুরবে।",
                    "Rotation follows the home phone's Auto-rotate — turn that phone and this view follows."))
            },
            rowButton(t("⤢ Fit/Stretch", "⤢ Fit/Stretch")) {
                screenView.scaleType =
                    if (screenView.scaleType == ImageView.ScaleType.FIT_CENTER)
                        ImageView.ScaleType.FIT_XY else ImageView.ScaleType.FIT_CENTER
            },
            rowButton(t("📱 Apps", "📱 Apps")) {
                sendControlAction("apps", JSONObject())
                setStatus(t("Host থেকে অ্যাপের তালিকা আসছে…", "Loading app list from host…"))
            }
        ))
        ctrlCard.addView(smallLabel(t(
            "⚡ Quality: Turbo = সবচেয়ে দ্রুত (ধীর নেটে), HD = পরিষ্কার ছবি (ভালো নেটে)",
            "⚡ Quality: Turbo = fastest (slow net), HD = clearest (good net)")))
        ctrlCard.addView(buttonRow(
            rowButton(t("🚀 Turbo", "🚀 Turbo")) { sendQualityPreset(8, 35, 640) },
            rowButton(t("⚖ Balanced", "⚖ Balanced")) { sendQualityPreset(10, 45, 720) },
            rowButton(t("🖥 HD", "🖥 HD")) { sendQualityPreset(12, 60, 960) }
        ))
        ctrlCard.addView(buttonRow(
            rowButton(t("✏️ আঁকুন (Annotation)", "✏️ Annotate")) { toggleAnnotate() }.also { annotateButton = it },
            rowButton(t("🧹 আঁকা মুছুন", "🧹 Clear drawing")) { annotationView?.clearStrokes() },
            rowButton(t("🖼 আঁকাসহ Screenshot", "🖼 Annotated shot")) { saveAnnotatedScreenshot(share = false) },
            rowButton(t("↗ Share", "↗ Share")) { saveAnnotatedScreenshot(share = true) }
        ))
        ctrlCard.addView(smallLabel(t("⚡ Quick macro (Host ফোনে খুলবে)", "⚡ Quick macros (open on host)")))
        ctrlCard.addView(buttonRow(
            rowButton("Wi-Fi") { sendMacro("wifi") },
            rowButton("Bluetooth") { sendMacro("bluetooth") },
            rowButton(t("Display", "Display")) { sendMacro("display") },
            rowButton(t("Sound", "Sound")) { sendMacro("sound") }
        ))
        ctrlCard.addView(buttonRow(
            rowButton(t("📋 Clipboard পাঠাও", "📋 Send clipboard")) { showClipboardDialog() },
            rowButton(t("📥 Host clipboard আনো", "📥 Get host clipboard")) {
                sendControlAction("clipboard_get", JSONObject())
                setStatus(t("Host clipboard আনা হচ্ছে…", "Fetching host clipboard…"))
            },
            rowButton(t("📁 ফাইল পাঠাও", "📁 Send file")) { pickFile(REQUEST_FILE_CONTROLLER) },
            rowButton(t("ℹ Device info", "ℹ Device info")) { sendControlAction("info", JSONObject()) }
        ))

        // Chat
        chatField = field(t("মেসেজ লেখো (Host/Controller দুই দিকেই যাবে)", "Type a message (works both ways)"))
        ctrlCard.addView(chatField)
        ctrlCard.addView(button(t("💬 মেসেজ পাঠাও", "💬 Send message")) { sendChat() })

        ctrlCard.addView(label(t("📱 Host ডিভাইস তথ্য", "📱 Host device info"), 15f, true))
        infoView = smallLabel(t("এখনো তথ্য আসেনি। Connect করলে আসবে।", "No info yet. It arrives after connecting."))
        ctrlCard.addView(infoView)
        ctrlCard.addView(label(t("🔔 Host নোটিফিকেশন", "🔔 Host notifications"), 15f, true))
        notifView = smallLabel(
            t(
                "নোটিফিকেশন ফরওয়ার্ড চালু থাকলে এখানে দেখা যাবে।",
                "Notifications appear here when forwarding is enabled on the host."
            )
        )
        ctrlCard.addView(notifView)
        section(ctrlCard, 1)

        // Settings card
        val settingsCard = card()
        settingsCard.addView(label(t("⚙ সেটিংস", "⚙ Settings"), 17f, true))
        val fpsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val fpsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fpsBox.addView(smallLabel("FPS (1–20)"))
        fpsField = field("10", InputType.TYPE_CLASS_NUMBER)
        fpsBox.addView(fpsField)
        val qualityBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        qualityBox.addView(smallLabel(t("JPEG quality (20–90)", "JPEG quality (20–90)")))
        qualityField = field("45", InputType.TYPE_CLASS_NUMBER)
        qualityBox.addView(qualityField)
        val reconnectBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        reconnectBox.addView(smallLabel(t("Reconnect (sec)", "Reconnect (sec)")))
        reconnectField = field("1", InputType.TYPE_CLASS_NUMBER)
        reconnectBox.addView(reconnectField)
        fpsRow.addView(fpsBox, LinearLayout.LayoutParams(0, -2, 1f))
        fpsRow.addView(qualityBox, LinearLayout.LayoutParams(0, -2, 1f))
        fpsRow.addView(reconnectBox, LinearLayout.LayoutParams(0, -2, 1f))
        settingsCard.addView(fpsRow)

        resolutionButton = button("") { cycleResolution() }
        settingsCard.addView(resolutionButton)
        accentButton = button("") { cycleAccent() }
        settingsCard.addView(accentButton)
        settingsCard.addView(button(
            if (lang() == "en") "🌐 ভাষা: English → বাংলা" else "🌐 Language: বাংলা → English"
        ) {
            saveSettings()
            prefs().edit().putString("lang", if (lang() == "en") "bn" else "en").apply()
            recreateUi()
        })

        val p = prefs()
        keepAwakeSwitch = switchRow(
            t("Host keep-awake (wake lock)", "Host keep-awake (wake lock)"),
            p.getBoolean("keep_awake", true)
        ) { prefs().edit().putBoolean("keep_awake", it).apply() }
        settingsCard.addView(keepAwakeSwitch)
        autoMinimizeSwitch = switchRow(
            t("Host Start-এর পর অ্যাপ minimize (Home-এ যাবে)", "Auto-minimize host app after Start (goes to Home)"),
            p.getBoolean("auto_minimize", true)
        ) { prefs().edit().putBoolean("auto_minimize", it).apply() }
        settingsCard.addView(autoMinimizeSwitch)
        confirmControlSwitch = switchRow(
            t("কন্ট্রোলের আগে একবার confirm (Controller)", "Confirm once before control (Controller)"),
            p.getBoolean("confirm_control", false)
        ) { prefs().edit().putBoolean("confirm_control", it).apply() }
        settingsCard.addView(confirmControlSwitch)
        forwardNotifSwitch = switchRow(
            t("🔔 নোটিফিকেশন Controller-এ পাঠাও (ডিফল্ট OFF)", "🔔 Forward notifications to controller (default OFF)"),
            p.getBoolean("forward_notifications", false)
        ) { prefs().edit().putBoolean("forward_notifications", it).apply() }
        settingsCard.addView(forwardNotifSwitch)
        bootAutoSwitch = switchRow(
            t("🔄 Reboot-এর পর auto-connect (Host)", "🔄 Auto-connect after reboot (Host)"),
            p.getBoolean("boot_auto_connect", true)
        ) { prefs().edit().putBoolean("boot_auto_connect", it).apply() }
        settingsCard.addView(bootAutoSwitch)
        settingsCard.addView(smallLabel(t(
            "রিবুটের পর Host নিজে relay-তে কানেক্ট হবে (কন্ট্রোল/ক্যামেরা/নোটিফিকেশন চলবে)। স্ক্রিন দেখতে Android-এর consent একবার দিতে হবে — notification-এ ট্যাপ করলেই consent স্ক্রিন আসবে।",
            "After reboot the host auto-connects to the relay (control/camera/notifications work). Screen view still needs one Android consent tap — tap the notification to grant it."
        )))
        settingsCard.addView(label(t("⭐ Pro সেটিংস (সব ফ্রি)", "⭐ Pro settings (all free)"), 16f, true))
        settingsCard.addView(smallLabel(t("বর্তমান ভার্সন: v3.2.1 (9)", "Current version: v3.2.1 (9)")))
        settingsCard.addView(button(t("🔄 আপডেট চেক করুন (Update Center)", "🔄 Check for update (Update Center)"), true) {
            checkForUpdate(manual = true)
        })
        settingsCard.addView(smallLabel(t("আপনার নাম (Host ফোনে দেখাবে)", "Your name (shown on host phone)")))
        controllerNameField = field(t("যেমন: মেহবুব", "e.g. Mehebub"))
        controllerNameField!!.setText(p.getString("controller_name", "") ?: "")
        settingsCard.addView(controllerNameField)
        settingsCard.addView(switchRow(
            t("🎚 Auto quality (latency দেখে নিজে ঠিক হবে)", "🎚 Adaptive auto-quality"),
            p.getBoolean("auto_quality", true)
        ) { prefs().edit().putBoolean("auto_quality", it).apply() })
        settingsCard.addView(switchRow(
            t("💾 Bandwidth saver (কম ডাটা খরচ)", "💾 Bandwidth saver"),
            p.getBoolean("bandwidth_saver", false)
        ) { checked ->
            prefs().edit().putBoolean("bandwidth_saver", checked).apply()
            if (checked) applyQualityStep(0)
        })
        settingsCard.addView(switchRow(
            t("🛡 Host approval (Controller এলে অনুমতি চাইবে)", "🛡 Host session approval"),
            p.getBoolean("host_approval", false)
        ) { prefs().edit().putBoolean("host_approval", it).apply() })
        settingsCard.addView(smallLabel(t(
            "Host approval ডিফল্ট OFF, তাই বয়স্কদের সহজ ফ্লো বদলাবে না। ON করলে প্রতিটি নতুন Controller-কে Host ফোনে Approve করতে হবে।",
            "Host approval is OFF by default so the elderly flow is unchanged. When ON, each new controller must be approved on the host phone."
        )))
        settingsCard.addView(button("") { cycleIdleDisconnect() }.also { idleButton = it })
        updateIdleButton()
        settingsCard.addView(button(t(
            "🔐 সব Permission চেক করুন (চেকলিস্ট)",
            "🔐 Check all permissions (checklist)")) { showPermissionChecklist() })
        settingsCard.addView(button(t("💾 সেটিংস সেভ করো", "💾 Save settings"), true) {
            saveSettings()
            setStatus(t("সেটিংস সেভ হয়েছে।", "Settings saved."))
        })
        section(settingsCard, 2)

        // History / log card
        val logCard = card()
        logCard.addView(label(t("🕘 হিস্টরি ও লগ", "🕘 History & Log"), 17f, true))
        logCard.addView(buttonRow(
            rowButton(t("📜 লগ দেখো", "📜 View log")) { showLog() },
            rowButton(t("🗑 লগ মুছো", "🗑 Clear log")) {
                prefs().edit().remove("log").apply()
                setStatus(t("লগ মোছা হয়েছে।", "Log cleared."))
            }
        ))
        logCard.addView(
            smallLabel(
                t(
                    "নিরাপত্তা: আইকন/notification লুকানো হয় না, Android-এর স্ক্রিন-ক্যাপচার ও ক্যামেরা ইন্ডিকেটর সবসময় দেখা যাবে। যার ফোন, তার সম্মতিতেই Host চালু করো।",
                    "Safety: icon/notification are never hidden; Android screen-capture and camera indicators always show. Only start Host with the phone owner's consent."
                )
            )
        )
        section(logCard, 3)

        // REMOTE JOB TOOLS (v3.0.0, free)
        val jobCard = card()
        jobCard.addView(label(t("💼 Remote Job Tools", "💼 Remote Job Tools"), 17f, true))
        jobView = smallLabel("")
        jobCard.addView(jobView)
        jobCard.addView(smallLabel(t("ঘণ্টার রেট (৳)", "Hourly rate (BDT)")))
        rateField = field("300", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        rateField!!.setText(prefs().getString("job_rate", "300") ?: "300")
        jobCard.addView(rateField)
        jobCard.addView(buttonRow(
            rowButton(t("▶ কাজ শুরু", "▶ Start job")) { startJobTimer() },
            rowButton(t("⏸ থামান", "⏸ Pause")) { pauseJobTimer() },
            rowButton(t("🧾 বিল সারাংশ", "🧾 Bill summary")) { showBillSummary() }
        ))
        jobCard.addView(smallLabel(t("কাজের নোট", "Session notes")))
        jobNotesField = field(t("কী কাজ হলো লিখুন…", "What was done…"))
        jobNotesField!!.setText(prefs().getString("job_notes", "") ?: "")
        jobCard.addView(jobNotesField)
        jobCard.addView(buttonRow(
            rowButton(t("💾 নোট সেভ", "💾 Save notes")) {
                prefs().edit().putString("job_notes", jobNotesField?.text.toString())
                    .putString("job_rate", rateField?.text.toString()).apply()
                setStatus(t("নোট সেভ হয়েছে।", "Notes saved."))
            },
            rowButton(t("✅ Checklist", "✅ Checklist")) { showChecklist() },
            rowButton(t("📋 Template", "📋 Templates")) { showChecklistTemplates() }
        ))
        jobCard.addView(buttonRow(
            rowButton(t("↗ Audit log share", "↗ Share audit log")) { shareAuditLog() },
            rowButton(t("💾 Audit log সেভ", "💾 Save audit log")) { saveAuditLog() }
        ))
        section(jobCard, 3)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0D0E26"))
            addView(root)
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#12132E"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            elevation = dp(8).toFloat()
        }
        val tabLabels = listOf(
            "🏠 " + t("হোম", "Home"),
            "🎮 Controller",
            "⚙ " + t("সেটিংস", "Settings"),
            "🕘 " + t("হিস্টরি", "History")
        )
        tabLabels.forEachIndexed { index, text ->
            val b = Button(this).apply {
                this.text = text
                isAllCaps = false
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2), 0, dp(2), 0) }
                setOnClickListener { selectTab(index) }
            }
            tabButtons.add(b)
            bottomBar.addView(b)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0E26"))
            addView(scroll)
            addView(bottomBar)
        })
        selectTab(currentTab)
        updateResolutionButton()
        updateAccentButton()
        refreshHealthChecklist()
        refreshDashboard()
        refreshJobView()
    }

    private fun recreateUi() {
        buildUi()
        loadSettings()
        HostService.statusListener = { text -> runOnUiThread { setStatus(text) } }
    }

    private fun selectTab(tab: Int) {
        currentTab = tab
        for ((key, views) in tabSections) {
            for (v in views) v.visibility = if (key == tab) View.VISIBLE else View.GONE
        }
        tabButtons.forEachIndexed { index, b ->
            val active = index == tab
            b.background = GradientDrawable().apply {
                setColor(if (active) accentColor() else Color.parseColor("#1F2148"))
                cornerRadius = dp(12).toFloat()
            }
            b.setTextColor(if (active) Color.parseColor("#06130D") else Color.WHITE)
        }
    }

    private fun setStatus(text: String) {
        if (::statusView.isInitialized) statusView.text = text
        statusPill?.text = "● " + text
    }

    private fun updateStats() {
        if (!::statsView.isInitialized) return
        val fpsNow = framesThisSecond
        val kbNow = bytesThisSecond / 1024
        framesThisSecond = 0
        bytesThisSecond = 0
        val sessionSec =
            if (sessionStartMs > 0 && controllerWanted)
                (System.currentTimeMillis() - sessionStartMs) / 1000L else 0L
        val timer = String.format(Locale.US, "%02d:%02d:%02d",
            sessionSec / 3600, (sessionSec % 3600) / 60, sessionSec % 60)
        statsView.text =
            "Host: ${if (hostPresent) "online" else "offline"} • FPS: $fpsNow • ${kbNow} KB/s • " +
                "Latency: ${if (latencyMs >= 0) "$latencyMs ms" else "—"} • Session: $timer • Camera: $cameraMode"
        hudView?.text = if (controllerWanted)
            "⚡ ${if (latencyMs >= 0) "$latencyMs ms" else "—"} • $fpsNow FPS • ${kbNow * 8} kbps"
            else ""
        diagnosticsView?.text = t(
            "Diagnostics: ping ${if (latencyMs >= 0) "$latencyMs ms" else "—"} • FPS $fpsNow • " +
                "${kbNow * 8} kbps • dropped ${droppedFramesLocal + hostDroppedFrames} • " +
                "reconnect $reconnectCount বার • queue ${(controllerSocket?.queueSize() ?: 0L) / 1024} KB",
            "Diagnostics: ping ${if (latencyMs >= 0) "$latencyMs ms" else "—"} • FPS $fpsNow • " +
                "${kbNow * 8} kbps • dropped ${droppedFramesLocal + hostDroppedFrames} • " +
                "reconnects $reconnectCount • queue ${(controllerSocket?.queueSize() ?: 0L) / 1024} KB")
        // Latency history is appended on each real pong (see pong handler),
        // never repeated from a stale value. No pong for 5s = unknown.
        if (controllerWanted && hostPresent && lastPongMs > 0 &&
            System.currentTimeMillis() - lastPongMs > 5000L
        ) latencyMs = -1L
        // Dead-connection watchdog: host present but no pong for 15s =
        // half-open socket. Force-close so reconnect starts immediately.
        if (controllerWanted && hostPresent && controllerSocket != null &&
            lastPongMs > 0 && System.currentTimeMillis() - lastPongMs > 15000L
        ) {
            lastPongMs = 0L
            addLog("Watchdog: no pong 15s, forcing reconnect")
            try { controllerSocket?.cancel() } catch (e: Exception) { /* ignore */ }
            controllerSocket = null
            controllerConnecting = false
            hostPresent = false
            scheduleControllerReconnect()
        }
        if (sessionStartMs > 0 && controllerWanted &&
            System.currentTimeMillis() - lastStatsCheckpointMs > 30000L
        ) {
            lastStatsCheckpointMs = System.currentTimeMillis()
            finalizeSessionStats()
        }
        refreshDashboard()
        refreshJobView()
        maybeAutoQuality(fpsNow, kbNow)
        maybeIdleDisconnect()
        if (controllerReconnectScheduled && reconnectDeadlineMs > 0) {
            val remain = ((reconnectDeadlineMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            setStatus(t("ইন্টারনেট কেটে গেছে। ${remain} সেকেন্ড পরে নিজে আবার কানেক্ট হবে…",
                "Connection lost. Reconnecting in ${remain}s…"))
        }
    }

    // ------------------------------------------------------------------
    // Settings, profiles, log
    // ------------------------------------------------------------------

    private fun prefs() = getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun loadSettings() {
        val p = prefs()
        // Migration: server link is built-in now; erase any old saved value
        // and strip it from saved device profiles so it never shows in UI.
        if (p.contains("server")) p.edit().remove("server").apply()
        try {
            val profiles = profilesJson()
            var changed = false
            val keys = profiles.keys()
            while (keys.hasNext()) {
                val profile = profiles.optJSONObject(keys.next()) ?: continue
                if (profile.has("server")) { profile.remove("server"); changed = true }
            }
            if (changed) p.edit().putString("profiles", profiles.toString()).apply()
        } catch (e: Exception) { /* ignore */ }
        // v3.2.0 fast profile migration (once): 720px, JPEG 45, 10 FPS,
        // 1s first reconnect — the old defaults queued seconds of video.
        if (!p.getBoolean("v31_fast_defaults", false)) {
            p.edit().putInt("fps", 10).putInt("quality", 45)
                .putInt("reconnect_sec", 1).putInt("max_width", 720)
                .putBoolean("v31_fast_defaults", true).apply()
        }
        // v3.2.0 leaner default: Turbo 640px / JPEG 38 / 8 FPS.
        if (!p.getBoolean("v32_turbo_defaults", false)) {
            p.edit().putInt("fps", 8).putInt("quality", 38)
                .putInt("max_width", 640)
                .putBoolean("v32_turbo_defaults", true).apply()
        }
        codeField.setText(p.getString("code", ""))
        passwordField.setText(p.getString("password", ""))
        if (::ctrlCodeField.isInitialized) ctrlCodeField.setText(p.getString("code", ""))
        if (::ctrlPinField.isInitialized) ctrlPinField.setText(p.getString("password", ""))
        fpsField.setText(p.getInt("fps", 8).toString())
        qualityField.setText(p.getInt("quality", 38).toString())
        reconnectField.setText(p.getInt("reconnect_sec", 1).toString())
    }

    private fun saveSettings() {
        prefs().edit()
            .putString("code", codeField.text.toString().trim())
            .putString("password", passwordField.text.toString())
            .putInt("fps", (fpsField.text.toString().toIntOrNull() ?: 10).coerceIn(1, 20))
            .putInt("quality", (qualityField.text.toString().toIntOrNull() ?: 45).coerceIn(20, 90))
            .putInt("reconnect_sec", (reconnectField.text.toString().toIntOrNull() ?: 1).coerceIn(1, 30))
            .putString("controller_name", controllerNameField?.text?.toString()?.trim() ?: prefs().getString("controller_name", ""))
            .apply()
    }

    private fun validateInputs(): Boolean {
        val code = codeField.text.toString().trim()
        val password = passwordField.text.toString()
        when {
            code.length < 6 -> {
                setStatus(t("কোড ৬ সংখ্যার দিন।", "Enter the 6-digit code."))
                return false
            }
            password.length < 4 -> {
                setStatus(t("PIN ৪ সংখ্যার দিন।", "Enter the 4-digit PIN."))
                return false
            }
        }
        saveSettings()
        return true
    }

    private fun resolution(): Int = prefs().getInt("max_width", 640)

    private fun updateResolutionButton() {
        if (::resolutionButton.isInitialized) {
            resolutionButton.text =
                t("🖼 Resolution: ${resolution()}px (বদলাতে চাপো)", "🖼 Resolution: ${resolution()}px (tap to change)")
        }
    }

    private fun cycleResolution() {
        val options = listOf(480, 720, 960, 1080)
        val next = options[(options.indexOf(resolution()) + 1) % options.size]
        prefs().edit().putInt("max_width", next).apply()
        updateResolutionButton()
    }

    private fun updateAccentButton() {
        if (::accentButton.isInitialized) {
            accentButton.text = t("🎨 Accent color বদলাও", "🎨 Change accent color")
        }
    }

    private fun cycleAccent() {
        val colors = listOf("#00E5A0", "#00C2FF", "#B388FF", "#FFC400", "#FF6E9A")
        val current = accentColor()
        val idx = colors.indexOfFirst { Color.parseColor(it) == current }
        val next = colors[(idx + 1) % colors.size]
        saveSettings()
        prefs().edit().putInt("accent", Color.parseColor(next)).apply()
        recreateUi()
    }

    private fun profilesJson(): JSONObject =
        try { JSONObject(prefs().getString("profiles", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }

    private fun saveProfile() {
        val name = profileNameField.text.toString().trim()
        if (name.isEmpty()) {
            setStatus(t("আগে ডিভাইসের নাম দাও।", "Enter a device name first."))
            return
        }
        if (!validateInputs()) return
        val profiles = profilesJson()
        val existing = profiles.optJSONObject(name) ?: JSONObject()
        existing.put("code", codeField.text.toString().trim())
            .put("password", passwordField.text.toString())
        profiles.put(name, existing)
        prefs().edit().putString("profiles", profiles.toString()).apply()
        addLog("Saved device profile: $name")
        setStatus(t("ডিভাইস সেভ হয়েছে: $name", "Device saved: $name"))
    }

    private fun showProfiles() {
        val profiles = profilesJson()
        val names = mutableListOf<String>()
        val keys = profiles.keys()
        while (keys.hasNext()) names.add(keys.next())
        if (names.isEmpty()) {
            setStatus(t("কোনো সেভ করা ডিভাইস নেই।", "No saved devices."))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(t("সেভ করা ডিভাইস", "Saved devices"))
            .setItems(names.toTypedArray()) { _, which ->
                val name = names[which]
                val profile = profiles.optJSONObject(name) ?: return@setItems
                codeField.setText(profile.optString("code"))
                passwordField.setText(profile.optString("password"))
                if (::ctrlCodeField.isInitialized) ctrlCodeField.setText(profile.optString("code"))
                if (::ctrlPinField.isInitialized) ctrlPinField.setText(profile.optString("password"))
                profileNameField.setText(name)
                saveSettings()
                setStatus(t("ডিভাইস লোড হয়েছে: $name", "Device loaded: $name"))
            }
            .setNeutralButton(t("মুছো…", "Delete…")) { _, _ -> showDeleteProfile(names) }
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .show()
    }

    private fun showDeleteProfile(names: List<String>) {
        AlertDialog.Builder(this)
            .setTitle(t("কোন ডিভাইস মুছবে?", "Delete which device?"))
            .setItems(names.toTypedArray()) { _, which ->
                val profiles = profilesJson()
                profiles.remove(names[which])
                prefs().edit().putString("profiles", profiles.toString()).apply()
                setStatus(t("মোছা হয়েছে: ${names[which]}", "Deleted: ${names[which]}"))
            }
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .show()
    }

    private fun addLog(entry: String) {
        try {
            val time = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            val array = try {
                JSONArray(prefs().getString("log", "[]") ?: "[]")
            } catch (e: Exception) { JSONArray() }
            array.put("[$time] $entry")
            while (array.length() > 100) array.remove(0)
            prefs().edit().putString("log", array.toString()).apply()
        } catch (e: Exception) { /* ignore */ }
    }

    private fun showLog() {
        val array = try {
            JSONArray(prefs().getString("log", "[]") ?: "[]")
        } catch (e: Exception) { JSONArray() }
        val lines = mutableListOf<String>()
        for (i in array.length() - 1 downTo 0) lines.add(array.optString(i))
        AlertDialog.Builder(this)
            .setTitle(t("হিস্টরি ও লগ", "History & Log"))
            .setMessage(if (lines.isEmpty()) t("লগ খালি।", "Log is empty.") else lines.joinToString("\n"))
            .setPositiveButton("OK", null)
            .show()
    }

    // ------------------------------------------------------------------
    // Host
    // ------------------------------------------------------------------

    /** Elderly-simple host: reuse saved 6-digit code + 4-digit PIN, or
     *  generate them once. No typing needed on the host phone. */
    private fun showEasyHost() {
        val p = prefs()
        var code = p.getString("code", "").orEmpty()
        var pin = p.getString("password", "").orEmpty()
        val random = java.security.SecureRandom()
        if (!(code.length == 6 && code.all { it.isDigit() })) {
            code = String.format(Locale.US, "%06d", random.nextInt(1000000))
        }
        if (!(pin.length == 4 && pin.all { it.isDigit() })) {
            pin = String.format(Locale.US, "%04d", random.nextInt(10000))
        }
        codeField.setText(code)
        passwordField.setText(pin)
        if (::ctrlCodeField.isInitialized) ctrlCodeField.setText(code)
        if (::ctrlPinField.isInitialized) ctrlPinField.setText(pin)
        p.edit().putString("code", code).putString("password", pin).apply()
        easyCodeView?.text = t("কোড: ", "Code: ") + code
        easyPinView?.text = "PIN: " + pin
        easyQrView?.setImageBitmap(makeQrBitmap(code, pin))
        easyHostPanel?.visibility = View.VISIBLE
        setStatus(t("কোড আর PIN অন্য ফোনে দিন, তারপর বড় ‘শুরু করুন’ বাটনে চাপ দিন।",
            "Give the code and PIN to the other phone, then tap the big Start button."))
    }

    private fun makeQrBitmap(code: String, pin: String): Bitmap? {
        return try {
            val payload = "cthremote://pair?code=$code&pin=$pin"
            val hints = mapOf(EncodeHintType.MARGIN to 2)
            val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 640, 640, hints)
            val bitmap = Bitmap.createBitmap(640, 640, Bitmap.Config.RGB_565)
            for (x in 0 until 640) {
                for (y in 0 until 640) {
                    bitmap.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            bitmap
        } catch (e: Exception) {
            null
        }
    }

    private fun startQrScan() {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, QrScannerActivity::class.java), REQUEST_QR_SCAN)
        } catch (e: Exception) {
            setStatus(t("QR স্ক্যানার খোলা যায়নি। কোড/PIN হাতে লিখুন।",
                "Could not open QR scanner. Type the code/PIN manually."))
        }
    }

    private fun handleQrText(text: String) {
        val uri = try { Uri.parse(text.trim()) } catch (e: Exception) { null }
        val code = uri?.getQueryParameter("code").orEmpty()
        val pin = uri?.getQueryParameter("pin").orEmpty()
        if (uri?.scheme != "cthremote" || code.length < 6 || pin.length < 4 ||
            !code.all { it.isDigit() } || !pin.all { it.isDigit() }
        ) {
            setStatus(t("এটা এই অ্যাপের QR নয়। বাসার ফোনের QR আবার স্ক্যান করুন।",
                "This is not this app's QR. Scan the home phone QR again."))
            return
        }
        codeField.setText(code)
        passwordField.setText(pin)
        if (::ctrlCodeField.isInitialized) ctrlCodeField.setText(code)
        if (::ctrlPinField.isInitialized) ctrlPinField.setText(pin)
        saveSettings()
        selectTab(1)
        addLog("QR scanned, auto-connecting")
        setStatus(t("QR পাওয়া গেছে ✅ কানেক্ট হচ্ছে…", "QR found ✅ Connecting…"))
        if (controllerSocket != null || controllerConnecting) {
            disconnectController()
            connectController()
        } else {
            connectController()
        }
    }

    private fun startHost() {
        if (!validateInputs()) return
        requestNotificationPermission()
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQUEST_CAPTURE -> {
                if (resultCode != RESULT_OK || data == null) {
                    setStatus(t("Screen-capture consent দেওয়া হয়নি, Host চালু হয়নি।",
                        "Screen-capture consent not granted; host not started."))
                    return
                }
                HostService.start(
                    context = this,
                    resultCode = resultCode,
                    data = data,
                    serverUrl = HostService.SERVER_URL,
                    code = codeField.text.toString().trim(),
                    password = passwordField.text.toString(),
                    fps = fpsField.text.toString().toIntOrNull() ?: 8,
                    quality = qualityField.text.toString().toIntOrNull() ?: 38,
                    maxWidth = resolution(),
                    reconnectSec = reconnectField.text.toString().toIntOrNull() ?: 1,
                    keepAwake = prefs().getBoolean("keep_awake", true)
                )
                prefs().edit().putBoolean("host_enabled", true).apply()
                addLog("Host started")
                setStatus(t(
                    "Host চালু হচ্ছে… notification-এ Stop থাকবে।",
                    "Host starting… Stop is in the notification."
                ))
                if (prefs().getBoolean("auto_minimize", true)) {
                    // App UI goes to Home; session stays visible in notification.
                    mainHandler.postDelayed({
                        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                        home.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        try { startActivity(home) } catch (e: Exception) { moveTaskToBack(true) }
                    }, 800L)
                }
            }
            REQUEST_QR_SCAN -> {
                if (resultCode == RESULT_OK) {
                    val text = data?.getStringExtra("qr_text").orEmpty()
                    if (text.isNotBlank()) handleQrText(text)
                } else if (data?.getStringExtra("qr_error") == "camera_denied") {
                    setStatus(t("ক্যামেরার অনুমতি দেওয়া হয়নি। অনুমতি দিন, অথবা কোড/PIN হাতে লিখুন।",
                        "Camera permission denied. Allow it, or type the code/PIN manually."))
                }
            }
            REQUEST_FILE_CONTROLLER, REQUEST_FILE_HOST -> {
                if (resultCode != RESULT_OK || data?.data == null) return
                handlePickedFile(data.data!!, requestCode == REQUEST_FILE_HOST)
            }
        }
    }

    // ------------------------------------------------------------------
    // Permission setup (first launch + Settings re-open)
    // ------------------------------------------------------------------

    private fun notificationGranted(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun cameraGranted(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun notificationAccessGranted(): Boolean {
        val listeners = Settings.Secure.getString(
            contentResolver, "enabled_notification_listeners") ?: ""
        return listeners.contains(packageName)
    }

    private fun batteryUnrestricted(): Boolean =
        getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(packageName)

    private fun installAppsGranted(): Boolean =
        Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()

    private fun refreshPermissionRows() {
        val rows = permissionRows ?: return
        for ((view, check) in rows) {
            val ok = try { check() } catch (e: Exception) { false }
            val base = view.tag as? String ?: view.text.toString()
            view.text = (if (ok) "✅ " else "❌ ") + base
        }
    }

    /**
     * Bengali checklist of every permission. Runtime ones (notifications,
     * camera) are requested by popup; special-access ones Android only
     * grants from Settings, so each row opens the right page and status
     * refreshes on return. Skipping never blocks app use.
     * Note: this app does not use "display over other apps", so it is
     * not requested. Screen-capture consent is per-session (Android
     * rule) and is asked at Host Start.
     */
    private fun showPermissionChecklist(firstLaunch: Boolean = false) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        container.addView(smallLabel(t(
            "সব permission একবারে দিয়ে রাখলে পরে ঝামেলা হবে না। যেকোনোটা বাদ দিলেও অ্যাপ চলবে। " +
                "স্ক্রিন শেয়ারের অনুমতি Android-এর নিয়মে Host শুরু করার সময় প্রতিবার চাইবে।",
            "Granting everything once avoids trouble later. Skipping any item still lets the app run. " +
                "Screen-share consent is asked at Host start (Android rule).")))
        val rows = mutableListOf<Pair<TextView, () -> Boolean>>()
        fun row(labelText: String, check: () -> Boolean, action: () -> Unit) {
            val view = label(labelText, 15f).apply {
                tag = labelText
                setPadding(dp(6), dp(10), dp(6), dp(10))
                setOnClickListener { action() }
            }
            rows.add(view to check)
            container.addView(view)
        }
        row(t("নোটিফিকেশন (session চলার খবর দেখাতে)", "Notifications (session status)"),
            { notificationGranted() }) { requestNotificationPermission() }
        row(t("ক্যামেরা (QR স্ক্যান + Host ক্যামেরা)", "Camera (QR scan + host camera)"),
            { cameraGranted() }) { requestCameraPermission() }
        row(t("Accessibility — CTH Remote Support Control ON করুন (কন্ট্রোলের জন্য)",
            "Accessibility — turn ON CTH Remote Support Control (for control)"),
            { RemoteAccessibilityService.isEnabled() }) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) { openAppSettings() }
        }
        row(t("Notification access (Host নোটিফিকেশন পাঠাতে চাইলে)",
            "Notification access (to forward host notifications)"),
            { notificationAccessGranted() }) { openNotificationAccess() }
        row(t("Battery Unrestricted (Host পেছনে চলতে)", "Battery Unrestricted (host in background)"),
            { batteryUnrestricted() }) { requestBatteryUnrestricted() }
        row(t("অজানা অ্যাপ ইনস্টল (অ্যাপের ভেতর আপডেটের জন্য)",
            "Install unknown apps (for in-app updates)"),
            { installAppsGranted() }) {
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    startActivity(Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")))
                } else openAppSettings()
            } catch (e: Exception) { openAppSettings() }
        }
        row(t("MIUI Autostart ON করুন (Xiaomi ফোনে; অ্যাপ থেকে যাচাই হয় না)",
            "MIUI Autostart ON (Xiaomi; cannot be verified from app)"),
            { false }) { openAutostartSettings() }
        permissionRows = rows
        val scroll = ScrollView(this).apply { addView(container) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(t("🔐 সব Permission সেটআপ", "🔐 Permission setup"))
            .setView(scroll)
            .setPositiveButton(t("সব permission দিন", "Grant all")) { _, _ ->
                // Sequential runtime popups; special-access rows above
                // open their Settings pages one by one.
                val wanted = mutableListOf<String>()
                if (!notificationGranted() && Build.VERSION.SDK_INT >= 33) {
                    wanted.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (!cameraGranted()) wanted.add(Manifest.permission.CAMERA)
                if (wanted.isNotEmpty()) {
                    requestPermissions(wanted.toTypedArray(), 9)
                }
                prefs().edit().putBoolean("perm_setup_seen", true).apply()
                setStatus(t(
                    "বাকি permission-গুলোর জন্য সেটিংস → 🔐 Permission চেকলিস্ট থেকে একটা একটা করে ON করুন।",
                    "For the rest, open Settings → 🔐 Permission checklist and enable them one by one."))
            }
            .setNegativeButton(t("পরে করবো", "Later")) { _, _ ->
                prefs().edit().putBoolean("perm_setup_seen", true).apply()
            }
            .setOnDismissListener {
                if (firstLaunch) {
                    prefs().edit().putBoolean("perm_setup_seen", true).apply()
                }
            }
            .create()
        dialog.show()
        refreshPermissionRows()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
    }

    private fun requestCameraPermission() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            setStatus(t("Camera permission ইতিমধ্যে দেওয়া আছে।", "Camera permission already granted."))
            return
        }
        requestPermissions(arrayOf(Manifest.permission.CAMERA), 8)
        setStatus(t(
            "Camera permission দিলে Controller থেকে front/back ক্যামেরা দেখা যাবে। চলার সময় Android ক্যামেরা ইন্ডিকেটর দেখাবে।",
            "Grant camera permission to allow front/back camera view from controller. Android shows its camera indicator while streaming."
        ))
    }

    private fun openNotificationAccess() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            setStatus(t(
                "তালিকা থেকে CTH Remote Support Notifications ON করো, তারপর সেটিংসে ফরওয়ার্ড ON করো।",
                "Enable CTH Remote Support Notifications, then turn forwarding ON in Settings."
            ))
        } catch (e: Exception) {
            setStatus(t("Notification access স্ক্রিন খোলা যায়নি।", "Could not open notification access settings."))
        }
    }

    private fun requestBatteryUnrestricted() {
        val power = getSystemService(PowerManager::class.java)
        if (power.isIgnoringBatteryOptimizations(packageName)) {
            setStatus(t("Battery already Unrestricted আছে।", "Battery already Unrestricted."))
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) { openAppSettings() }
    }

    private fun openAutostartSettings() {
        val miuiIntent = Intent().apply {
            component = ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        }
        try {
            startActivity(miuiIntent)
            setStatus(t("তালিকা থেকে CTH Remote Support-এর Autostart ON করো।",
                "Turn ON Autostart for CTH Remote Support."))
        } catch (e: Exception) {
            openAppSettings()
        }
    }

    private fun openAppSettings() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        )
    }

    private fun showHostFileOfferDialog(name: String, size: Long) {
        AlertDialog.Builder(this)
            .setTitle(t("ফাইল আসছে", "Incoming file"))
            .setMessage("$name (${size / 1024} KB)\n" +
                t("Accept করলে Downloads-এ সেভ হবে।", "Accept to save to Downloads."))
            .setPositiveButton(t("Accept", "Accept")) { _, _ -> HostService.instance?.acceptIncomingFile() }
            .setNegativeButton(t("Reject", "Reject")) { _, _ -> HostService.instance?.rejectIncomingFile() }
            .show()
    }

    // ------------------------------------------------------------------
    // Controller
    // ------------------------------------------------------------------

    private fun cancelControllerReconnect() {
        controllerReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        controllerReconnectRunnable = null
        controllerReconnectScheduled = false
        reconnectDeadlineMs = 0L
    }

    private fun connectToCthHost() {
        if (controllerSocket != null || controllerConnecting) disconnectController()
        useCthHostPreset = true
        setStatus(t("🏠 CTH Host-এ কানেক্ট হচ্ছে…", "🏠 Connecting to CTH Host…"))
        addLog("One-tap CTH Host connect")
        connectControllerInternal()
    }

    private fun connectController() {
        useCthHostPreset = false
        connectControllerInternal()
    }

    private fun connectControllerInternal() {
        if (controllerConnecting || controllerSocket != null) {
            setStatus(t("কানেক্ট হচ্ছে… একটু অপেক্ষা করুন।", "Connecting… please wait."))
            return
        }
        // Manual/QR connect supersedes any pending auto-reconnect so we
        // never end up with two controller sockets racing each other.
        cancelControllerReconnect()
        if (!useCthHostPreset) {
            // Big Controller fields are the source of truth for connecting.
            if (::ctrlCodeField.isInitialized && ctrlCodeField.text.toString().isNotBlank()) {
                codeField.setText(ctrlCodeField.text.toString().trim())
            }
            if (::ctrlPinField.isInitialized && ctrlPinField.text.toString().isNotBlank()) {
                passwordField.setText(ctrlPinField.text.toString())
            }
            if (!validateInputs()) return
        }
        controllerWanted = true
        controllerAuthFailed = false
        controllerAttempt = 0
        controlConfirmed = false
        sessionStartMs = 0L
        sessionBytesTotal = 0L
        sessionStatsCounted = false
        sessionAccountedSec = 0L
        sessionAccountedBytes = 0L
        lastStatsCheckpointMs = System.currentTimeMillis()
        latencyMs = -1L
        lastPongMs = 0L
        lastActivityMs = System.currentTimeMillis()
        addLog("Controller connecting")
        openControllerSocket()
    }

    private fun disconnectController() {
        finalizeSessionStats()
        controllerWanted = false
        controllerAuthFailed = false
        controllerConnecting = false
        cancelControllerReconnect()
        sessionStartMs = 0L
        controllerGeneration++
        hostPresent = false
        try { controllerSocket?.close(1000, "controller disconnected") } catch (e: Exception) { /* ignore */ }
        controllerSocket = null
        setStatus(t("কানেকশন বন্ধ করা হয়েছে।", "Disconnected."))
        addLog("Controller disconnected")
    }

    private fun reconnectControllerNow() {
        if (!useCthHostPreset) {
            if (::ctrlCodeField.isInitialized && ctrlCodeField.text.toString().isNotBlank()) {
                codeField.setText(ctrlCodeField.text.toString().trim())
            }
            if (::ctrlPinField.isInitialized && ctrlPinField.text.toString().isNotBlank()) {
                passwordField.setText(ctrlPinField.text.toString())
            }
            if (!validateInputs()) return
        }
        controllerWanted = true
        controllerAuthFailed = false
        controllerAttempt = 0
        cancelControllerReconnect()
        controllerGeneration++
        try { controllerSocket?.cancel() } catch (e: Exception) { /* ignore */ }
        controllerSocket = null
        controllerConnecting = false
        wakingServer = false
        hostPresent = false
        setStatus(t("আবার কানেক্ট করা হচ্ছে…", "Reconnecting…"))
        openControllerSocket()
    }

    private fun openControllerSocket() {
        if (!controllerWanted || controllerAuthFailed) return
        if (controllerConnecting || controllerSocket != null || wakingServer) return
        // Render free tier sleeps; wake it patiently (30-60s) with clear
        // status instead of failing every 10s. Skip if authed recently.
        if (System.currentTimeMillis() - lastAuthOkMs > 10 * 60_000L) {
            wakingServer = true
            setStatus(t(
                "সার্ভার জাগছে… প্রথমবার ৩০–৬০ সেকেন্ড লাগতে পারে, অপেক্ষা করুন। বার বার বাটন চাপবেন না।",
                "Waking the server… first time can take 30-60s, please wait."))
            val wakeGeneration = controllerGeneration
            Thread {
                try {
                    val healthUrl = HostService.SERVER_URL
                        .replaceFirst("wss://", "https://")
                        .replaceFirst("ws://", "http://") + "/health"
                    wakeClient.newCall(Request.Builder().url(healthUrl).build())
                        .execute().use { /* any response = awake */ }
                } catch (e: Exception) { /* still try socket */ }
                runOnUiThread {
                    wakingServer = false
                    if (controllerWanted && !controllerAuthFailed &&
                        wakeGeneration == controllerGeneration &&
                        controllerSocket == null && !controllerConnecting
                    ) openControllerSocketInternal()
                }
            }.apply { isDaemon = true; name = "ctrl-wake"; start() }
            return
        }
        openControllerSocketInternal()
    }

    private fun openControllerSocketInternal() {
        if (!controllerWanted || controllerAuthFailed) return
        if (controllerConnecting || controllerSocket != null) return
        controllerConnecting = true
        val myGeneration = ++controllerGeneration
        val request = Request.Builder().url(HostService.SERVER_URL).build()
        setStatus(t("কানেক্ট হচ্ছে…", "Connecting…"))
        controllerSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (myGeneration != controllerGeneration) return
                // Do NOT reset the attempt counter here: resetting before
                // auth is what hammered the relay into rate-limiting.
                ws.send(
                    JSONObject().put("type", "auth").put("role", "controller")
                        .put("code", effectiveCode())
                        .put("password", effectivePin()).toString()
                )
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (myGeneration != controllerGeneration) return
                val data = bytes.toByteArray()
                if (data.isEmpty()) return
                // First byte: 1 = screen frame, 2 = camera frame.
                val kind = data[0]
                val jpeg = if (kind == HostService.FRAME_SCREEN || kind == HostService.FRAME_CAMERA)
                    data.copyOfRange(1, data.size) else data
                framesThisSecond++
                bytesThisSecond += data.size
                sessionBytesTotal += data.size
                lastActivityMs = System.currentTimeMillis()
                submitFrame(kind, jpeg)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (myGeneration != controllerGeneration) return
                val json = try { JSONObject(text) } catch (e: Exception) { return }
                runOnUiThread { handleControllerMessage(json) }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (myGeneration != controllerGeneration) return
                controllerConnecting = false
                if (controllerSocket === ws) controllerSocket = null
                hostPresent = false
                scheduleControllerReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (myGeneration != controllerGeneration) return
                controllerConnecting = false
                if (controllerSocket === ws) controllerSocket = null
                hostPresent = false
                scheduleControllerReconnect()
            }
        })
    }

    /** Latest-frame-only JPEG decode on a background thread. */
    private fun submitFrame(kind: Byte, jpeg: ByteArray) {
        synchronized(frameLock) {
            if (pendingFrame != null) droppedFramesLocal++
            pendingFrame = kind to jpeg
            if (frameWorkerRunning) return
            frameWorkerRunning = true
        }
        try {
            frameExecutor.execute {
                while (true) {
                    val frame = synchronized(frameLock) {
                        val next = pendingFrame
                        pendingFrame = null
                        if (next == null) frameWorkerRunning = false
                        next
                    } ?: break
                    val bitmap = try {
                        BitmapFactory.decodeByteArray(frame.second, 0, frame.second.size)
                    } catch (e: Exception) { null } ?: continue
                    runOnUiThread {
                        if (frame.first == HostService.FRAME_CAMERA) {
                            cameraView.setImageBitmap(bitmap)
                            showCameraView(true)
                        } else {
                            lastBitmap = bitmap
                            screenView.setImageBitmap(bitmap)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            synchronized(frameLock) { frameWorkerRunning = false }
        }
    }

    private fun scheduleControllerReconnect() {
        if (!controllerWanted || controllerAuthFailed || controllerReconnectScheduled) return
        controllerReconnectScheduled = true
        controllerAttempt++
        reconnectCount++
        // Fast first retry (~1s), then 2/4/8/16 capped 20s + jitter.
        val base = (reconnectField.text.toString().toIntOrNull() ?: 1).coerceIn(1, 30)
        val delaySec = min(20L, base.toLong() shl min(controllerAttempt - 1, 4))
        val delayMs = delaySec * 1000L + (Math.random() * 500).toLong()
        val scheduledGeneration = controllerGeneration
        reconnectDeadlineMs = System.currentTimeMillis() + delayMs
        runOnUiThread {
            setStatus(t(
                "ইন্টারনেট কেটে গেছে। ${delaySec} সেকেন্ড পরে নিজে আবার কানেক্ট হবে…",
                "Connection lost. Reconnecting automatically in ${delaySec}s…"
            ))
        }
        val runnable = Runnable {
            controllerReconnectScheduled = false
            controllerReconnectRunnable = null
            reconnectDeadlineMs = 0L
            if (controllerWanted && !controllerAuthFailed &&
                scheduledGeneration == controllerGeneration
            ) openControllerSocket()
        }
        controllerReconnectRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun handleControllerMessage(json: JSONObject) {
        when (json.optString("type")) {
            "auth_ok" -> {
                controllerConnecting = false
                lastAuthOkMs = System.currentTimeMillis()
                controllerAttempt = 0
                cancelControllerReconnect()
                if (sessionStartMs == 0L) {
                    sessionStartMs = System.currentTimeMillis()
                    val p = prefs()
                    p.edit()
                        .putInt("stat_sessions", p.getInt("stat_sessions", 0) + 1)
                        .putLong("stat_last_session", sessionStartMs)
                        .apply()
                    markDeviceConnected(effectiveCode())
                }
                sendRaw(JSONObject().put("type", "control").put("action", "hello")
                    .put("name", controllerDisplayName()))
                // Push the fast profile so an old host setting cannot queue
                // seconds of video. Bandwidth saver keeps its low step.
                if (prefs().getBoolean("bandwidth_saver", false)) applyQualityStep(0)
                else if (prefs().getBoolean("auto_quality", true)) applyQualityStep(0)
                setStatus(t("কানেক্ট হয়েছে ✅ বাসার ফোনের স্ক্রিন আসছে…",
                    "Connected ✅ Waiting for the home phone screen…"))
            }
            "peer" -> {
                hostPresent = json.optBoolean("present", false)
                setStatus(
                    if (hostPresent) t("বাসার ফোন কানেক্ট আছে ✅ স্ক্রিন দেখা যাচ্ছে।", "Home phone connected ✅")
                    else t("বাসার ফোন এখনো চালু হয়নি। ওই ফোনে ‘শুরু করুন’ চাপতে বলুন।",
                        "Home phone not started yet. Ask them to tap Start.")
                )
                addLog(if (hostPresent) "Host online" else "Host offline")
                if (hostPresent) {
                    if (prefs().getBoolean("bandwidth_saver", false)) applyQualityStep(0)
                    else if (prefs().getBoolean("auto_quality", true)) applyQualityStep(0)
                }
            }
            "error" -> {
                if (json.optString("code") == "role_taken") {
                    // Old relay holding a stale socket: brief retry; the new
                    // relay replaces stale sockets on correct PIN.
                    controllerConnecting = false
                    setStatus(t("আগের কানেকশন বন্ধ হচ্ছে, আবার চেষ্টা হচ্ছে…",
                        "Previous connection is closing, retrying…"))
                    addLog("Controller role_taken, retrying")
                    try { controllerSocket?.close(1000, "role taken retry") } catch (e: Exception) { /* ignore */ }
                    controllerSocket = null
                    scheduleControllerReconnect()
                    return
                }
                // Auth errors: STOP the reconnect loop and wait for the
                // user. Retrying wrong credentials is what caused the
                // 'Too many failed attempts' lockout.
                finalizeSessionStats()
                controllerAuthFailed = true
                controllerWanted = false
                controllerConnecting = false
                sessionStartMs = 0L
                val msg = when (json.optString("code")) {
                    "wrong_pin", "invalid" -> t(
                        "কোড বা PIN ভুল, আবার দেখে দিন। বাসার ফোনে দেখানো কোড আর PIN হুবহু বসান।",
                        "Wrong code or PIN. Copy them exactly from the home phone.")
                    "rate_limited" -> t(
                        "অনেকবার ভুল PIN দেওয়া হয়েছে। একটু অপেক্ষা করে সঠিক PIN দিন।",
                        "Too many wrong PINs. Wait a bit, then enter the correct PIN.")
                    else -> json.optString("message", t("কানেকশন সমস্যা।", "Connection problem."))
                }
                setStatus(msg)
                addLog("Controller auth error: " + json.optString("code"))
                try { controllerSocket?.close(1000, "auth error") } catch (e: Exception) { /* ignore */ }
                controllerSocket = null
            }
            "clipboard" -> {
                val text = json.optString("text")
                if (text.isNotEmpty()) {
                    try {
                        val clipboard = getSystemService(ClipboardManager::class.java)
                        clipboard.setPrimaryClip(ClipData.newPlainText("CTH Remote Support", text))
                        setStatus(t(
                            "📥 Host clipboard এই ফোনে কপি হয়েছে: ${text.take(80)}",
                            "📥 Host clipboard copied to this phone: ${text.take(80)}"))
                    } catch (e: Exception) {
                        setStatus(t("Clipboard বসানো গেল না।", "Could not set clipboard."))
                    }
                }
            }
            "pong" -> {
                hostDroppedFrames = json.optLong("dropped", hostDroppedFrames)
                latencyMs = (System.currentTimeMillis() - json.optLong("t")).coerceAtLeast(0L)
                lastPongMs = System.currentTimeMillis()
                latencyHistory.add(latencyMs.toFloat())
                while (latencyHistory.size > 30) latencyHistory.removeAt(0)
                latencyGraph?.values = latencyHistory.toList()
                if (pingTestRemaining > 0) {
                    pingTestResults.add(latencyMs)
                    pingTestRemaining--
                    if (pingTestRemaining == 0 && pingTestResults.isNotEmpty()) {
                        val avg = pingTestResults.average().toLong()
                        setStatus(t("🏓 Ping টেস্ট: গড় ${avg} ms (সর্বনিম্ন ${pingTestResults.minOrNull()} ms, সর্বোচ্চ ${pingTestResults.maxOrNull()} ms)",
                            "🏓 Ping test: avg ${avg} ms"))
                        addLog("Ping test avg ${avg}ms")
                    }
                }
            }
            "info" -> showDeviceInfo(json)
            "app_list" -> showAppList(json.optJSONArray("apps"))
            "chat" -> {
                val msg = json.optString("text")
                addLog("Chat from host: $msg")
                Toast.makeText(this, "Host: $msg", Toast.LENGTH_LONG).show()
                setStatus("💬 Host: $msg")
            }
            "notification" -> showHostNotification(json)
            "ack" -> {
                when (json.optString("what")) {
                    "camera" -> {
                        val error = json.optString("error")
                        if (error.isNotEmpty()) {
                            cameraMode = "off"
                            showCameraView(false)
                            setStatus(t("ক্যামেরা: $error", "Camera: $error"))
                        } else if (!json.optBoolean("on", false)) {
                            cameraMode = "off"
                            showCameraView(false)
                        }
                    }
                    "torch" -> torchOn = json.optBoolean("on", torchOn)
                    "screen" -> setStatus(t(
                        "Host online, কিন্তু স্ক্রিন consent বাকি — বাসার ফোনে notification-এ ট্যাপ করে consent দিতে হবে। কন্ট্রোল/ক্যামেরা/নোটিফিকেশন চলবে।",
                        "Host online but screen consent pending — tap the notification on the home phone to grant it. Control/camera/notifications still work."
                    ))
                    "settings" -> setStatus(
                        "Quality: FPS ${json.optInt("fps")}, Q ${json.optInt("quality")}, ${json.optInt("maxWidth")}px"
                    )
                    "approval" -> setStatus(
                        if (json.optBoolean("approved", false))
                            t("Host অনুমতি দিয়েছে ✅ কন্ট্রোল করা যাবে।", "Host approved ✅ You can control now.")
                        else t("Host ফোনে অনুমতির অপেক্ষা… ওই ফোনে Approve চাপতে হবে।",
                            "Waiting for host approval… Approve must be tapped on the host phone.")
                    )
                    "hello" -> {
                        val hostName = json.optString("name")
                        if (hostName.isNotEmpty()) {
                            prefs().edit().putString("trusted_host_name", hostName).apply()
                            setStatus(t("কানেক্ট হয়েছে ✅ Host: $hostName", "Connected ✅ Host: $hostName"))
                        }
                    }
                    "macro" -> setStatus(t("Host ফোনে খোলা হয়েছে: ${json.optString("name")}",
                        "Opened on host: ${json.optString("name")}"))
                    "control_error" -> setStatus("⚠️ " + json.optString("error"))
                    "type_text" -> setStatus(
                        if (json.optBoolean("ok", false))
                            t("⌨️ লেখা বসানো হয়েছে ✅", "⌨️ Text typed ✅")
                        else "⚠️ " + json.optString("error"))
                    "clipboard_set" -> setStatus(t(
                        "📋 Host clipboard-এ বসানো হয়েছে ✅",
                        "📋 Set on host clipboard ✅"))
                    "mute" -> setStatus(
                        if (json.optBoolean("muted", false))
                            t("🔇 Host mute হয়েছে।", "🔇 Host muted.")
                        else t("🔊 Host unmute হয়েছে।", "🔊 Host unmuted."))
                    "open_app" -> setStatus(t("অ্যাপ খোলা হয়েছে ✅", "App opened ✅"))
                }
            }
            "file_offer" -> showControllerFileOffer(json)
            "file_accept" -> sendOutgoingFileChunks(json.optString("id"))
            "file_reject" -> {
                if (json.optString("id") == outgoingFileId) {
                    outgoingBytes = null; outgoingFileId = null
                    setStatus(t("Host ফাইল reject করেছে।", "Host rejected the file."))
                }
            }
            "file_chunk" -> onControllerFileChunk(json)
        }
    }

    private fun showDeviceInfo(json: JSONObject) {
        val battery = json.optInt("battery", -1)
        infoView.text =
            "${json.optString("manufacturer")} ${json.optString("model")} • Android ${json.optString("android")} (SDK ${json.optInt("sdk")})\n" +
                "🔋 ${if (battery >= 0) "$battery%" else "—"}${if (json.optBoolean("charging")) " ⚡" else ""} • " +
                "🌐 ${json.optString("network")} • 🖥 ${json.optString("screen")}\n" +
                "💾 Free: ${String.format(Locale.US, "%.1f", json.optDouble("freeGb", -1.0))} GB • " +
                "⏱ Uptime: ${json.optLong("uptimeMin")} min • " +
                "Accessibility: ${if (json.optBoolean("accessibility")) "ON" else "OFF"}"
    }

    private fun showHostNotification(json: JSONObject) {
        val time = SimpleDateFormat("HH:mm", Locale.US).format(Date(json.optLong("time")))
        val line = "[$time] ${json.optString("app")}: ${json.optString("title")} — ${json.optString("text")}"
        val current = notifView.text.toString()
        val lines = (listOf(line) + current.lines().filter { it.startsWith("[") }).take(20)
        notifView.text = lines.joinToString("\n")
    }

    private fun showTypeTextDialog() {
        val input = field(t(
            "Host ফোনে যে লেখা বসবে (আগে ওই ফোনে লেখার জায়গায় ট্যাপ করুন)",
            "Text to type on host (tap a text field there first)"))
        AlertDialog.Builder(this)
            .setTitle(t("⌨️ লেখা পাঠাও", "⌨️ Type text on host"))
            .setView(input)
            .setPositiveButton(t("পাঠাও", "Send")) { _, _ ->
                val text = input.text.toString()
                if (text.isNotEmpty()) {
                    sendControlAction("type_text", JSONObject().put("text", text.take(2000)))
                    setStatus(t("লেখা পাঠানো হচ্ছে…", "Sending text…"))
                }
            }
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .show()
    }

    private fun showAppList(apps: JSONArray?) {
        if (apps == null || apps.length() == 0) {
            setStatus(t("Host থেকে কোনো অ্যাপ পাওয়া যায়নি।", "No apps received from host."))
            return
        }
        val labels = mutableListOf<String>()
        val packages = mutableListOf<String>()
        for (i in 0 until apps.length()) {
            val app = apps.optJSONObject(i) ?: continue
            labels.add(app.optString("label"))
            packages.add(app.optString("package"))
        }
        // Searchable app list: type to filter, tap to launch on host.
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val search = field(t("অ্যাপ খুঁজুন…", "Search apps…"))
        val listView = android.widget.ListView(this)
        container.addView(search)
        container.addView(listView)
        var shown = labels.indices.toList()
        val adapter = android.widget.ArrayAdapter(
            this, android.R.layout.simple_list_item_1,
            shown.map { labels[it] }.toMutableList()
        )
        listView.adapter = adapter
        val dialog = AlertDialog.Builder(this)
            .setTitle(t("Host-এ অ্যাপ খোলো", "Open app on host"))
            .setView(container)
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .create()
        listView.setOnItemClickListener { _, _, position, _ ->
            val idx = shown[position]
            sendControlAction("open_app", JSONObject().put("package", packages[idx]))
            setStatus(t("খুলছে: ${labels[idx]}", "Opening: ${labels[idx]}"))
            dialog.dismiss()
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(editable: android.text.Editable?) {
                val query = editable?.toString().orEmpty().trim()
                shown = labels.indices.filter {
                    query.isEmpty() || labels[it].contains(query, ignoreCase = true)
                }
                adapter.clear()
                adapter.addAll(shown.map { labels[it] })
                adapter.notifyDataSetChanged()
            }
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
        })
        dialog.show()
    }

    // ------------------------------------------------------------------
    // Fullscreen / camera view / screenshot
    // ------------------------------------------------------------------

    private fun setFullscreen(on: Boolean) {
        if (on == fullscreen) return
        fullscreen = on
        exitFsButton.visibility = if (on) View.VISIBLE else View.GONE
        if (on) {
            // True fullscreen: move the screen frame to the window root,
            // immersive system bars hidden, exit button overlays.
            (screenFrame.parent as? android.view.ViewGroup)?.removeView(screenFrame)
            screenFrame.layoutParams = FrameLayout.LayoutParams(-1, -1)
            setContentView(screenFrame)
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            (screenFrame.parent as? android.view.ViewGroup)?.removeView(screenFrame)
            screenFrame.layoutParams = LinearLayout.LayoutParams(-1, dp(460))
            val card = controllerCard
            if (card != null && screenFrameIndex >= 0) {
                card.addView(screenFrame, min(screenFrameIndex, card.childCount))
            }
            // Rebuild dashboard around the restored frame (socket stays alive).
            recreateUi()
        }
    }

    private fun showCameraView(show: Boolean) {
        cameraView.visibility = if (show) View.VISIBLE else View.GONE
        screenView.visibility = if (show) View.GONE else View.VISIBLE
    }

    private fun setCameraMode(mode: String) {
        cameraMode = mode
        if (mode == "off") showCameraView(false)
        sendControlAction("camera", JSONObject().put("mode", mode))
        setStatus(
            when (mode) {
                "front" -> t("Front camera চালু হচ্ছে… Host-এ camera permission লাগবে, Android ইন্ডিকেটর দেখাবে।",
                    "Starting front camera… host needs camera permission; Android indicator will show.")
                "back" -> t("Back camera চালু হচ্ছে… Host-এ camera permission লাগবে, Android ইন্ডিকেটর দেখাবে।",
                    "Starting back camera… host needs camera permission; Android indicator will show.")
                else -> t("ক্যামেরা বন্ধ করা হচ্ছে।", "Stopping camera.")
            }
        )
    }

    private fun saveScreenshot() {
        val bitmap = lastBitmap
        if (bitmap == null) {
            setStatus(t("আগে স্ক্রিন আসতে দাও।", "Wait for the screen first."))
            return
        }
        val name = "cth-remote-${System.currentTimeMillis()}.jpg"
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        val saved = saveBytesToDownloads(name, out.toByteArray(), "image/jpeg")
        setStatus(
            if (saved) t("Screenshot সেভ হয়েছে Downloads-এ: $name", "Screenshot saved to Downloads: $name")
            else t("Screenshot সেভ হয়নি।", "Screenshot save failed.")
        )
    }

    private fun saveBytesToDownloads(name: String, bytes: ByteArray, mime: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return false
                true
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                File(dir, name).writeBytes(bytes)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------
    // Chat / clipboard / quality / file transfer
    // ------------------------------------------------------------------

    private fun sendChat() {
        val text = chatField.text.toString().trim()
        if (text.isEmpty()) return
        chatField.setText("")
        if (HostService.isRunning && HostService.instance != null) {
            HostService.instance?.sendChatToController(text)
            addLog("Chat to controller: $text")
            setStatus(t("মেসেজ পাঠানো হয়েছে Controller-এ।", "Message sent to controller."))
        } else {
            sendRaw(JSONObject().put("type", "chat").put("text", text.take(500)))
            addLog("Chat to host: $text")
        }
    }

    private fun showClipboardDialog() {
        val input = field(t("Host-এর clipboard-এ পাঠানোর টেক্সট", "Text for host clipboard"))
        AlertDialog.Builder(this)
            .setTitle(t("📋 Clipboard পাঠাও", "📋 Send clipboard"))
            .setView(input)
            .setPositiveButton(t("পাঠাও", "Send")) { _, _ ->
                val text = input.text.toString()
                if (text.isNotEmpty()) {
                    sendControlAction("clipboard", JSONObject().put("text", text.take(4000)))
                    setStatus(t("Clipboard টেক্সট পাঠানো হয়েছে।", "Clipboard text sent."))
                }
            }
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .show()
    }

    private fun sendQualityPreset(fps: Int, quality: Int, maxWidth: Int) {
        qualityStep = when (maxWidth) { 640 -> 0; 720 -> 1; else -> 2 }
        fpsField.setText(fps.toString())
        qualityField.setText(quality.toString())
        prefs().edit().putInt("max_width", maxWidth).apply()
        updateResolutionButton()
        saveSettings()
        // Quality changes are not "control" — never gate them behind the
        // confirm-control dialog (auto-quality must work unattended).
        doSendControl(
            "settings",
            JSONObject().put("fps", fps).put("quality", quality).put("maxWidth", maxWidth)
        )
    }

    private fun pickFile(requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, requestCode)
        } catch (e: Exception) {
            setStatus(t("ফাইল পিকার খোলা যায়নি।", "Could not open file picker."))
        }
    }

    private fun handlePickedFile(uri: Uri, fromHost: Boolean) {
        Thread {
            try {
                var name = "file.bin"
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) name = cursor.getString(idx) ?: name
                    }
                }
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw Exception("cannot read file")
                runOnUiThread {
                    if (bytes.size > HostService.MAX_FILE_BYTES) {
                        setStatus(t(
                            "ফাইল বড় (সর্বোচ্চ ${HostService.MAX_FILE_BYTES / 1024} KB)।",
                            "File too large (max ${HostService.MAX_FILE_BYTES / 1024} KB)."
                        ))
                        return@runOnUiThread
                    }
                    if (fromHost) {
                        val host = HostService.instance
                        if (host == null || !HostService.isRunning) {
                            setStatus(t("আগে Host চালু করো।", "Start Host first."))
                        } else {
                            host.offerFileToController(name, bytes)
                        }
                    } else {
                        outgoingFileId = "c" + System.currentTimeMillis()
                        outgoingBytes = bytes
                        outgoingName = name
                        sendRaw(
                            JSONObject().put("type", "file_offer").put("id", outgoingFileId)
                                .put("name", name).put("size", bytes.size)
                        )
                        setStatus(t(
                            "Host-এর Accept-এর অপেক্ষা: $name",
                            "Waiting for host to accept: $name"
                        ))
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { setStatus(t("ফাইল পড়া যায়নি।", "Could not read file.")) }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun showControllerFileOffer(json: JSONObject) {
        val id = json.optString("id")
        val name = json.optString("name").substringAfterLast('/').take(120)
        val size = json.optLong("size", 0L)
        if (id.isEmpty() || name.isEmpty() || size <= 0 || size > HostService.MAX_FILE_BYTES) {
            sendRaw(JSONObject().put("type", "file_reject").put("id", id))
            return
        }
        incomingFileId = id
        incomingFileName = name
        incomingChunks.clear()
        incomingExpected = ((size + HostService.CHUNK_BYTES - 1) / HostService.CHUNK_BYTES).toInt()
        AlertDialog.Builder(this)
            .setTitle(t("ফাইল আসছে Host থেকে", "Incoming file from host"))
            .setMessage("$name (${size / 1024} KB)\n" +
                t("Accept করলে Downloads-এ সেভ হবে।", "Accept to save to Downloads."))
            .setPositiveButton(t("Accept", "Accept")) { _, _ ->
                sendRaw(JSONObject().put("type", "file_accept").put("id", id))
                setStatus(t("ফাইল আসছে: $name", "Receiving file: $name"))
            }
            .setNegativeButton(t("Reject", "Reject")) { _, _ ->
                sendRaw(JSONObject().put("type", "file_reject").put("id", id))
                incomingFileId = null
            }
            .show()
    }

    private fun onControllerFileChunk(json: JSONObject) {
        if (json.optString("id") != incomingFileId) return
        val seq = json.optInt("seq", -1)
        if (seq < 0 || seq >= incomingExpected) return
        try {
            incomingChunks[seq] = Base64.decode(json.optString("data"), Base64.NO_WRAP)
        } catch (e: Exception) { return }
        if (incomingChunks.size >= incomingExpected) {
            val out = ByteArrayOutputStream()
            for (i in 0 until incomingExpected) incomingChunks[i]?.let { out.write(it) }
            val saved = saveBytesToDownloads(
                incomingFileName, out.toByteArray(), "application/octet-stream"
            )
            setStatus(
                if (saved) t("ফাইল সেভ হয়েছে Downloads-এ: $incomingFileName",
                    "File saved to Downloads: $incomingFileName")
                else t("ফাইল এসেছে কিন্তু সেভ হয়নি।", "File received but save failed.")
            )
            addLog("Received file: $incomingFileName")
            incomingFileId = null
            incomingChunks.clear()
        }
    }

    private fun sendOutgoingFileChunks(id: String) {
        if (id != outgoingFileId) return
        val bytes = outgoingBytes ?: return
        Thread {
            var seq = 0
            var offset = 0
            while (offset < bytes.size) {
                val end = min(bytes.size, offset + HostService.CHUNK_BYTES)
                sendRaw(
                    JSONObject().put("type", "file_chunk").put("id", id).put("seq", seq)
                        .put("data", Base64.encodeToString(
                            bytes.copyOfRange(offset, end), Base64.NO_WRAP))
                )
                seq++; offset = end
                try { Thread.sleep(30L) } catch (e: InterruptedException) { break }
            }
            outgoingBytes = null; outgoingFileId = null
            runOnUiThread {
                setStatus(t("ফাইল পাঠানো হয়েছে: $outgoingName", "File sent: $outgoingName"))
                addLog("Sent file: $outgoingName")
            }
        }.apply { isDaemon = true; start() }
    }

    // ------------------------------------------------------------------
    // Touch control + sending
    // ------------------------------------------------------------------

    private fun resetZoom() {
        zoomScale = 1f; panX = 0f; panY = 0f
        screenView.scaleX = 1f; screenView.scaleY = 1f
        screenView.translationX = 0f; screenView.translationY = 0f
        setStatus(t("Zoom reset হয়েছে।", "Zoom reset."))
    }

    private fun attachTouchControl() {
        var downX = 0f
        var downY = 0f
        var lastX = 0f
        var lastY = 0f
        var downTime = 0L
        var dragging = false
        var lastDragSentMs = 0L
        var twoFingerStartY = 0f
        var twoFingerLastY = 0f
        var pinchActive = false
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    pinchActive = true
                    zoomScale = (zoomScale * detector.scaleFactor).coerceIn(1f, 4f)
                    screenView.scaleX = zoomScale
                    screenView.scaleY = zoomScale
                    return true
                }
            }
        )
        screenView.setOnTouchListener { view, event ->
            scaleDetector.onTouchEvent(event)
            // Two fingers: pinch zooms locally; vertical drag scrolls host.
            if (event.pointerCount >= 2) {
                val avgY = (event.getY(0) + event.getY(1)) / 2f
                when (event.actionMasked) {
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        twoFingerStartY = avgY; twoFingerLastY = avgY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = avgY - twoFingerLastY
                        if (!pinchActive && kotlin.math.abs(dy) > 24f && view.height > 0) {
                            // Scroll host content opposite the finger drag.
                            val frac = (dy / view.height).coerceIn(-0.4f, 0.4f)
                            sendControlAction(
                                "swipe",
                                JSONObject()
                                    .put("x1", 0.5).put("y1", (0.5f - frac).toDouble())
                                    .put("x2", 0.5).put("y2", (0.5f + frac).toDouble())
                                    .put("duration", 120L)
                            )
                            twoFingerLastY = avgY
                        }
                    }
                    MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP,
                    MotionEvent.ACTION_CANCEL -> pinchActive = false
                }
                return@setOnTouchListener true
            }
            // Pan when zoomed in with one finger would fight host drag;
            // host drag wins (zoom is for viewing, reset to interact).
            val point = toNormalized(view, event.x, event.y)
                ?: return@setOnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = point.first; downY = point.second
                    lastX = point.first; lastY = point.second
                    downTime = System.currentTimeMillis()
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val moved = kotlin.math.hypot(
                        (point.first - downX).toDouble(),
                        (point.second - downY).toDouble()
                    )
                    val now = System.currentTimeMillis()
                    if (moved > 0.03 && now - lastDragSentMs >= 120L) {
                        // Live drag segments: host follows the finger.
                        dragging = true
                        lastDragSentMs = now
                        sendControlAction(
                            "swipe",
                            JSONObject()
                                .put("x1", lastX.toDouble()).put("y1", lastY.toDouble())
                                .put("x2", point.first.toDouble())
                                .put("y2", point.second.toDouble())
                                .put("duration", 100L)
                        )
                        lastX = point.first; lastY = point.second
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) return@setOnTouchListener true
                    val duration = System.currentTimeMillis() - downTime
                    val moved = kotlin.math.hypot(
                        (point.first - downX).toDouble(),
                        (point.second - downY).toDouble()
                    )
                    when {
                        moved < 0.02 && duration >= 500 -> sendControlAction(
                            "longpress",
                            JSONObject().put("x", point.first.toDouble())
                                .put("y", point.second.toDouble())
                        )
                        moved < 0.02 -> sendControlAction(
                            "tap",
                            JSONObject().put("x", point.first.toDouble())
                                .put("y", point.second.toDouble())
                        )
                        else -> sendControlAction(
                            "swipe",
                            JSONObject()
                                .put("x1", downX.toDouble()).put("y1", downY.toDouble())
                                .put("x2", point.first.toDouble())
                                .put("y2", point.second.toDouble())
                                .put("duration", duration.coerceIn(80L, 1500L))
                        )
                    }
                }
            }
            true
        }
    }

    private fun toNormalized(view: View, x: Float, y: Float): Pair<Float, Float>? {
        val bitmap = lastBitmap ?: return null
        val viewW = view.width.toFloat()
        val viewH = view.height.toFloat()
        if (viewW == 0f || viewH == 0f) return null
        if (screenView.scaleType == ImageView.ScaleType.FIT_XY) {
            return (x / viewW).coerceIn(0f, 1f) to (y / viewH).coerceIn(0f, 1f)
        }
        val scale = min(viewW / bitmap.width, viewH / bitmap.height)
        val drawnW = bitmap.width * scale
        val drawnH = bitmap.height * scale
        val left = (viewW - drawnW) / 2f
        val top = (viewH - drawnH) / 2f
        val nx = (x - left) / drawnW
        val ny = (y - top) / drawnH
        if (nx < 0f || nx > 1f || ny < 0f || ny > 1f) return null
        return nx to ny
    }

    private fun sendGlobal(name: String) {
        sendControlAction("global", JSONObject().put("name", name))
    }

    private fun sendControlAction(action: String, extra: JSONObject) {
        if (prefs().getBoolean("confirm_control", false) && !controlConfirmed) {
            AlertDialog.Builder(this)
                .setTitle(t("কন্ট্রোল শুরু করবে?", "Start controlling?"))
                .setMessage(t(
                    "এই সেশনে Host ফোন কন্ট্রোল করা হবে।",
                    "You will control the host phone in this session."
                ))
                .setPositiveButton(t("হ্যাঁ", "Yes")) { _, _ ->
                    controlConfirmed = true
                    doSendControl(action, extra)
                }
                .setNegativeButton(t("না", "No"), null)
                .show()
            return
        }
        doSendControl(action, extra)
    }

    private fun doSendControl(action: String, extra: JSONObject) {
        val json = JSONObject().put("type", "control").put("action", action)
        val keys = extra.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            json.put(key, extra.opt(key))
        }
        sendRaw(json)
    }

    private fun sendRaw(json: JSONObject) {
        if (json.optString("type") == "control" || json.optString("type") == "chat") {
            lastActivityMs = System.currentTimeMillis()
        }
        val socket = controllerSocket
        if (socket == null) {
            if (json.optString("type") != "ping") {
                setStatus(t("আগে Controller Connect করো।", "Connect controller first."))
            }
            return
        }
        if (!socket.send(json.toString()) &&
            json.optString("type") != "ping"
        ) {
            setStatus(t(
                "পাঠানো গেল না — কানেকশন আটকে আছে, Reconnect চাপুন।",
                "Could not send — connection stuck, tap Reconnect."))
        }
    }


    // ------------------------------------------------------------------
    // v3.2.0 PRO — all features free, no paywall
    // ------------------------------------------------------------------

    private fun controllerDisplayName(): String {
        val saved = prefs().getString("controller_name", "").orEmpty().trim()
        return if (saved.isNotEmpty()) saved.take(40)
        else (Build.MANUFACTURER + " " + Build.MODEL).trim().take(40)
    }

    @Suppress("DEPRECATION")
    private fun currentVersionCode(): Long = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
        else info.versionCode.toLong()
    } catch (e: Exception) { 7L }

    // ---- Update Center ----
    private fun checkForUpdate(manual: Boolean) {
        val p = prefs()
        val now = System.currentTimeMillis()
        if (!manual && now - p.getLong("last_update_check", 0L) < 6 * 60 * 60 * 1000L) return
        p.edit().putLong("last_update_check", now).apply()
        if (manual) setStatus(t("আপডেট চেক হচ্ছে…", "Checking for update…"))
        Thread {
            try {
                val request = Request.Builder().url(UPDATE_VERSION_URL).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw Exception("http " + response.code)
                    val body = response.body?.string() ?: throw Exception("empty")
                    val json = JSONObject(body)
                    val remoteCode = json.optLong("versionCode", 0L)
                    val remoteName = json.optString("versionName", "")
                    val apkUrl = json.optString("apkUrl", "")
                    val notes = json.optString("notes", "")
                    runOnUiThread {
                        if (remoteCode > currentVersionCode() && apkUrl.startsWith("https://")) {
                            AlertDialog.Builder(this)
                                .setTitle(t("🔄 নতুন আপডেট: v$remoteName", "🔄 Update available: v$remoteName"))
                                .setMessage(
                                    t("বর্তমান ভার্সন: v3.2.1\n\n", "Current version: v3.2.1\n\n") + notes
                                )
                                .setPositiveButton(t("এখনই আপডেট", "Update now")) { _, _ ->
                                    downloadUpdate(apkUrl, remoteName)
                                }
                                .setNegativeButton(t("পরে", "Later"), null)
                                .show()
                            addLog("Update available: v$remoteName")
                        } else if (manual) {
                            setStatus(t("✅ অ্যাপ আপ-টু-ডেট আছে (v3.2.1)।", "✅ App is up to date (v3.2.1)."))
                        }
                    }
                }
            } catch (e: Exception) {
                if (manual) runOnUiThread {
                    setStatus(t("আপডেট চেক হয়নি। ইন্টারনেট দেখে আবার চেষ্টা করুন।",
                        "Update check failed. Check internet and try again."))
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun downloadUpdate(apkUrl: String, versionName: String) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle(t("ইনস্টলের অনুমতি লাগবে", "Install permission needed"))
                .setMessage(t(
                    "আপডেট ইনস্টল করতে Android-এ ‘এই অ্যাপ থেকে ইনস্টল’ অনুমতি দিন, তারপর আবার আপডেট চেক করুন।",
                    "Allow installs from this app in Android settings, then check for update again."))
                .setPositiveButton(t("সেটিংস খুলুন", "Open settings")) { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")))
                    } catch (e: Exception) { openAppSettings() }
                }
                .setNegativeButton(t("বন্ধ", "Close"), null)
                .show()
            return
        }
        try {
            val manager = getSystemService(DownloadManager::class.java)
            val request = DownloadManager.Request(Uri.parse(apkUrl))
                .setTitle("CTH Remote Support v$versionName")
                .setDescription(t("আপডেট ডাউনলোড হচ্ছে…", "Downloading update…"))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, "cth-remote-support-update.apk")
                .setMimeType("application/vnd.android.package-archive")
            pendingUpdateDownloadId = manager.enqueue(request)
            setStatus(t("আপডেট ডাউনলোড হচ্ছে… শেষ হলে ইনস্টল স্ক্রিন আসবে।",
                "Downloading update… installer will open when done."))
            addLog("Update download started: v$versionName")
        } catch (e: Exception) {
            setStatus(t("ডাউনলোড শুরু হয়নি।", "Download could not start."))
        }
    }

    private fun installDownloadedApk(downloadId: Long) {
        try {
            val manager = getSystemService(DownloadManager::class.java)
            val uri = manager.getUriForDownloadedFile(downloadId) ?: return
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            setStatus(t("ইনস্টল স্ক্রিন এসেছে — Install চাপুন।", "Installer opened — tap Install."))
        } catch (e: Exception) {
            setStatus(t("ইনস্টল স্ক্রিন খোলা যায়নি। Downloads থেকে APK ইনস্টল করুন।",
                "Could not open installer. Install the APK from Downloads."))
        }
    }

    // ---- Pro dashboard / stats ----
    /** Incremental checkpoint: adds only the unaccounted delta, so the
     *  dashboard total grows during the session (not just on disconnect)
     *  and reconnects never double-count. */
    private fun finalizeSessionStats() {
        if (sessionStartMs <= 0L) return
        val durationSec = ((System.currentTimeMillis() - sessionStartMs) / 1000L).coerceAtLeast(0L)
        val deltaSec = (durationSec - sessionAccountedSec).coerceAtLeast(0L)
        val deltaBytes = (sessionBytesTotal - sessionAccountedBytes).coerceAtLeast(0L)
        if (deltaSec == 0L && deltaBytes == 0L) return
        sessionStatsCounted = true
        sessionAccountedSec = durationSec
        sessionAccountedBytes = sessionBytesTotal
        val p = prefs()
        p.edit()
            .putLong("stat_total_sec", p.getLong("stat_total_sec", 0L) + deltaSec)
            .putLong("stat_total_bytes", p.getLong("stat_total_bytes", 0L) + deltaBytes)
            .apply()
    }

    private fun formatDuration(totalSec: Long): String =
        String.format(Locale.US, "%d:%02d:%02d", totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
        bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun refreshDashboard() {
        val view = dashboardView ?: return
        val p = prefs()
        val last = p.getLong("stat_last_session", 0L)
        val lastText = if (last > 0L)
            SimpleDateFormat("dd MMM, HH:mm", Locale.US).format(Date(last)) else "—"
        val health = when {
            !controllerWanted -> t("কানেক্ট নয়", "not connected")
            latencyMs in 0..150 -> t("চমৎকার 🟢", "excellent 🟢")
            latencyMs in 151..400 -> t("ভালো 🟡", "good 🟡")
            latencyMs > 400 -> t("ধীর 🔴", "slow 🔴")
            else -> t("মাপা হচ্ছে…", "measuring…")
        }
        val liveSec = if (sessionStartMs > 0 && controllerWanted)
            (((System.currentTimeMillis() - sessionStartMs) / 1000L) - sessionAccountedSec)
                .coerceAtLeast(0L) else 0L
        val liveBytes = (sessionBytesTotal - sessionAccountedBytes).coerceAtLeast(0L)
        view.text =
            t("সেশন: ${p.getInt("stat_sessions", 0)}টি • মোট সময়: ${formatDuration(p.getLong("stat_total_sec", 0L) + liveSec)}\n",
                "Sessions: ${p.getInt("stat_sessions", 0)} • Total time: ${formatDuration(p.getLong("stat_total_sec", 0L) + liveSec)}\n") +
            t("ডাটা ব্যবহার (আনুমানিক): ${formatBytes(p.getLong("stat_total_bytes", 0L) + liveBytes)}\n",
                "Data used (approx): ${formatBytes(p.getLong("stat_total_bytes", 0L) + liveBytes)}\n") +
            t("শেষ সেশন: $lastText • কানেকশন: $health",
                "Last session: $lastText • Health: $health")
    }

    private fun startPingTest() {
        if (controllerSocket == null) {
            setStatus(t("আগে Controller Connect করুন, তারপর Ping টেস্ট।",
                "Connect the controller first, then run the ping test."))
            return
        }
        pingTestResults.clear()
        pingTestRemaining = 3
        setStatus(t("🏓 Ping টেস্ট চলছে…", "🏓 Ping test running…"))
        for (i in 0 until 3) {
            mainHandler.postDelayed({
                sendRaw(JSONObject().put("type", "ping").put("t", System.currentTimeMillis()))
            }, i * 350L)
        }
    }

    // ---- Host health checklist ----
    private fun refreshHealthChecklist() {
        val view = healthView ?: return
        val power = getSystemService(PowerManager::class.java)
        val batteryOk = power.isIgnoringBatteryOptimizations(packageName)
        val cameraOk = checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val listeners = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        val notifOk = listeners.contains(packageName)
        fun mark(ok: Boolean) = if (ok) "✅" else "❌"
        view.text =
            "${mark(RemoteAccessibilityService.isEnabled())} Accessibility (কন্ট্রোলের জন্য)\n" +
            "${mark(batteryOk)} Battery Unrestricted\n" +
            "ℹ️ MIUI Autostart — Settings-এ গিয়ে ON করুন (অ্যাপ থেকে যাচাই হয় না)\n" +
            "${mark(cameraOk)} Camera permission (ক্যামেরা দেখতে চাইলে)\n" +
            "${mark(notifOk)} Notification access (নোটিফিকেশন পাঠাতে চাইলে)"
    }

    // ---- Device Book ----
    private fun deviceNamesSorted(): List<String> {
        val profiles = profilesJson()
        val names = mutableListOf<String>()
        val keys = profiles.keys()
        while (keys.hasNext()) names.add(keys.next())
        return names.sortedWith(compareByDescending<String> {
            profiles.optJSONObject(it)?.optBoolean("fav", false) == true
        }.thenByDescending {
            profiles.optJSONObject(it)?.optLong("lastConnected", 0L) ?: 0L
        })
    }

    private fun markDeviceConnected(code: String) {
        try {
            val profiles = profilesJson()
            val keys = profiles.keys()
            var changed = false
            while (keys.hasNext()) {
                val profile = profiles.optJSONObject(keys.next()) ?: continue
                if (profile.optString("code") == code) {
                    profile.put("lastConnected", System.currentTimeMillis())
                    changed = true
                }
            }
            if (changed) prefs().edit().putString("profiles", profiles.toString()).apply()
        } catch (e: Exception) { /* ignore */ }
    }

    private fun showDeviceBook(filter: String = "") {
        val profiles = profilesJson()
        val names = deviceNamesSorted().filter {
            filter.isEmpty() || it.contains(filter, ignoreCase = true)
        }
        if (names.isEmpty()) {
            setStatus(t("Device Book খালি। আগে ডিভাইস সেভ করুন।", "Device Book is empty. Save a device first."))
            return
        }
        val labels = names.map { name ->
            val profile = profiles.optJSONObject(name)
            val fav = if (profile?.optBoolean("fav", false) == true) "⭐ " else ""
            val last = profile?.optLong("lastConnected", 0L) ?: 0L
            val lastText = if (last > 0L)
                " • " + SimpleDateFormat("dd MMM HH:mm", Locale.US).format(Date(last)) else ""
            fav + name + lastText
        }
        AlertDialog.Builder(this)
            .setTitle(t("📖 Device Book", "📖 Device Book"))
            .setItems(labels.toTypedArray()) { _, which -> showDeviceActions(names[which]) }
            .setNeutralButton(t("🔍 খুঁজুন", "🔍 Search")) { _, _ ->
                val input = field(t("নামের অংশ লিখুন", "Type part of the name"))
                AlertDialog.Builder(this)
                    .setTitle(t("ডিভাইস খুঁজুন", "Search devices"))
                    .setView(input)
                    .setPositiveButton(t("খুঁজুন", "Search")) { _, _ ->
                        showDeviceBook(input.text.toString().trim())
                    }
                    .setNegativeButton(t("বন্ধ", "Close"), null)
                    .show()
            }
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .show()
    }

    private fun loadDevice(name: String): Boolean {
        val profile = profilesJson().optJSONObject(name) ?: return false
        codeField.setText(profile.optString("code"))
        passwordField.setText(profile.optString("password"))
        if (::ctrlCodeField.isInitialized) ctrlCodeField.setText(profile.optString("code"))
        if (::ctrlPinField.isInitialized) ctrlPinField.setText(profile.optString("password"))
        profileNameField.setText(name)
        saveSettings()
        return true
    }

    private fun showDeviceActions(name: String) {
        val profile = profilesJson().optJSONObject(name) ?: return
        val isFav = profile.optBoolean("fav", false)
        val notes = profile.optString("notes", "")
        val actions = arrayOf(
            t("▶ এখনই কানেক্ট (এক ট্যাপ)", "▶ Connect now (one tap)"),
            t("শুধু লোড করুন", "Load only"),
            if (isFav) t("⭐ প্রিয় থেকে সরান", "⭐ Remove favorite") else t("⭐ প্রিয় করুন", "⭐ Make favorite"),
            t("📝 নোট লিখুন/দেখুন", "📝 Edit notes"),
            t("🗑 মুছুন", "🗑 Delete")
        )
        AlertDialog.Builder(this)
            .setTitle(name + if (notes.isNotEmpty()) "\n📝 $notes" else "")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        if (loadDevice(name)) {
                            selectTab(1)
                            if (controllerSocket != null || controllerConnecting) {
                                disconnectController()
                                connectController()
                            } else connectController()
                        }
                    }
                    1 -> {
                        loadDevice(name)
                        setStatus(t("ডিভাইস লোড হয়েছে: $name", "Device loaded: $name"))
                    }
                    2 -> {
                        val profiles = profilesJson()
                        profiles.optJSONObject(name)?.put("fav", !isFav)
                        prefs().edit().putString("profiles", profiles.toString()).apply()
                        showDeviceBook()
                    }
                    3 -> {
                        val input = field(t("এই ডিভাইস সম্পর্কে নোট", "Notes about this device"))
                        input.setText(notes)
                        AlertDialog.Builder(this)
                            .setTitle(name)
                            .setView(input)
                            .setPositiveButton(t("সেভ", "Save")) { _, _ ->
                                val profiles = profilesJson()
                                profiles.optJSONObject(name)?.put("notes", input.text.toString().take(300))
                                prefs().edit().putString("profiles", profiles.toString()).apply()
                                setStatus(t("নোট সেভ হয়েছে।", "Notes saved."))
                            }
                            .setNegativeButton(t("বন্ধ", "Close"), null)
                            .show()
                    }
                    4 -> showDeleteProfile(listOf(name))
                }
            }
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .show()
    }

    // ---- Remote job tools ----
    private fun jobElapsedSec(): Long {
        val p = prefs()
        val accum = p.getLong("job_accum_sec", 0L)
        val start = p.getLong("job_start_ms", 0L)
        return accum + if (start > 0L) (System.currentTimeMillis() - start) / 1000L else 0L
    }

    private fun jobRate(): Double =
        (rateField?.text?.toString()?.toDoubleOrNull()
            ?: prefs().getString("job_rate", "300")?.toDoubleOrNull() ?: 300.0)
            .coerceIn(0.0, 1000000.0)

    private fun refreshJobView() {
        val view = jobView ?: return
        val elapsed = jobElapsedSec()
        val bill = elapsed / 3600.0 * jobRate()
        val running = prefs().getLong("job_start_ms", 0L) > 0L
        view.text =
            t("কাজের সময়: ${formatDuration(elapsed)}${if (running) " ▶ চলছে" else ""} • ",
                "Job time: ${formatDuration(elapsed)}${if (running) " ▶ running" else ""} • ") +
            t("বিল এখন পর্যন্ত: ৳${String.format(Locale.US, "%.2f", bill)}",
                "Bill so far: BDT ${String.format(Locale.US, "%.2f", bill)}")
    }

    private fun startJobTimer() {
        val p = prefs()
        if (p.getLong("job_start_ms", 0L) > 0L) {
            setStatus(t("কাজের টাইমার ইতিমধ্যে চলছে।", "Job timer already running."))
            return
        }
        p.edit().putLong("job_start_ms", System.currentTimeMillis())
            .putString("job_rate", rateField?.text.toString()).apply()
        addLog("Job timer started")
        setStatus(t("▶ কাজের টাইমার শুরু।", "▶ Job timer started."))
        refreshJobView()
    }

    private fun pauseJobTimer() {
        val p = prefs()
        val start = p.getLong("job_start_ms", 0L)
        if (start <= 0L) {
            setStatus(t("টাইমার চলছে না।", "Timer is not running."))
            return
        }
        p.edit()
            .putLong("job_accum_sec", p.getLong("job_accum_sec", 0L) +
                (System.currentTimeMillis() - start) / 1000L)
            .putLong("job_start_ms", 0L)
            .apply()
        addLog("Job timer paused at ${formatDuration(jobElapsedSec())}")
        refreshJobView()
    }

    private fun billSummaryText(): String {
        val elapsed = jobElapsedSec()
        val rate = jobRate()
        val bill = elapsed / 3600.0 * rate
        val notes = jobNotesField?.text?.toString()?.trim().orEmpty()
        val device = profileNameField.text.toString().trim()
        return "🧾 CTH Remote Support — কাজের বিল\n" +
            (if (device.isNotEmpty()) "ডিভাইস/ক্লায়েন্ট: $device\n" else "") +
            "তারিখ: ${SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.US).format(Date())}\n" +
            "কাজের সময়: ${formatDuration(elapsed)}\n" +
            "রেট: ৳${String.format(Locale.US, "%.0f", rate)}/ঘণ্টা\n" +
            "মোট বিল: ৳${String.format(Locale.US, "%.2f", bill)}\n" +
            (if (notes.isNotEmpty()) "নোট: $notes\n" else "") +
            "— MEHEBUB HASAN SHIMUL"
    }

    private fun showBillSummary() {
        val text = billSummaryText()
        AlertDialog.Builder(this)
            .setTitle(t("🧾 বিল সারাংশ", "🧾 Bill summary"))
            .setMessage(text)
            .setPositiveButton(t("📋 কপি", "📋 Copy")) { _, _ ->
                val clipboard = getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("CTH bill", text))
                setStatus(t("বিল কপি হয়েছে।", "Bill copied."))
            }
            .setNeutralButton(t("↗ Share", "↗ Share")) { _, _ -> shareText(text) }
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .show()
    }

    private fun shareText(text: String) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(intent, t("Share করুন", "Share")))
        } catch (e: Exception) {
            setStatus(t("Share করা যায়নি।", "Could not share."))
        }
    }

    private fun checklistArray(): JSONArray = try {
        JSONArray(prefs().getString("job_checklist", "[]") ?: "[]")
    } catch (e: Exception) { JSONArray() }

    private fun saveChecklist(array: JSONArray) {
        prefs().edit().putString("job_checklist", array.toString()).apply()
    }

    private fun showChecklistTemplates() {
        val templates = linkedMapOf(
            t("সাধারণ সাপোর্ট", "General support") to listOf(
                "সমস্যা শুনুন ও নোট করুন", "স্ক্রিন দেখে সমস্যা যাচাই", "সমাধান করুন",
                "ক্লায়েন্টকে দেখিয়ে নিশ্চিত করুন", "বিল সারাংশ পাঠান"),
            t("সফটওয়্যার ইনস্টল", "Software install") to listOf(
                "Storage জায়গা চেক", "অ্যাপ ইনস্টল", "Permission সেটআপ",
                "খুলে টেস্ট", "ব্যবহার শেখানো"),
            t("নেটওয়ার্ক সমস্যা", "Network problem") to listOf(
                "Wi-Fi/ডাটা চেক", "Router restart পরামর্শ", "Speed টেস্ট",
                "DNS সেটিংস চেক", "আবার কানেক্ট টেস্ট")
        )
        val names = templates.keys.toList()
        AlertDialog.Builder(this)
            .setTitle(t("📋 Checklist template", "📋 Checklist templates"))
            .setItems(names.toTypedArray()) { _, which ->
                val array = checklistArray()
                for (item in templates[names[which]].orEmpty()) {
                    array.put(JSONObject().put("text", item).put("done", false))
                }
                saveChecklist(array)
                showChecklist()
            }
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .show()
    }

    private fun showChecklist() {
        val array = checklistArray()
        if (array.length() == 0) {
            AlertDialog.Builder(this)
                .setTitle(t("✅ Checklist", "✅ Checklist"))
                .setMessage(t("Checklist খালি। Template থেকে যোগ করুন বা নতুন আইটেম লিখুন।",
                    "Checklist is empty. Add from a template or write a new item."))
                .setPositiveButton(t("📋 Template", "📋 Templates")) { _, _ -> showChecklistTemplates() }
                .setNeutralButton(t("➕ নতুন আইটেম", "➕ New item")) { _, _ -> addChecklistItem() }
                .setNegativeButton(t("বন্ধ", "Close"), null)
                .show()
            return
        }
        val labels = (0 until array.length()).map { i ->
            val item = array.optJSONObject(i)
            (if (item?.optBoolean("done", false) == true) "☑ " else "☐ ") +
                (item?.optString("text") ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle(t("✅ Checklist (ট্যাপে done/undone)", "✅ Checklist (tap to toggle)"))
            .setItems(labels.toTypedArray()) { _, which ->
                val item = array.optJSONObject(which)
                if (item != null) {
                    item.put("done", !item.optBoolean("done", false))
                    saveChecklist(array)
                }
                showChecklist()
            }
            .setPositiveButton(t("➕ নতুন", "➕ Add")) { _, _ -> addChecklistItem() }
            .setNeutralButton(t("🧹 Done মুছুন", "🧹 Clear done")) { _, _ ->
                val kept = JSONArray()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    if (!item.optBoolean("done", false)) kept.put(item)
                }
                saveChecklist(kept)
                showChecklist()
            }
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .show()
    }

    private fun addChecklistItem() {
        val input = field(t("কাজের ধাপ লিখুন", "Write the task step"))
        AlertDialog.Builder(this)
            .setTitle(t("➕ Checklist আইটেম", "➕ Checklist item"))
            .setView(input)
            .setPositiveButton(t("যোগ করুন", "Add")) { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) {
                    val array = checklistArray()
                    array.put(JSONObject().put("text", text.take(160)).put("done", false))
                    saveChecklist(array)
                }
                showChecklist()
            }
            .setNegativeButton(t("বন্ধ", "Close"), null)
            .show()
    }

    private fun auditLogText(): String {
        val array = try {
            JSONArray(prefs().getString("log", "[]") ?: "[]")
        } catch (e: Exception) { JSONArray() }
        val lines = (0 until array.length()).map { array.optString(it) }
        return "CTH Remote Support — Audit Log\n" +
            "Exported: ${SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.US).format(Date())}\n" +
            "Sessions: ${prefs().getInt("stat_sessions", 0)} • " +
            "Total time: ${formatDuration(prefs().getLong("stat_total_sec", 0L))}\n\n" +
            if (lines.isEmpty()) "(empty)" else lines.joinToString("\n")
    }

    private fun shareAuditLog() = shareText(auditLogText())

    private fun saveAuditLog() {
        val name = "cth-audit-log-${System.currentTimeMillis()}.txt"
        val saved = saveBytesToDownloads(name, auditLogText().toByteArray(), "text/plain")
        setStatus(if (saved) t("Audit log সেভ হয়েছে Downloads-এ: $name", "Audit log saved: $name")
            else t("Audit log সেভ হয়নি।", "Audit log save failed."))
    }

    // ---- Annotation ----
    private fun toggleAnnotate() {
        val view = annotationView ?: return
        view.drawingEnabled = !view.drawingEnabled
        annotateButton?.text = if (view.drawingEnabled)
            t("✏️ আঁকা চলছে (বন্ধ করতে চাপুন)", "✏️ Drawing ON (tap to stop)")
        else t("✏️ আঁকুন (Annotation)", "✏️ Annotate")
        setStatus(if (view.drawingEnabled)
            t("স্ক্রিনের উপর আঙুল দিয়ে আঁকুন। আঁকা শুধু এই ফোনেই থাকবে।",
                "Draw on the screen with your finger. Drawing stays on this phone.")
        else t("আঁকা বন্ধ। এখন ট্যাপ/সোয়াইপ কন্ট্রোল চলবে।", "Drawing off. Tap/swipe control is back."))
    }

    private fun saveAnnotatedScreenshot(share: Boolean) {
        val bitmap = lastBitmap
        if (bitmap == null) {
            setStatus(t("আগে স্ক্রিন আসতে দাও।", "Wait for the screen first."))
            return
        }
        val composed = annotationView?.compositeOnto(bitmap) ?: bitmap
        val name = "cth-annotated-${System.currentTimeMillis()}.jpg"
        val out = ByteArrayOutputStream()
        composed.compress(Bitmap.CompressFormat.JPEG, 92, out)
        val bytes = out.toByteArray()
        if (!share) {
            val saved = saveBytesToDownloads(name, bytes, "image/jpeg")
            setStatus(if (saved) t("আঁকাসহ Screenshot সেভ হয়েছে: $name", "Annotated screenshot saved: $name")
                else t("সেভ হয়নি।", "Save failed."))
            return
        }
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw Exception("insert failed")
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, t("Screenshot share করুন", "Share screenshot")))
        } catch (e: Exception) {
            setStatus(t("Share করা যায়নি।", "Could not share."))
        }
    }

    // ---- Adaptive quality / bandwidth saver / idle ----
    private fun applyQualityStep(step: Int) {
        val presets = listOf(
            intArrayOf(8, 35, 640), intArrayOf(10, 45, 720),
            intArrayOf(12, 60, 960), intArrayOf(12, 60, 960)
        )
        val preset = presets[step.coerceIn(0, 3)]
        sendQualityPreset(preset[0], preset[1], preset[2])
    }

    private fun maybeAutoQuality(fpsNow: Int, kbNow: Long) {
        if (!controllerWanted || !hostPresent || controllerSocket == null) return
        val p = prefs()
        if (p.getBoolean("bandwidth_saver", false)) return
        if (!p.getBoolean("auto_quality", true)) return
        val now = System.currentTimeMillis()
        if (now - lastAutoQualityMs < 8000L) return
        when {
            (latencyMs > 600 || kbNow > 250) && qualityStep > 0 -> {
                lastAutoQualityMs = now
                applyQualityStep(qualityStep - 1)
                setStatus(t("🎚 কানেকশন ধীর — quality কমানো হলো যাতে স্ক্রিন আটকে না যায়।",
                    "🎚 Slow connection — quality lowered to keep the screen smooth."))
            }
            latencyMs in 0..250 && fpsNow in 1..8 && qualityStep < 2 -> {
                lastAutoQualityMs = now
                applyQualityStep(qualityStep + 1)
            }
        }
    }

    private fun cycleIdleDisconnect() {
        val options = listOf(0, 5, 10, 15, 30)
        val current = prefs().getInt("idle_min", 0)
        val next = options[(options.indexOf(current) + 1) % options.size]
        prefs().edit().putInt("idle_min", next).apply()
        updateIdleButton()
    }

    private fun updateIdleButton() {
        val minutes = prefs().getInt("idle_min", 0)
        idleButton?.text = if (minutes == 0)
            t("⏳ Idle auto-disconnect: OFF (বদলাতে চাপুন)", "⏳ Idle auto-disconnect: OFF (tap to change)")
        else t("⏳ Idle auto-disconnect: $minutes মিনিট (বদলাতে চাপুন)",
            "⏳ Idle auto-disconnect: $minutes min (tap to change)")
    }

    private fun maybeIdleDisconnect() {
        val minutes = prefs().getInt("idle_min", 0)
        if (minutes <= 0 || !controllerWanted || sessionStartMs <= 0L) return
        if (System.currentTimeMillis() - lastActivityMs > minutes * 60_000L) {
            addLog("Idle auto-disconnect after $minutes min")
            disconnectController()
            setStatus(t("⏳ $minutes মিনিট কোনো কাজ হয়নি — নিরাপত্তার জন্য কানেকশন বন্ধ করা হলো।",
                "⏳ Idle for $minutes min — disconnected for safety."))
        }
    }

    // ---- Security pro ----
    private fun rotatePin() {
        AlertDialog.Builder(this)
            .setTitle(t("🔐 নতুন কোড/PIN বানাবেন?", "🔐 Create new code/PIN?"))
            .setMessage(t(
                "পুরোনো কোড, PIN আর QR আর কাজ করবে না। Host চললে Stop করে নতুন কোড দিয়ে আবার শুরু করতে হবে।",
                "The old code, PIN and QR will stop working. If Host is running, Stop it and start again with the new code."))
            .setPositiveButton(t("হ্যাঁ, নতুন বানান", "Yes, rotate")) { _, _ ->
                val random = java.security.SecureRandom()
                val code = String.format(Locale.US, "%06d", random.nextInt(1000000))
                val pin = String.format(Locale.US, "%04d", random.nextInt(10000))
                prefs().edit().putString("code", code).putString("password", pin).apply()
                codeField.setText(code)
                passwordField.setText(pin)
                if (::ctrlCodeField.isInitialized) ctrlCodeField.setText(code)
                if (::ctrlPinField.isInitialized) ctrlPinField.setText(pin)
                easyCodeView?.text = t("কোড: ", "Code: ") + code
                easyPinView?.text = "PIN: " + pin
                easyQrView?.setImageBitmap(makeQrBitmap(code, pin))
                easyHostPanel?.visibility = View.VISIBLE
                addLog("Code/PIN rotated")
                setStatus(t("✅ নতুন কোড/PIN তৈরি। পুরোনো QR বাতিল — নতুন QR স্ক্যান করুন।",
                    "✅ New code/PIN created. Old QR is invalid — scan the new QR."))
            }
            .setNegativeButton(t("না", "No"), null)
            .show()
    }

    private fun showApprovalDialog(controllerName: String) {
        AlertDialog.Builder(this)
            .setTitle(t("🛡 কানেকশনের অনুমতি", "🛡 Connection approval"))
            .setMessage(t(
                "‘$controllerName’ এই ফোনে কানেক্ট হতে চায়। অনুমতি দিলে সে স্ক্রিন দেখতে ও কন্ট্রোল করতে পারবে।",
                "‘$controllerName’ wants to connect to this phone. If approved, they can view and control the screen."))
            .setPositiveButton(t("✅ অনুমতি দিন", "✅ Approve")) { _, _ ->
                HostService.instance?.approveController()
            }
            .setNegativeButton(t("❌ না", "❌ Reject")) { _, _ ->
                HostService.instance?.rejectController()
            }
            .show()
    }

    private fun sendMacro(name: String) {
        sendControlAction("macro", JSONObject().put("name", name))
        setStatus(t("Host ফোনে খোলা হচ্ছে: $name", "Opening on host: $name"))
    }

    companion object {
        private const val REQUEST_CAPTURE = 42
        private const val REQUEST_FILE_CONTROLLER = 43
        private const val REQUEST_FILE_HOST = 44
        private const val REQUEST_QR_SCAN = 45
        private const val UPDATE_VERSION_URL =
            "https://raw.githubusercontent.com/mehebubhasanshimul/cth-remote-support/main/version.json"
    }
}
