package com.gocart.camlib

import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HTTP MJPEG (`multipart/x-mixed-replace`) and JPEG snapshot (`/shot.jpg`) source with
 * backoff reconnects (`1s`, `2s`, `5s`), configurable `maxEdge` scaling, and `canAcceptFrame()` gating.
 */
class HttpMjpegSource(
    private val label: String,
    private val streamUrl: String,
    private val canAcceptFrame: () -> Boolean = { true },
    private val onJpegCaptured: (ByteArray) -> Unit,
    private val onLog: (String) -> Unit = {},
    maxFps: Int = 30,
    maxEdge: Int = CameraFrameUtils.MAX_EDGE_PX,
    quality: Int = CameraFrameUtils.JPEG_QUALITY
) {
    private val captureIntervalMs: Long = CameraFrameUtils.captureIntervalMsForFps(maxFps)
    private val safeMaxEdge: Int = maxOf(1, maxEdge)
    private val safeQuality: Int = quality.coerceIn(1, 100)
    private val started = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    @Volatile
    private var lastCaptureMs: Long = 0L

    fun start() {
        if (!started.compareAndSet(false, true)) return
        stopped.set(false)

        val safeLabel = label.lowercase(Locale.US).replace(Regex("[^a-z0-9_-]"), "")
        val thread = Thread({
            runLoop()
        }, "gocart-mjpeg-${safeLabel.ifEmpty { "src" }}").apply { isDaemon = true }
        workerThread = thread
        thread.start()
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        try {
            activeConnection?.disconnect()
        } catch (_: Exception) {
        }
        activeConnection = null
        val t = workerThread
        workerThread = null
        t?.interrupt()
        try {
            t?.join(500)
        } catch (_: InterruptedException) {
        }
    }

    private fun runLoop() {
        var retryIndex = 0
        var loggedStreamStart = false

        while (!stopped.get()) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL(streamUrl)
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    useCaches = false
                    doInput = true
                    instanceFollowRedirects = true
                    setRequestProperty("Accept", "multipart/x-mixed-replace, image/jpeg, */*")
                }
                activeConnection = conn

                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }

                val contentType = conn.contentType?.lowercase(Locale.US).orEmpty()
                if (contentType.contains("image/jpeg") || contentType.contains("image/jpg")) {
                    if (!loggedStreamStart) {
                        onLog("[$label] Polling JPEG snapshot $streamUrl")
                        loggedStreamStart = true
                    }
                    val rawBytes = readSingleJpeg(conn)
                    retryIndex = 0
                    if (rawBytes != null && !stopped.get()) {
                        val nowMs = SystemClock.elapsedRealtime()
                        if ((nowMs - lastCaptureMs) >= captureIntervalMs &&
                            canAcceptFrame()
                        ) {
                            lastCaptureMs = nowMs
                            val scaled = CameraFrameUtils.scaleAndRotateJpeg(
                                rawBytes,
                                maxEdge = safeMaxEdge,
                                quality = safeQuality,
                                rotationDeg = 0
                            )
                            if (scaled != null && !stopped.get()) {
                                onJpegCaptured(scaled)
                            }
                        }
                    }
                    sleepQuietly(captureIntervalMs)
                } else {
                    if (!loggedStreamStart) {
                        onLog("[$label] Connected to MJPEG stream $streamUrl")
                        loggedStreamStart = true
                    }
                    streamMultipartMjpeg(conn) {
                        retryIndex = 0
                    }
                    if (!stopped.get()) {
                        throw IllegalStateException("Stream ended")
                    }
                }
            } catch (exc: Exception) {
                if (stopped.get()) break
                loggedStreamStart = false
                val delayMs = RETRY_DELAYS_MS[minOf(retryIndex, RETRY_DELAYS_MS.lastIndex)]
                retryIndex = minOf(retryIndex + 1, RETRY_DELAYS_MS.lastIndex)
                onLog("[$label] HTTP MJPEG error (${exc.message}); retrying in ${delayMs}ms")
                sleepQuietly(delayMs)
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
                if (activeConnection === conn) {
                    activeConnection = null
                }
            }
        }
    }

    private fun readSingleJpeg(conn: HttpURLConnection): ByteArray? {
        BufferedInputStream(conn.inputStream, IO_CHUNK_BYTES).use { input ->
            val baos = ByteArrayOutputStream(32 * 1024)
            val chunk = ByteArray(IO_CHUNK_BYTES)
            var total = 0
            while (!stopped.get()) {
                val n = input.read(chunk)
                if (n < 0) break
                total += n
                if (total > MAX_FRAME_BUFFER_BYTES) return null
                baos.write(chunk, 0, n)
            }
            val bytes = baos.toByteArray()
            return if (bytes.isNotEmpty()) bytes else null
        }
    }

    private fun streamMultipartMjpeg(conn: HttpURLConnection, onFrameSeen: () -> Unit) {
        var buffer = ByteArray(INITIAL_BUFFER_BYTES)
        var bufLen = 0
        val chunk = ByteArray(IO_CHUNK_BYTES)

        BufferedInputStream(conn.inputStream, IO_CHUNK_BYTES).use { input ->
            while (!stopped.get()) {
                val read = input.read(chunk)
                if (read < 0) break
                if (read == 0) continue

                if (bufLen + read > MAX_FRAME_BUFFER_BYTES) {
                    // Drop stalled partial data to prevent unbounded growth.
                    bufLen = 0
                }
                if (bufLen + read > buffer.size) {
                    val newCap = minOf(
                        MAX_FRAME_BUFFER_BYTES,
                        maxOf(buffer.size * 2, bufLen + read)
                    )
                    buffer = buffer.copyOf(newCap)
                }
                System.arraycopy(chunk, 0, buffer, bufLen, read)
                bufLen += read

                while (!stopped.get()) {
                    val extracted = CameraFrameUtils.extractNextMjpegFrame(buffer, bufLen) ?: break
                    val remaining = bufLen - extracted.nextOffset
                    if (remaining > 0) {
                        System.arraycopy(buffer, extracted.nextOffset, buffer, 0, remaining)
                    }
                    bufLen = remaining
                    onFrameSeen()

                    val nowMs = SystemClock.elapsedRealtime()
                    if ((nowMs - lastCaptureMs) >= captureIntervalMs &&
                        canAcceptFrame()
                    ) {
                        lastCaptureMs = nowMs
                        val scaled = CameraFrameUtils.scaleAndRotateJpeg(
                            extracted.jpeg,
                            maxEdge = safeMaxEdge,
                            quality = safeQuality,
                            rotationDeg = 0
                        )
                        if (scaled != null && !stopped.get()) {
                            onJpegCaptured(scaled)
                        }
                    }
                }
            }
        }
    }

    private fun sleepQuietly(ms: Long) {
        if (stopped.get() || ms <= 0L) return
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val READ_TIMEOUT_MS = 8000
        private const val IO_CHUNK_BYTES = 8192
        private const val INITIAL_BUFFER_BYTES = 128 * 1024
        private const val MAX_FRAME_BUFFER_BYTES = 2 * 1024 * 1024
        private val RETRY_DELAYS_MS = longArrayOf(1000L, 2000L, 5000L)
    }
}
