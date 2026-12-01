package com.gocart.camlib

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CameraFrameUtilsTest {

    @Test
    fun computeScaledDimensions_scalesAspectRatioAndPreservesSmallerFrames() {
        assertEquals(640 to 360, CameraFrameUtils.computeScaledDimensions(1920, 1080))
        assertEquals(360 to 640, CameraFrameUtils.computeScaledDimensions(1080, 1920))
        assertEquals(640 to 480, CameraFrameUtils.computeScaledDimensions(640, 480))
        assertEquals(320 to 240, CameraFrameUtils.computeScaledDimensions(320, 240))
        assertEquals(640 to 360, CameraFrameUtils.computeScaledDimensions(0, 480))
        assertEquals(320 to 240, CameraFrameUtils.computeScaledDimensions(640, 480, maxEdge = 320))
    }

    @Test
    fun computeTargetRotationDeg_handlesBackAndFrontSensorsAcrossDisplayRotations() {
        assertEquals(90, CameraFrameUtils.computeTargetRotationDeg(90, facingFront = false, displayRotationDeg = 0))
        assertEquals(0, CameraFrameUtils.computeTargetRotationDeg(90, facingFront = false, displayRotationDeg = 90))
        assertEquals(270, CameraFrameUtils.computeTargetRotationDeg(90, facingFront = false, displayRotationDeg = 180))
        assertEquals(180, CameraFrameUtils.computeTargetRotationDeg(90, facingFront = false, displayRotationDeg = 270))

        assertEquals(270, CameraFrameUtils.computeTargetRotationDeg(270, facingFront = true, displayRotationDeg = 0))
        assertEquals(0, CameraFrameUtils.computeTargetRotationDeg(270, facingFront = true, displayRotationDeg = 90))
        assertEquals(90, CameraFrameUtils.computeTargetRotationDeg(270, facingFront = true, displayRotationDeg = 180))
        assertEquals(180, CameraFrameUtils.computeTargetRotationDeg(270, facingFront = true, displayRotationDeg = 270))
    }

    @Test
    fun yuv420888ToNv21_packsPlanarPixelStride1WithRowPadding() {
        val width = 4
        val height = 4
        val yRowStride = 6 // 2 bytes padding per row; last row omits trailing padding like Android ImageReader
        val yBytes = byteArrayOf(
            1, 2, 3, 4, 99, 99,
            5, 6, 7, 8, 99, 99,
            9, 10, 11, 12, 99, 99,
            13, 14, 15, 16
        )

        val uvRowStride = 4 // uvWidth = 2, plus 2 padding bytes on row 0
        val uBytes = byteArrayOf(
            21, 22, 99, 99,
            23, 24
        )
        val vBytes = byteArrayOf(
            31, 32, 99, 99,
            33, 34
        )

        val nv21 = CameraFrameUtils.yuv420888ToNv21(
            width = width,
            height = height,
            yBytes = yBytes,
            yRowStride = yRowStride,
            yPixelStride = 1,
            uBytes = uBytes,
            uRowStride = uvRowStride,
            uPixelStride = 1,
            vBytes = vBytes,
            vRowStride = uvRowStride,
            vPixelStride = 1
        )

        val expected = byteArrayOf(
            1, 2, 3, 4,
            5, 6, 7, 8,
            9, 10, 11, 12,
            13, 14, 15, 16,
            // Interleaved V, U
            31, 21, 32, 22,
            33, 23, 34, 24
        )
        assertArrayEquals(expected, nv21)
    }

    @Test
    fun yuv420888ToNv21_packsSemiPlanarPixelStride2WithRowPadding() {
        val width = 4
        val height = 4
        val yBytes = ByteArray(16) { (it + 1).toByte() }

        // Simulate semi-planar interleaved buffer with rowStride = 6 (uvWidth = 2 -> 4 bytes + 2 pad)
        val uRowStride = 6
        val vRowStride = 6
        val uBytes = byteArrayOf(
            41, 51, 42, 52, 99, 99,
            43, 53, 44
        )
        val vBytes = byteArrayOf(
            51, 42, 52, 99, 99, 99,
            53, 44, 54
        )

        val nv21 = CameraFrameUtils.yuv420888ToNv21(
            width = width,
            height = height,
            yBytes = yBytes,
            yRowStride = 4,
            yPixelStride = 1,
            uBytes = uBytes,
            uRowStride = uRowStride,
            uPixelStride = 2,
            vBytes = vBytes,
            vRowStride = vRowStride,
            vPixelStride = 2
        )

        val expected = byteArrayOf(
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
            51, 41, 52, 42,
            53, 43, 54, 44
        )
        assertArrayEquals(expected, nv21)
    }

    @Test(expected = IllegalArgumentException::class)
    fun yuv420888ToNv21_rejectsUndersizedPlaneBuffer() {
        CameraFrameUtils.yuv420888ToNv21(
            width = 4,
            height = 4,
            yBytes = ByteArray(10),
            yRowStride = 4,
            yPixelStride = 1,
            uBytes = ByteArray(4),
            uRowStride = 2,
            uPixelStride = 1,
            vBytes = ByteArray(4),
            vRowStride = 2,
            vPixelStride = 1
        )
    }

    @Test
    fun extractNextMjpegFrame_handlesGarbagePrefixPartialChunksAndBackToBackFrames() {
        val frame1 = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0x33, 0xFF.toByte(), 0xD9.toByte()
        )
        val frame2 = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0x44, 0x55, 0xFF.toByte(), 0xD9.toByte()
        )
        val garbage = byteArrayOf(0x0D, 0x0A, 0xFF.toByte(), 0x00, 0x2D, 0x2D)

        val combined = garbage + frame1 + frame2

        // Partial read ending mid-frame1 (right on trailing 0xFF before 0xD9) -> null
        val partialLen = garbage.size + frame1.size - 1
        assertNull(CameraFrameUtils.extractNextMjpegFrame(combined, partialLen))

        // Full buffer yields frame1 first
        val res1 = CameraFrameUtils.extractNextMjpegFrame(combined, combined.size)
        assertNotNull(res1)
        assertArrayEquals(frame1, res1!!.jpeg)
        assertEquals(garbage.size + frame1.size, res1.nextOffset)

        // Shift remaining bytes and extract frame2
        val remLen = combined.size - res1.nextOffset
        val shifted = ByteArray(combined.size)
        System.arraycopy(combined, res1.nextOffset, shifted, 0, remLen)

        val res2 = CameraFrameUtils.extractNextMjpegFrame(shifted, remLen)
        assertNotNull(res2)
        assertArrayEquals(frame2, res2!!.jpeg)
        assertEquals(frame2.size, res2.nextOffset)
    }

    @Test
    fun extractNextMjpegFrame_ignoresBytesPastLength() {
        val buf = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0x01, 0xFF.toByte(), 0xD9.toByte()
        )
        assertNull(CameraFrameUtils.extractNextMjpegFrame(buf, 4))
        assertNotNull(CameraFrameUtils.extractNextMjpegFrame(buf, 5))
    }

    @Test
    fun parseCam2BeaconPayload_andFormatBeaconPayload_validateProperly() {
        assertEquals(
            "http://192.168.43.105:8085/video",
            CameraFrameUtils.parseCam2BeaconPayload("GOCART_CAM2 http://192.168.43.105:8085/video")
        )
        assertEquals(
            "http://192.168.1.42:8085/video",
            CameraFrameUtils.parseCam2BeaconPayload("  GOCART_CAM2   HTTP://192.168.1.42:8085/video \n")
        )
        assertEquals(
            "GOCART_CAM2 http://192.168.43.2:8085/video",
            LanBeacon.formatBeaconPayload("http://192.168.43.2:8085/video")
        )

        assertNull(CameraFrameUtils.parseCam2BeaconPayload(""))
        assertNull(CameraFrameUtils.parseCam2BeaconPayload("http://192.168.43.105:8085/video"))
        assertNull(CameraFrameUtils.parseCam2BeaconPayload("GOCART_CAM2 "))
        assertNull(CameraFrameUtils.parseCam2BeaconPayload("GOCART_CAM2 http://"))
        assertNull(CameraFrameUtils.parseCam2BeaconPayload("GOCART_CAM2 http:///video"))
        assertNull(CameraFrameUtils.parseCam2BeaconPayload("GOCART_CAM2 rtsp://192.168.1.2:8554/live"))
        assertNull(CameraFrameUtils.parseCam2BeaconPayload("GOCART_CAM2 https://192.168.1.2:8085/video"))
        assertNull(CameraFrameUtils.parseCam2BeaconPayload("GOCART_CAM2 http://192.168.1.2:99999/video"))
        assertNull(CameraFrameUtils.parseCam2BeaconPayload("GOCART_CAM2 http://192.168.1.2:abc/video"))
        assertNull(CameraFrameUtils.parseCam2BeaconPayload("GOCART_CAM2 http://192.168.1.2:8085/video extra"))
    }

    @Test
    fun captureIntervalMsForFps_clampsAndMapsCleanly() {
        assertEquals(83L, CameraFrameUtils.captureIntervalMsForFps(12))
        assertEquals(50L, CameraFrameUtils.captureIntervalMsForFps(20))
        assertEquals(41L, CameraFrameUtils.captureIntervalMsForFps(24))
        assertEquals(33L, CameraFrameUtils.captureIntervalMsForFps(30))
        assertEquals(33L, CameraFrameUtils.captureIntervalMsForFps(60))
        assertEquals(200L, CameraFrameUtils.captureIntervalMsForFps(1))
    }

    @Test
    fun rotateNv21_rotates90_180_270PreservingPixels() {
        // 4x2 even NV21 buffer: Y has 8 bytes (row-major 4x2), VU has 4 bytes (2x1 chroma pairs)
        val src = byteArrayOf(
            10, 11, 12, 13,
            20, 21, 22, 23,
            100, 101, 110, 111
        )

        val (r0, w0, h0) = CameraFrameUtils.rotateNv21(src, 4, 2, 0)
        assertEquals(4, w0)
        assertEquals(2, h0)
        assertArrayEquals(src, r0)

        // 90 deg CW -> 2x4:
        // row 0: 20, 10
        // row 1: 21, 11
        // row 2: 22, 12
        // row 3: 23, 13
        // UV 1x2: (100, 101), (110, 111)
        val (r90, w90, h90) = CameraFrameUtils.rotateNv21(src, 4, 2, 90)
        assertEquals(2, w90)
        assertEquals(4, h90)
        assertArrayEquals(
            byteArrayOf(
                20, 10,
                21, 11,
                22, 12,
                23, 13,
                100, 101,
                110, 111
            ),
            r90
        )

        val (r180, w180, h180) = CameraFrameUtils.rotateNv21(src, 4, 2, 180)
        assertEquals(4, w180)
        assertEquals(2, h180)
        assertArrayEquals(
            byteArrayOf(
                23, 22, 21, 20,
                13, 12, 11, 10,
                110, 111, 100, 101
            ),
            r180
        )

        val (r270, w270, h270) = CameraFrameUtils.rotateNv21(src, 4, 2, 270)
        assertEquals(2, w270)
        assertEquals(4, h270)
        assertArrayEquals(
            byteArrayOf(
                13, 23,
                12, 22,
                11, 21,
                10, 20,
                110, 111,
                100, 101
            ),
            r270
        )
    }
}
