package com.gocart.cam2host

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.ScrollView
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
import com.gocart.cam2host.databinding.ActivityCam2HostBinding
import com.gocart.camlib.CameraFrameUtils
import com.gocart.camlib.LanBeacon
import com.gocart.camlib.MjpegCameraServer
import kotlinx.coroutines.launch
import java.util.Locale

class Cam2HostActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCam2HostBinding
    private lateinit var prefs: SharedPreferences
    private var suppressSwitchCallback = false
    private var lastRenderedLogs: List<String>? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val cameraGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            results[Manifest.permission.POST_NOTIFICATIONS] == false
        ) {
            Cam2HostService.appendLog("[Perm] POST_NOTIFICATIONS denied; notification alert hidden.")
        }

        if (cameraGranted) {
            startCam2Service()
        } else {
            val msg = "Camera permission is required to stream Cam 2."
            Cam2HostService.appendLog("[Perm] $msg")
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        binding = ActivityCam2HostBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedFacingFront = prefs.getBoolean(KEY_FACING_FRONT, false)
        val savedTargetFps = Cam2HostService.normalizeTargetFps(
            prefs.getInt(KEY_TARGET_FPS, CameraFrameUtils.DEFAULT_TARGET_FPS),
        )
        val savedHd720p = prefs.getBoolean(KEY_HD_720P, false)
        if (!Cam2HostService.uiState.value.running) {
            Cam2HostService.setFacingFront(this, savedFacingFront)
            Cam2HostService.setTargetFps(this, savedTargetFps)
            Cam2HostService.setHd720p(this, savedHd720p)
        }

        bindListeners()
        observeUiState()
    }

    override fun onResume() {
        super.onResume()
        if (!Cam2HostService.uiState.value.running) {
            val ip = LanBeacon.resolveLanIpv4Addresses().firstOrNull()
            val previewUrl = Cam2HostService.formatStreamUrl(ip, MjpegCameraServer.DEFAULT_PORT)
            binding.tvStreamUrl.text = previewUrl.ifBlank { getString(R.string.url_placeholder) }
        }
    }

    private fun applyEdgeToEdgeInsets() {
        val baseLeft = binding.rootContainer.paddingLeft
        val baseTop = binding.rootContainer.paddingTop
        val baseRight = binding.rootContainer.paddingRight
        val baseBottom = binding.rootContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom,
            )
            windowInsets
        }
    }

    private fun bindListeners() {
        binding.switchFrontCamera.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(KEY_FACING_FRONT, isChecked).apply()
            Cam2HostService.setFacingFront(this, isChecked)
        }

        val fpsButtons = listOf(
            12 to binding.btnFps12,
            20 to binding.btnFps20,
            24 to binding.btnFps24,
            30 to binding.btnFps30,
        )
        for ((fpsVal, btn) in fpsButtons) {
            btn.setOnClickListener {
                prefs.edit().putInt(KEY_TARGET_FPS, fpsVal).apply()
                Cam2HostService.setTargetFps(this, fpsVal)
            }
        }

        binding.btnRes480p.setOnClickListener {
            prefs.edit().putBoolean(KEY_HD_720P, false).apply()
            Cam2HostService.setHd720p(this, false)
        }
        binding.btnRes720p.setOnClickListener {
            prefs.edit().putBoolean(KEY_HD_720P, true).apply()
            Cam2HostService.setHd720p(this, true)
        }
        binding.btnRefocus.setOnClickListener {
            if (!Cam2HostService.uiState.value.running) {
                Toast.makeText(this, "Start Cam 2 before refocusing.", Toast.LENGTH_SHORT).show()
            } else {
                Cam2HostService.refocus(this)
            }
        }

        binding.btnStartStop.setOnClickListener {
            if (Cam2HostService.uiState.value.running) {
                Cam2HostService.stopHost(this)
            } else {
                requestPermissionsAndStart()
            }
        }
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Cam2HostService.uiState.collect { state ->
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: Cam2HostUiState) {
        if (binding.switchFrontCamera.isChecked != state.facingFront) {
            suppressSwitchCallback = true
            binding.switchFrontCamera.isChecked = state.facingFront
            suppressSwitchCallback = false
        }
        binding.tvCameraLens.text = getString(
            if (state.facingFront) R.string.lens_front else R.string.lens_back,
        )

        val fpsButtons = listOf(
            12 to binding.btnFps12,
            20 to binding.btnFps20,
            24 to binding.btnFps24,
            30 to binding.btnFps30,
        )
        for ((fpsVal, btn) in fpsButtons) {
            val active = state.targetFps == fpsVal
            btn.backgroundTintList = ColorStateList.valueOf(
                if (active) COLOR_GREEN else COLOR_SURFACE_PILL,
            )
        }

        binding.btnRes480p.backgroundTintList = ColorStateList.valueOf(
            if (!state.hd720p) COLOR_GREEN else COLOR_SURFACE_PILL,
        )
        binding.btnRes720p.backgroundTintList = ColorStateList.valueOf(
            if (state.hd720p) COLOR_GREEN else COLOR_SURFACE_PILL,
        )
        binding.btnRefocus.alpha = if (state.running) 1.0f else 0.55f

        binding.tvStatusPill.text = state.statusText
        val pillColor = when {
            state.running -> COLOR_GREEN
            state.statusText.startsWith("ERROR") -> COLOR_RED
            else -> COLOR_SURFACE_PILL
        }
        binding.tvStatusPill.setBackgroundColor(pillColor)

        val displayUrl = state.url.ifBlank {
            val ip = LanBeacon.resolveLanIpv4Addresses().firstOrNull()
            Cam2HostService.formatStreamUrl(ip, MjpegCameraServer.DEFAULT_PORT)
                .ifBlank { getString(R.string.url_placeholder) }
        }
        binding.tvStreamUrl.text = displayUrl

        val clientLabel = if (state.clients == 1) "client" else "clients"
        binding.tvMetrics.text = String.format(
            Locale.US,
            "%d %s  |  %.1f fps",
            state.clients,
            clientLabel,
            state.fps,
        )

        if (state.running) {
            binding.btnStartStop.text = getString(R.string.btn_stop_cam2)
            binding.btnStartStop.backgroundTintList = ColorStateList.valueOf(COLOR_RED)
        } else {
            binding.btnStartStop.text = getString(R.string.btn_start_cam2)
            binding.btnStartStop.backgroundTintList = ColorStateList.valueOf(COLOR_GREEN)
        }

        if (state.logs != lastRenderedLogs) {
            lastRenderedLogs = state.logs
            binding.tvLogs.text = if (state.logs.isEmpty()) {
                getString(R.string.logs_empty)
            } else {
                state.logs.joinToString("\n")
            }
            binding.svLogs.post {
                binding.svLogs.fullScroll(ScrollView.FOCUS_DOWN)
            }
        }
    }

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.CAMERA
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }

        if (needed.isEmpty()) {
            startCam2Service()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startCam2Service() {
        val facingFront = binding.switchFrontCamera.isChecked
        val targetFps = Cam2HostService.uiState.value.targetFps
        val hd720p = Cam2HostService.uiState.value.hd720p
        prefs.edit()
            .putBoolean(KEY_FACING_FRONT, facingFront)
            .putInt(KEY_TARGET_FPS, targetFps)
            .putBoolean(KEY_HD_720P, hd720p)
            .apply()
        Cam2HostService.startHost(this, facingFront, targetFps, hd720p)
    }

    companion object {
        private const val PREFS_NAME = "cam2_host_prefs"
        private const val KEY_FACING_FRONT = "facing_front"
        private const val KEY_TARGET_FPS = "target_fps"
        private const val KEY_HD_720P = "hd_720p"

        private val COLOR_GREEN = Color.parseColor("#238636")
        private val COLOR_RED = Color.parseColor("#DA3633")
        private val COLOR_SURFACE_PILL = Color.parseColor("#21262D")
    }
}
