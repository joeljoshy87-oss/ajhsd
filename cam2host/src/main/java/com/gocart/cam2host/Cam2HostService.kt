package com.gocart.cam2host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.gocart.camlib.LanBeacon
import com.gocart.camlib.MjpegCameraServer
import com.gocart.camlib.PhoneCameraSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class Cam2HostUiState(
    val running: Boolean = false,
    val url: String = "",
    val fps: Double = 0.0,
    val clients: Int = 0,
    val facingFront: Boolean = false,
    val statusText: String = "IDLE",
    val logs: List<String> = emptyList(),
)

class Cam2HostService : Service() {

    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pipelineLock = Any()

    private var cameraSource: PhoneCameraSource? = null
    private var mjpegServer: MjpegCameraServer? = null
    private var beaconBroadcaster: LanBeacon.BeaconBroadcaster? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var statsJob: Job? = null

    private val frameCounter = AtomicInteger(0)
    private var lastStatsMs = 0L
    private var lastNotifUpdateMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val facingFront = intent.getBooleanExtra(
                    EXTRA_FACING_FRONT,
                    _uiState.value.facingFront,
                )
                _uiState.update {
                    it.copy(
                        facingFront = facingFront,
                        statusText = "STARTING",
                    )
                }
                startForegroundCompat(buildNotification(_uiState.value))
                workerExecutor.execute {
                    startStreaming(facingFront)
                }
            }

            ACTION_SET_FACING -> {
                val facingFront = intent.getBooleanExtra(EXTRA_FACING_FRONT, false)
                _uiState.update { it.copy(facingFront = facingFront) }
                if (runningFlag.get()) {
                    workerExecutor.execute {
                        switchCameraFacing(facingFront)
                    }
                }
            }

            ACTION_STOP -> {
                workerExecutor.execute {
                    stopStreaming(finalStatus = "IDLE", logLine = "[Cam2Host] Stopped")
                    stopSelfCompat()
                }
            }

            else -> {
                startForegroundCompat(buildNotification(_uiState.value))
                workerExecutor.execute {
                    if (!runningFlag.get()) {
                        stopSelfCompat()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runningFlag.set(false)
        statsJob?.cancel()
        statsJob = null
        synchronized(pipelineLock) {
            teardownPipelineLocked()
        }
        releaseWakeLock()
        serviceScope.cancel()
        workerExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startStreaming(facingFront: Boolean) {
        synchronized(pipelineLock) {
            teardownPipelineLocked()
        }
        acquireWakeLock()

        val server = MjpegCameraServer(port = MjpegCameraServer.DEFAULT_PORT) { msg ->
            appendLog(msg)
        }
        if (!server.start()) {
            appendLog("[Cam2Host] Failed to bind HTTP port ${MjpegCameraServer.DEFAULT_PORT}")
            releaseWakeLock()
            runningFlag.set(false)
            _uiState.update {
                it.copy(
                    running = false,
                    fps = 0.0,
                    clients = 0,
                    statusText = "ERROR: PORT ${MjpegCameraServer.DEFAULT_PORT}",
                )
            }
            stopSelfCompat()
            return
        }

        val camera = createCameraSource(facingFront, server)
        val beacon = LanBeacon.BeaconBroadcaster(
            context = this,
            port = LanBeacon.DEFAULT_BEACON_PORT,
            getStreamUrl = { resolveStreamUrl() },
            onLog = { msg -> appendLog(msg) },
        )

        synchronized(pipelineLock) {
            mjpegServer = server
            cameraSource = camera
            beaconBroadcaster = beacon
        }

        runningFlag.set(true)
        frameCounter.set(0)
        lastStatsMs = SystemClock.elapsedRealtime()

        camera.start()
        beacon.start()

        val streamUrl = resolveStreamUrl().orEmpty()
        _uiState.update {
            it.copy(
                running = true,
                facingFront = facingFront,
                url = streamUrl,
                fps = 0.0,
                clients = 0,
                statusText = "LIVE",
            )
        }
        appendLog(
            "[Cam2Host] Started (${if (facingFront) "front" else "back"} camera) " +
                if (streamUrl.isNotEmpty()) streamUrl else "(waiting for Wi-Fi IP)",
        )
        updateNotification(force = true)
        startStatsLoop()
    }

    private fun switchCameraFacing(facingFront: Boolean) {
        if (!runningFlag.get()) {
            _uiState.update { it.copy(facingFront = facingFront) }
            return
        }
        val server: MjpegCameraServer?
        val oldCamera: PhoneCameraSource?
        synchronized(pipelineLock) {
            server = mjpegServer
            oldCamera = cameraSource
            cameraSource = null
        }
        try {
            oldCamera?.stop()
        } catch (_: Throwable) {
        }
        if (server == null || !runningFlag.get()) return

        val nextCamera = createCameraSource(facingFront, server)
        synchronized(pipelineLock) {
            if (!runningFlag.get()) return
            cameraSource = nextCamera
        }
        frameCounter.set(0)
        lastStatsMs = SystemClock.elapsedRealtime()
        nextCamera.start()
        _uiState.update { it.copy(facingFront = facingFront) }
        appendLog("[Cam2Host] Switched to ${if (facingFront) "Front" else "Back"} camera")
        updateNotification(force = true)
    }

    private fun stopStreaming(finalStatus: String, logLine: String?) {
        runningFlag.set(false)
        statsJob?.cancel()
        statsJob = null
        synchronized(pipelineLock) {
            teardownPipelineLocked()
        }
        releaseWakeLock()
        _uiState.update {
            it.copy(
                running = false,
                fps = 0.0,
                clients = 0,
                statusText = finalStatus,
            )
        }
        if (!logLine.isNullOrBlank()) {
            appendLog(logLine)
        }
    }

    private fun createCameraSource(
        facingFront: Boolean,
        server: MjpegCameraServer,
    ): PhoneCameraSource {
        return PhoneCameraSource(
            context = this,
            label = "Cam2Host",
            facingFront = facingFront,
            canAcceptFrame = { runningFlag.get() },
            onJpegCaptured = { jpeg ->
                frameCounter.incrementAndGet()
                server.updateFrame(jpeg)
            },
            onLog = { msg -> appendLog(msg) },
        )
    }

    private fun teardownPipelineLocked() {
        try {
            beaconBroadcaster?.stop()
        } catch (_: Throwable) {
        }
        beaconBroadcaster = null

        try {
            cameraSource?.stop()
        } catch (_: Throwable) {
        }
        cameraSource = null

        try {
            mjpegServer?.stop()
        } catch (_: Throwable) {
        }
        mjpegServer = null
    }

    private fun startStatsLoop() {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            while (isActive && runningFlag.get()) {
                delay(STATS_INTERVAL_MS)
                if (!runningFlag.get()) break
                val nowMs = SystemClock.elapsedRealtime()
                val elapsedMs = (nowMs - lastStatsMs).coerceAtLeast(1L)
                val frames = frameCounter.getAndSet(0)
                lastStatsMs = nowMs
                val fps = (frames * 1000.0) / elapsedMs.toDouble()
                val clients = synchronized(pipelineLock) { mjpegServer?.clientCount ?: 0 }
                val streamUrl = resolveStreamUrl().orEmpty()
                _uiState.update {
                    it.copy(
                        url = streamUrl,
                        fps = fps,
                        clients = clients,
                    )
                }
                updateNotification(force = false)
            }
        }
    }

    private fun resolveStreamUrl(): String? {
        val ip = LanBeacon.resolveLanIpv4Addresses().firstOrNull()
        return formatStreamUrl(ip, MjpegCameraServer.DEFAULT_PORT).ifBlank { null }
    }

    private fun acquireWakeLock() {
        val existing = wakeLock
        if (existing != null && existing.isHeld) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "GoCartCam2Host::CameraWakeLock",
        ).apply {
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
                "GoCart Cam2 Host",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Background MJPEG camera server for GoCart Cam 2"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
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
        if (!force && (nowMs - lastNotifUpdateMs) < NOTIF_UPDATE_INTERVAL_MS) {
            return
        }
        lastNotifUpdateMs = nowMs
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIF_ID, buildNotification(_uiState.value))
    }

    private fun buildNotification(state: Cam2HostUiState): Notification {
        val openIntent = Intent(this, Cam2HostActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, Cam2HostService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val urlPart = state.url.ifBlank { "waiting for Wi-Fi" }
        val summary = String.format(
            Locale.US,
            "%s | %s | %d clients | %.1f fps",
            state.statusText,
            urlPart,
            state.clients,
            state.fps,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("GoCart Cam2 Host")
            .setContentText(summary)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPending)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "gocart_cam2_host_channel"
        const val NOTIF_ID = 4208

        const val ACTION_START = "com.gocart.cam2host.action.START"
        const val ACTION_STOP = "com.gocart.cam2host.action.STOP"
        const val ACTION_SET_FACING = "com.gocart.cam2host.action.SET_FACING"

        const val EXTRA_FACING_FRONT = "extra_facing_front"

        private const val STATS_INTERVAL_MS = 500L
        private const val NOTIF_UPDATE_INTERVAL_MS = 1500L
        private const val MAX_LOG_LINES = 80

        private val runningFlag = AtomicBoolean(false)
        private val _uiState = MutableStateFlow(Cam2HostUiState())
        val uiState: StateFlow<Cam2HostUiState> = _uiState.asStateFlow()

        fun formatStreamUrl(ip: String?, port: Int = MjpegCameraServer.DEFAULT_PORT): String {
            val cleanIp = ip?.trim().orEmpty()
            if (cleanIp.isEmpty()) return ""
            return "http://$cleanIp:$port/video"
        }

        fun appendLog(line: String) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            val formatted = "[$ts] $trimmed"
            _uiState.update { cur ->
                val nextLogs = (cur.logs + formatted).takeLast(MAX_LOG_LINES)
                cur.copy(logs = nextLogs)
            }
        }

        fun startHost(context: Context, facingFront: Boolean) {
            val intent = Intent(context, Cam2HostService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_FACING_FRONT, facingFront)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopHost(context: Context) {
            if (!runningFlag.get()) {
                _uiState.update { it.copy(running = false, fps = 0.0, clients = 0, statusText = "IDLE") }
                return
            }
            val intent = Intent(context, Cam2HostService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun setFacingFront(context: Context, facingFront: Boolean) {
            _uiState.update { it.copy(facingFront = facingFront) }
            if (runningFlag.get()) {
                val intent = Intent(context, Cam2HostService::class.java).apply {
                    action = ACTION_SET_FACING
                    putExtra(EXTRA_FACING_FRONT, facingFront)
                }
                context.startService(intent)
            }
        }
    }
}
