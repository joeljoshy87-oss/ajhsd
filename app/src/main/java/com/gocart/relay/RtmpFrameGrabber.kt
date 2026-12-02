package com.gocart.relay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.gocart.camlib.HttpMjpegSource
import com.gocart.camlib.PhoneCameraSource
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Multi-source offscreen frame grabber supporting:
 * - `phone://back` and `phone://front` via [PhoneCameraSource]
 * - `http://`, `https://`, and `mjpeg://` via [HttpMjpegSource]
 * - `rtsp://` via Media3 [RtspMediaSource.Factory] + EGL14 Pbuffer/FBO
 * - `rtmp://`, `rtmps://`, and `file://` via Media3 [ProgressiveMediaSource] + EGL14 Pbuffer/FBO
 *
 * - All ExoPlayer API calls run strictly on [ExoGlPipeline]'s dedicated playback [HandlerThread].
 * - [SurfaceTexture.updateTexImage] is always called on every available frame so MediaCodec / MediaMTX
 *   buffers never back up.
 * - GPU->CPU [GLES20.glReadPixels] + JPEG Q75 compression run only when
 *   `(nowMs - lastCaptureMs) >= 83L` AND [canAcceptFrame] returns `true`.
 * - Single-cam mode (`cam2Url == null` or blank) allocates only 1 pipeline.
 * - [setCam2Active] cleanly stops/restarts Cam 2 without interrupting Cam 1.
 */
@OptIn(UnstableApi::class)
class RtmpFrameGrabber(
    private val context: Context,
    private val cam1Url: String,
    private val cam2Url: String? = null,
    private val canAcceptFrame: () -> Boolean,
    private val onFramePair: (cam1Jpeg: ByteArray, cam2Jpeg: ByteArray?) -> Unit,
    private val onLog: (String) -> Unit,
    maxEdge: Int = MAX_EDGE_PX,
    quality: Int = JPEG_QUALITY
) {
    private val safeMaxEdge: Int = maxOf(1, maxEdge)
    private val safeQuality: Int = quality.coerceIn(1, 100)
    private val started = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val pipelineLock = Any()
    private val latestCam2Jpeg = AtomicReference<ByteArray?>(null)

    @Volatile
    var cam2Active: Boolean = true
        private set

    @Volatile
    private var cam1Pipeline: SourcePipeline? = null

    @Volatile
    private var cam2Pipeline: SourcePipeline? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        synchronized(pipelineLock) {
            stopped.set(false)

            val trimmedCam2 = cam2Url?.trim()?.takeIf { it.isNotEmpty() }
            if (trimmedCam2 != null && cam2Active) {
                cam2Pipeline = createCam2Pipeline(trimmedCam2).also { it.start() }
            }

            cam1Pipeline = createPipeline(
                label = "Cam1",
                rawUrl = cam1Url.trim(),
                playbackThreadName = "gocart-rtmp-playback",
                glThreadName = "gocart-gl-grabber",
                canAcceptFrame = canAcceptFrame,
                onJpegCaptured = { cam1Jpeg ->
                    val cam2Jpeg = if (cam2Active && cam2Pipeline != null) {
                        latestCam2Jpeg.getAndSet(null)
                    } else {
                        null
                    }
                    onFramePair(cam1Jpeg, cam2Jpeg)
                }
            ).also { it.start() }
        }
    }

    fun setCam2Active(enabled: Boolean) {
        synchronized(pipelineLock) {
            if (cam2Active == enabled) {
                if (!enabled) latestCam2Jpeg.set(null)
                return
            }
            cam2Active = enabled
            if (stopped.get() || !started.get()) {
                if (!enabled) latestCam2Jpeg.set(null)
                return
            }
            val trimmedCam2 = cam2Url?.trim()?.takeIf { it.isNotEmpty() } ?: return
            if (enabled) {
                if (cam2Pipeline == null) {
                    onLog("[Cam2] Resuming Cam 2 pipeline")
                    cam2Pipeline = createCam2Pipeline(trimmedCam2).also { it.start() }
                }
            } else {
                onLog("[Cam2] Pausing Cam 2 pipeline")
                cam2Pipeline?.stop()
                cam2Pipeline = null
                latestCam2Jpeg.set(null)
            }
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        synchronized(pipelineLock) {
            cam1Pipeline?.stop()
            cam1Pipeline = null
            cam2Pipeline?.stop()
            cam2Pipeline = null
            latestCam2Jpeg.set(null)
        }
    }

    /**
     * Triggers one-shot Camera2 autofocus on any active local `phone://` camera pipeline.
     * Returns `true` if at least one local camera source was triggered.
     */
    fun triggerRefocus(): Boolean {
        synchronized(pipelineLock) {
            if (stopped.get() || !started.get()) return false
            var triggered = false
            if (cam1Pipeline?.triggerRefocus() == true) {
                triggered = true
            }
            if (cam2Active && cam2Pipeline?.triggerRefocus() == true) {
                triggered = true
            }
            return triggered
        }
    }

    private fun createCam2Pipeline(trimmedCam2Url: String): SourcePipeline =
        createPipeline(
            label = "Cam2",
            rawUrl = trimmedCam2Url,
            playbackThreadName = "gocart-rtmp-playback-2",
            glThreadName = "gocart-gl-grabber-2",
            canAcceptFrame = { canAcceptFrame() && cam2Active },
            onJpegCaptured = { jpeg ->
                if (cam2Active) {
                    latestCam2Jpeg.set(jpeg)
                } else {
                    latestCam2Jpeg.set(null)
                }
            }
        )

    private fun createPipeline(
        label: String,
        rawUrl: String,
        playbackThreadName: String,
        glThreadName: String,
        canAcceptFrame: () -> Boolean,
        onJpegCaptured: (ByteArray) -> Unit
    ): SourcePipeline {
        val normalizedUrl = RelayConfig.normalizeStreamUrl(rawUrl)
        val lower = normalizedUrl.lowercase(Locale.US)
        return when {
            RelayConfig.isPhoneCameraUrl(normalizedUrl) -> {
                val facingFront = RelayConfig.isPhoneFrontUrl(normalizedUrl)
                val source = PhoneCameraSource(
                    context = context,
                    label = label,
                    facingFront = facingFront,
                    canAcceptFrame = canAcceptFrame,
                    onJpegCaptured = onJpegCaptured,
                    onLog = onLog,
                    maxEdge = safeMaxEdge,
                    quality = safeQuality
                )
                object : SourcePipeline {
                    private val phoneSource = source
                    override fun start() = phoneSource.start()
                    override fun stop() = phoneSource.stop()
                    override fun triggerRefocus(): Boolean {
                        phoneSource.triggerRefocus()
                        return true
                    }
                }
            }

            lower.startsWith("http://") || lower.startsWith("https://") -> {
                val source = HttpMjpegSource(
                    label = label,
                    streamUrl = normalizedUrl,
                    canAcceptFrame = canAcceptFrame,
                    onJpegCaptured = onJpegCaptured,
                    onLog = onLog,
                    maxEdge = safeMaxEdge,
                    quality = safeQuality
                )
                object : SourcePipeline {
                    override fun start() = source.start()
                    override fun stop() = source.stop()
                }
            }

            else -> {
                val useRtsp = lower.startsWith("rtsp://")
                ExoGlPipeline(
                    label = label,
                    streamUrl = normalizedUrl,
                    useRtsp = useRtsp,
                    playbackThreadName = playbackThreadName,
                    glThreadName = glThreadName,
                    canAcceptFrame = canAcceptFrame,
                    onJpegCaptured = onJpegCaptured,
                    onLog = onLog
                )
            }
        }
    }

    private interface SourcePipeline {
        fun start()
        fun stop()
        fun triggerRefocus(): Boolean = false
    }

    companion object {
        const val MIN_CAPTURE_INTERVAL_MS = 83L
        const val MAX_EDGE_PX = 640
        const val JPEG_QUALITY = 75
        val RETRY_DELAYS_MS = longArrayOf(1000L, 2000L, 5000L)

        fun computeScaledDimensions(srcW: Int, srcH: Int, maxEdge: Int = MAX_EDGE_PX): Pair<Int, Int> {
            if (srcW <= 0 || srcH <= 0) return 640 to 360
            val longest = maxOf(srcW, srcH)
            if (longest <= maxEdge) return srcW to srcH
            val scale = maxEdge.toDouble() / longest.toDouble()
            val outW = maxOf(1, (srcW * scale).roundToInt())
            val outH = maxOf(1, (srcH * scale).roundToInt())
            return outW to outH
        }
    }

    private inner class ExoGlPipeline(
        private val label: String,
        private val streamUrl: String,
        private val useRtsp: Boolean,
        playbackThreadName: String,
        glThreadName: String,
        private val canAcceptFrame: () -> Boolean,
        private val onJpegCaptured: (ByteArray) -> Unit,
        private val onLog: (String) -> Unit
    ) : SourcePipeline {
        private val protoLabel = if (useRtsp) "RTSP" else "RTMP"
        private val playbackThread = HandlerThread(playbackThreadName)
        private val glThread = HandlerThread(glThreadName)
        private lateinit var playbackHandler: Handler
        private lateinit var glHandler: Handler

        private val released = AtomicBoolean(false)
        private var player: ExoPlayer? = null
        private var retryIndex = 0
        private var seekedToLiveEdge = false
        private var pendingRetryRunnable: Runnable? = null

        @Volatile
        private var videoWidth = 0

        @Volatile
        private var videoHeight = 0

        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var oesTextureId = 0
        private var surfaceTexture: SurfaceTexture? = null
        private var decoderSurface: Surface? = null

        private var shaderProgram = 0
        private var posHandle = -1
        private var texCoordHandle = -1
        private var texMatrixHandle = -1
        private var oesSamplerHandle = -1

        private var fboId = 0
        private var fboTextureId = 0
        private var fboWidth = 0
        private var fboHeight = 0
        private var pixelBuffer: ByteBuffer? = null
        private var reusableBitmap: Bitmap? = null
        private val jpegStream = ByteArrayOutputStream(64 * 1024)
        private val texMatrix = FloatArray(16)
        private var lastCaptureMs = 0L

        private val vertexBuffer: FloatBuffer = ByteBuffer
            .allocateDirect(QUAD_VERTICES.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_VERTICES)
                position(0)
            }

        private val texCoordBuffer: FloatBuffer = ByteBuffer
            .allocateDirect(QUAD_TEX_COORDS.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_TEX_COORDS)
                position(0)
            }

        override fun start() {
            playbackThread.start()
            glThread.start()
            playbackHandler = Handler(playbackThread.looper)
            glHandler = Handler(glThread.looper)

            glHandler.post {
                if (released.get()) return@post
                try {
                    initGlAndSurface()
                    val surface = decoderSurface ?: return@post
                    playbackHandler.post {
                        if (!released.get()) {
                            initAndStartPlayer(surface)
                        }
                    }
                } catch (t: Throwable) {
                    onLog("[$label] GL init failed: ${t.message}")
                }
            }
        }

        override fun stop() {
            if (!released.compareAndSet(false, true)) return
            playbackHandler.post {
                pendingRetryRunnable?.let { playbackHandler.removeCallbacks(it) }
                pendingRetryRunnable = null
                try {
                    player?.setVideoSurface(null)
                    player?.stop()
                    player?.release()
                } catch (_: Throwable) {
                } finally {
                    player = null
                }
                glHandler.post {
                    releaseGlResources()
                    glThread.quitSafely()
                }
                playbackThread.quitSafely()
            }
        }

        private fun initAndStartPlayer(surface: Surface) {
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(150, 400, 50, 50)
                .build()

            val exoPlayer = ExoPlayer.Builder(context)
                .setLooper(playbackThread.looper)
                .setLoadControl(loadControl)
                .build()

            exoPlayer.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        videoWidth = videoSize.width
                        videoHeight = videoSize.height
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (released.get()) return
                    if (playbackState == Player.STATE_READY) {
                        retryIndex = 0
                        if (!seekedToLiveEdge) {
                            seekedToLiveEdge = true
                            try {
                                exoPlayer.seekToDefaultPosition()
                            } catch (_: Throwable) {
                            }
                        }
                        onLog("[$label] $protoLabel stream ready (${videoWidth}x${videoHeight})")
                    } else if (playbackState == Player.STATE_ENDED) {
                        scheduleRetry("stream ended")
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) {
                        retryIndex = 0
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (released.get()) return
                    scheduleRetry(error.errorCodeName)
                }
            })

            player = exoPlayer
            exoPlayer.setVideoSurface(surface)
            prepareMediaSource(exoPlayer)
            onLog("[$label] Connecting $protoLabel: $streamUrl")
        }

        private fun prepareMediaSource(exoPlayer: ExoPlayer) {
            seekedToLiveEdge = false
            val liveConfig = MediaItem.LiveConfiguration.Builder()
                .setTargetOffsetMs(50L)
                .setMinOffsetMs(0L)
                .setMaxOffsetMs(250L)
                .setMaxPlaybackSpeed(1.5f)
                .build()
            val mediaItem = MediaItem.Builder()
                .setUri(streamUrl)
                .setLiveConfiguration(liveConfig)
                .build()
            val mediaSource = if (useRtsp) {
                RtspMediaSource.Factory().createMediaSource(mediaItem)
            } else {
                ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context))
                    .createMediaSource(mediaItem)
            }
            exoPlayer.setMediaSource(mediaSource)
            exoPlayer.playWhenReady = true
            exoPlayer.prepare()
            exoPlayer.play()
        }

        private fun scheduleRetry(reason: String) {
            if (released.get()) return
            pendingRetryRunnable?.let { playbackHandler.removeCallbacks(it) }
            val idx = retryIndex.coerceAtMost(RETRY_DELAYS_MS.lastIndex)
            val delayMs = RETRY_DELAYS_MS[idx]
            if (retryIndex < RETRY_DELAYS_MS.lastIndex) {
                retryIndex += 1
            }
            onLog("[$label] $protoLabel $reason; retrying in ${delayMs}ms")
            val retryTask = Runnable {
                pendingRetryRunnable = null
                if (released.get()) return@Runnable
                val exoPlayer = player ?: return@Runnable
                try {
                    prepareMediaSource(exoPlayer)
                } catch (t: Throwable) {
                    scheduleRetry(t.message ?: "retry error")
                }
            }
            pendingRetryRunnable = retryTask
            playbackHandler.postDelayed(retryTask, delayMs)
        }

        private fun initGlAndSurface() {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }

            val version = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            check(EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
                "eglChooseConfig failed"
            }
            val config = configs[0]!!

            val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

            val pbufferAttribs = intArrayOf(
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
            )
            eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, pbufferAttribs, 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface failed" }

            check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                "eglMakeCurrent failed"
            }

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            oesTextureId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            shaderProgram = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            posHandle = GLES20.glGetAttribLocation(shaderProgram, "aPos")
            texCoordHandle = GLES20.glGetAttribLocation(shaderProgram, "aTexCoord")
            texMatrixHandle = GLES20.glGetUniformLocation(shaderProgram, "uTexMatrix")
            oesSamplerHandle = GLES20.glGetUniformLocation(shaderProgram, "sTexture")

            val st = SurfaceTexture(oesTextureId)
            st.setOnFrameAvailableListener({ onFrameAvailable(it) }, glHandler)
            surfaceTexture = st
            decoderSurface = Surface(st)
        }

        private fun onFrameAvailable(st: SurfaceTexture) {
            if (released.get()) return
            if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) return

            // Always drain SurfaceTexture unconditionally so MediaCodec/MediaMTX never block.
            try {
                st.updateTexImage()
            } catch (_: Throwable) {
                return
            }

            val nowMs = SystemClock.elapsedRealtime()
            if ((nowMs - lastCaptureMs) < MIN_CAPTURE_INTERVAL_MS) {
                return
            }
            if (!canAcceptFrame()) {
                return
            }

            val srcW = videoWidth
            val srcH = videoHeight
            if (srcW <= 0 || srcH <= 0) {
                return
            }

            val (outW, outH) = computeScaledDimensions(srcW, srcH, safeMaxEdge)
            ensureFbo(outW, outH)

            st.getTransformMatrix(texMatrix)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(shaderProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glUniform1i(oesSamplerHandle, 0)
            GLES20.glUniformMatrix4fv(texMatrixHandle, 1, false, texMatrix, 0)

            vertexBuffer.position(0)
            GLES20.glEnableVertexAttribArray(posHandle)
            GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

            texCoordBuffer.position(0)
            GLES20.glEnableVertexAttribArray(texCoordHandle)
            GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(posHandle)
            GLES20.glDisableVertexAttribArray(texCoordHandle)

            val buf = ensurePixelBuffer(outW, outH)
            buf.clear()
            GLES20.glReadPixels(0, 0, outW, outH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            buf.rewind()

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

            val bmp = ensureBitmap(outW, outH)
            bmp.copyPixelsFromBuffer(buf)

            jpegStream.reset()
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, safeQuality, jpegStream)) {
                return
            }
            val jpegBytes = jpegStream.toByteArray()
            if (jpegBytes.isEmpty()) return

            lastCaptureMs = nowMs
            onJpegCaptured(jpegBytes)
        }

        private fun ensureFbo(width: Int, height: Int) {
            if (fboId != 0 && fboWidth == width && fboHeight == height) return

            if (fboId != 0) {
                GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
                fboId = 0
            }
            if (fboTextureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(fboTextureId), 0)
                fboTextureId = 0
            }

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            fboTextureId = texIds[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTextureId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_RGBA,
                width,
                height,
                0,
                GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE,
                null
            )

            val fbos = IntArray(1)
            GLES20.glGenFramebuffers(1, fbos, 0)
            fboId = fbos[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER,
                GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D,
                fboTextureId,
                0
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            check(status == GLES20.GL_FRAMEBUFFER_COMPLETE) {
                "FBO incomplete: 0x${Integer.toHexString(status)}"
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            fboWidth = width
            fboHeight = height
        }

        private fun ensurePixelBuffer(width: Int, height: Int): ByteBuffer {
            val needed = width * height * 4
            val existing = pixelBuffer
            if (existing != null && existing.capacity() == needed) {
                return existing
            }
            return ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder()).also {
                pixelBuffer = it
            }
        }

        private fun ensureBitmap(width: Int, height: Int): Bitmap {
            val existing = reusableBitmap
            if (existing != null && existing.width == width && existing.height == height && !existing.isRecycled) {
                return existing
            }
            existing?.recycle()
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                reusableBitmap = it
            }
        }

        private fun releaseGlResources() {
            try {
                decoderSurface?.release()
            } catch (_: Throwable) {
            } finally {
                decoderSurface = null
            }

            try {
                surfaceTexture?.setOnFrameAvailableListener(null)
                surfaceTexture?.release()
            } catch (_: Throwable) {
            } finally {
                surfaceTexture = null
            }

            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                if (eglSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                }
                if (fboId != 0) {
                    GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
                    fboId = 0
                }
                if (fboTextureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(fboTextureId), 0)
                    fboTextureId = 0
                }
                if (oesTextureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                    oesTextureId = 0
                }
                if (shaderProgram != 0) {
                    GLES20.glDeleteProgram(shaderProgram)
                    shaderProgram = 0
                }
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    eglSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }

            reusableBitmap?.recycle()
            reusableBitmap = null
            pixelBuffer = null
        }

        private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vs)
            GLES20.glAttachShader(program, fs)
            GLES20.glLinkProgram(program)
            val linkStatus = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            if (linkStatus[0] == 0) {
                val err = GLES20.glGetProgramInfoLog(program)
                GLES20.glDeleteProgram(program)
                error("GL program link failed: $err")
            }
            return program
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] == 0) {
                val err = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                error("GL shader compile failed: $err")
            }
            return shader
        }
    }
}

private val QUAD_VERTICES = floatArrayOf(
    -1f, -1f,
    1f, -1f,
    -1f, 1f,
    1f, 1f
)

private val QUAD_TEX_COORDS = floatArrayOf(
    0f, 0f,
    1f, 0f,
    0f, 1f,
    1f, 1f
)

// Negate aPos.y when drawing into the FBO so glReadPixels (bottom-to-top) yields
// top-down rows expected by Bitmap.copyPixelsFromBuffer.
private const val VERTEX_SHADER = """
    attribute vec4 aPos;
    attribute vec2 aTexCoord;
    uniform mat4 uTexMatrix;
    varying vec2 vTexCoord;
    void main() {
        gl_Position = vec4(aPos.x, -aPos.y, 0.0, 1.0);
        vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
    }
"""

private const val FRAGMENT_SHADER = """
    #extension GL_OES_EGL_image_external : require
    precision mediump float;
    varying vec2 vTexCoord;
    uniform samplerExternalOES sTexture;
    void main() {
        gl_FragColor = texture2D(sTexture, vTexCoord);
    }
"""
