package com.gocart.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RelayConfigTest {

    @Test
    fun normalizeColabWsUrl_convertsHttpsHttpWsAndBareHosts() {
        assertEquals(
            "wss://demo-host.trycloudflare.com/ws/cart?token=abc123",
            RelayConfig.normalizeColabWsUrl("https://demo-host.trycloudflare.com/?token=abc123")
        )
        assertEquals(
            "wss://demo-host.trycloudflare.com/ws/cart?token=abc123",
            RelayConfig.normalizeColabWsUrl("demo-host.trycloudflare.com?token=abc123")
        )
        assertEquals(
            "ws://192.168.1.50:8000/ws/cart?token=local",
            RelayConfig.normalizeColabWsUrl("http://192.168.1.50:8000/ws/cart?token=local")
        )
        assertEquals(
            "ws://127.0.0.1:8000/ws/cart",
            RelayConfig.normalizeColabWsUrl("ws://127.0.0.1:8000")
        )
        assertEquals(
            "wss://demo.trycloudflare.com/api/ws/cart?token=xyz",
            RelayConfig.normalizeColabWsUrl("wss://demo.trycloudflare.com/api/ws/cart/?token=xyz")
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun normalizeColabWsUrl_throwsOnBlank() {
        RelayConfig.normalizeColabWsUrl("   ")
    }

    @Test(expected = IllegalArgumentException::class)
    fun normalizeColabWsUrl_throwsOnUnsupportedScheme() {
        RelayConfig.normalizeColabWsUrl("ftp://example.com/?token=1")
    }

    @Test
    fun normalizeColabUrl_rejectsInvalidWithoutThrowing() {
        assertNull(RelayConfig.normalizeColabUrl(""))
        assertNull(RelayConfig.normalizeColabUrl("   "))
        assertNull(RelayConfig.normalizeColabUrl("https:///ws/cart"))
        assertNull(RelayConfig.normalizeColabUrl("ftp://example.com/?token=1"))
        assertFalse(RelayConfig.isValidColabUrl("ftp://example.com"))
        assertTrue(RelayConfig.isValidColabUrl("https://demo.trycloudflare.com/?token=1"))
    }

    @Test
    fun validateRtmpUrl_acceptsStreamSchemesAndRejectsInvalid() {
        assertTrue(RelayConfig.validateRtmpUrl("rtmp://127.0.0.1:1935/live"))
        assertTrue(RelayConfig.isValidStreamUrl("rtmps://stream.example.com/live/cam1"))
        assertTrue(RelayConfig.isValidStreamUrl("http://127.0.0.1:8080/cam.mp4"))
        assertFalse(RelayConfig.validateRtmpUrl(""))
        assertFalse(RelayConfig.isValidStreamUrl("not-a-url"))
        assertFalse(RelayConfig.isValidStreamUrl("ftp://127.0.0.1/live"))
    }

    @Test
    fun formatCommandSummary_andNormalizeCommandInput_handleAllCommands() {
        assertEquals("Barcode: 5449000000996", RelayConfig.formatCommandSummary("b 5449000000996"))
        assertEquals("Barcode: ABC-123", RelayConfig.formatCommandSummary("barcode   ABC-123"))
        assertEquals("Barcode: 5449000000996", RelayConfig.formatCommandSummary("5449000000996"))
        assertEquals("Reset session", RelayConfig.formatCommandSummary("r"))
        assertEquals("Reset session", RelayConfig.formatCommandSummary("RESET"))
        assertEquals("Flush evidence", RelayConfig.formatCommandSummary("f"))
        assertEquals("Flush evidence", RelayConfig.formatCommandSummary(" flush "))
        assertEquals("Quit relay", RelayConfig.formatCommandSummary("q"))
        assertEquals("Quit relay", RelayConfig.formatCommandSummary("EXIT"))
        assertEquals("", RelayConfig.formatCommandSummary("   "))
        assertTrue(RelayConfig.formatCommandSummary("b ").startsWith("Invalid command:"))
        assertTrue(RelayConfig.formatCommandSummary("unknown_cmd").startsWith("Invalid command:"))

        assertEquals("b 5449000000996", RelayConfig.normalizeCommandInput("b 5449000000996"))
        assertEquals("b ABC-123", RelayConfig.normalizeCommandInput("barcode   ABC-123"))
        assertEquals("5449000000996", RelayConfig.normalizeCommandInput("5449000000996"))
        assertEquals("r", RelayConfig.normalizeCommandInput("R"))
        assertEquals("flush", RelayConfig.normalizeCommandInput(" flush "))
        assertEquals("q", RelayConfig.normalizeCommandInput("q"))
        assertNull(RelayConfig.normalizeCommandInput(""))
        assertNull(RelayConfig.normalizeCommandInput("123"))
        assertNull(RelayConfig.normalizeCommandInput("b "))
        assertNull(RelayConfig.normalizeCommandInput("unknown_cmd"))
    }

    @Test
    fun validateStart_enforcesBundleAndUrls() {
        val blocked = RelayConfig.validateStart(
            bundleLoaded = false,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = RelayConfig.DEFAULT_RTMP_URL
        )
        assertFalse(blocked.ok)
        assertTrue(blocked.errorMessage.orEmpty().contains("mobile_part.zip"))

        val singleCamReady = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = RelayConfig.DEFAULT_RTMP_URL,
            cam2Url = null
        )
        assertTrue(singleCamReady.ok)

        val dualCamReady = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = RelayConfig.DEFAULT_RTMP_URL,
            cam2Url = "rtmp://127.0.0.1:1935/cam2"
        )
        assertTrue(dualCamReady.ok)

        val badColab = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "ftp://demo.trycloudflare.com",
            rtmpUrl = RelayConfig.DEFAULT_RTMP_URL
        )
        assertFalse(badColab.ok)

        val badCam2 = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = RelayConfig.DEFAULT_RTMP_URL,
            cam2Url = "bad-cam2"
        )
        assertFalse(badCam2.ok)
    }

    @Test
    fun mobileZipManager_extractsValidAndWrappedZips_andBlocksZipSlip() {
        val tempRoot = Files.createTempDirectory("gocart_bundle_test_").toFile()
        try {
            val validZipBytes = buildZipBytes(
                mapOf(
                    "cloud/__init__.py" to "# init\n",
                    "cloud/protocol.py" to "FRAME_MAGIC = b'GCF1'\n",
                    "cloud/cart_client.py" to "# client\n"
                )
            )
            val destDir = File(tempRoot, "bundle_ok")
            MobileZipManager.extractZipStream(ByteArrayInputStream(validZipBytes), destDir)
            assertTrue(MobileZipManager.isValidBundleDir(destDir))

            val wrappedZipBytes = buildZipBytes(
                mapOf(
                    "mobile_part/cloud/__init__.py" to "# init\n",
                    "mobile_part/cloud/protocol.py" to "FRAME_MAGIC = b'GCF1'\n",
                    "mobile_part/cloud/cart_client.py" to "# client\n"
                )
            )
            val wrappedDest = File(tempRoot, "bundle_wrapped")
            MobileZipManager.extractZipStream(ByteArrayInputStream(wrappedZipBytes), wrappedDest)
            assertTrue(MobileZipManager.isValidBundleDir(wrappedDest))

            val slipZipBytes = buildZipBytes(
                mapOf(
                    "../evil.txt" to "pwned"
                )
            )
            val slipDest = File(tempRoot, "bundle_slip")
            var blocked = false
            try {
                MobileZipManager.extractZipStream(ByteArrayInputStream(slipZipBytes), slipDest)
            } catch (_: SecurityException) {
                blocked = true
            }
            assertTrue("Expected SecurityException on zip-slip entry", blocked)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun relayUiState_andScaledDimensions_formatCorrectly() {
        val state = RelayUiState(
            status = RelayStatus.LIVE,
            fps = 11.5,
            inferMs = 42.0,
            cartItems = 3,
            cartTotalCents = 1245
        )
        assertEquals("LIVE | 11.5 fps | 42 ms | Cart: 3 ($12.45)", state.formatStatusLine())
        assertEquals("LIVE | 11.5 fps | Cart: 3 ($12.45)", state.formatNotificationText())
        assertEquals("-$0.50", RelayUiState.formatCents(-50))

        assertEquals(640 to 360, RtmpFrameGrabber.computeScaledDimensions(1920, 1080))
        assertEquals(360 to 640, RtmpFrameGrabber.computeScaledDimensions(1080, 1920))
        assertEquals(320 to 240, RtmpFrameGrabber.computeScaledDimensions(320, 240))
    }

    private fun buildZipBytes(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            entries.forEach { (name, content) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
