package com.gocart.relay

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gocart.relay.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences
    private var cam2Visible = false
    private var lastRenderedLogs: List<String>? = null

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

        binding.etColabUrl.setText(savedColab)
        binding.etRtmpUrl.setText(savedRtmp)
        binding.etCam2Url.setText(savedCam2)

        if (savedCam2.isNotBlank()) {
            setCam2Visible(true)
        }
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
        })
        binding.etCam2Url.addTextChangedListener(SimpleTextWatcher { value ->
            prefs.edit().putString(KEY_CAM2_URL, value.trim()).apply()
        })

        binding.tvToggleCam2.setOnClickListener {
            setCam2Visible(!cam2Visible)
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
        binding.etCam2Url.visibility = if (visible) View.VISIBLE else View.GONE
        binding.tvToggleCam2.setText(
            if (visible) R.string.toggle_cam2_hide else R.string.toggle_cam2_show
        )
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

        prefs.edit()
            .putString(KEY_COLAB_URL, colabUrl)
            .putString(KEY_RTMP_URL, rtmpUrl)
            .putString(KEY_CAM2_URL, cam2Url.orEmpty())
            .apply()

        val check = RelayConfig.validateStart(bundleLoaded, colabUrl, rtmpUrl, cam2Url)
        if (!check.ok) {
            val msg = check.errorMessage ?: "Invalid relay configuration."
            RelayStateRepository.appendLog("[Error] $msg")
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            return
        }

        val bundleDir = MobileZipManager.getBundleDir(this).absolutePath
        RelayForegroundService.startRelay(
            context = this,
            colabUrl = colabUrl,
            rtmpUrl = rtmpUrl,
            cam2Url = cam2Url,
            bundleDir = bundleDir
        )
    }

    private fun sendCommandFromInput() {
        val raw = binding.etCommand.text?.toString().orEmpty()
        val normalized = RelayConfig.normalizeCommandInput(raw)
        if (normalized == null) {
            val hint = "Use: b <code>, 4+ digit barcode, r, f, or q"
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

        private val COLOR_GREEN = Color.parseColor("#3FB950")
        private val COLOR_RED = Color.parseColor("#F85149")
        private val COLOR_START_GREEN = Color.parseColor("#238636")
        private val COLOR_STOP_RED = Color.parseColor("#DA3633")
        private val COLOR_WARN_AMBER = Color.parseColor("#9E6A03")
        private val COLOR_SURFACE_PILL = Color.parseColor("#21262D")
        private val COLOR_DISABLED_GRAY = Color.parseColor("#30363D")
    }
}
