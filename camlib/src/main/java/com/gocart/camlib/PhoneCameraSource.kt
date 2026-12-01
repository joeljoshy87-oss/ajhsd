package com.gocart.camlib

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Local Android Camera2 frame source capturing `YUV_420_888` at ~640x480 and emitting
 * upright, `<= 640px` Q60 JPEGs gated by [CameraFrameUtils.MIN_CAPTURE_INTERVAL_MS] and
 * [canAcceptFrame].
 */
class PhoneCameraSource(
    private val context: Context,
    private val label: String = "Cam",
    private val facingFront: Boolean = false,
    private val canAcceptFrame: () -> Boolean = { true },
    private val onJpegCaptured: (ByteArray) -> Unit,
    private val onLog: (String) -> Unit = {},
    private val targetFps: Int = CameraFrameUtils.DEFAULT_TARGET_FPS
) {
    private val captureIntervalMs: Long = CameraFrameUtils.captureIntervalMsForFps(targetFps)
    private val started = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val stateLock = Any()

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var imageReader: ImageReader? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    @Volatile
    private var targetRotationDeg: Int = 0

    @Volatile
    private var lastCaptureMs: Long = 0L

    @Volatile
    private var supportedAfModes: IntArray = IntArray(0)

    @Volatile
    private var selectedFpsRange: Range<Int>? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (!started.compareAndSet(false, true)) return
        stopped.set(false)

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            onLog("[$label] CAMERA permission not granted")
            stopped.set(true)
            return
        }

        val safeLabel = label.lowercase(Locale.US).replace(Regex("[^a-z0-9_-]"), "")
        val thread = HandlerThread("gocart-cam-${safeLabel.ifEmpty { "src" }}").apply { start() }
        val camHandler = Handler(thread.looper)
        synchronized(stateLock) {
            handlerThread = thread
            handler = camHandler
        }

        camHandler.post {
            if (stopped.get()) return@post
            try {
                openCameraOnHandler(camHandler)
            } catch (exc: Exception) {
                onLog("[$label] Camera2 init failed: ${exc.message}")
            }
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        val threadToStop: HandlerThread?
        synchronized(stateLock) {
            try {
                captureSession?.close()
            } catch (_: Exception) {
            }
            captureSession = null

            try {
                cameraDevice?.close()
            } catch (_: Exception) {
            }
            cameraDevice = null

            try {
                imageReader?.close()
            } catch (_: Exception) {
            }
            imageReader = null

            threadToStop = handlerThread
            handlerThread = null
            handler = null
        }

        threadToStop?.quitSafely()
        try {
            threadToStop?.join(500)
        } catch (_: InterruptedException) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraOnHandler(camHandler: Handler) {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (manager == null) {
            onLog("[$label] CameraManager unavailable")
            return
        }

        val desiredFacing = if (facingFront) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }

        val cameraIds = manager.cameraIdList
        if (cameraIds.isEmpty()) {
            onLog("[$label] No cameras found on device")
            return
        }

        var chosenId: String? = null
        var chosenChars: CameraCharacteristics? = null
        for (id in cameraIds) {
            val chars = manager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == desiredFacing) {
                chosenId = id
                chosenChars = chars
                break
            }
        }
        if (chosenId == null) {
            chosenId = cameraIds[0]
            chosenChars = manager.getCameraCharacteristics(chosenId)
        }

        val chars = chosenChars ?: return
        val actualFacingFront =
            chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION)
            ?: if (actualFacingFront) 270 else 90
        val displayRotDeg = resolveDisplayRotationDeg()
        targetRotationDeg = CameraFrameUtils.computeTargetRotationDeg(
            sensorOrientation = sensorOrientation,
            facingFront = actualFacingFront,
            displayRotationDeg = displayRotDeg
        )
        supportedAfModes =
            chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        selectedFpsRange = chooseAeFpsRange(
            chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES),
            targetFps
        )

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val outputSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
        val chosenSize = chooseCaptureSize(outputSizes)

        val reader = ImageReader.newInstance(
            chosenSize.width,
            chosenSize.height,
            ImageFormat.YUV_420_888,
            2
        )
        reader.setOnImageAvailableListener({ ir ->
            val image = try {
                ir.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                if (stopped.get()) return@setOnImageAvailableListener
                val nowMs = SystemClock.elapsedRealtime()
                if ((nowMs - lastCaptureMs) < captureIntervalMs) {
                    return@setOnImageAvailableListener
                }
                if (!canAcceptFrame()) {
                    return@setOnImageAvailableListener
                }

                val planes = image.planes
                if (planes.size < 3) return@setOnImageAvailableListener

                val yPlane = planes[0]
                val uPlane = planes[1]
                val vPlane = planes[2]

                val yBuf = yPlane.buffer.duplicate().apply { rewind() }
                val uBuf = uPlane.buffer.duplicate().apply { rewind() }
                val vBuf = vPlane.buffer.duplicate().apply { rewind() }

                val yBytes = ByteArray(yBuf.remaining()).also { yBuf.get(it) }
                val uBytes = ByteArray(uBuf.remaining()).also { uBuf.get(it) }
                val vBytes = ByteArray(vBuf.remaining()).also { vBuf.get(it) }

                lastCaptureMs = nowMs

                val nv21 = CameraFrameUtils.yuv420888ToNv21(
                    width = image.width,
                    height = image.height,
                    yBytes = yBytes,
                    yRowStride = yPlane.rowStride,
                    yPixelStride = yPlane.pixelStride,
                    uBytes = uBytes,
                    uRowStride = uPlane.rowStride,
                    uPixelStride = uPlane.pixelStride,
                    vBytes = vBytes,
                    vRowStride = vPlane.rowStride,
                    vPixelStride = vPlane.pixelStride
                )

                val jpeg = CameraFrameUtils.nv21ToJpeg(
                    nv21 = nv21,
                    width = image.width,
                    height = image.height,
                    maxEdge = CameraFrameUtils.MAX_EDGE_PX,
                    quality = CameraFrameUtils.JPEG_QUALITY,
                    rotationDeg = targetRotationDeg
                )
                if (jpeg != null && !stopped.get()) {
                    onJpegCaptured(jpeg)
                }
            } catch (exc: Exception) {
                if (!stopped.get()) {
                    onLog("[$label] Frame convert error: ${exc.message}")
                }
            } finally {
                image.close()
            }
        }, camHandler)

        synchronized(stateLock) {
            if (stopped.get()) {
                reader.close()
                return
            }
            imageReader = reader
        }

        val lensDesc = if (actualFacingFront) "front" else "back"
        onLog("[$label] Opening $lensDesc camera ($chosenId) ${chosenSize.width}x${chosenSize.height} rot=$targetRotationDeg")

        manager.openCamera(chosenId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                synchronized(stateLock) {
                    if (stopped.get()) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                }
                createSession(camera, reader.surface, camHandler)
            }

            override fun onDisconnected(camera: CameraDevice) {
                onLog("[$label] Camera disconnected")
                synchronized(stateLock) {
                    if (cameraDevice === camera) cameraDevice = null
                }
                try {
                    camera.close()
                } catch (_: Exception) {
                }
            }

            override fun onError(camera: CameraDevice, error: Int) {
                onLog("[$label] Camera error code=$error")
                synchronized(stateLock) {
                    if (cameraDevice === camera) cameraDevice = null
                }
                try {
                    camera.close()
                } catch (_: Exception) {
                }
            }
        }, camHandler)
    }

    @Suppress("DEPRECATION")
    private fun createSession(camera: CameraDevice, surface: Surface, camHandler: Handler) {
        try {
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        synchronized(stateLock) {
                            if (stopped.get()) {
                                session.close()
                                return
                            }
                            captureSession = session
                        }
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            builder.addTarget(surface)
                            if (CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in supportedAfModes) {
                                builder.set(
                                    CaptureRequest.CONTROL_AF_MODE,
                                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                                )
                            } else if (CameraMetadata.CONTROL_AF_MODE_AUTO in supportedAfModes) {
                                builder.set(
                                    CaptureRequest.CONTROL_AF_MODE,
                                    CameraMetadata.CONTROL_AF_MODE_AUTO
                                )
                            }
                            builder.set(
                                CaptureRequest.CONTROL_AE_MODE,
                                CameraMetadata.CONTROL_AE_MODE_ON
                            )
                            selectedFpsRange?.let { fpsRange ->
                                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                            }
                            session.setRepeatingRequest(builder.build(), null, camHandler)
                            val rangeMsg = selectedFpsRange?.let { " range=${it.lower}..${it.upper}" }.orEmpty()
                            onLog("[$label] Camera2 capture active (target=${targetFps}fps$rangeMsg)")
                        } catch (exc: Exception) {
                            if (!stopped.get()) {
                                onLog("[$label] Capture request failed: ${exc.message}")
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onLog("[$label] Camera2 session configure failed")
                    }
                },
                camHandler
            )
        } catch (exc: CameraAccessException) {
            onLog("[$label] CameraAccessException: ${exc.message}")
        } catch (exc: IllegalStateException) {
            if (!stopped.get()) {
                onLog("[$label] Camera closed before session start: ${exc.message}")
            }
        }
    }

    private fun resolveDisplayRotationDeg(): Int {
        return try {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return 0
            val rot = dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
            when (rot) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun chooseAeFpsRange(ranges: Array<Range<Int>>?, desiredFps: Int): Range<Int>? {
        if (ranges == null || ranges.isEmpty()) return null
        val target = desiredFps.coerceIn(5, 30)
        val covering = ranges.filter { it.upper >= target }
        val pool = if (covering.isNotEmpty()) covering else ranges.toList()
        return pool.minWithOrNull(
            compareBy<Range<Int>>(
                { abs(it.upper - target) },
                { -it.lower }
            )
        )
    }

    private fun chooseCaptureSize(sizes: Array<Size>?): Size {
        if (sizes == null || sizes.isEmpty()) return Size(640, 480)
        sizes.firstOrNull { it.width == 640 && it.height == 480 }?.let { return it }

        val targetPixels = 640 * 480
        val candidates = sizes.filter { maxOf(it.width, it.height) in 320..1280 }
        val pool = if (candidates.isNotEmpty()) candidates else sizes.toList()
        return pool.minWithOrNull(
            compareBy<Size>(
                { if (maxOf(it.width, it.height) >= 480) 0 else 1 },
                { abs(it.width * it.height - targetPixels) }
            )
        ) ?: Size(640, 480)
    }
}
