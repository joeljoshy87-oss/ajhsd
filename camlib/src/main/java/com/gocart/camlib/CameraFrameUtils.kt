package com.gocart.camlib

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import java.io.ByteArrayOutputStream
import java.net.URI
import kotlin.math.roundToInt

data class MjpegExtractResult(
    val jpeg: ByteArray,
    val nextOffset: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MjpegExtractResult) return false
        return nextOffset == other.nextOffset && jpeg.contentEquals(other.jpeg)
    }

    override fun hashCode(): Int {
        var result = jpeg.contentHashCode()
        result = 31 * result + nextOffset
        return result
    }
}

/**
 * Pure-JVM camera geometry, YUV420->NV21 packing, MJPEG frame extraction, and beacon payload
 * helpers, plus Android Bitmap/YuvImage scaling & rotation utilities.
 */
object CameraFrameUtils {
    const val MAX_EDGE_PX = 640
    const val HD_720P_MAX_EDGE_PX = 1280
    const val JPEG_QUALITY = 75
    const val DEFAULT_TARGET_FPS = 24
    const val MIN_CAPTURE_INTERVAL_MS = 41L
    const val BEACON_PREFIX = "GOCART_CAM2 "

    fun captureIntervalMsForFps(targetFps: Int): Long {
        val clamped = targetFps.coerceIn(5, 30)
        return (1000L / clamped.toLong()).coerceAtLeast(33L)
    }

    private const val JPEG_SOI_0 = 0xFF.toByte()
    private const val JPEG_SOI_1 = 0xD8.toByte()
    private const val JPEG_EOI_1 = 0xD9.toByte()

    fun computeScaledDimensions(srcW: Int, srcH: Int, maxEdge: Int = MAX_EDGE_PX): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0) return 640 to 360
        val safeMax = maxOf(1, maxEdge)
        val longest = maxOf(srcW, srcH)
        if (longest <= safeMax) return srcW to srcH
        val scale = safeMax.toDouble() / longest.toDouble()
        val outW = maxOf(1, (srcW * scale).roundToInt())
        val outH = maxOf(1, (srcH * scale).roundToInt())
        return outW to outH
    }

    /**
     * Computes clockwise rotation degrees (0, 90, 180, 270) needed to make a raw Camera2
     * [ImageReader] buffer upright given [sensorOrientation], [facingFront], and [displayRotationDeg].
     */
    fun computeTargetRotationDeg(
        sensorOrientation: Int,
        facingFront: Boolean,
        displayRotationDeg: Int = 0
    ): Int {
        val normSensor = ((sensorOrientation % 360) + 360) % 360
        val normDisplay = ((displayRotationDeg % 360) + 360) % 360
        return if (facingFront) {
            (normSensor + normDisplay) % 360
        } else {
            (normSensor - normDisplay + 360) % 360
        }
    }

    /**
     * Converts Android Camera2 `YUV_420_888` planes into packed `NV21` (`Y` followed by
     * interleaved `VU`), handling arbitrary row strides and both `pixelStride == 1` and `2`.
     */
    fun yuv420888ToNv21(
        width: Int,
        height: Int,
        yBytes: ByteArray,
        yRowStride: Int,
        yPixelStride: Int,
        uBytes: ByteArray,
        uRowStride: Int,
        uPixelStride: Int,
        vBytes: ByteArray,
        vRowStride: Int,
        vPixelStride: Int
    ): ByteArray {
        require(width > 0 && height > 0) { "width and height must be positive" }
        require(yRowStride > 0 && yPixelStride > 0) { "Invalid Y plane strides" }
        require(uRowStride > 0 && uPixelStride > 0) { "Invalid U plane strides" }
        require(vRowStride > 0 && vPixelStride > 0) { "Invalid V plane strides" }

        val uvWidth = (width + 1) / 2
        val uvHeight = (height + 1) / 2

        val lastY = (height - 1) * yRowStride + (width - 1) * yPixelStride
        val lastU = (uvHeight - 1) * uRowStride + (uvWidth - 1) * uPixelStride
        val lastV = (uvHeight - 1) * vRowStride + (uvWidth - 1) * vPixelStride
        require(lastY < yBytes.size) { "Y buffer too small for ${width}x$height with stride $yRowStride/$yPixelStride" }
        require(lastU < uBytes.size) { "U buffer too small for ${width}x$height with stride $uRowStride/$uPixelStride" }
        require(lastV < vBytes.size) { "V buffer too small for ${width}x$height with stride $vRowStride/$vPixelStride" }

        val ySize = width * height
        val nv21 = ByteArray(ySize + uvWidth * uvHeight * 2)

        if (yPixelStride == 1 && yRowStride == width) {
            System.arraycopy(yBytes, 0, nv21, 0, ySize)
        } else {
            var outPos = 0
            for (row in 0 until height) {
                val rowBase = row * yRowStride
                if (yPixelStride == 1) {
                    System.arraycopy(yBytes, rowBase, nv21, outPos, width)
                    outPos += width
                } else {
                    for (col in 0 until width) {
                        nv21[outPos++] = yBytes[rowBase + col * yPixelStride]
                    }
                }
            }
        }

        var uvPos = ySize
        for (row in 0 until uvHeight) {
            val uRowBase = row * uRowStride
            val vRowBase = row * vRowStride
            for (col in 0 until uvWidth) {
                nv21[uvPos++] = vBytes[vRowBase + col * vPixelStride]
                nv21[uvPos++] = uBytes[uRowBase + col * uPixelStride]
            }
        }
        return nv21
    }

    /**
     * Scans `[0, minOf(length, buffer.size))` for a complete JPEG frame (`0xFF 0xD8 ... 0xFF 0xD9`).
     * Returns `null` if no complete frame is buffered yet.
     */
    fun extractNextMjpegFrame(buffer: ByteArray, length: Int): MjpegExtractResult? {
        val safeLen = minOf(length, buffer.size)
        if (safeLen < 4) return null

        var soi = -1
        for (i in 0 until safeLen - 1) {
            if (buffer[i] == JPEG_SOI_0 && buffer[i + 1] == JPEG_SOI_1) {
                soi = i
                break
            }
        }
        if (soi < 0) return null

        for (i in (soi + 2) until safeLen - 1) {
            if (buffer[i] == JPEG_SOI_0 && buffer[i + 1] == JPEG_EOI_1) {
                val end = i + 2
                return MjpegExtractResult(
                    jpeg = buffer.copyOfRange(soi, end),
                    nextOffset = end
                )
            }
        }
        return null
    }

    /**
     * Validates a UDP discovery payload of the form `"GOCART_CAM2 http://<host>[:port][/path]"`
     * and returns the normalized `http://...` URL, or `null` if invalid.
     */
    fun parseCam2BeaconPayload(payload: String): String? {
        val trimmed = payload.trim()
        if (!trimmed.startsWith(BEACON_PREFIX)) return null
        val urlPart = trimmed.substring(BEACON_PREFIX.length).trim()
        if (urlPart.isEmpty() || urlPart.any { it.isWhitespace() }) return null

        val uri = try {
            URI(urlPart)
        } catch (_: Exception) {
            return null
        }

        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http") return null

        val authority = uri.rawAuthority?.takeIf { it.isNotBlank() } ?: return null
        if (authority.any { it.isWhitespace() }) return null

        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        if (host.any { it.isWhitespace() }) return null

        val port = uri.port
        if (port != -1 && port !in 1..65535) return null

        return "http://" + urlPart.substring("http://".length)
    }

    /**
     * Decodes [jpegBytes], scales down so the longest edge is at most [maxEdge], applies
     * clockwise [rotationDeg], and re-encodes as JPEG with [quality].
     */
    fun scaleAndRotateJpeg(
        jpegBytes: ByteArray,
        maxEdge: Int = MAX_EDGE_PX,
        quality: Int = JPEG_QUALITY,
        rotationDeg: Int = 0
    ): ByteArray? {
        if (jpegBytes.isEmpty()) return null
        val safeMax = maxOf(1, maxEdge)
        val safeQuality = quality.coerceIn(1, 100)
        val normRot = ((rotationDeg % 360) + 360) % 360

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        if (normRot == 0 && maxOf(srcW, srcH) <= safeMax) {
            return jpegBytes
        }

        var sampleSize = 1
        val longest = maxOf(srcW, srcH)
        while ((longest / (sampleSize * 2)) >= safeMax) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts)
            ?: return null

        var rotated: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            val oriented: Bitmap = if (normRot != 0) {
                val matrix = Matrix().apply { postRotate(normRot.toFloat()) }
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                    .also { rotated = it }
            } else {
                decoded
            }

            val (targetW, targetH) = computeScaledDimensions(oriented.width, oriented.height, safeMax)
            val finalBitmap: Bitmap = if (oriented.width != targetW || oriented.height != targetH) {
                Bitmap.createScaledBitmap(oriented, targetW, targetH, true).also { scaled = it }
            } else {
                oriented
            }

            ByteArrayOutputStream(32 * 1024).use { baos ->
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, safeQuality, baos)
                baos.toByteArray()
            }
        } finally {
            if (scaled != null && scaled !== rotated && scaled !== decoded) {
                scaled?.recycle()
            }
            if (rotated != null && rotated !== decoded) {
                rotated?.recycle()
            }
            decoded.recycle()
        }
    }

    /**
     * Rotates an even-dimensioned `NV21` (`Y` followed by interleaved `VU`) buffer clockwise by
     * `0`, `90`, `180`, or `270` degrees in a single byte pass to avoid double-JPEG re-encoding.
     */
    fun rotateNv21(
        nv21: ByteArray,
        width: Int,
        height: Int,
        rotationDeg: Int
    ): Triple<ByteArray, Int, Int> {
        require(width > 0 && height > 0) { "width and height must be positive" }
        val normRot = ((rotationDeg % 360) + 360) % 360
        if (normRot == 0) {
            return Triple(nv21, width, height)
        }
        require(width % 2 == 0 && height % 2 == 0) {
            "NV21 rotation requires even dimensions, got ${width}x$height"
        }

        val ySize = width * height
        val uvWidth = width / 2
        val uvHeight = height / 2
        val expectedSize = ySize + uvWidth * uvHeight * 2
        require(nv21.size >= expectedSize) {
            "NV21 buffer too small for ${width}x$height: ${nv21.size} < $expectedSize"
        }

        val outW = if (normRot == 90 || normRot == 270) height else width
        val outH = if (normRot == 90 || normRot == 270) width else height
        val out = ByteArray(expectedSize)

        when (normRot) {
            90 -> {
                for (y in 0 until height) {
                    val srcRow = y * width
                    val dstCol = height - 1 - y
                    for (x in 0 until width) {
                        out[x * outW + dstCol] = nv21[srcRow + x]
                    }
                }
                val outUvW = outW / 2
                for (uy in 0 until uvHeight) {
                    val srcUvRow = ySize + uy * width
                    val dstUvCol = uvHeight - 1 - uy
                    for (ux in 0 until uvWidth) {
                        val srcIdx = srcUvRow + ux * 2
                        val dstIdx = ySize + (ux * outUvW + dstUvCol) * 2
                        out[dstIdx] = nv21[srcIdx]
                        out[dstIdx + 1] = nv21[srcIdx + 1]
                    }
                }
            }

            180 -> {
                for (y in 0 until height) {
                    val srcRow = y * width
                    val dstRow = (height - 1 - y) * outW
                    for (x in 0 until width) {
                        out[dstRow + (width - 1 - x)] = nv21[srcRow + x]
                    }
                }
                val outUvW = outW / 2
                for (uy in 0 until uvHeight) {
                    val srcUvRow = ySize + uy * width
                    val dstUvRow = ySize + (uvHeight - 1 - uy) * outUvW * 2
                    for (ux in 0 until uvWidth) {
                        val srcIdx = srcUvRow + ux * 2
                        val dstIdx = dstUvRow + (uvWidth - 1 - ux) * 2
                        out[dstIdx] = nv21[srcIdx]
                        out[dstIdx + 1] = nv21[srcIdx + 1]
                    }
                }
            }

            270 -> {
                for (y in 0 until height) {
                    val srcRow = y * width
                    for (x in 0 until width) {
                        val dstRow = (width - 1 - x) * outW
                        out[dstRow + y] = nv21[srcRow + x]
                    }
                }
                val outUvW = outW / 2
                for (uy in 0 until uvHeight) {
                    val srcUvRow = ySize + uy * width
                    for (ux in 0 until uvWidth) {
                        val srcIdx = srcUvRow + ux * 2
                        val dstRow = ySize + (uvWidth - 1 - ux) * outUvW * 2
                        val dstIdx = dstRow + uy * 2
                        out[dstIdx] = nv21[srcIdx]
                        out[dstIdx + 1] = nv21[srcIdx + 1]
                    }
                }
            }

            else -> return Triple(nv21, width, height)
        }
        return Triple(out, outW, outH)
    }

    /**
     * Compresses an [nv21] frame of [width]x[height] into a scaled & rotated JPEG.
     * Rotates the NV21 bytes before encoding when possible so only a single JPEG pass runs.
     */
    fun nv21ToJpeg(
        nv21: ByteArray,
        width: Int,
        height: Int,
        maxEdge: Int = MAX_EDGE_PX,
        quality: Int = JPEG_QUALITY,
        rotationDeg: Int = 0
    ): ByteArray? {
        if (width <= 0 || height <= 0 || nv21.isEmpty()) return null
        val safeQuality = quality.coerceIn(1, 100)
        val safeMax = maxOf(1, maxEdge)
        val normRot = ((rotationDeg % 360) + 360) % 360

        val canRotateNv21 = normRot != 0 && width % 2 == 0 && height % 2 == 0
        val (encNv21, encW, encH) = if (canRotateNv21) {
            rotateNv21(nv21, width, height, normRot)
        } else {
            Triple(nv21, width, height)
        }

        val remainingRot = if (canRotateNv21) 0 else normRot
        val needsPostTransform = remainingRot != 0 || maxOf(encW, encH) > safeMax
        val encodeQuality = if (needsPostTransform) maxOf(safeQuality, 85) else safeQuality

        val baos = ByteArrayOutputStream(48 * 1024)
        val ok = YuvImage(encNv21, ImageFormat.NV21, encW, encH, null)
            .compressToJpeg(Rect(0, 0, encW, encH), encodeQuality, baos)
        if (!ok) return null
        val rawJpeg = baos.toByteArray()
        return if (needsPostTransform) {
            scaleAndRotateJpeg(rawJpeg, maxEdge = safeMax, quality = safeQuality, rotationDeg = remainingRot)
        } else {
            rawJpeg
        }
    }
}
