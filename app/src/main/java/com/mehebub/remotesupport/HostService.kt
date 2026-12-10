package com.mehebub.remotesupport

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Host mode foreground service (v3.2.0 Pro).
 *
 * Consent boundaries (unchanged from v1):
 * - Screen capture only starts from the explicit Android MediaProjection
 *   consent dialog; the ongoing notification and Android's own
 *   screen-capture indicator are always visible and cannot be hidden.
 * - The launcher icon is never hidden. After Start the app UI may
 *   auto-minimize to Home (user setting), but the session is always
 *   visible in the notification with a Stop action.
 * - No keylogging / credential capture. Accessibility is used only to
 *   inject tap/swipe/global actions the paired controller requests.
 * - Incoming files need explicit Accept (notification action or in-app
 *   dialog) before any chunk is saved.
 */
class HostService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    // v3.2.0: 70s connect timeout — Render free tier cold-start takes
    // 30-60s; the old 10s default failed every wake-up attempt and looked
    // like constant disconnects. WS ping every 10s detects dead peers.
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

    @Volatile private var running = false
    @Volatile private var controllerPresent = false
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var connecting = false
    @Volatile private var authFailed = false
    private var reconnectScheduled = false
    private var reconnectRunnable: Runnable? = null
    private var countdownRunnable: Runnable? = null
    private var reconnectAttempt = 0
    private var generation = 0
    private var sessionStartMs = 0L
    @Volatile private var lastAuthOkMs = 0L
    @Volatile private var wakingServer = false
    @Volatile private var feedbackRttMs = -1L
    @Volatile private var droppedFrames = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var captureWidth = 0
    private var captureHeight = 0
    private var screenDensity = 0
    private var reusableBitmap: Bitmap? = null
    private val jpegOut = ByteArrayOutputStream()

    private var serverUrl = ""
    private var pairingCode = ""
    private var password = ""
    @Volatile private var fps = 8
    @Volatile private var jpegQuality = 38
    @Volatile private var maxWidth = 640
    private var reconnectBaseSec = 1
    private var keepAwake = true

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var statusText = "Starting…"
    @Volatile private var torchOn = false
    // v3.0.0 security pro: optional session approval (default OFF).
    @Volatile private var approvalPending = false
    @Volatile private var controllerApproved = true
    @Volatile private var trustedControllerName = ""

    // Incoming file transfer (explicit accept required)
    private var pendingFileId: String? = null
    private var pendingFileName = ""
    private var pendingFileSize = 0L
    private val incomingChunks = mutableMapOf<Int, ByteArray>()
    private var incomingExpectedChunks = 0

    // Outgoing file transfer (host -> controller)
    private var outgoingFileId: String? = null
    private var outgoingBytes: ByteArray? = null
    private var outgoingName = ""

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Keep relay/control/camera/notifications alive without screen
            // capture; user can re-grant consent from the notification.
            stopCapture()
            setStatus("Screen consent needed. Tap notification to grant screen sharing.")
            sendScreenConsentAck()
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, buildNotification(statusText))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        instance = this
        registerNetworkCallback()
    }

    /** Net back / Wi-Fi<->mobile switch: reconnect NOW, don't wait out
     *  the backoff timer (a top cause of "net cut" complaints). */
    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!running || authFailed) return
                    mainHandler.post {
                        if (running && !authFailed && webSocket == null) {
                            cancelPendingReconnect()
                            reconnectAttempt = 0
                            connect()
                        }
                    }
                }
                override fun onLost(network: Network) {
                    if (running) setStatus("ইন্টারনেট কেটে গেছে। নেট ফিরলেই নিজে কানেক্ট হবে…")
                }
            }
            networkCallback = callback
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(), callback
            )
        } catch (e: Exception) { /* reconnect timer still covers it */ }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .edit().putBoolean("host_enabled", false).apply()
                setStatus("Host stopped.")
                stopEverything()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_FILE_ACCEPT -> { acceptIncomingFile(); return START_STICKY }
            ACTION_FILE_REJECT -> { rejectIncomingFile(); return START_STICKY }
            ACTION_APPROVE -> { approveController(); return START_STICKY }
            ACTION_REJECT_HOST -> { rejectController(); return START_STICKY }
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        // Built-in relay; any legacy saved server value is ignored/erased.
        if (prefs.contains("server")) prefs.edit().remove("server").apply()
        serverUrl = SERVER_URL
        pairingCode = intent?.getStringExtra(EXTRA_CODE)
            ?: prefs.getString("code", "").orEmpty()
        password = intent?.getStringExtra(EXTRA_PASSWORD)
            ?: prefs.getString("password", "").orEmpty()
        fps = (intent?.getIntExtra(EXTRA_FPS, -1)?.takeIf { it > 0 }
            ?: prefs.getInt("fps", 8)).coerceIn(1, 20)
        jpegQuality = (intent?.getIntExtra(EXTRA_QUALITY, -1)?.takeIf { it > 0 }
            ?: prefs.getInt("quality", 38)).coerceIn(20, 90)
        maxWidth = (intent?.getIntExtra(EXTRA_MAX_WIDTH, -1)?.takeIf { it > 0 }
            ?: prefs.getInt("max_width", 640)).coerceIn(360, 1280)
        reconnectBaseSec = (intent?.getIntExtra(EXTRA_RECONNECT_SEC, -1)?.takeIf { it > 0 }
            ?: prefs.getInt("reconnect_sec", 1)).coerceIn(1, 30)
        keepAwake = intent?.getBooleanExtra(EXTRA_KEEP_AWAKE, prefs.getBoolean("keep_awake", true))
            ?: prefs.getBoolean("keep_awake", true)

        if (pairingCode.length < 6 || password.length < 4) {
            notifyConsentNeeded()
            stopSelf()
            return START_NOT_STICKY
        }
        prefs.edit().putBoolean("host_enabled", true).apply()

        // Foreground first (dataSync type works without projection consent,
        // e.g. right after reboot); upgraded to mediaProjection type below
        // once consent data is available.
        startForegroundWithType(buildNotification(statusText), withProjection = data != null)
        if (keepAwake) acquireWakeLock()

        running = true
        isRunning = true
        authFailed = false
        connecting = false
        wakingServer = false
        cancelPendingReconnect()
        if (sessionStartMs == 0L) sessionStartMs = System.currentTimeMillis()
        reconnectAttempt = 0
        // Fresh socket with current credentials (also after consent grant).
        generation++
        try { webSocket?.close(1000, "restarting") } catch (e: Exception) { /* ignore */ }
        webSocket = null
        connect()

        if (data == null) {
            // Boot / no-projection state: relay, control, camera,
            // notifications and device info work; screen needs one consent
            // tap on the notification (Android rule, cannot be bypassed).
            setStatus("Host online. Tap notification to grant screen sharing consent.")
            sendScreenConsentAck()
            return START_STICKY
        }

        stopCapture()
        val manager = getSystemService(MediaProjectionManager::class.java)
        val proj = manager.getMediaProjection(resultCode, data)
        if (proj == null) {
            setStatus("Screen consent needed. Tap notification to grant screen sharing.")
            sendScreenConsentAck()
            return START_STICKY
        }
        projection = proj
        proj.registerCallback(projectionCallback, mainHandler)
        startForegroundWithType(buildNotification(statusText), withProjection = true)
        startCapture(proj)
        setStatus("Host running. Waiting for controller…")
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the foreground service/session alive when swiped from Recents.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        try {
            networkCallback?.let {
                getSystemService(ConnectivityManager::class.java)
                    .unregisterNetworkCallback(it)
            }
        } catch (e: Exception) { /* ignore */ }
        networkCallback = null
        if (instance === this) instance = null
        stopEverything()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Screen capture
    // ------------------------------------------------------------------

    private fun startCapture(proj: MediaProjection) {
        val windowManager = getSystemService(WindowManager::class.java)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val fullW = metrics.widthPixels
        val fullH = metrics.heightPixels
        val density = metrics.densityDpi
        screenDensity = density
        // v3.2.0: capture DIRECTLY at stream size. Capturing 1080x2400 then
        // scaling every frame in software was the biggest delay/heat cause.
        val width = min(fullW, maxWidth)
        val height = max(2, fullH * width / fullW)
        captureWidth = width
        captureHeight = height

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = proj.createVirtualDisplay(
            "CTHRemoteSupport", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, null
        )

        captureThread = Thread {
            var lastSent = 0L
            while (running || projection != null) {
                var image: Image? = null
                try {
                    image = imageReader?.acquireLatestImage()
                    val now = System.currentTimeMillis()
                    // Backpressure: never queue stale frames behind a slow
                    // network — drop them so the controller sees "now",
                    // not seconds-old video. Queue pressure also lowers
                    // effective FPS/quality until it drains.
                    val queued = webSocket?.queueSize() ?: 0L
                    // Tight queue = low delay. 256KB queued on a 1Mbps
                    // uplink is ~2s of stale video; 48KB is ~0.4s.
                    val congested = queued > 32 * 1024L || feedbackRttMs > 600L
                    val effectiveFps = if (congested) max(3, fps / 2) else fps
                    val effectiveQuality =
                        if (congested) max(25, jpegQuality - 13) else jpegQuality
                    val frameIntervalMs = (1000L / effectiveFps).coerceAtLeast(50L)
                    if (image != null && controllerPresent && webSocket != null &&
                        now - lastSent >= frameIntervalMs
                    ) {
                        if (queued > 48 * 1024L) {
                            droppedFrames++ // latest-frame-only: skip, never queue
                        } else {
                            val jpeg = imageToJpeg(image, effectiveQuality)
                            if (jpeg != null && queued + jpeg.size <= 128 * 1024L) {
                                val framed = Buffer().writeByte(FRAME_SCREEN.toInt())
                                    .write(jpeg).readByteString()
                                if (webSocket?.send(framed) == true) lastSent = now
                                else droppedFrames++
                            } else droppedFrames++
                        }
                    }
                } catch (e: Exception) {
                    // Reader closed during shutdown.
                } finally {
                    try { image?.close() } catch (e: Exception) { /* ignore */ }
                }
                try {
                    Thread.sleep(if (controllerPresent) 30L else 250L)
                } catch (e: InterruptedException) {
                    break
                }
                if (!running && projection == null) break
            }
        }.apply { name = "host-capture"; isDaemon = true; start() }
    }

    private fun imageToJpeg(image: Image, quality: Int = jpegQuality): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        // Reuse one bitmap + output stream: per-frame allocation caused
        // GC pauses that showed up as screen stutter.
        var bitmap = reusableBitmap
        if (bitmap == null || bitmap.width != paddedWidth || bitmap.height != image.height) {
            bitmap?.recycle()
            bitmap = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            reusableBitmap = bitmap
        }
        bitmap.copyPixelsFromBuffer(buffer)
        var toCompress = bitmap
        if (rowPadding != 0) {
            toCompress = Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
        }
        if (toCompress.width > maxWidth) {
            val scaledHeight = max(1, toCompress.height * maxWidth / toCompress.width)
            val scaled = Bitmap.createScaledBitmap(toCompress, maxWidth, scaledHeight, true)
            if (toCompress !== bitmap) toCompress.recycle()
            toCompress = scaled
        }
        jpegOut.reset()
        toCompress.compress(Bitmap.CompressFormat.JPEG, quality, jpegOut)
        if (toCompress !== bitmap) toCompress.recycle()
        return jpegOut.toByteArray()
    }

    /** Quality preset changed width: resize virtual display + reader. */
    private fun resizeCaptureIfNeeded() {
        val display = virtualDisplay ?: return
        val metrics = resources.displayMetrics
        val fullW = metrics.widthPixels
        val fullH = metrics.heightPixels
        val width = min(fullW, maxWidth)
        val height = max(2, fullH * width / fullW)
        if (width == captureWidth && height == captureHeight) return
        try {
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            val old = imageReader
            imageReader = reader
            display.resize(width, height, screenDensity)
            display.surface = reader.surface
            captureWidth = width
            captureHeight = height
            try { old?.close() } catch (e: Exception) { /* ignore */ }
        } catch (e: Exception) { /* keep old size; stream continues */ }
    }

    private fun stopCapture() {
        try { virtualDisplay?.release() } catch (e: Exception) { /* ignore */ }
        virtualDisplay = null
        try { imageReader?.close() } catch (e: Exception) { /* ignore */ }
        imageReader = null
        projection?.let {
            try { it.unregisterCallback(projectionCallback) } catch (e: Exception) { /* ignore */ }
            try { it.stop() } catch (e: Exception) { /* ignore */ }
        }
        projection = null
        reusableBitmap?.recycle(); reusableBitmap = null
        captureThread?.interrupt()
        captureThread = null
    }

    // ------------------------------------------------------------------
    // Relay connection with automatic reconnect
    // ------------------------------------------------------------------

    private fun connect() {
        if (!running || authFailed) return
        if (connecting || webSocket != null || wakingServer) return
        // Render free tier sleeps after ~15 min idle; first request wakes
        // it (30-60s). Wake patiently over HTTPS with clear status instead
        // of error-looping. Skip when we authed recently (server awake).
        if (System.currentTimeMillis() - lastAuthOkMs > 10 * 60_000L) {
            wakingServer = true
            setStatus("সার্ভার জাগছে… প্রথমবার ৩০–৬০ সেকেন্ড লাগতে পারে, অপেক্ষা করুন।")
            val wakeGeneration = generation
            Thread {
                try {
                    val healthUrl = SERVER_URL.replaceFirst("wss://", "https://")
                        .replaceFirst("ws://", "http://") + "/health"
                    wakeClient.newCall(Request.Builder().url(healthUrl).build())
                        .execute().use { /* any response = server awake */ }
                } catch (e: Exception) { /* still try the socket below */ }
                mainHandler.post {
                    wakingServer = false
                    if (running && !authFailed && wakeGeneration == generation &&
                        webSocket == null && !connecting
                    ) openSocket()
                }
            }.apply { isDaemon = true; name = "host-wake"; start() }
            return
        }
        openSocket()
    }

    private fun openSocket() {
        if (!running || authFailed) return
        if (connecting || webSocket != null) return
        connecting = true
        val myGeneration = ++generation
        val request = try {
            Request.Builder().url(serverUrl).build()
        } catch (e: Exception) {
            setStatus("Connection problem. Check internet and try again.")
            return
        }
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (myGeneration != generation) return
                // Attempt counter resets only on auth_ok, never before auth.
                ws.send(
                    JSONObject().put("type", "auth").put("role", "host")
                        .put("code", pairingCode).put("password", password).toString()
                )
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (myGeneration != generation) return
                handleServerMessage(text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (myGeneration != generation) return
                connecting = false
                if (webSocket === ws) webSocket = null
                controllerPresent = false
                scheduleReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (myGeneration != generation) return
                connecting = false
                if (webSocket === ws) webSocket = null
                controllerPresent = false
                scheduleReconnect()
            }
        })
    }

    private fun cancelPendingReconnect() {
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        countdownRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
        countdownRunnable = null
        reconnectScheduled = false
    }

    private fun scheduleReconnect() {
        if (!running || authFailed || reconnectScheduled) return
        reconnectScheduled = true
        reconnectAttempt++
        // Fast first retry (~1s), then 2/4/8/16 capped 20s, + jitter so
        // host+controller don't retry in lockstep and collide.
        val delaySec = min(20L, reconnectBaseSec.toLong() shl min(reconnectAttempt - 1, 4))
        val scheduledGeneration = generation
        val delayMs = delaySec * 1000L + (Math.random() * 500).toLong()
        val deadline = System.currentTimeMillis() + delayMs
        val countdown = object : Runnable {
            override fun run() {
                if (!reconnectScheduled || scheduledGeneration != generation) return
                val remain = ((deadline - System.currentTimeMillis() + 999L) / 1000L)
                    .coerceAtLeast(0L)
                setStatus("ইন্টারনেট কেটে গেছে। ${remain} সেকেন্ড পরে নিজে আবার কানেক্ট হবে…")
                if (remain > 0L) mainHandler.postDelayed(this, 1000L)
            }
        }
        countdownRunnable = countdown
        mainHandler.post(countdown)
        val runnable = Runnable {
            reconnectScheduled = false
            reconnectRunnable = null
            countdownRunnable?.let { mainHandler.removeCallbacks(it) }
            countdownRunnable = null
            if (running && !authFailed && scheduledGeneration == generation) connect()
        }
        reconnectRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun sendJson(json: JSONObject) {
        webSocket?.send(json.toString())
    }

    private fun handleServerMessage(text: String) {
        val json = try { JSONObject(text) } catch (e: Exception) { return }
        when (json.optString("type")) {
            "auth_ok" -> {
                connecting = false
                lastAuthOkMs = System.currentTimeMillis()
                reconnectAttempt = 0
                cancelPendingReconnect()
                setStatus(
                    when {
                        projection == null -> "Host online. Tap notification to grant screen sharing consent."
                        controllerPresent -> "Controller connected."
                        else -> "Host online. Waiting for controller…"
                    }
                )
                if (controllerPresent) { sendDeviceInfo(); if (projection == null) sendScreenConsentAck() }
            }
            "peer" -> {
                controllerPresent = json.optBoolean("present", false)
                if (controllerPresent) {
                    val approvalOn = getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .getBoolean("host_approval", false)
                    if (approvalOn) {
                        controllerApproved = false
                        approvalPending = true
                        sendJson(JSONObject().put("type", "ack").put("what", "approval")
                            .put("approved", false))
                        setStatus("Controller অনুমতির অপেক্ষায় — notification বা অ্যাপে Approve করুন।")
                        approvalListener?.invoke(
                            trustedControllerName.ifEmpty { "Controller" })
                    } else {
                        controllerApproved = true
                        approvalPending = false
                        setStatus("Controller connected.")
                    }
                    sendDeviceInfo()
                    if (projection == null) sendScreenConsentAck()
                } else {
                    approvalPending = false
                    controllerApproved = true
                    setStatus("Controller disconnected. Host still running, waiting…")
                }
            }
            "error" -> {
                if (json.optString("code") == "role_taken") {
                    // Old relay still holding a stale socket: wait briefly
                    // and retry; the new relay replaces stale sockets.
                    connecting = false
                    setStatus("আগের কানেকশন বন্ধ হচ্ছে, আবার চেষ্টা হচ্ছে…")
                    try { webSocket?.close(1000, "role taken retry") } catch (e: Exception) { /* ignore */ }
                    webSocket = null
                    scheduleReconnect()
                    return
                }
                // Stop retrying wrong credentials; wait for the user to
                // fix the code/PIN and tap Start again.
                authFailed = true
                connecting = false
                val msg = when (json.optString("code")) {
                    "wrong_pin", "invalid" ->
                        "কোড বা PIN ভুল, আবার দেখে দিন। দুই ফোনে একই কোড আর PIN থাকতে হবে।"
                    "rate_limited" ->
                        "অনেকবার ভুল PIN দেওয়া হয়েছে। একটু অপেক্ষা করে সঠিক PIN দিন।"
                    "role_taken" ->
                        "এই কোডে অন্য ফোন ইতিমধ্যে Host হয়ে আছে। আগের ফোনে Stop করে আবার চেষ্টা করুন।"
                    else -> json.optString("message", "কানেকশন সমস্যা।")
                }
                setStatus(msg)
                try { webSocket?.close(1000, "auth error") } catch (e: Exception) { /* ignore */ }
                webSocket = null
            }
            "control" -> handleControl(json)
            "ping", "feedback" -> {
                feedbackRttMs = json.optLong("rtt", feedbackRttMs)
                if (json.optString("type") == "ping") {
                    sendJson(JSONObject().put("type", "pong").put("t", json.optLong("t"))
                        .put("dropped", droppedFrames))
                }
            }
            "chat" -> {
                val msg = json.optString("text").take(500)
                if (msg.isNotEmpty()) {
                    mainHandler.post {
                        Toast.makeText(this, "Controller: $msg", Toast.LENGTH_LONG).show()
                    }
                    chatListener?.invoke(msg)
                }
            }
            "file_offer" -> onIncomingFileOffer(json)
            "file_accept" -> onOutgoingFileAccepted(json.optString("id"))
            "file_reject" -> {
                if (json.optString("id") == outgoingFileId) {
                    outgoingBytes = null; outgoingFileId = null
                    setStatus("Controller rejected the file.")
                }
            }
            "file_chunk" -> onIncomingFileChunk(json)
        }
    }

    // ------------------------------------------------------------------
    // Controller commands
    // ------------------------------------------------------------------

    fun approveController() {
        controllerApproved = true
        approvalPending = false
        sendJson(JSONObject().put("type", "ack").put("what", "approval").put("approved", true))
        setStatus("Controller approved" +
            if (trustedControllerName.isNotEmpty()) ": $trustedControllerName" else ".")
    }

    fun rejectController() {
        controllerApproved = false
        approvalPending = false
        sendJson(JSONObject().put("type", "ack").put("what", "approval").put("approved", false))
        setStatus("Controller rejected. Host still running, waiting…")
    }

    private fun openMacro(name: String) {
        val action = when (name) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        try {
            startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            sendJson(JSONObject().put("type", "ack").put("what", "macro").put("name", name))
        } catch (e: Exception) { /* ignore */ }
    }

    private fun handleControl(json: JSONObject) {
        val action = json.optString("action")
        if (action == "hello") {
            trustedControllerName = json.optString("name").take(40)
            val ownName = getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getString("controller_name", "").orEmpty().trim()
                .ifEmpty { (Build.MANUFACTURER + " " + Build.MODEL).trim() }
            sendJson(JSONObject().put("type", "ack").put("what", "hello").put("name", ownName))
            if (approvalPending) {
                setStatus("‘$trustedControllerName’ অনুমতির অপেক্ষায় — Approve করুন।")
                approvalListener?.invoke(trustedControllerName.ifEmpty { "Controller" })
            } else if (controllerPresent) {
                setStatus("Controller connected: $trustedControllerName")
            }
            return
        }
        if (approvalPending && !controllerApproved) {
            // Blocked until the phone owner approves this session.
            sendJson(JSONObject().put("type", "ack").put("what", "approval")
                .put("approved", false))
            return
        }
        val service = RemoteAccessibilityService.instance
        val needsAccessibility = action in setOf(
            "tap", "longpress", "swipe", "global", "type_text"
        )
        if (needsAccessibility && service == null) {
            sendJson(JSONObject().put("type", "ack").put("what", "control_error")
                .put("error", "বাসার ফোনে Accessibility (CTH Remote Support Control) ON করা নেই — ওই ফোনের সেটিংস থেকে ON করতে হবে।"))
            setStatus("Controller কন্ট্রোল চাইছে, কিন্তু Accessibility ON নেই।")
            return
        }
        when (action) {
            "macro" -> openMacro(json.optString("name"))
            "tap" -> service?.tap(json.optDouble("x", 0.5).toFloat(), json.optDouble("y", 0.5).toFloat())
            "longpress" -> service?.longPress(json.optDouble("x", 0.5).toFloat(), json.optDouble("y", 0.5).toFloat())
            "swipe" -> service?.swipe(
                json.optDouble("x1", 0.5).toFloat(), json.optDouble("y1", 0.5).toFloat(),
                json.optDouble("x2", 0.5).toFloat(), json.optDouble("y2", 0.5).toFloat(),
                json.optLong("duration", 300L)
            )
            "global" -> {
                val ok = service?.globalAction(json.optString("name")) == true
                if (!ok) sendJson(JSONObject().put("type", "ack")
                    .put("what", "control_error")
                    .put("error", "এই কাজটা এই ফোনে Android করতে দিল না (যেমন পুরোনো Android-এ Lock)।"))
            }
            "type_text" -> typeText(json.optString("text").take(2000))
            "clipboard_get" -> sendClipboardToController()
            "volume_mute" -> muteVolume()
            "brightness" -> {
                openMacro("display")
                sendJson(JSONObject().put("type", "ack").put("what", "control_error")
                    .put("error", "Android সরাসরি brightness বদলাতে দেয় না — বাসার ফোনে Display সেটিংস খুলে দেওয়া হয়েছে।"))
            }
            "rotate_hint" -> sendJson(JSONObject().put("type", "ack")
                .put("what", "control_error")
                .put("error", "স্ক্রিন ঘোরানো বাসার ফোনের Auto-rotate-এর উপর নির্ভর করে; Controller থেকে জোর করে ঘোরানো যায় না।"))
            "volume" -> adjustVolume(json.optInt("dir", 0))
            "wake" -> wakeScreen()
            "torch" -> setTorch(json.optBoolean("on", !torchOn))
            "clipboard" -> setClipboard(json.optString("text").take(4000))
            "settings" -> {
                fps = json.optInt("fps", fps).coerceIn(1, 20)
                jpegQuality = json.optInt("quality", jpegQuality).coerceIn(20, 90)
                maxWidth = json.optInt("maxWidth", maxWidth).coerceIn(360, 1280)
                mainHandler.post { resizeCaptureIfNeeded() }
                sendJson(JSONObject().put("type", "ack").put("what", "settings")
                    .put("fps", fps).put("quality", jpegQuality).put("maxWidth", maxWidth))
            }
            "info" -> sendDeviceInfo()
            "apps" -> sendAppList()
            "open_app" -> openApp(json.optString("package"))
            "camera" -> {
                when (json.optString("mode")) {
                    "front" -> startCamera(true)
                    "back" -> startCamera(false)
                    else -> {
                        stopCamera()
                        sendJson(JSONObject().put("type", "ack").put("what", "camera").put("on", false))
                    }
                }
            }
            "toast" -> {
                val msg = json.optString("text").take(200)
                if (msg.isNotEmpty()) mainHandler.post {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun muteVolume() {
        try {
            val audio = getSystemService(AudioManager::class.java)
            val muted = audio.isStreamMute(AudioManager.STREAM_MUSIC)
            audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (muted) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE,
                AudioManager.FLAG_SHOW_UI
            )
            sendJson(JSONObject().put("type", "ack").put("what", "mute")
                .put("muted", !muted))
        } catch (e: Exception) {
            sendJson(JSONObject().put("type", "ack").put("what", "control_error")
                .put("error", "Mute করা গেল না এই ফোনে।"))
        }
    }

    private fun typeText(text: String) {
        if (text.isEmpty()) return
        // Clipboard first (paste fallback), then accessibility set-text.
        setClipboard(text)
        mainHandler.postDelayed({
            val ok = RemoteAccessibilityService.instance?.typeText(text) == true
            sendJson(JSONObject().put("type", "ack").put("what", "type_text")
                .put("ok", ok)
                .put("error", if (ok) "" else
                    "লেখা clipboard-এ বসানো হয়েছে। বাসার ফোনে লেখার জায়গায় ট্যাপ করে long-press → Paste করুন (কোনো field সিলেক্ট করা ছিল না)।"))
        }, 150L)
    }

    private fun sendClipboardToController() {
        mainHandler.post {
            try {
                val clipboard = getSystemService(ClipboardManager::class.java)
                val text = clipboard.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
                if (text.isEmpty()) {
                    sendJson(JSONObject().put("type", "ack").put("what", "control_error")
                        .put("error", "বাসার ফোনের clipboard খালি, অথবা Android পেছন থেকে clipboard পড়তে দিল না।"))
                } else {
                    sendJson(JSONObject().put("type", "clipboard")
                        .put("text", text.take(4000)))
                }
            } catch (e: Exception) {
                sendJson(JSONObject().put("type", "ack").put("what", "control_error")
                    .put("error", "Clipboard পড়া গেল না (Android বাধা দিয়েছে)।"))
            }
        }
    }

    private fun adjustVolume(dir: Int) {
        try {
            val audio = getSystemService(AudioManager::class.java)
            audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (dir >= 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI
            )
        } catch (e: Exception) { /* ignore */ }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        try {
            val power = getSystemService(PowerManager::class.java)
            val lock = power.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "CTHRemoteSupport:wake"
            )
            lock.setReferenceCounted(false)
            lock.acquire(10_000L)
        } catch (e: Exception) { /* ignore */ }
    }

    private fun setTorch(on: Boolean) {
        try {
            val cameraManager = getSystemService(CameraManager::class.java)
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return
            cameraManager.setTorchMode(cameraId, on)
            torchOn = on
            sendJson(JSONObject().put("type", "ack").put("what", "torch").put("on", on))
        } catch (e: Exception) { /* ignore */ }
    }

    private fun setClipboard(text: String) {
        if (text.isEmpty()) return
        mainHandler.post {
            try {
                val clipboard = getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("CTH Remote Support", text))
                Toast.makeText(this, "Clipboard text received from controller", Toast.LENGTH_SHORT).show()
                sendJson(JSONObject().put("type", "ack").put("what", "clipboard_set")
                    .put("ok", true))
            } catch (e: Exception) {
                sendJson(JSONObject().put("type", "ack").put("what", "control_error")
                    .put("error", "Clipboard-এ বসানো গেল না (Android বাধা দিয়েছে)।"))
            }
        }
    }

    // ------------------------------------------------------------------
    // Device info + app launcher
    // ------------------------------------------------------------------

    private fun sendDeviceInfo() {
        try {
            val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val charging = (batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

            var network = "unknown"
            try {
                val cm = getSystemService(ConnectivityManager::class.java)
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                network = when {
                    caps == null -> "offline"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                    else -> "other"
                }
            } catch (e: Exception) { /* ignore */ }

            val metrics = resources.displayMetrics
            var freeGb = -1.0
            try {
                val stat = StatFs(Environment.getDataDirectory().path)
                freeGb = stat.availableBytes / 1_073_741_824.0
            } catch (e: Exception) { /* ignore */ }

            sendJson(
                JSONObject().put("type", "info")
                    .put("model", Build.MODEL ?: "")
                    .put("manufacturer", Build.MANUFACTURER ?: "")
                    .put("android", Build.VERSION.RELEASE ?: "")
                    .put("sdk", Build.VERSION.SDK_INT)
                    .put("battery", batteryPct)
                    .put("charging", charging)
                    .put("network", network)
                    .put("screen", "${metrics.widthPixels}x${metrics.heightPixels}")
                    .put("freeGb", freeGb)
                    .put("uptimeMin", SystemClock.elapsedRealtime() / 60000L)
                    .put("accessibility", RemoteAccessibilityService.isEnabled())
                    .put("torch", torchOn)
                    .put("sessionSec", (System.currentTimeMillis() - sessionStartMs) / 1000L)
            )
        } catch (e: Exception) { /* ignore */ }
    }

    private fun launcherApps(): List<Pair<String, String>> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val resolved = packageManager.queryIntentActivities(intent, 0)
        return resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = info.loadLabel(packageManager)?.toString() ?: pkg
            label to pkg
        }.distinctBy { it.second }.sortedBy { it.first.lowercase() }.take(200)
    }

    private fun sendAppList() {
        try {
            val array = JSONArray()
            for ((label, pkg) in launcherApps()) {
                array.put(JSONObject().put("label", label).put("package", pkg))
            }
            sendJson(JSONObject().put("type", "app_list").put("apps", array))
        } catch (e: Exception) { /* ignore */ }
    }

    private fun openApp(pkg: String) {
        // Only launch apps that appear in the launcher list we sent.
        if (pkg.isEmpty() || launcherApps().none { it.second == pkg }) {
            sendJson(JSONObject().put("type", "ack").put("what", "control_error")
                .put("error", "এই অ্যাপটা বাসার ফোনে পাওয়া গেল না।"))
            return
        }
        try {
            val launch = packageManager.getLaunchIntentForPackage(pkg)
                ?: throw Exception("no launch intent")
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
            sendJson(JSONObject().put("type", "ack").put("what", "open_app")
                .put("package", pkg))
        } catch (e: Exception) {
            sendJson(JSONObject().put("type", "ack").put("what", "control_error")
                .put("error", "অ্যাপটা খোলা গেল না বাসার ফোনে।"))
        }
    }

    // ------------------------------------------------------------------
    // File transfer (small files, explicit accept on receiving side)
    // ------------------------------------------------------------------

    private fun onIncomingFileOffer(json: JSONObject) {
        val id = json.optString("id")
        val name = json.optString("name").substringAfterLast('/').take(120)
        val size = json.optLong("size", 0L)
        if (id.isEmpty() || name.isEmpty() || size <= 0 || size > MAX_FILE_BYTES) {
            sendJson(JSONObject().put("type", "file_reject").put("id", id))
            return
        }
        pendingFileId = id
        pendingFileName = name
        pendingFileSize = size
        incomingChunks.clear()
        incomingExpectedChunks = ((size + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()
        setStatus("Controller wants to send file: $name (${size / 1024} KB). Accept?")
        fileOfferListener?.invoke(name, size)
        notifyFileOffer(name, size)
    }

    fun acceptIncomingFile() {
        val id = pendingFileId ?: return
        sendJson(JSONObject().put("type", "file_accept").put("id", id))
        setStatus("Receiving file $pendingFileName…")
    }

    fun rejectIncomingFile() {
        val id = pendingFileId ?: return
        sendJson(JSONObject().put("type", "file_reject").put("id", id))
        pendingFileId = null
        incomingChunks.clear()
        setStatus("File rejected.")
    }

    private fun onIncomingFileChunk(json: JSONObject) {
        if (json.optString("id") != pendingFileId) return
        val seq = json.optInt("seq", -1)
        if (seq < 0 || seq >= incomingExpectedChunks) return
        try {
            incomingChunks[seq] = Base64.decode(json.optString("data"), Base64.NO_WRAP)
        } catch (e: Exception) { return }
        if (incomingChunks.size >= incomingExpectedChunks) {
            val out = ByteArrayOutputStream()
            for (i in 0 until incomingExpectedChunks) {
                incomingChunks[i]?.let { out.write(it) }
            }
            val saved = saveToDownloads(pendingFileName, out.toByteArray())
            setStatus(if (saved) "File saved to Downloads: $pendingFileName" else "File received but save failed.")
            pendingFileId = null
            incomingChunks.clear()
        }
    }

    /** Called from MainActivity (host UI) to offer a file to the controller. */
    fun offerFileToController(name: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > MAX_FILE_BYTES) {
            setStatus("File too large (max ${MAX_FILE_BYTES / 1024} KB).")
            return
        }
        outgoingFileId = "h" + System.currentTimeMillis()
        outgoingBytes = bytes
        outgoingName = name.substringAfterLast('/').take(120)
        sendJson(
            JSONObject().put("type", "file_offer").put("id", outgoingFileId)
                .put("name", outgoingName).put("size", bytes.size)
        )
        setStatus("Waiting for controller to accept file $outgoingName…")
    }

    private fun onOutgoingFileAccepted(id: String) {
        if (id != outgoingFileId) return
        val bytes = outgoingBytes ?: return
        Thread {
            var seq = 0
            var offset = 0
            while (offset < bytes.size) {
                val end = min(bytes.size, offset + CHUNK_BYTES)
                val chunk = bytes.copyOfRange(offset, end)
                sendJson(
                    JSONObject().put("type", "file_chunk").put("id", id).put("seq", seq)
                        .put("data", Base64.encodeToString(chunk, Base64.NO_WRAP))
                )
                seq++; offset = end
                try { Thread.sleep(30L) } catch (e: InterruptedException) { break }
            }
            outgoingBytes = null; outgoingFileId = null
            setStatus("File sent: $outgoingName")
        }.apply { isDaemon = true; start() }
    }

    fun sendChatToController(text: String) {
        if (text.isBlank()) return
        sendJson(JSONObject().put("type", "chat").put("text", text.take(500)))
    }

    private fun saveToDownloads(name: String, bytes: ByteArray): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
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
    // Camera streaming (explicit CAMERA permission on host; Android shows
    // its camera indicator while in use — never hidden)
    // ------------------------------------------------------------------

    private var cameraThread: android.os.HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: android.hardware.camera2.CameraDevice? = null
    private var cameraSession: android.hardware.camera2.CameraCaptureSession? = null
    private var cameraReader: ImageReader? = null
    @Volatile private var cameraStreaming = false
    private var lastCameraFrameMs = 0L

    fun startCamera(front: Boolean) {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            sendJson(JSONObject().put("type", "ack").put("what", "camera")
                .put("error", "CAMERA permission not granted on host"))
            setStatus("Controller asked for camera, but CAMERA permission is not granted on this phone.")
            return
        }
        stopCamera()
        try {
            val manager = getSystemService(CameraManager::class.java)
            val wantedFacing = if (front)
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
            else
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
            var cameraId: String? = null
            for (id in manager.cameraIdList) {
                val facing = manager.getCameraCharacteristics(id)
                    .get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)
                if (facing == wantedFacing) { cameraId = id; break }
            }
            if (cameraId == null) cameraId = manager.cameraIdList.firstOrNull()
            if (cameraId == null) {
                sendJson(JSONObject().put("type", "ack").put("what", "camera")
                    .put("error", "No camera found"))
                return
            }
            // Pick a JPEG size no larger than 1280x720.
            val characteristics = manager.getCameraCharacteristics(cameraId)
            val map = characteristics.get(
                android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
            )
            val sizes = map?.getOutputSizes(android.graphics.ImageFormat.JPEG)
                ?.filter { it.width <= 1280 && it.height <= 720 }
                ?.maxByOrNull { it.width * it.height }
            val width = sizes?.width ?: 640
            val height = sizes?.height ?: 480

            cameraThread = android.os.HandlerThread("host-camera").apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
            val reader = ImageReader.newInstance(width, height, android.graphics.ImageFormat.JPEG, 2)
            cameraReader = reader
            reader.setOnImageAvailableListener({ r ->
                var image: Image? = null
                try {
                    image = r.acquireLatestImage()
                    val now = System.currentTimeMillis()
                    if (image != null && cameraStreaming && controllerPresent &&
                        now - lastCameraFrameMs >= 200L // ~5 fps camera
                    ) {
                        val buffer = image.planes[0].buffer
                        val jpeg = ByteArray(buffer.remaining())
                        buffer.get(jpeg)
                        if ((webSocket?.queueSize() ?: 0L) <= 64 * 1024L) {
                            webSocket?.send(
                                Buffer().writeByte(FRAME_CAMERA.toInt())
                                    .write(jpeg).readByteString()
                            )
                        } else droppedFrames++
                        lastCameraFrameMs = now
                    }
                } catch (e: Exception) {
                    // Reader closed during shutdown.
                } finally {
                    try { image?.close() } catch (e: Exception) { /* ignore */ }
                }
            }, cameraHandler)

            cameraStreaming = true
            manager.openCamera(cameraId, object : android.hardware.camera2.CameraDevice.StateCallback() {
                override fun onOpened(camera: android.hardware.camera2.CameraDevice) {
                    cameraDevice = camera
                    try {
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(reader.surface),
                            object : android.hardware.camera2.CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: android.hardware.camera2.CameraCaptureSession) {
                                    cameraSession = session
                                    try {
                                        val request = camera.createCaptureRequest(
                                            android.hardware.camera2.CameraDevice.TEMPLATE_PREVIEW
                                        ).apply { addTarget(reader.surface) }
                                        session.setRepeatingRequest(request.build(), null, cameraHandler)
                                        sendJson(JSONObject().put("type", "ack").put("what", "camera")
                                            .put("on", true).put("front", front))
                                        setStatus("Camera streaming to controller (Android camera indicator is shown).")
                                    } catch (e: Exception) { /* ignore */ }
                                }
                                override fun onConfigureFailed(session: android.hardware.camera2.CameraCaptureSession) {
                                    sendJson(JSONObject().put("type", "ack").put("what", "camera")
                                        .put("error", "Camera configure failed"))
                                }
                            },
                            cameraHandler
                        )
                    } catch (e: Exception) { /* ignore */ }
                }
                override fun onDisconnected(camera: android.hardware.camera2.CameraDevice) {
                    camera.close()
                }
                override fun onError(camera: android.hardware.camera2.CameraDevice, error: Int) {
                    camera.close()
                    sendJson(JSONObject().put("type", "ack").put("what", "camera")
                        .put("error", "Camera error $error"))
                }
            }, cameraHandler)
        } catch (e: Exception) {
            sendJson(JSONObject().put("type", "ack").put("what", "camera")
                .put("error", e.message ?: "camera failed"))
        }
    }

    fun stopCamera() {
        cameraStreaming = false
        try { cameraSession?.close() } catch (e: Exception) { /* ignore */ }
        cameraSession = null
        try { cameraDevice?.close() } catch (e: Exception) { /* ignore */ }
        cameraDevice = null
        try { cameraReader?.close() } catch (e: Exception) { /* ignore */ }
        cameraReader = null
        try { cameraThread?.quitSafely() } catch (e: Exception) { /* ignore */ }
        cameraThread = null
        cameraHandler = null
    }

    /** Called by NotificationForwardService when forwarding is enabled. */
    fun forwardNotification(app: String, title: String, text: String, timeMs: Long) {
        if (!running || !controllerPresent) return
        sendJson(
            JSONObject().put("type", "notification")
                .put("app", app.take(80)).put("title", title.take(200))
                .put("text", text.take(500)).put("time", timeMs)
        )
    }

    // ------------------------------------------------------------------
    // Notification / wake lock / shutdown
    // ------------------------------------------------------------------

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID, "Remote support session", NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shown while this phone is sharing its screen for remote support."
        }
        manager.createNotificationChannel(channel)
    }

    private fun sendScreenConsentAck() {
        sendJson(
            JSONObject().put("type", "ack").put("what", "screen")
                .put("on", false).put("error", "consent_needed")
        )
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .putExtra("grant_consent", projection == null)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, HostService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(if (projection != null) "CTH Remote Support — sharing screen" else "CTH Remote Support — tap to share screen")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .apply {
                if (approvalPending) {
                    val approveIntent = PendingIntent.getService(
                        this@HostService, 5,
                        Intent(this@HostService, HostService::class.java).setAction(ACTION_APPROVE),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val rejectIntent = PendingIntent.getService(
                        this@HostService, 6,
                        Intent(this@HostService, HostService::class.java).setAction(ACTION_REJECT_HOST),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    addAction(Notification.Action.Builder(null, "Approve", approveIntent).build())
                    addAction(Notification.Action.Builder(null, "Reject", rejectIntent).build())
                }
            }
            .build()
    }

    private fun notifyFileOffer(name: String, size: Long) {
        val manager = getSystemService(NotificationManager::class.java)
        val acceptIntent = PendingIntent.getService(
            this, 3, Intent(this, HostService::class.java).setAction(ACTION_FILE_ACCEPT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val rejectIntent = PendingIntent.getService(
            this, 4, Intent(this, HostService::class.java).setAction(ACTION_FILE_REJECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Incoming file from controller")
            .setContentText("$name (${size / 1024} KB) — Accept to save to Downloads")
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "Accept", acceptIntent).build())
            .addAction(Notification.Action.Builder(null, "Reject", rejectIntent).build())
            .build()
        manager.notify(NOTIFICATION_ID + 2, notification)
    }

    private fun startForegroundWithType(notification: Notification, withProjection: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (withProjection)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            else
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            try {
                startForeground(NOTIFICATION_ID, notification, type)
            } catch (e: Exception) {
                // Fall back so the visible service/notification still starts.
                try { startForeground(NOTIFICATION_ID, notification) } catch (e2: Exception) { /* ignore */ }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun setStatus(text: String) {
        statusText = text
        statusListener?.invoke(text)
        if (isRunning) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    private fun notifyConsentNeeded() {
        val manager = getSystemService(NotificationManager::class.java)
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("CTH Remote Support")
            .setContentText("Host stopped. Open the app and grant screen-capture consent again.")
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID + 1, notification)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "CTHRemoteSupport:host"
        ).apply { setReferenceCounted(false); acquire(4 * 60 * 60 * 1000L) }
    }

    private fun stopEverything() {
        running = false
        isRunning = false
        controllerPresent = false
        generation++
        cancelPendingReconnect()
        mainHandler.removeCallbacksAndMessages(null)
        stopCamera()
        if (torchOn) setTorch(false)
        try { webSocket?.close(1000, "host stopped") } catch (e: Exception) { /* ignore */ }
        webSocket = null
        stopCapture()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) { /* ignore */ }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "remote_support"
        private const val NOTIFICATION_ID = 1001
        const val MAX_FILE_BYTES = 1024 * 1024
        const val CHUNK_BYTES = 48 * 1024
        const val FRAME_SCREEN: Byte = 1
        const val FRAME_CAMERA: Byte = 2

        const val SERVER_URL = "wss://cth-remote-support-relay.onrender.com"
        const val ACTION_STOP = "com.mehebub.remotesupport.STOP_HOST"
        const val ACTION_BOOT_START = "com.mehebub.remotesupport.BOOT_START_HOST"
        const val ACTION_FILE_ACCEPT = "com.mehebub.remotesupport.FILE_ACCEPT"
        const val ACTION_FILE_REJECT = "com.mehebub.remotesupport.FILE_REJECT"
        const val ACTION_APPROVE = "com.mehebub.remotesupport.APPROVE_CONTROLLER"
        const val ACTION_REJECT_HOST = "com.mehebub.remotesupport.REJECT_CONTROLLER"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_SERVER_URL = "server_url"
        const val EXTRA_CODE = "code"
        const val EXTRA_PASSWORD = "password"
        const val EXTRA_FPS = "fps"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_MAX_WIDTH = "max_width"
        const val EXTRA_RECONNECT_SEC = "reconnect_sec"
        const val EXTRA_KEEP_AWAKE = "keep_awake"

        @Volatile var isRunning = false
            private set
        @Volatile var instance: HostService? = null
            private set
        @Volatile var statusListener: ((String) -> Unit)? = null
        @Volatile var chatListener: ((String) -> Unit)? = null
        @Volatile var fileOfferListener: ((String, Long) -> Unit)? = null
        @Volatile var approvalListener: ((String) -> Unit)? = null

        fun start(
            context: Context, resultCode: Int, data: Intent,
            serverUrl: String, code: String, password: String,
            fps: Int, quality: Int, maxWidth: Int,
            reconnectSec: Int = 1, keepAwake: Boolean = true
        ) {
            val intent = Intent(context, HostService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
                putExtra(EXTRA_CODE, code)
                putExtra(EXTRA_PASSWORD, password)
                putExtra(EXTRA_FPS, fps)
                putExtra(EXTRA_QUALITY, quality)
                putExtra(EXTRA_MAX_WIDTH, maxWidth)
                putExtra(EXTRA_RECONNECT_SEC, reconnectSec)
                putExtra(EXTRA_KEEP_AWAKE, keepAwake)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Reboot auto-connect: relay/control/camera/notifications come up
         *  immediately; screen capture waits for one consent tap. */
        fun startAfterBoot(context: Context) {
            val intent = Intent(context, HostService::class.java)
                .setAction(ACTION_BOOT_START)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) { /* MIUI/Android may block; app open retries */ }
        }

        fun stop(context: Context) {
            val intent = Intent(context, HostService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
