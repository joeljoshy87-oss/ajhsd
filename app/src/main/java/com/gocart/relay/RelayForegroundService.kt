package com.gocart.relay

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class RelayForegroundService : Service() {

    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val relayActive = AtomicBoolean(false)

    @Volatile
    private var bridgeModule: PyObject? = null
    private var eventPollingJob: Job? = null
    private val grabberLock = Any()
    private var frameGrabber: RtmpFrameGrabber? = null
    @Volatile
    private var activeRtmpUrl: String? = null
    @Volatile
    private var activeCam2Url: String? = null
    @Volatile
    private var activeMaxEdge: Int = MAX_EDGE_480P
    private var espManager: EspTransportManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotificationUpdateMs = 0L
    private var lastStreamLogMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        val bundleDir = MobileZipManager.getBundleDir(this)
        val valid = MobileZipManager.isValidBundleDir(bundleDir)
        RelayStateRepository.update { cur ->
            cur.copy(
                bundleLoaded = valid,
                bundleDir = if (valid) bundleDir.absolutePath else cur.bundleDir
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val colabUrl = intent.getStringExtra(EXTRA_COLAB_URL).orEmpty().trim()
                val rtmpUrl = intent.getStringExtra(EXTRA_RTMP_URL).orEmpty().trim()
                val cam2Url = intent.getStringExtra(EXTRA_CAM2_URL)?.trim()?.takeIf { it.isNotEmpty() }
                val espUrl = intent.getStringExtra(EXTRA_ESP_URL)?.trim()?.takeIf { it.isNotEmpty() }
                val explicitBundle = intent.getStringExtra(EXTRA_BUNDLE_DIR)?.trim()?.takeIf { it.isNotEmpty() }
                val maxEdge = normalizeMaxEdge(intent.getIntExtra(EXTRA_MAX_EDGE, MAX_EDGE_480P))
                val hasCameraPerm = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                val includeCamera = RelayConfig.usesLocalCameraSource(rtmpUrl, cam2Url) && hasCameraPerm
                startForegroundCompat(buildNotification(RelayStateRepository.uiState.value), includeCamera)
                workerExecutor.execute {
                    startRelayPipeline(colabUrl, rtmpUrl, cam2Url, espUrl, explicitBundle, maxEdge)
                }
            }

            ACTION_SEND_COMMAND -> {
                val command = intent.getStringExtra(EXTRA_COMMAND).orEmpty()
                if (command.isNotBlank()) {
                    workerExecutor.execute {
                        dispatchCommand(command)
                    }
                }
            }

            ACTION_ENROLL -> {
                val name = intent.getStringExtra(EXTRA_ENROLL_NAME).orEmpty()
                val priceCents = intent.getIntExtra(EXTRA_ENROLL_PRICE_CENTS, 0)
                val skuId = intent.getStringExtra(EXTRA_ENROLL_SKU_ID).orEmpty()
                val barcode = intent.getStringExtra(EXTRA_ENROLL_BARCODE).orEmpty()
                val weightGrams = intent.getDoubleExtra(EXTRA_ENROLL_WEIGHT_GRAMS, 0.0)
                val frameCount = intent.getIntExtra(EXTRA_ENROLL_FRAME_COUNT, DEFAULT_ENROLL_FRAME_COUNT)
                val packagingType = intent.getStringExtra(EXTRA_ENROLL_PACKAGING_TYPE)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                if (name.isNotBlank()) {
                    workerExecutor.execute {
                        dispatchEnroll(
                            name,
                            priceCents,
                            skuId,
                            barcode,
                            weightGrams,
                            frameCount,
                            packagingType
                        )
                    }
                }
            }

            ACTION_REFOCUS -> {
                workerExecutor.execute {
                    val grabber = synchronized(grabberLock) { frameGrabber }
                    if (!relayActive.get() || grabber == null) {
                        RelayStateRepository.appendLog("[Cam] Refocus skipped: relay camera not active.")
                    } else if (!grabber.triggerRefocus()) {
                        RelayStateRepository.appendLog("[Cam] Refocus applies to local phone:// camera sources only.")
                    }
                }
            }

            ACTION_SET_RESOLUTION -> {
                val nextMaxEdge = normalizeMaxEdge(intent.getIntExtra(EXTRA_MAX_EDGE, MAX_EDGE_480P))
                workerExecutor.execute {
                    if (activeMaxEdge == nextMaxEdge) return@execute
                    activeMaxEdge = nextMaxEdge
                    val resLabel = if (nextMaxEdge >= MAX_EDGE_720P) "720p (1280px)" else "480p (640px)"
                    RelayStateRepository.appendLog("[Cam] Stream resolution -> $resLabel")
                    if (!relayActive.get()) return@execute
                    val rtmp = activeRtmpUrl
                    val hadGrabber = synchronized(grabberLock) { frameGrabber != null }
                    if (hadGrabber && !rtmp.isNullOrBlank()) {
                        val useCam2 = RelayStateRepository.uiState.value.modalities["use_cam2"] ?: true
                        stopFrameGrabberLocked()
                        startFrameGrabberIfStoppedLocked(
                            rtmpUrl = rtmp,
                            cam2Url = activeCam2Url,
                            initialCam2Active = useCam2
                        )
                    }
                }
            }

            ACTION_STOP -> {
                workerExecutor.execute {
                    stopRelayPipeline(finalStatus = RelayStatus.STOPPED, logLine = "[Relay] Stopping...")
                    stopSelfCompat()
                }
            }

            else -> {
                // Satisfy Android 14/15 foreground timeout if restarted with a null intent.
                startForegroundCompat(buildNotification(RelayStateRepository.uiState.value))
                workerExecutor.execute {
                    if (!relayActive.get()) {
                        stopSelfCompat()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        relayActive.set(false)
        eventPollingJob?.cancel()
        eventPollingJob = null
        try {
            espManager?.stop()
        } catch (_: Throwable) {
        }
        espManager = null
        activeRtmpUrl = null
        activeCam2Url = null
        stopFrameGrabberLocked()
        try {
            bridgeModule?.callAttr("stop_relay")
        } catch (_: Throwable) {
        }
        bridgeModule = null
        releaseWakeLock()
        serviceScope.cancel()
        workerExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startRelayPipeline(
        colabUrl: String,
        rtmpUrl: String,
        cam2Url: String?,
        espUrl: String?,
        explicitBundlePath: String?,
        maxEdge: Int = MAX_EDGE_480P
    ) {
        stopRelayPipeline(finalStatus = RelayStatus.CONNECTING, logLine = null)
        activeMaxEdge = normalizeMaxEdge(maxEdge)

        val bundleDir = explicitBundlePath?.let { File(it) } ?: MobileZipManager.getBundleDir(this)
        if (!MobileZipManager.isValidBundleDir(bundleDir)) {
            val msg = "[Error] mobile_part.zip not loaded; upload bundle first."
            RelayStateRepository.appendLog(msg)
            RelayStateRepository.update {
                it.copy(
                    isRunning = false,
                    isWsConnected = false,
                    status = RelayStatus.ERROR,
                    bundleLoaded = false,
                    lastEventMessage = msg
                )
            }
            stopSelfCompat()
            return
        }

        if (colabUrl.isEmpty() || rtmpUrl.isEmpty()) {
            val msg = "[Error] Colab URL and Cam 1 URL are required."
            RelayStateRepository.appendLog(msg)
            RelayStateRepository.update {
                it.copy(
                    isRunning = false,
                    isWsConnected = false,
                    status = RelayStatus.ERROR,
                    lastEventMessage = msg
                )
            }
            stopSelfCompat()
            return
        }

        if (RelayConfig.usesLocalCameraSource(rtmpUrl, cam2Url) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            val msg = "[Error] Camera permission is required for phone:// camera source."
            RelayStateRepository.appendLog(msg)
            RelayStateRepository.update {
                it.copy(
                    isRunning = false,
                    isWsConnected = false,
                    status = RelayStatus.ERROR,
                    lastEventMessage = msg
                )
            }
            stopSelfCompat()
            return
        }

        try {
            acquireWakeLock()
            val py = ensurePython()
            val bridge = py.getModule("bridge_runner")

            val loadJson = bridge.callAttr("load_bundle", bundleDir.absolutePath).toString()
            val loadObj = JSONObject(loadJson)
            if (!loadObj.optBoolean("ok", false)) {
                error("Bundle verification failed: $loadJson")
            }

            val normalizedWsUrl = bridge.callAttr("normalize_colab_ws_url", colabUrl).toString()

            val espSpec = RelayConfig.parseEspEndpoint(espUrl)
            val espWsUrl = if (espSpec?.mode == EspTransportMode.WEBSOCKET) espSpec.normalizedUrl else null
            val initialEspText = if (espSpec != null && espSpec.mode != EspTransportMode.NONE) {
                "ESP: Connecting"
            } else {
                "ESP: OFF"
            }

            RelayStateRepository.update {
                it.copy(
                    isRunning = true,
                    isWsConnected = false,
                    status = RelayStatus.CONNECTING,
                    bundleLoaded = true,
                    bundleDir = bundleDir.absolutePath,
                    fps = 0.0,
                    inferMs = 0.0,
                    droppedFrames = 0,
                    espConnected = false,
                    espStatusText = initialEspText,
                    modalities = emptyMap(),
                    modesBadgeText = "ALL ON"
                )
            }
            updateNotification(force = true)

            val started = bridge.callAttr("start_relay", normalizedWsUrl, bundleDir.absolutePath, espWsUrl).toBoolean()
            if (!started) {
                error("bridge_runner.start_relay returned false")
            }

            bridgeModule = bridge
            activeRtmpUrl = rtmpUrl
            activeCam2Url = cam2Url
            relayActive.set(true)
            startEventPollingLoop(bridge)

            if (espSpec != null && espSpec.mode != EspTransportMode.NONE && espSpec.mode != EspTransportMode.WEBSOCKET) {
                val mgr = EspTransportManager(
                    context = applicationContext,
                    endpoint = espSpec,
                    onLine = { rawLine ->
                        val mod = bridgeModule
                        if (relayActive.get() && mod != null) {
                            try {
                                val tsSec = SystemClock.elapsedRealtime() / 1000.0
                                mod.callAttr("ingest_esp_signal", rawLine, tsSec)
                            } catch (t: Throwable) {
                                RelayStateRepository.appendLog("[ESP] ingest failed: ${t.message}")
                            }
                        }
                    },
                    onStatus = { state, msg ->
                        if (msg.isNotEmpty()) RelayStateRepository.appendLog(msg)
                        val label = when (state) {
                            "connected" -> "ESP: Connected"
                            "listening" -> "ESP: Listening"
                            "connecting" -> "ESP: Connecting"
                            "reconnecting" -> "ESP: Waiting"
                            "error" -> "ESP: Error"
                            else -> "ESP: $state"
                        }
                        RelayStateRepository.update { cur ->
                            val keepLiveReadout = state == "connected" && cur.espStatusText.startsWith("ESP: ") &&
                                (cur.espStatusText.contains("g") || cur.espStatusText.contains("raw:"))
                            cur.copy(
                                espConnected = (state == "connected" || state == "listening"),
                                espStatusText = if (keepLiveReadout) cur.espStatusText else label
                            )
                        }
                    }
                )
                espManager = mgr
                mgr.start()
            }

            startFrameGrabberIfStoppedLocked(rtmpUrl, cam2Url)
        } catch (t: Throwable) {
            val err = "[Error] Failed to start relay: ${t.message}"
            RelayStateRepository.appendLog(err)
            stopRelayPipeline(finalStatus = RelayStatus.ERROR, logLine = null)
            RelayStateRepository.update { it.copy(lastEventMessage = err) }
            stopSelfCompat()
        }
    }

    private fun startEventPollingLoop(bridge: PyObject) {
        eventPollingJob?.cancel()
        eventPollingJob = serviceScope.launch {
            while (isActive && relayActive.get()) {
                try {
                    val batchJson = bridge.callAttr("next_event_batch", EVENT_POLL_WAIT_S).toString()
                    if (batchJson.isBlank() || batchJson == "[]") continue
                    val array = JSONArray(batchJson)
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        val shouldStop = handleBridgeEvent(obj)
                        if (shouldStop) {
                            return@launch
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (!relayActive.get()) break
                    RelayStateRepository.appendLog("[Relay] Event poll error: ${t.message}")
                }
            }
        }
    }

    private fun dispatchCommand(command: String) {
        val mod = bridgeModule
        if (!relayActive.get() || mod == null) {
            RelayStateRepository.appendLog("[CLI] Relay is not running.")
            return
        }
        try {
            val respJson = mod.callAttr("send_command", command).toString()
            val obj = JSONObject(respJson)
            val ok = obj.optBoolean("ok", false)
            val action = obj.optString("action", "")
            val msg = obj.optString("message", "")
            if (ok) {
                val label = if (action == "quit") "Quit requested" else "Sent: ${command.trim()}"
                RelayStateRepository.appendLog("[CLI] $label")
            } else {
                RelayStateRepository.appendLog("[CLI] ${msg.ifBlank { "Ignored command: ${command.trim()}" }}")
            }
        } catch (t: Throwable) {
            RelayStateRepository.appendLog("[CLI] Command error: ${t.message}")
        }
    }

    private fun dispatchEnroll(
        name: String,
        priceCents: Int,
        skuId: String,
        barcode: String,
        weightGrams: Double,
        frameCount: Int,
        packagingType: String? = null
    ) {
        val mod = bridgeModule
        if (!relayActive.get() || mod == null) {
            val msg = "[Enroll] Relay is not running."
            RelayStateRepository.appendLog(msg)
            RelayStateRepository.update { it.copy(enrollInProgress = false, lastEventMessage = msg) }
            return
        }
        try {
            RelayStateRepository.update {
                it.copy(
                    enrollInProgress = true,
                    enrollStatusText = "[Enroll] Requesting capture for $name..."
                )
            }
            val respJson = mod.callAttr(
                "send_enroll_command",
                name,
                priceCents,
                skuId,
                barcode,
                weightGrams,
                frameCount,
                packagingType
            ).toString()
            val obj = JSONObject(respJson)
            val ok = obj.optBoolean("ok", false)
            val msg = obj.optString("message", "")
            if (ok) {
                RelayStateRepository.appendLog("[Enroll] Capture requested: $name ($skuId)")
            } else {
                val err = "[Enroll] ${msg.ifBlank { "Enroll request rejected." }}"
                RelayStateRepository.appendLog(err)
                RelayStateRepository.update {
                    it.copy(
                        enrollInProgress = false,
                        enrollStatusText = err,
                        lastEventMessage = err
                    )
                }
            }
        } catch (t: Throwable) {
            val err = "[Enroll] Command error: ${t.message}"
            RelayStateRepository.appendLog(err)
            RelayStateRepository.update {
                it.copy(
                    enrollInProgress = false,
                    enrollStatusText = err,
                    lastEventMessage = err
                )
            }
        }
    }

    private fun stopRelayPipeline(finalStatus: RelayStatus, logLine: String?) {
        relayActive.set(false)
        eventPollingJob?.cancel()
        eventPollingJob = null
        if (!logLine.isNullOrBlank()) {
            RelayStateRepository.appendLog(logLine)
        }
        try {
            espManager?.stop()
        } catch (_: Throwable) {
        }
        espManager = null
        activeRtmpUrl = null
        activeCam2Url = null
        stopFrameGrabberLocked()

        val mod = bridgeModule
        bridgeModule = null
        if (mod != null) {
            try {
                mod.callAttr("stop_relay")
            } catch (_: Throwable) {
            }
        }
        releaseWakeLock()
        RelayStateRepository.update {
            it.copy(
                isRunning = false,
                isWsConnected = false,
                status = finalStatus,
                fps = 0.0,
                espConnected = false,
                espStatusText = "ESP: OFF",
                enrollInProgress = false,
                enrollStatusText = "",
                scaleFeedbackText = "",
                modalities = emptyMap(),
                modesBadgeText = "ALL ON"
            )
        }
    }

    private fun createFrameGrabber(rtmpUrl: String, cam2Url: String?): RtmpFrameGrabber {
        return RtmpFrameGrabber(
            context = applicationContext,
            cam1Url = rtmpUrl,
            cam2Url = cam2Url,
            canAcceptFrame = {
                val mod = bridgeModule
                if (!relayActive.get() || mod == null) {
                    false
                } else {
                    try {
                        mod.callAttr("can_accept_frame").toBoolean()
                    } catch (_: Throwable) {
                        false
                    }
                }
            },
            onFramePair = { cam1Jpeg, cam2Jpeg ->
                val mod = bridgeModule
                if (relayActive.get() && mod != null) {
                    try {
                        val tsSec = SystemClock.elapsedRealtime() / 1000.0
                        mod.callAttr("push_frame", tsSec, cam1Jpeg, cam2Jpeg)
                    } catch (t: Throwable) {
                        RelayStateRepository.appendLog("[Frame] push failed: ${t.message}")
                    }
                }
            },
            onLog = { line ->
                RelayStateRepository.appendLog(line)
            },
            maxEdge = activeMaxEdge,
            quality = RtmpFrameGrabber.JPEG_QUALITY
        )
    }

    private fun startFrameGrabberIfStoppedLocked(
        rtmpUrl: String,
        cam2Url: String?,
        initialCam2Active: Boolean = true
    ): Boolean {
        val grabber = synchronized(grabberLock) {
            if (!relayActive.get() || frameGrabber != null) {
                return false
            }
            val nextGrabber = createFrameGrabber(rtmpUrl, cam2Url)
            frameGrabber = nextGrabber
            nextGrabber
        }
        grabber.setCam2Active(initialCam2Active)
        grabber.start()
        return true
    }

    private fun stopFrameGrabberLocked(): Boolean {
        val grabber = synchronized(grabberLock) {
            val existing = frameGrabber
            frameGrabber = null
            existing
        } ?: return false
        try {
            grabber.stop()
        } catch (_: Throwable) {
        }
        return true
    }

    /**
     * Processes a single JSON event from `bridge_runner.next_event_batch`.
     * Returns `true` if a `"stopped"` event triggered service shutdown.
     */
    private fun handleBridgeEvent(obj: JSONObject): Boolean {
        val type = obj.optString("type", "")
        val message = obj.optString("message", "")

        when (type) {
            "ws_status" -> {
                val wsState = obj.optString("state", "")
                if (message.isNotEmpty()) RelayStateRepository.appendLog(message)
                when (wsState) {
                    "connecting" -> {
                        RelayStateRepository.update {
                            it.copy(status = RelayStatus.CONNECTING, isWsConnected = false)
                        }
                        updateNotification(force = true)
                    }
                    "connected" -> {
                        RelayStateRepository.update {
                            it.copy(status = RelayStatus.LIVE, isWsConnected = true)
                        }
                        updateNotification(force = true)
                    }
                    "disconnected" -> {
                        RelayStateRepository.update {
                            it.copy(status = RelayStatus.RECONNECTING, isWsConnected = false)
                        }
                        updateNotification(force = true)
                    }
                }
            }

            "stream" -> {
                val fps = obj.optDouble("fps", 0.0)
                val inferMs = obj.optDouble("infer_ms", 0.0)
                val dropped = obj.optInt("dropped_frames", 0)
                RelayStateRepository.update {
                    it.copy(
                        status = if (it.isWsConnected) RelayStatus.LIVE else it.status,
                        fps = fps,
                        inferMs = inferMs,
                        droppedFrames = dropped
                    )
                }
                val nowMs = SystemClock.elapsedRealtime()
                if (message.isNotEmpty() && (nowMs - lastStreamLogMs) >= 3000L) {
                    lastStreamLogMs = nowMs
                    RelayStateRepository.appendLog(message)
                }
                updateNotification(force = false)
            }

            "decision" -> {
                val items = obj.optInt("cart_total_items", 0)
                val cents = obj.optInt("cart_total_price_cents", 0)
                if (message.isNotEmpty()) RelayStateRepository.appendLog(message)
                RelayStateRepository.update {
                    it.copy(
                        cartItems = items,
                        cartTotalCents = cents,
                        lastEventMessage = message
                    )
                }
                updateNotification(force = true)
            }

            "bom" -> {
                val items = obj.optInt("total_items", 0)
                val cents = obj.optInt("total_price_cents", 0)
                if (message.isNotEmpty()) RelayStateRepository.appendLog(message)
                RelayStateRepository.update {
                    it.copy(
                        cartItems = items,
                        cartTotalCents = cents,
                        lastEventMessage = message
                    )
                }
                updateNotification(force = true)
            }

            "barcode" -> {
                if (message.isNotEmpty()) RelayStateRepository.appendLog(message)
            }

            "esp_status" -> {
                val espState = obj.optString("state", "")
                if (message.isNotEmpty()) RelayStateRepository.appendLog(message)
                val label = when (espState) {
                    "connected" -> "ESP: Connected"
                    "connecting" -> "ESP: Connecting"
                    "reconnecting" -> "ESP: Waiting"
                    else -> "ESP: ${espState.ifBlank { "OK" }}"
                }
                RelayStateRepository.update {
                    it.copy(
                        espConnected = (espState == "connected"),
                        espStatusText = label
                    )
                }
            }

            "esp_telemetry" -> {
                val summary = obj.optString("summary", "Signal")
                if (obj.optBoolean("log", false) && message.isNotEmpty()) {
                    RelayStateRepository.appendLog(message)
                }
                RelayStateRepository.update {
                    it.copy(
                        espConnected = true,
                        espStatusText = "ESP: $summary"
                    )
                }
            }

            "scale_ack" -> {
                val ok = obj.optBoolean("ok", true)
                val hasNet = obj.has("net_grams") && !obj.isNull("net_grams")
                val netGrams = if (hasNet) obj.optDouble("net_grams", Double.NaN) else Double.NaN
                val err = obj.optString("error", "").ifBlank { obj.optString("detail", "") }
                val logLine = message.ifBlank {
                    if (ok) "[Scale] Updated" else "[Scale] Error: $err"
                }
                RelayStateRepository.appendLog(logLine)
                RelayStateRepository.update { cur ->
                    val nextEspStatus = if (ok && netGrams.isFinite()) {
                        val cleanG = if (kotlin.math.abs(netGrams) < 0.05) 0.0 else netGrams
                        String.format(Locale.US, "ESP: %.1fg", cleanG)
                    } else {
                        cur.espStatusText
                    }
                    cur.copy(
                        espConnected = if (ok && netGrams.isFinite()) true else cur.espConnected,
                        espStatusText = nextEspStatus,
                        scaleFeedbackText = logLine,
                        lastEventMessage = logLine
                    )
                }
            }

            "enroll_progress" -> {
                val captured = obj.optInt("captured", obj.optInt("frames_captured", 0))
                val total = obj.optInt("total", obj.optInt("frame_count", 0))
                val logLine = message.ifBlank {
                    if (total > 0) {
                        "[Enroll] Capturing frames ($captured/$total)..."
                    } else {
                        "[Enroll] Capturing frames..."
                    }
                }
                RelayStateRepository.appendLog(logLine)
                RelayStateRepository.update {
                    it.copy(
                        enrollInProgress = true,
                        enrollStatusText = logLine,
                        lastEventMessage = logLine
                    )
                }
            }

            "enroll_ack" -> {
                val ok = obj.optBoolean("ok", false)
                val skuId = obj.optString("sku_id", "")
                val name = obj.optString("name", "")
                val hasWeight = obj.has("weight_grams") && !obj.isNull("weight_grams")
                val weightGrams = if (hasWeight) obj.optDouble("weight_grams", 0.0) else 0.0
                val packagingType = obj.optString("packaging_type", "")
                    .trim()
                    .takeIf { it.isNotEmpty() && !obj.isNull("packaging_type") }
                val err = obj.optString("error", "").ifBlank {
                    obj.optString("detail", "Enrollment failed")
                }
                val logLine = message.ifBlank {
                    if (ok) {
                        val pkgSuffix = packagingType?.let { " | pkg=$it" }.orEmpty()
                        String.format(
                            Locale.US,
                            "[Enroll] Enrolled %s (%s, %.1fg%s) — remove item to scan",
                            name.ifBlank { skuId },
                            skuId,
                            weightGrams,
                            pkgSuffix
                        )
                    } else {
                        "[Enroll] Failed: $err"
                    }
                }
                RelayStateRepository.appendLog(logLine)
                RelayStateRepository.update {
                    it.copy(
                        enrollInProgress = false,
                        enrollStatusText = logLine,
                        lastEventMessage = logLine
                    )
                }
            }

            "modalities" -> {
                val modObj = obj.optJSONObject("modalities")
                val parsedModalities = LinkedHashMap<String, Boolean>()
                if (modObj != null) {
                    val keys = modObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        parsedModalities[key] = modObj.optBoolean(key, true)
                    }
                }
                val offCount = parsedModalities.values.count { !it }
                val badgeText = if (offCount == 0) "ALL ON" else "$offCount OFF"
                val logLine = message.ifBlank { "[Modes] $badgeText" }
                RelayStateRepository.appendLog(logLine)
                RelayStateRepository.update {
                    it.copy(
                        modalities = parsedModalities,
                        modesBadgeText = badgeText,
                        lastEventMessage = logLine
                    )
                }
                val useCam1 = parsedModalities["use_cam1"] ?: true
                val useCam2 = parsedModalities["use_cam2"] ?: true
                if (!useCam1) {
                    if (stopFrameGrabberLocked()) {
                        RelayStateRepository.appendLog("[Cam1] Paused frame grabber (use_cam1=false)")
                    }
                } else if (relayActive.get()) {
                    val rtmp = activeRtmpUrl
                    if (!rtmp.isNullOrBlank()) {
                        val resumed = startFrameGrabberIfStoppedLocked(
                            rtmpUrl = rtmp,
                            cam2Url = activeCam2Url,
                            initialCam2Active = useCam2
                        )
                        if (resumed) {
                            RelayStateRepository.appendLog("[Cam1] Resumed frame grabber (use_cam1=true)")
                        } else {
                            synchronized(grabberLock) { frameGrabber }?.setCam2Active(useCam2)
                        }
                    }
                }
            }

            "log" -> {
                if (message.isNotEmpty()) RelayStateRepository.appendLog(message)
                if (obj.optString("level") == "error") {
                    RelayStateRepository.update { it.copy(lastEventMessage = message) }
                }
            }

            "stopped" -> {
                if (message.isNotEmpty()) RelayStateRepository.appendLog(message)
                if (relayActive.compareAndSet(true, false)) {
                    workerExecutor.execute {
                        stopRelayPipeline(finalStatus = RelayStatus.STOPPED, logLine = null)
                        stopSelfCompat()
                    }
                }
                return true
            }

            else -> {
                if (message.isNotEmpty()) RelayStateRepository.appendLog(message)
            }
        }
        return false
    }

    private fun ensurePython(): Python {
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(applicationContext))
        }
        return Python.getInstance()
    }

    private fun acquireWakeLock() {
        val existing = wakeLock
        if (existing != null && existing.isHeld) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GoCartRelay::StreamWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        wakeLock = lock
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { lock ->
                if (lock.isHeld) lock.release()
            }
        } catch (_: Throwable) {
        } finally {
            wakeLock = null
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "GoCart Live Relay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background RTMP to Colab WebSocket relay"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat(notification: Notification, includeCamera: Boolean = false) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val fgType = if (includeCamera) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
            startForeground(NOTIF_ID, notification, fgType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun stopSelfCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun updateNotification(force: Boolean) {
        val nowMs = SystemClock.elapsedRealtime()
        if (!force && (nowMs - lastNotificationUpdateMs) < 1500L) {
            return
        }
        lastNotificationUpdateMs = nowMs
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIF_ID, buildNotification(RelayStateRepository.uiState.value))
    }

    private fun buildNotification(state: RelayUiState): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, RelayForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val summary = String.format(
            Locale.US,
            "%s | %.1f fps | Infer %.0f ms | Cart: %d (%s)",
            state.status.label,
            state.fps,
            state.inferMs,
            state.cartItems,
            RelayUiState.formatCents(state.cartTotalCents)
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("GoCart Relay")
            .setContentText(summary)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPending)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "gocart_relay_channel"
        const val NOTIF_ID = 4107
        private const val EVENT_POLL_WAIT_S = 0.15
        private const val DEFAULT_ENROLL_FRAME_COUNT = 4

        const val ACTION_START = "com.gocart.relay.action.START"
        const val ACTION_STOP = "com.gocart.relay.action.STOP"
        const val ACTION_SEND_COMMAND = "com.gocart.relay.action.SEND_COMMAND"
        const val ACTION_ENROLL = "com.gocart.relay.action.ENROLL"
        const val ACTION_REFOCUS = "com.gocart.relay.action.REFOCUS"
        const val ACTION_SET_RESOLUTION = "com.gocart.relay.action.SET_RESOLUTION"

        const val MAX_EDGE_480P = RtmpFrameGrabber.MAX_EDGE_PX
        const val MAX_EDGE_720P = 1280

        fun normalizeMaxEdge(maxEdge: Int): Int =
            if (maxEdge >= MAX_EDGE_720P) MAX_EDGE_720P else MAX_EDGE_480P

        const val EXTRA_COLAB_URL = "extra_colab_url"
        const val EXTRA_RTMP_URL = "extra_rtmp_url"
        const val EXTRA_CAM2_URL = "extra_cam2_url"
        const val EXTRA_ESP_URL = "extra_esp_url"
        const val EXTRA_COMMAND = "extra_command"
        const val EXTRA_BUNDLE_DIR = "extra_bundle_dir"
        const val EXTRA_MAX_EDGE = "extra_max_edge"
        const val EXTRA_ENROLL_NAME = "extra_enroll_name"
        const val EXTRA_ENROLL_PRICE_CENTS = "extra_enroll_price_cents"
        const val EXTRA_ENROLL_SKU_ID = "extra_enroll_sku_id"
        const val EXTRA_ENROLL_BARCODE = "extra_enroll_barcode"
        const val EXTRA_ENROLL_WEIGHT_GRAMS = "extra_enroll_weight_grams"
        const val EXTRA_ENROLL_FRAME_COUNT = "extra_enroll_frame_count"
        const val EXTRA_ENROLL_PACKAGING_TYPE = "extra_enroll_packaging_type"

        val uiState: StateFlow<RelayUiState>
            get() = RelayStateRepository.uiState

        fun startRelay(
            context: Context,
            colabUrl: String,
            rtmpUrl: String,
            cam2Url: String? = null,
            bundleDir: String? = null,
            espUrl: String? = null,
            maxEdge: Int = MAX_EDGE_480P
        ) {
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_COLAB_URL, colabUrl)
                putExtra(EXTRA_RTMP_URL, rtmpUrl)
                putExtra(EXTRA_MAX_EDGE, normalizeMaxEdge(maxEdge))
                if (!cam2Url.isNullOrBlank()) {
                    putExtra(EXTRA_CAM2_URL, cam2Url.trim())
                }
                if (!espUrl.isNullOrBlank()) {
                    putExtra(EXTRA_ESP_URL, espUrl.trim())
                }
                if (!bundleDir.isNullOrBlank()) {
                    putExtra(EXTRA_BUNDLE_DIR, bundleDir)
                }
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopRelay(context: Context) {
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun sendCommand(context: Context, command: String) {
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_SEND_COMMAND
                putExtra(EXTRA_COMMAND, command)
            }
            context.startService(intent)
        }

        fun refocusLocalCamera(context: Context) {
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_REFOCUS
            }
            context.startService(intent)
        }

        fun setResolution(context: Context, hd720p: Boolean) {
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_SET_RESOLUTION
                putExtra(EXTRA_MAX_EDGE, if (hd720p) MAX_EDGE_720P else MAX_EDGE_480P)
            }
            context.startService(intent)
        }

        fun enrollItem(
            context: Context,
            name: String,
            priceCents: Int,
            skuId: String = "",
            barcode: String = "",
            weightGrams: Double = 0.0,
            frameCount: Int = DEFAULT_ENROLL_FRAME_COUNT,
            packagingType: String? = null
        ) {
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_ENROLL
                putExtra(EXTRA_ENROLL_NAME, name)
                putExtra(EXTRA_ENROLL_PRICE_CENTS, priceCents)
                putExtra(EXTRA_ENROLL_SKU_ID, skuId)
                putExtra(EXTRA_ENROLL_BARCODE, barcode)
                putExtra(EXTRA_ENROLL_WEIGHT_GRAMS, weightGrams)
                putExtra(EXTRA_ENROLL_FRAME_COUNT, frameCount)
                val cleanPkg = packagingType?.trim()?.takeIf { it.isNotEmpty() }
                if (cleanPkg != null) {
                    putExtra(EXTRA_ENROLL_PACKAGING_TYPE, cleanPkg)
                }
            }
            context.startService(intent)
        }
    }
}
