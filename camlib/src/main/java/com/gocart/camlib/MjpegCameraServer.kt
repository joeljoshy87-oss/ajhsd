package com.gocart.camlib

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Lightweight HTTP MJPEG server serving:
 * - `GET /video`: `multipart/x-mixed-replace; boundary=frame` latest-frame stream
 * - `GET /shot.jpg`: latest JPEG snapshot
 */
class MjpegCameraServer(
    private val port: Int = DEFAULT_PORT,
    private val onLog: (String) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private val activeClients = AtomicInteger(0)
    private val clientSockets: MutableSet<Socket> =
        Collections.synchronizedSet(HashSet())

    private val frameLock = ReentrantLock()
    private val frameCondition = frameLock.newCondition()
    private var latestFrame: ByteArray? = null
    private var frameSeq: Long = 0L

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    val clientCount: Int
        get() = activeClients.get()

    fun start(): Boolean {
        if (running.get()) return true

        val srv = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
        } catch (exc: IOException) {
            onLog("[MjpegServer] Failed to bind :$port: ${exc.message}")
            return false
        }

        serverSocket = srv
        running.set(true)

        val thread = Thread({
            onLog("[MjpegServer] Listening on :$port")
            while (running.get() && !srv.isClosed) {
                try {
                    val client = srv.accept()
                    if (!running.get()) {
                        client.close()
                        break
                    }
                    spawnClientWorker(client)
                } catch (_: IOException) {
                    if (running.get()) {
                        onLog("[MjpegServer] Accept loop interrupted")
                    }
                    break
                }
            }
        }, "gocart-mjpeg-srv-$port").apply { isDaemon = true }
        acceptThread = thread
        thread.start()
        return true
    }

    fun updateFrame(jpeg: ByteArray) {
        if (jpeg.isEmpty()) return
        frameLock.withLock {
            latestFrame = jpeg
            frameSeq++
            frameCondition.signalAll()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        frameLock.withLock {
            frameCondition.signalAll()
        }

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null

        val socketsCopy = synchronized(clientSockets) { clientSockets.toList() }
        for (sock in socketsCopy) {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
        clientSockets.clear()

        val t = acceptThread
        acceptThread = null
        t?.interrupt()
        try {
            t?.join(500)
        } catch (_: InterruptedException) {
        }
    }

    private fun spawnClientWorker(socket: Socket) {
        clientSockets.add(socket)
        Thread({
            try {
                handleClient(socket)
            } catch (_: Exception) {
            } finally {
                clientSockets.remove(socket)
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }, "gocart-mjpeg-client").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.tcpNoDelay = true
        socket.soTimeout = 5000

        val input = BufferedInputStream(socket.getInputStream(), 2048)
        val requestLine = readHttpLine(input) ?: return
        while (true) {
            val header = readHttpLine(input) ?: break
            if (header.isEmpty()) break
        }

        val parts = requestLine.split(' ')
        val method = parts.getOrNull(0)?.uppercase().orEmpty()
        val rawPath = parts.getOrNull(1)?.substringBefore('?').orEmpty()

        if (method != "GET") {
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            return
        }

        socket.soTimeout = 0
        val out = socket.getOutputStream()

        when (rawPath) {
            "/video", "/video.mjpg" -> {
                if (activeClients.get() >= MAX_STREAM_CLIENTS) {
                    out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                activeClients.incrementAndGet()
                try {
                    val headerBytes = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
                            "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
                            "Pragma: no-cache\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                    out.write(headerBytes)
                    out.flush()

                    var lastSentSeq = -1L
                    while (running.get() && !socket.isClosed) {
                        var frameToSend: ByteArray? = null
                        var seqToSend = -1L
                        frameLock.withLock {
                            while (running.get() && (latestFrame == null || frameSeq == lastSentSeq)) {
                                try {
                                    frameCondition.await(1000, TimeUnit.MILLISECONDS)
                                } catch (_: InterruptedException) {
                                    return
                                }
                            }
                            if (running.get() && latestFrame != null && frameSeq != lastSentSeq) {
                                frameToSend = latestFrame
                                seqToSend = frameSeq
                            }
                        }

                        val frame = frameToSend ?: continue
                        val partHeader = (
                            "--$BOUNDARY\r\n" +
                                "Content-Type: image/jpeg\r\n" +
                                "Content-Length: ${frame.size}\r\n\r\n"
                            ).toByteArray(Charsets.US_ASCII)
                        out.write(partHeader)
                        out.write(frame)
                        out.write(CRLF_BYTES)
                        out.flush()
                        lastSentSeq = seqToSend
                    }
                } finally {
                    activeClients.decrementAndGet()
                }
            }

            "/shot.jpg" -> {
                val frame = frameLock.withLock { latestFrame }
                if (frame == null) {
                    out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                val respHeader = (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: ${frame.size}\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII)
                out.write(respHeader)
                out.write(frame)
                out.flush()
            }

            "/" -> {
                val body = "GoCart Cam2 MJPEG Server\nStream: /video\nSnapshot: /shot.jpg\n"
                    .toByteArray(Charsets.UTF_8)
                val respHeader = (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/plain; charset=utf-8\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII)
                out.write(respHeader)
                out.write(body)
                out.flush()
            }

            else -> {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            }
        }
    }

    private fun readHttpLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("US-ASCII").trimEnd('\r')
            }
            if (b == '\n'.code) {
                return baos.toString("US-ASCII").trimEnd('\r')
            }
            if (baos.size() < 4096) {
                baos.write(b)
            }
        }
    }

    companion object {
        const val DEFAULT_PORT = 8085
        private const val BOUNDARY = "frame"
        private const val MAX_STREAM_CLIENTS = 16
        private val CRLF_BYTES = "\r\n".toByteArray(Charsets.US_ASCII)
    }
}
