package com.gocart.relay

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gocart.camlib.LanBeacon
import com.gocart.relay.databinding.ActivityMainBinding
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private var cam2Visible = false
    private var espVisible = false
    private var hd720p = false
    private var sawEnrollInProgress = false
    private var pendingBtAction: (() -> Unit)? = null
    private var pendingCameraAction: (() -> Unit)? = null
    private var lastRenderedLogs: List<String>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeBleScanner: BluetoothLeScanner? = null
    private var activeBleScanCallback: ScanCallback? = null
    private var activeBleScanTimeoutRunnable: Runnable? = null
    private var activeBeaconListener: LanBeacon.BeaconListener? = null
    private var activeCamPickerDialog: AlertDialog? = null
    private var activeEspPickerDialog: AlertDialog? = null
    private var activeEnrollDialog: AlertDialog? = null
    private var activeModesDialog: AlertDialog? = null

    private val zipPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importMobileZip(uri)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            RelayStateRepository.appendLog("[Perm] POST_NOTIFICATIONS denied; foreground alert hidden.")
        }
    }

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.isNotEmpty() && results.values.all { it }
        val action = pendingBtAction
        pendingBtAction = null
        if (allGranted) {
            action?.invoke()
        } else {
            val msg = "Bluetooth permission is needed to scan/connect ESP via BT/BLE."
            RelayStateRepository.appendLog("[Perm] $msg")
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingCameraAction
        pendingCameraAction = null
        if (granted) {
            action?.invoke()
        } else {
            val msg = "Camera permission is needed to use Phone Camera (phone://back or phone://front)."
            RelayStateRepository.appendLog("[Perm] $msg")
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        restoreInputs()
        syncExistingBundleState()
        bindListeners()
        observeUiState()
        requestNotificationPermissionIfNeeded()
    }

    override fun onStop() {
        stopActiveBleScan()
        super.onStop()
    }

    override fun onDestroy() {
        stopActiveBeaconListener()
        activeCamPickerDialog?.dismiss()
        activeCamPickerDialog = null
        activeEspPickerDialog?.dismiss()
        activeEspPickerDialog = null
        activeEnrollDialog?.dismiss()
        activeEnrollDialog = null
        activeModesDialog?.dismiss()
        activeModesDialog = null
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        val baseLeft = binding.rootContainer.paddingLeft
        val baseTop = binding.rootContainer.paddingTop
        val baseRight = binding.rootContainer.paddingRight
        val baseBottom = binding.rootContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            windowInsets
        }
    }

    private fun restoreInputs() {
        val savedColab = prefs.getString(KEY_COLAB_URL, "").orEmpty()
        val savedRtmp = prefs.getString(KEY_RTMP_URL, RelayConfig.DEFAULT_RTMP_URL).orEmpty()
            .ifBlank { RelayConfig.DEFAULT_RTMP_URL }
        val savedCam2 = prefs.getString(KEY_CAM2_URL, "").orEmpty()
        val savedEsp = prefs.getString(KEY_ESP_URL, "").orEmpty()

        binding.etColabUrl.setText(savedColab)
        binding.etRtmpUrl.setText(savedRtmp)
        binding.etCam2Url.setText(savedCam2)
        binding.etEspEndpoint.setText(savedEsp)

        if (savedCam2.isNotBlank()) {
            setCam2Visible(true)
        }
        if (savedEsp.isNotBlank()) {
            setEspVisible(true)
        }
        hd720p = prefs.getBoolean(KEY_HD_720P, false)
        updateCamControlsUi(RelayForegroundService.uiState.value)
    }

    private fun syncExistingBundleState() {
        val bundleDir = MobileZipManager.getBundleDir(this)
        val valid = MobileZipManager.isValidBundleDir(bundleDir)
        RelayStateRepository.update { cur ->
            cur.copy(
                bundleLoaded = valid,
                bundleDir = if (valid) bundleDir.absolutePath else ""
            )
        }
    }

    private fun bindListeners() {
        binding.etColabUrl.addTextChangedListener(SimpleTextWatcher { value ->
            prefs.edit().putString(KEY_COLAB_URL, value.trim()).apply()
        })
        binding.etRtmpUrl.addTextChangedListener(SimpleTextWatcher { value ->
            prefs.edit().putString(KEY_RTMP_URL, value.trim()).apply()
            updateCamControlsUi(RelayForegroundService.uiState.value)
        })
        binding.etCam2Url.addTextChangedListener(SimpleTextWatcher { value ->
            prefs.edit().putString(KEY_CAM2_URL, value.trim()).apply()
            updateCamControlsUi(RelayForegroundService.uiState.value)
        })
        binding.etEspEndpoint.addTextChangedListener(SimpleTextWatcher { value ->
            prefs.edit().putString(KEY_ESP_URL, value.trim()).apply()
        })

        binding.tvToggleCam2.setOnClickListener {
            setCam2Visible(!cam2Visible)
        }
        binding.btnPickCam1.setOnClickListener {
            showCam1PickerDialog()
        }
        binding.btnPickCam2.setOnClickListener {
            showCam2PickerDialog()
        }
        binding.tvToggleEsp.setOnClickListener {
            setEspVisible(!espVisible)
        }
        binding.btnPickEsp.setOnClickListener {
            showEspPickerDialog()
        }

        binding.btnUploadZip.setOnClickListener {
            zipPickerLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
        }

        binding.btnStartStop.setOnClickListener {
            val state = RelayForegroundService.uiState.value
            if (state.isRunning) {
                RelayForegroundService.stopRelay(this)
            } else {
                startRelayWithValidation(state.bundleLoaded)
            }
        }

        binding.btnSend.setOnClickListener {
            sendCommandFromInput()
        }

        binding.btnReset.setOnClickListener {
            if (!RelayForegroundService.uiState.value.isRunning) {
                val msg = "Relay is not running."
                RelayStateRepository.appendLog("[CLI] $msg")
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            } else {
                RelayForegroundService.sendCommand(this, "r")
            }
        }

        binding.btnTare.setOnClickListener {
            if (!RelayForegroundService.uiState.value.isRunning) {
                val msg = "Relay is not running."
                RelayStateRepository.appendLog("[CLI] $msg")
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            } else {
                RelayForegroundService.sendCommand(this, "tare")
            }
        }

        binding.btnModes.setOnClickListener {
            showModesDialog()
        }

        binding.btnEnroll.setOnClickListener {
            showEnrollDialog()
        }

        binding.btnRes480p.setOnClickListener {
            setStreamResolution(false)
        }

        binding.btnRes720p.setOnClickListener {
            setStreamResolution(true)
        }

        binding.btnRefocus.setOnClickListener {
            if (!RelayForegroundService.uiState.value.isRunning) {
                val msg = "Relay is not running."
                RelayStateRepository.appendLog("[Cam] $msg")
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cam1 = binding.etRtmpUrl.text?.toString()?.trim()
            val cam2 = binding.etCam2Url.text?.toString()?.trim()
            if (!RelayConfig.usesLocalCameraSource(cam1, cam2)) {
                val msg = "Refocus applies to local phone:// camera sources."
                RelayStateRepository.appendLog("[Cam] $msg")
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            RelayForegroundService.refocusLocalCamera(this)
        }

        binding.etCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendCommandFromInput()
                true
            } else {
                false
            }
        }
    }

    private fun setCam2Visible(visible: Boolean) {
        cam2Visible = visible
        binding.llCam2Config.visibility = if (visible) View.VISIBLE else View.GONE
        binding.tvToggleCam2.setText(
            if (visible) R.string.toggle_cam2_hide else R.string.toggle_cam2_show
        )
    }

    private fun setEspVisible(visible: Boolean) {
        espVisible = visible
        binding.llEspConfig.visibility = if (visible) View.VISIBLE else View.GONE
        binding.tvToggleEsp.setText(
            if (visible) R.string.toggle_esp_hide else R.string.toggle_esp_show
        )
    }

    private fun setStreamResolution(is720p: Boolean) {
        hd720p = is720p
        prefs.edit().putBoolean(KEY_HD_720P, is720p).apply()
        updateCamControlsUi(RelayForegroundService.uiState.value)
        if (RelayForegroundService.uiState.value.isRunning) {
            RelayForegroundService.setResolution(this, is720p)
        }
    }

    private fun updateCamControlsUi(state: RelayUiState) {
        binding.btnRes480p.backgroundTintList = ColorStateList.valueOf(
            if (!hd720p) COLOR_START_GREEN else COLOR_SURFACE_PILL
        )
        binding.btnRes720p.backgroundTintList = ColorStateList.valueOf(
            if (hd720p) COLOR_START_GREEN else COLOR_SURFACE_PILL
        )
        val cam1 = binding.etRtmpUrl.text?.toString()?.trim()
        val cam2 = binding.etCam2Url.text?.toString()?.trim()
        val hasLocalCam = RelayConfig.usesLocalCameraSource(cam1, cam2)
        binding.btnRefocus.alpha = if (state.isRunning && hasLocalCam) 1.0f else 0.55f
    }

    private fun ensureCameraPermission(onGranted: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            onGranted()
            return
        }
        pendingCameraAction = onGranted
        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun stopActiveBeaconListener() {
        val listener = activeBeaconListener
        activeBeaconListener = null
        try {
            listener?.stop()
        } catch (_: Throwable) {
        }
    }

    private fun applyCam1Selection(url: String) {
        val trimmed = url.trim()
        binding.etRtmpUrl.setText(trimmed)
        prefs.edit().putString(KEY_RTMP_URL, trimmed).apply()
    }

    private fun applyCam2Selection(url: String) {
        val trimmed = url.trim()
        binding.etCam2Url.setText(trimmed)
        prefs.edit().putString(KEY_CAM2_URL, trimmed).apply()
        if (trimmed.isNotEmpty()) {
            setCam2Visible(true)
        }
    }

    private fun showCustomCameraUrlDialog(
        title: String,
        initialValue: String,
        hintText: String,
        onSelected: (String) -> Unit
    ) {
        activeCamPickerDialog?.dismiss()
        activeCamPickerDialog = null

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_DARK_BG)
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }

        val prefill = initialValue.trim().takeIf {
            it.startsWith("http://", ignoreCase = true) ||
                it.startsWith("https://", ignoreCase = true) ||
                it.startsWith("mjpeg://", ignoreCase = true)
        } ?: "http://"

        val input = EditText(this).apply {
            setText(prefill)
            setSelection(text.length)
            hint = hintText
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_INPUT_HINT)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(COLOR_DARK_INPUT_BG)
                setStroke(dp(1), COLOR_DISABLED_GRAY)
            }
            setPadding(dp(10), dp(8), dp(10), dp(8))
            minimumHeight = dp(42)
        }
        container.addView(input)

        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnDismissListener {
            if (activeCamPickerDialog === dialog) {
                activeCamPickerDialog = null
            }
        }

        activeCamPickerDialog = dialog
        dialog.show()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            setTextColor(COLOR_GREEN)
            setOnClickListener {
                val entered = input.text?.toString().orEmpty().trim()
                if (!RelayConfig.validateRtmpUrl(entered)) {
                    input.error = "Enter a valid http://, mjpeg://, rtsp://, or rtmp:// URL"
                    return@setOnClickListener
                }
                onSelected(entered)
                dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(COLOR_MUTED_TEXT)
    }

    private fun showCam1PickerDialog() {
        stopActiveBeaconListener()
        activeCamPickerDialog?.dismiss()
        activeCamPickerDialog = null

        val options = listOf(
            CamPickerOption("USB Webcam (RTMP 127.0.0.1:1935)", RelayConfig.DEFAULT_RTMP_URL),
            CamPickerOption("This Phone Back Camera (phone://back)", "phone://back"),
            CamPickerOption("This Phone Front Camera (phone://front)", "phone://front"),
            CamPickerOption("HTTP MJPEG URL (http://...)", "", CamPickerAction.PROMPT_HTTP_URL)
        )
        val labels = options.map { it.label }.toTypedArray()

        val dialog = AlertDialog.Builder(this)
            .setTitle("Select Cam 1 Source")
            .setItems(labels) { d, which ->
                val picked = options.getOrNull(which) ?: return@setItems
                d.dismiss()
                when (picked.action) {
                    CamPickerAction.SELECT_URL -> applyCam1Selection(picked.value)
                    CamPickerAction.PROMPT_HTTP_URL -> showCustomCameraUrlDialog(
                        title = "Cam 1 HTTP MJPEG URL",
                        initialValue = binding.etRtmpUrl.text?.toString().orEmpty(),
                        hintText = "http://192.168.1.50:8085/video",
                        onSelected = ::applyCam1Selection
                    )
                    CamPickerAction.NOOP -> Unit
                }
            }
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnDismissListener {
            if (activeCamPickerDialog === dialog) {
                activeCamPickerDialog = null
            }
        }

        activeCamPickerDialog = dialog
        dialog.show()
    }

    private fun showCam2PickerDialog() {
        stopActiveBeaconListener()
        activeCamPickerDialog?.dismiss()
        activeCamPickerDialog = null

        val statusOption = CamPickerOption(
            label = "LAN Discovery: Listening for Cam2 Host (UDP :${LanBeacon.DEFAULT_BEACON_PORT})...",
            action = CamPickerAction.NOOP
        )
        val options = mutableListOf(
            statusOption,
            CamPickerOption("This Phone Back Camera (phone://back)", "phone://back"),
            CamPickerOption("This Phone Front Camera (phone://front)", "phone://front"),
            CamPickerOption("HTTP MJPEG / IP Webcam (http://.../video)", "", CamPickerAction.PROMPT_HTTP_URL),
            CamPickerOption("RTMP Stream (rtmp://127.0.0.1:1935/cam2)", "rtmp://127.0.0.1:1935/cam2"),
            CamPickerOption("Disable Cam 2 (Clear)", "")
        )

        val labels = options.map { it.label }.toMutableList()
        val adapter = ArrayAdapter(this, android.R.layout.select_dialog_item, labels)

        fun syncAdapter() {
            labels.clear()
            options.forEach { labels.add(it.label) }
            adapter.notifyDataSetChanged()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Select Cam 2 Source")
            .setAdapter(adapter, null)
            .setNegativeButton("Cancel") { _, _ -> stopActiveBeaconListener() }
            .create()

        dialog.setOnCancelListener { stopActiveBeaconListener() }
        dialog.setOnDismissListener {
            stopActiveBeaconListener()
            if (activeCamPickerDialog === dialog) {
                activeCamPickerDialog = null
            }
        }

        var discoveredCount = 0
        val listener = LanBeacon.BeaconListener(
            port = LanBeacon.DEFAULT_BEACON_PORT,
            onDiscovered = { rawUrl, _ ->
                val validUrl = RelayConfig.parseCam2BeaconPayload("${LanBeacon.BEACON_PREFIX}$rawUrl")
                    ?: return@BeaconListener
                runOnUiThread {
                    if (activeCamPickerDialog !== dialog || !dialog.isShowing) return@runOnUiThread
                    val alreadyListed = options.any {
                        it.action == CamPickerAction.SELECT_URL &&
                            it.value.equals(validUrl, ignoreCase = true)
                    }
                    if (alreadyListed) return@runOnUiThread
                    discoveredCount++
                    statusOption.label =
                        "LAN Discovery: Found $discoveredCount Cam 2 Host(s) (:${LanBeacon.DEFAULT_BEACON_PORT})"
                    val statusIdx = options.indexOf(statusOption)
                    val insertIdx = if (statusIdx >= 0) statusIdx + 1 else 0
                    options.add(
                        insertIdx,
                        CamPickerOption(
                            label = "Discovered Cam 2: $validUrl",
                            value = validUrl
                        )
                    )
                    syncAdapter()
                }
            },
            onLog = { line ->
                RelayStateRepository.appendLog(line)
            }
        )

        activeCamPickerDialog = dialog
        activeBeaconListener = listener
        dialog.show()

        dialog.listView?.setOnItemClickListener { _, _, which, _ ->
            val picked = options.getOrNull(which) ?: return@setOnItemClickListener
            when (picked.action) {
                CamPickerAction.NOOP -> Unit
                CamPickerAction.SELECT_URL -> {
                    stopActiveBeaconListener()
                    applyCam2Selection(picked.value)
                    dialog.dismiss()
                }
                CamPickerAction.PROMPT_HTTP_URL -> {
                    stopActiveBeaconListener()
                    dialog.dismiss()
                    showCustomCameraUrlDialog(
                        title = "Cam 2 HTTP MJPEG URL",
                        initialValue = binding.etCam2Url.text?.toString().orEmpty(),
                        hintText = "http://192.168.43.100:8085/video",
                        onSelected = ::applyCam2Selection
                    )
                }
            }
        }

        listener.start()
    }

    private fun ensureBluetoothPermissions(
        requireScan: Boolean = false,
        onGranted: () -> Unit
    ) {
        val hasConnect = EspTransportManager.hasBluetoothConnectPermission(this)
        val hasScan = !requireScan || EspTransportManager.hasBluetoothScanPermission(this)
        if (hasConnect && hasScan) {
            onGranted()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            pendingBtAction = onGranted
            bluetoothPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN
                )
            )
        } else if (requireScan) {
            pendingBtAction = onGranted
            bluetoothPermissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            )
        } else {
            onGranted()
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopActiveBleScan() {
        activeBleScanTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        activeBleScanTimeoutRunnable = null
        val scanner = activeBleScanner
        val callback = activeBleScanCallback
        activeBleScanner = null
        activeBleScanCallback = null
        if (scanner != null && callback != null && EspTransportManager.hasBluetoothScanPermission(this)) {
            try {
                scanner.stopScan(callback)
            } catch (_: SecurityException) {
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun showEspPickerDialog() {
        stopActiveBleScan()
        activeEspPickerDialog?.dismiss()
        activeEspPickerDialog = null

        val options = mutableListOf(
            EspPickerOption("Wi-Fi UDP Listen (${RelayConfig.DEFAULT_ESP_UDP_URL})", RelayConfig.DEFAULT_ESP_UDP_URL),
            EspPickerOption("Wi-Fi TCP Stream (tcp://192.168.4.1:81)", "tcp://192.168.4.1:81"),
            EspPickerOption("Wi-Fi HTTP Poll (http://192.168.4.1/telemetry)", "http://192.168.4.1/telemetry"),
            EspPickerOption("Wi-Fi WebSocket (ws://192.168.4.1:81)", "ws://192.168.4.1:81")
        )

        val btConnectGranted = EspTransportManager.hasBluetoothConnectPermission(this)
        val btScanGranted = EspTransportManager.hasBluetoothScanPermission(this)
        val btAdapter = EspTransportManager.getBluetoothAdapter(this)
        var scanStatusOption: EspPickerOption? = null

        if (!btConnectGranted) {
            options.add(
                EspPickerOption(
                    label = "Bluetooth: Grant permission to scan & list ESP devices...",
                    action = EspPickerAction.REQUEST_BT_PERMISSION
                )
            )
        } else if (btAdapter != null) {
            val bonded = try {
                btAdapter.bondedDevices.orEmpty().sortedBy { it.name ?: it.address }
            } catch (_: SecurityException) {
                emptySet<BluetoothDevice>()
            }
            for (dev in bonded) {
                val addr = dev.address?.uppercase(Locale.US) ?: continue
                val devName = try {
                    dev.name?.takeIf { it.isNotBlank() }
                } catch (_: SecurityException) {
                    null
                } ?: "BT Device"
                when (dev.type) {
                    BluetoothDevice.DEVICE_TYPE_LE -> {
                        options.add(EspPickerOption("BLE (Paired): $devName ($addr)", "ble://$addr"))
                    }
                    BluetoothDevice.DEVICE_TYPE_DUAL -> {
                        options.add(EspPickerOption("BLE (Paired Dual): $devName ($addr)", "ble://$addr"))
                        options.add(EspPickerOption("BT Classic (Paired Dual): $devName ($addr)", "bt://$addr"))
                    }
                    else -> {
                        options.add(EspPickerOption("BT Classic (Paired): $devName ($addr)", "bt://$addr"))
                    }
                }
            }

            if (!btScanGranted) {
                options.add(
                    EspPickerOption(
                        label = "BLE Scan: Grant permission to scan nearby BLE devices...",
                        action = EspPickerAction.REQUEST_BT_PERMISSION
                    )
                )
            } else if (!btAdapter.isEnabled) {
                options.add(
                    EspPickerOption(
                        label = "BLE Scan: Turn on Bluetooth to scan nearby devices",
                        action = EspPickerAction.NOOP
                    )
                )
            } else {
                val scanRow = EspPickerOption(
                    label = "BLE Scan: Scanning nearby devices (5s)...",
                    action = EspPickerAction.TRIGGER_BLE_SCAN
                )
                scanStatusOption = scanRow
                options.add(scanRow)
            }
        }

        val clearOption = EspPickerOption("Disable ESP Sensor (Clear)", "")
        options.add(clearOption)

        val labels = options.map { it.label }.toMutableList()
        val adapter = ArrayAdapter(this, android.R.layout.select_dialog_item, labels)

        fun syncAdapter() {
            labels.clear()
            options.forEach { labels.add(it.label) }
            adapter.notifyDataSetChanged()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Select ESP Telemetry Source")
            .setAdapter(adapter, null)
            .setNeutralButton("Scan BLE (5s)", null)
            .setNegativeButton("Cancel") { _, _ -> stopActiveBleScan() }
            .create()

        dialog.setOnCancelListener { stopActiveBleScan() }
        dialog.setOnDismissListener {
            stopActiveBleScan()
            if (activeEspPickerDialog === dialog) {
                activeEspPickerDialog = null
            }
        }

        var scanFoundCount = 0

        fun updateScanRow(text: String) {
            scanStatusOption?.label = text
            syncAdapter()
        }

        fun handleDiscoveredBleDevice(result: ScanResult) {
            if (!dialog.isShowing) return
            val device = result.device ?: return
            val mac = device.address?.uppercase(Locale.US) ?: return
            val endpointUri = "ble://$mac"
            if (options.any {
                    it.action == EspPickerAction.SELECT_ENDPOINT &&
                        it.value.equals(endpointUri, ignoreCase = true)
                }
            ) {
                return
            }

            val record = result.scanRecord
            val scanName = record?.deviceName?.trim()?.takeIf { it.isNotEmpty() }
            val devName = if (EspTransportManager.hasBluetoothConnectPermission(this)) {
                try {
                    device.name?.trim()?.takeIf { it.isNotEmpty() }
                } catch (_: SecurityException) {
                    null
                }
            } else {
                null
            }
            val displayName = scanName ?: devName
            val hasNusUuid = record?.serviceUuids
                ?.any { it.uuid == EspTransportManager.NUS_SERVICE_UUID } == true
            val isGoCart = displayName?.contains("GoCart", ignoreCase = true) == true || hasNusUuid
            if (!isGoCart && displayName == null) {
                return
            }

            val finalName = displayName ?: "GoCart-Scale"
            val label = if (isGoCart) {
                "BLE (Found): $finalName ($mac)"
            } else {
                "BLE (Nearby): $finalName ($mac)"
            }
            val newOption = EspPickerOption(label = label, value = endpointUri)

            val scanIdx = scanStatusOption?.let { options.indexOf(it) } ?: -1
            val clearIdx = options.indexOf(clearOption)
            val insertIdx = when {
                isGoCart && scanIdx >= 0 -> scanIdx + 1
                clearIdx >= 0 -> clearIdx
                else -> options.size
            }
            options.add(insertIdx, newOption)
            scanFoundCount++
            if (activeBleScanCallback != null) {
                scanStatusOption?.label = "BLE Scan: Scanning... ($scanFoundCount found)"
            }
            syncAdapter()
        }

        fun startBleScan() {
            stopActiveBleScan()
            if (!dialog.isShowing) return
            if (!EspTransportManager.hasBluetoothConnectPermission(this) ||
                !EspTransportManager.hasBluetoothScanPermission(this)
            ) {
                dialog.dismiss()
                ensureBluetoothPermissions(requireScan = true) { showEspPickerDialog() }
                return
            }
            val adapterNow = EspTransportManager.getBluetoothAdapter(this)
            if (adapterNow == null || !adapterNow.isEnabled) {
                updateScanRow("BLE Scan: Turn on Bluetooth to scan nearby devices")
                Toast.makeText(this, "Turn on Bluetooth to scan BLE devices.", Toast.LENGTH_SHORT).show()
                return
            }
            val scanner = adapterNow.bluetoothLeScanner
            if (scanner == null) {
                updateScanRow("BLE Scan: BLE scanner unavailable on this device")
                return
            }

            scanFoundCount = options.count {
                it.label.startsWith("BLE (Found):") || it.label.startsWith("BLE (Nearby):")
            }
            updateScanRow("BLE Scan: Scanning nearby devices (5s)...")
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.text = "Scanning..."

            val scanCallback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    runOnUiThread {
                        if (activeBleScanCallback !== this || !dialog.isShowing) return@runOnUiThread
                        handleDiscoveredBleDevice(result)
                    }
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>) {
                    runOnUiThread {
                        if (activeBleScanCallback !== this || !dialog.isShowing) return@runOnUiThread
                        for (res in results) {
                            handleDiscoveredBleDevice(res)
                        }
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    runOnUiThread {
                        if (activeBleScanCallback !== this) return@runOnUiThread
                        stopActiveBleScan()
                        if (dialog.isShowing) {
                            updateScanRow("BLE Scan failed (code=$errorCode) — tap to retry")
                            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.text = "Scan BLE (5s)"
                        }
                    }
                }
            }

            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()

            val timeoutRunnable = Runnable {
                stopActiveBleScan()
                if (dialog.isShowing) {
                    val summary = if (scanFoundCount > 0) {
                        "BLE Scan: Done ($scanFoundCount found) — tap to rescan"
                    } else {
                        "BLE Scan: No new BLE devices found — tap to rescan"
                    }
                    updateScanRow(summary)
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.text = "Scan BLE (5s)"
                }
            }

            activeBleScanner = scanner
            activeBleScanCallback = scanCallback
            activeBleScanTimeoutRunnable = timeoutRunnable

            try {
                scanner.startScan(emptyList<ScanFilter>(), settings, scanCallback)
                mainHandler.postDelayed(timeoutRunnable, BLE_SCAN_TIMEOUT_MS)
            } catch (se: SecurityException) {
                stopActiveBleScan()
                updateScanRow("BLE Scan: Bluetooth permission denied")
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.text = "Scan BLE (5s)"
                RelayStateRepository.appendLog("[Perm] BLE scan permission denied: ${se.message}")
            } catch (t: Throwable) {
                stopActiveBleScan()
                updateScanRow("BLE Scan error: ${t.message ?: "unknown"}")
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.text = "Scan BLE (5s)"
            }
        }

        activeEspPickerDialog = dialog
        dialog.show()

        dialog.listView?.setOnItemClickListener { _, _, which, _ ->
            val picked = options.getOrNull(which) ?: return@setOnItemClickListener
            when (picked.action) {
                EspPickerAction.REQUEST_BT_PERMISSION -> {
                    stopActiveBleScan()
                    dialog.dismiss()
                    ensureBluetoothPermissions(requireScan = true) { showEspPickerDialog() }
                }
                EspPickerAction.TRIGGER_BLE_SCAN -> {
                    startBleScan()
                }
                EspPickerAction.NOOP -> Unit
                EspPickerAction.SELECT_ENDPOINT -> {
                    stopActiveBleScan()
                    binding.etEspEndpoint.setText(picked.value)
                    prefs.edit().putString(KEY_ESP_URL, picked.value).apply()
                    dialog.dismiss()
                }
            }
        }

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            startBleScan()
        }

        if (btConnectGranted && btScanGranted && btAdapter != null && btAdapter.isEnabled) {
            startBleScan()
        }
    }

    private fun importMobileZip(uri: Uri) {
        binding.btnUploadZip.isEnabled = false
        RelayStateRepository.appendLog("[Zip] Importing mobile_part.zip...")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                MobileZipManager.extractAndValidate(applicationContext, uri)
            }
            binding.btnUploadZip.isEnabled = true
            RelayStateRepository.update { cur ->
                cur.copy(
                    bundleLoaded = result.ok,
                    bundleDir = if (result.ok) result.bundleDir.absolutePath else cur.bundleDir
                )
            }
            val prefix = if (result.ok) "[Zip]" else "[Error]"
            RelayStateRepository.appendLog("$prefix ${result.message}")
            Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startRelayWithValidation(bundleLoaded: Boolean) {
        val colabUrl = binding.etColabUrl.text?.toString().orEmpty().trim()
        val rtmpUrl = binding.etRtmpUrl.text?.toString().orEmpty().trim()
            .ifEmpty { RelayConfig.DEFAULT_RTMP_URL }
        val cam2Url = binding.etCam2Url.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val espEndpoint = binding.etEspEndpoint.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }

        prefs.edit()
            .putString(KEY_COLAB_URL, colabUrl)
            .putString(KEY_RTMP_URL, rtmpUrl)
            .putString(KEY_CAM2_URL, cam2Url.orEmpty())
            .putString(KEY_ESP_URL, espEndpoint.orEmpty())
            .apply()

        val check = RelayConfig.validateStart(bundleLoaded, colabUrl, rtmpUrl, cam2Url, espEndpoint)
        if (!check.ok) {
            val msg = check.errorMessage ?: "Invalid relay configuration."
            RelayStateRepository.appendLog("[Error] $msg")
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            return
        }

        val espSpec = RelayConfig.parseEspEndpoint(espEndpoint)
        val needsBt = espSpec != null && (
            espSpec.mode == EspTransportMode.BLUETOOTH_CLASSIC ||
                espSpec.mode == EspTransportMode.BLUETOOTH_BLE
            )
        val needsCamera = RelayConfig.usesLocalCameraSource(rtmpUrl, cam2Url)

        val launchRelay = {
            val bundleDir = MobileZipManager.getBundleDir(this).absolutePath
            val maxEdge = if (hd720p) {
                RelayForegroundService.MAX_EDGE_720P
            } else {
                RelayForegroundService.MAX_EDGE_480P
            }
            RelayForegroundService.startRelay(
                context = this,
                colabUrl = colabUrl,
                rtmpUrl = rtmpUrl,
                cam2Url = cam2Url,
                bundleDir = bundleDir,
                espUrl = espEndpoint,
                maxEdge = maxEdge
            )
        }
        val afterCameraCheck = {
            if (needsBt) {
                ensureBluetoothPermissions(requireScan = false, onGranted = launchRelay)
            } else {
                launchRelay()
            }
        }
        if (needsCamera) {
            ensureCameraPermission(onGranted = afterCameraCheck)
        } else {
            afterCameraCheck()
        }
    }

    private fun showEnrollDialog() {
        activeEnrollDialog?.dismiss()
        activeEnrollDialog = null

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        fun makeInputBg(): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(6).toFloat()
            setColor(COLOR_DARK_INPUT_BG)
            setStroke(dp(1), COLOR_DISABLED_GRAY)
        }

        fun makeLabel(text: String, topMarginDp: Int = 8): TextView = TextView(this).apply {
            this.text = text
            setTextColor(COLOR_MUTED_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (topMarginDp > 0) topMargin = dp(topMarginDp)
            }
        }

        fun makeDarkInput(hintText: String, inputTypeFlags: Int): EditText = EditText(this).apply {
            hint = hintText
            inputType = inputTypeFlags
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_INPUT_HINT)
            background = makeInputBg()
            setPadding(dp(10), dp(8), dp(10), dp(8))
            minimumHeight = dp(42)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_DARK_BG)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        val liveScaleTv = TextView(this).apply {
            val curState = RelayForegroundService.uiState.value
            text = "Scale: ${curState.espStatusText}"
            typeface = Typeface.MONOSPACE
            setTextColor(if (curState.espConnected) COLOR_GREEN else COLOR_MUTED_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        container.addView(liveScaleTv)

        container.addView(makeLabel("Product Name *", topMarginDp = 10))
        val etName = makeDarkInput(
            "e.g. Coca-Cola 330ml",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        )
        container.addView(etName)

        container.addView(makeLabel("Price ($) *", topMarginDp = 10))
        val etPrice = makeDarkInput(
            "e.g. 1.50",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        )
        container.addView(etPrice)

        container.addView(makeLabel("Barcode (optional)", topMarginDp = 10))
        val etBarcode = makeDarkInput(
            "Blank = auto-scan from camera",
            InputType.TYPE_CLASS_TEXT
        )
        container.addView(etBarcode)

        container.addView(makeLabel("Weight g (optional)", topMarginDp = 10))
        val etWeight = makeDarkInput(
            "Blank = auto-measure live ESP scale",
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        )
        container.addView(etWeight)

        container.addView(makeLabel("Packaging Type", topMarginDp = 10))
        var selectedPackagingType = PACKAGING_OPTIONS[0].first
        val packagingRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
        }
        val packagingButtons = ArrayList<Pair<String, MaterialButton>>(PACKAGING_OPTIONS.size)
        fun syncPackagingButtons() {
            for ((pkgValue, btn) in packagingButtons) {
                val active = pkgValue == selectedPackagingType
                btn.backgroundTintList = ColorStateList.valueOf(
                    if (active) COLOR_START_GREEN else COLOR_SURFACE_PILL
                )
            }
        }
        PACKAGING_OPTIONS.forEachIndexed { idx, (pkgValue, pkgLabel) ->
            val btn = MaterialButton(this).apply {
                text = pkgLabel
                setAllCaps(false)
                setTextColor(COLOR_TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                insetTop = 0
                insetBottom = 0
                minWidth = 0
                setPadding(dp(8), 0, dp(8), 0)
                cornerRadius = dp(6)
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    dp(38),
                    1f
                ).apply {
                    if (idx > 0) marginStart = dp(6)
                }
                setOnClickListener {
                    selectedPackagingType = pkgValue
                    syncPackagingButtons()
                }
            }
            packagingButtons.add(pkgValue to btn)
            packagingRow.addView(btn)
        }
        syncPackagingButtons()
        container.addView(packagingRow)

        val divider = View(this).apply {
            setBackgroundColor(COLOR_DISABLED_GRAY)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(14)
                bottomMargin = dp(10)
            }
        }
        container.addView(divider)

        val calHeader = TextView(this).apply {
            text = "Scale Calibration (Known Weight)"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
        }
        container.addView(calHeader)

        val calRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }

        val etKnownWeight = EditText(this).apply {
            hint = "Known Weight (g), e.g. 500"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            isSingleLine = true
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_INPUT_HINT)
            background = makeInputBg()
            setPadding(dp(10), dp(8), dp(10), dp(8))
            minimumHeight = dp(42)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }

        val btnCalibrate = MaterialButton(this).apply {
            setText(R.string.btn_calibrate_scale)
            setAllCaps(false)
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            backgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_PILL)
            cornerRadius = dp(6)
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(42)
            ).apply {
                marginStart = dp(8)
            }
        }

        calRow.addView(etKnownWeight)
        calRow.addView(btnCalibrate)
        container.addView(calRow)

        val scrollView = ScrollView(this).apply {
            setBackgroundColor(COLOR_DARK_BG)
            isFillViewport = true
            addView(container)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.enroll_dialog_title)
            .setView(scrollView)
            .setPositiveButton(R.string.btn_capture_enroll, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnDismissListener {
            if (activeEnrollDialog === dialog) {
                activeEnrollDialog = null
            }
        }

        btnCalibrate.setOnClickListener {
            val rawKnown = etKnownWeight.text?.toString().orEmpty().trim()
            val calCmd = RelayConfig.normalizeCommandInput("cal $rawKnown")
            if (calCmd == null) {
                etKnownWeight.error = "Enter known weight > 0g"
                return@setOnClickListener
            }
            if (!RelayForegroundService.uiState.value.isRunning) {
                val msg = "Relay is not running."
                RelayStateRepository.appendLog("[CLI] $msg")
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            RelayForegroundService.sendCommand(this, calCmd)
            Toast.makeText(this, "Sent: $calCmd", Toast.LENGTH_SHORT).show()
        }

        activeEnrollDialog = dialog
        dialog.show()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            setTextColor(COLOR_GREEN)
            setOnClickListener {
                val name = etName.text?.toString().orEmpty().trim()
                if (name.isEmpty()) {
                    etName.error = "Enter product name"
                    return@setOnClickListener
                }
                val priceRaw = etPrice.text?.toString().orEmpty().trim()
                val priceCents = RelayConfig.parsePriceDollarsToCents(priceRaw)
                if (priceCents == null) {
                    etPrice.error = "Enter valid price (e.g. 1.50)"
                    return@setOnClickListener
                }
                val barcode = etBarcode.text?.toString().orEmpty().trim()
                val weightRaw = etWeight.text?.toString().orEmpty().trim()
                val weightGrams = if (weightRaw.isEmpty()) {
                    0.0
                } else {
                    val parsed = weightRaw.toDoubleOrNull()
                    if (parsed == null || !parsed.isFinite() || parsed <= 0.0) {
                        etWeight.error = "Leave blank or enter weight > 0g"
                        return@setOnClickListener
                    }
                    parsed
                }

                if (!RelayForegroundService.uiState.value.isRunning) {
                    val msg = "Relay is not running."
                    RelayStateRepository.appendLog("[Enroll] $msg")
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                val skuId = RelayConfig.buildEnrollSkuId(name)
                RelayForegroundService.enrollItem(
                    context = this@MainActivity,
                    name = name,
                    priceCents = priceCents,
                    skuId = skuId,
                    barcode = barcode,
                    weightGrams = weightGrams,
                    frameCount = ENROLL_FRAME_COUNT,
                    packagingType = selectedPackagingType
                )
                Toast.makeText(this@MainActivity, "Capturing $ENROLL_FRAME_COUNT frames for $name...", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(COLOR_MUTED_TEXT)
    }

    private fun showModesDialog() {
        activeModesDialog?.dismiss()
        activeModesDialog = null

        val currentModalities = RelayForegroundService.uiState.value.modalities
        val labels = Array<CharSequence>(MODALITY_ITEMS.size) { idx -> MODALITY_ITEMS[idx].second }
        val checked = BooleanArray(MODALITY_ITEMS.size) { idx ->
            currentModalities[MODALITY_ITEMS[idx].first] ?: true
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.modes_dialog_title)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setNeutralButton(R.string.btn_modes_all_on, null)
            .setPositiveButton(R.string.btn_modes_apply, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnDismissListener {
            if (activeModesDialog === dialog) {
                activeModesDialog = null
            }
        }

        activeModesDialog = dialog
        dialog.show()

        dialog.listView?.setBackgroundColor(COLOR_DARK_BG)

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            setTextColor(COLOR_GREEN)
            setOnClickListener {
                if (!RelayForegroundService.uiState.value.isRunning) {
                    val msg = "Relay is not running."
                    RelayStateRepository.appendLog("[CLI] $msg")
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val cmd = "set_modes " + MODALITY_ITEMS.indices.joinToString(",") { idx ->
                    "${MODALITY_ITEMS[idx].first}=${checked[idx]}"
                }
                RelayForegroundService.sendCommand(this@MainActivity, cmd)
                dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
            setTextColor(COLOR_WARN_AMBER_TEXT)
            setOnClickListener {
                if (!RelayForegroundService.uiState.value.isRunning) {
                    val msg = "Relay is not running."
                    RelayStateRepository.appendLog("[CLI] $msg")
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                RelayForegroundService.sendCommand(this@MainActivity, "toggle all on")
                dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(COLOR_MUTED_TEXT)
    }

    private fun sendCommandFromInput() {
        val raw = binding.etCommand.text?.toString().orEmpty()
        val normalized = RelayConfig.normalizeCommandInput(raw)
        if (normalized == null) {
            val hint = "Use: b <code>, w <grams>, tare, cal <g>, modes, toggle <m>, r, f, or q"
            RelayStateRepository.appendLog("[CLI] $hint")
            Toast.makeText(this, hint, Toast.LENGTH_SHORT).show()
            return
        }
        if (!RelayForegroundService.uiState.value.isRunning) {
            val msg = "Relay is not running."
            RelayStateRepository.appendLog("[CLI] $msg")
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            return
        }
        RelayForegroundService.sendCommand(this, normalized)
        binding.etCommand.setText("")
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RelayForegroundService.uiState.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: RelayUiState) {
        val pillLabel = if (state.status == RelayStatus.LIVE) "LIVE" else state.status.label
        binding.tvStatusPill.text = String.format(
            Locale.US,
            "%s | %.1f fps | %.0f ms",
            pillLabel,
            state.fps,
            state.inferMs
        )
        val pillColor = when (state.status) {
            RelayStatus.LIVE -> COLOR_START_GREEN
            RelayStatus.ERROR -> COLOR_STOP_RED
            RelayStatus.CONNECTING, RelayStatus.RECONNECTING -> COLOR_WARN_AMBER
            RelayStatus.IDLE, RelayStatus.STOPPED -> COLOR_SURFACE_PILL
        }
        binding.tvStatusPill.setBackgroundColor(pillColor)

        val itemWord = if (state.cartItems == 1) "item" else "items"
        binding.tvCartSummary.text = String.format(
            Locale.US,
            "Cart: %d %s (%s)",
            state.cartItems,
            itemWord,
            RelayUiState.formatCents(state.cartTotalCents)
        )

        if (state.bundleLoaded) {
            binding.tvBundleStatus.setText(R.string.bundle_ready)
            binding.tvBundleStatus.setTextColor(COLOR_GREEN)
        } else {
            binding.tvBundleStatus.setText(R.string.bundle_not_loaded)
            binding.tvBundleStatus.setTextColor(COLOR_RED)
        }

        binding.tvEspStatus.text = state.espStatusText
        val espColor = when {
            state.espStatusText.contains("Error", ignoreCase = true) -> COLOR_RED
            state.espConnected -> COLOR_GREEN
            state.espStatusText != "ESP: OFF" -> COLOR_WARN_AMBER_TEXT
            else -> COLOR_MUTED_TEXT
        }
        binding.tvEspStatus.setTextColor(espColor)

        if (state.isRunning) {
            binding.btnStartStop.setText(R.string.btn_stop)
            binding.btnStartStop.backgroundTintList = ColorStateList.valueOf(COLOR_STOP_RED)
            binding.btnStartStop.alpha = 1.0f
        } else {
            binding.btnStartStop.setText(R.string.btn_start)
            val tint = if (state.bundleLoaded) COLOR_START_GREEN else COLOR_DISABLED_GRAY
            binding.btnStartStop.backgroundTintList = ColorStateList.valueOf(tint)
            binding.btnStartStop.alpha = if (state.bundleLoaded) 1.0f else 0.75f
        }

        if (state.modesBadgeText.isBlank() || state.modesBadgeText == "ALL ON") {
            binding.btnModes.setText(R.string.btn_modes)
            binding.btnModes.backgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_PILL)
        } else {
            binding.btnModes.text = "Modes (${state.modesBadgeText})"
            binding.btnModes.backgroundTintList = ColorStateList.valueOf(COLOR_WARN_AMBER)
        }

        if (state.enrollInProgress) {
            sawEnrollInProgress = true
            binding.btnEnroll.text = "Enrolling..."
        } else {
            binding.btnEnroll.setText(R.string.btn_enroll_item)
            if (sawEnrollInProgress && state.enrollStatusText.isNotBlank()) {
                sawEnrollInProgress = false
                Toast.makeText(this, state.enrollStatusText, Toast.LENGTH_LONG).show()
            }
        }
        updateCamControlsUi(state)

        if (state.logs !== lastRenderedLogs && state.logs != lastRenderedLogs) {
            lastRenderedLogs = state.logs
            if (state.logs.isEmpty()) {
                binding.tvLogs.setText(R.string.logs_empty)
            } else {
                binding.tvLogs.text = state.logs.joinToString("\n")
                binding.svLogs.post {
                    binding.svLogs.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private enum class CamPickerAction {
        SELECT_URL,
        PROMPT_HTTP_URL,
        NOOP
    }

    private data class CamPickerOption(
        var label: String,
        val value: String = "",
        val action: CamPickerAction = CamPickerAction.SELECT_URL
    )

    private enum class EspPickerAction {
        SELECT_ENDPOINT,
        REQUEST_BT_PERMISSION,
        TRIGGER_BLE_SCAN,
        NOOP
    }

    private data class EspPickerOption(
        var label: String,
        val value: String = "",
        val action: EspPickerAction = EspPickerAction.SELECT_ENDPOINT
    )

    private class SimpleTextWatcher(private val onChanged: (String) -> Unit) : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            onChanged(s?.toString().orEmpty())
        }
    }

    companion object {
        private const val PREFS_NAME = "gocart_relay_prefs"
        private const val KEY_COLAB_URL = "colab_url"
        private const val KEY_RTMP_URL = "rtmp_url"
        private const val KEY_CAM2_URL = "cam2_url"
        private const val KEY_ESP_URL = "esp_url"
        private const val KEY_HD_720P = "hd_720p"
        private const val BLE_SCAN_TIMEOUT_MS = 5_000L
        private const val ENROLL_FRAME_COUNT = 4

        private val PACKAGING_OPTIONS = listOf(
            "auto" to "Auto (AI)",
            "rigid_box" to "Rigid",
            "flexible_pouch" to "Pouch"
        )

        private val COLOR_GREEN = Color.parseColor("#3FB950")
        private val COLOR_RED = Color.parseColor("#F85149")
        private val COLOR_START_GREEN = Color.parseColor("#238636")
        private val COLOR_STOP_RED = Color.parseColor("#DA3633")
        private val COLOR_WARN_AMBER = Color.parseColor("#9E6A03")
        private val COLOR_WARN_AMBER_TEXT = Color.parseColor("#D29922")
        private val COLOR_MUTED_TEXT = Color.parseColor("#8B949E")
        private val COLOR_SURFACE_PILL = Color.parseColor("#21262D")
        private val COLOR_DISABLED_GRAY = Color.parseColor("#30363D")
        private val COLOR_DARK_BG = Color.parseColor("#0E1117")
        private val COLOR_DARK_INPUT_BG = Color.parseColor("#161B22")
        private val COLOR_TEXT_PRIMARY = Color.parseColor("#E6EDF3")
        private val COLOR_INPUT_HINT = Color.parseColor("#6E7681")

        private val MODALITY_ITEMS = listOf(
            "use_weight" to "Weight",
            "use_cam1" to "Cam 1",
            "use_cam2" to "Cam 2 (Dual)",
            "use_barcode" to "Barcode",
            "use_visual" to "Visual Art",
            "use_ocr" to "OCR Text",
            "allow_show_and_put" to "Way 1: Show & Put",
            "allow_toss_in" to "Way 2: Toss In",
            "enable_clump_guard" to "Clump Guard",
            "enable_tamper_guard" to "Tamper Guard"
        )
    }
}
