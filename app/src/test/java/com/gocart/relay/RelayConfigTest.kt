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
        assertTrue(RelayConfig.isValidStreamUrl("rtsp://192.168.1.50:554/stream1"))
        assertTrue(RelayConfig.isValidStreamUrl("mjpeg://192.168.1.50:8085/video"))
        assertTrue(RelayConfig.isValidStreamUrl("phone://back"))
        assertTrue(RelayConfig.isValidStreamUrl("phone://front"))
        assertTrue(RelayConfig.isValidStreamUrl("PHONE://BACK"))
        assertTrue(RelayConfig.isValidStreamUrl("Phone://Front"))
        assertFalse(RelayConfig.validateRtmpUrl(""))
        assertFalse(RelayConfig.isValidStreamUrl("not-a-url"))
        assertFalse(RelayConfig.isValidStreamUrl("ftp://127.0.0.1/live"))
        assertFalse(RelayConfig.isValidStreamUrl("phone://sideways"))
        assertFalse(RelayConfig.isValidStreamUrl("phone://back/extra"))
        assertFalse(RelayConfig.isValidStreamUrl("phone://back:8080"))
        assertFalse(RelayConfig.isValidStreamUrl("phone://back?x=1"))
        assertFalse(RelayConfig.isValidStreamUrl("phone://"))
        assertFalse(RelayConfig.isValidStreamUrl("mjpeg://"))
        assertFalse(RelayConfig.isValidStreamUrl("mjpeg:///video"))
    }

    @Test
    fun streamHelpers_normalizeAndDetectPhoneSourcesAndBeacons() {
        assertEquals(
            "http://192.168.43.10:8085/video",
            RelayConfig.normalizeStreamUrl("mjpeg://192.168.43.10:8085/video")
        )
        assertEquals(
            "http://192.168.43.10:8085/video",
            RelayConfig.normalizeStreamUrl("  MJPEG://192.168.43.10:8085/video ")
        )
        assertEquals("phone://back", RelayConfig.normalizeStreamUrl("PHONE://BACK"))
        assertEquals("phone://front", RelayConfig.normalizeStreamUrl("Phone://Front/"))
        assertEquals("rtsp://192.168.1.10:554/ch1", RelayConfig.normalizeStreamUrl(" rtsp://192.168.1.10:554/ch1 "))

        assertTrue(RelayConfig.isPhoneCameraUrl("phone://back"))
        assertTrue(RelayConfig.isPhoneCameraUrl("PHONE://FRONT"))
        assertFalse(RelayConfig.isPhoneCameraUrl("phone://sideways"))
        assertFalse(RelayConfig.isPhoneCameraUrl("http://192.168.1.1:8085/video"))
        assertFalse(RelayConfig.isPhoneCameraUrl(null))
        assertFalse(RelayConfig.isPhoneCameraUrl(""))

        assertTrue(RelayConfig.isPhoneFrontUrl("phone://front"))
        assertTrue(RelayConfig.isPhoneFrontUrl("PHONE://FRONT"))
        assertFalse(RelayConfig.isPhoneFrontUrl("phone://back"))
        assertFalse(RelayConfig.isPhoneFrontUrl(null))

        assertTrue(RelayConfig.usesLocalCameraSource("phone://back", null))
        assertTrue(RelayConfig.usesLocalCameraSource(RelayConfig.DEFAULT_RTMP_URL, "phone://front"))
        assertFalse(RelayConfig.usesLocalCameraSource(RelayConfig.DEFAULT_RTMP_URL, "http://192.168.43.10:8085/video"))
        assertFalse(RelayConfig.usesLocalCameraSource("rtsp://192.168.1.50:554/live", "mjpeg://192.168.1.51:8085/video"))
        assertFalse(RelayConfig.usesLocalCameraSource(null, null))

        assertEquals(
            "http://192.168.43.10:8085/video",
            RelayConfig.parseCam2BeaconPayload("GOCART_CAM2 http://192.168.43.10:8085/video")
        )
        assertEquals(
            "http://192.168.43.10:8085/video",
            RelayConfig.parseCam2BeaconPayload("  GOCART_CAM2  http://192.168.43.10:8085/video\r\n")
        )
        assertEquals(
            "http://10.0.0.5:8085/video",
            RelayConfig.parseCam2BeaconPayload("GOCART_CAM2 HTTP://10.0.0.5:8085/video")
        )
        assertNull(RelayConfig.parseCam2BeaconPayload(""))
        assertNull(RelayConfig.parseCam2BeaconPayload("OTHER http://192.168.43.10:8085/video"))
        assertNull(RelayConfig.parseCam2BeaconPayload("GOCART_CAM2_EXTRA http://192.168.43.10:8085/video"))
        assertNull(RelayConfig.parseCam2BeaconPayload("GOCART_CAM2"))
        assertNull(RelayConfig.parseCam2BeaconPayload("GOCART_CAM2 http://"))
        assertNull(RelayConfig.parseCam2BeaconPayload("GOCART_CAM2 http:///video"))
        assertNull(RelayConfig.parseCam2BeaconPayload("GOCART_CAM2 http://192.168.43.10:99999/video"))
        assertNull(RelayConfig.parseCam2BeaconPayload("GOCART_CAM2 rtsp://192.168.43.10:554/live"))
        assertNull(RelayConfig.parseCam2BeaconPayload("GOCART_CAM2 http://192.168.43.10:8085/video extra"))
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
        assertEquals("Tare scale", RelayConfig.formatCommandSummary("tare"))
        assertEquals("Tare scale", RelayConfig.formatCommandSummary(" TARE "))
        assertEquals("Calibrate scale: 500 g", RelayConfig.formatCommandSummary("cal 500"))
        assertEquals("Calibrate scale: 250.5 g", RelayConfig.formatCommandSummary("CAL   250.5 "))
        assertTrue(RelayConfig.formatCommandSummary("cal").startsWith("Invalid command:"))
        assertTrue(RelayConfig.formatCommandSummary("cal 0").startsWith("Invalid command:"))
        assertTrue(RelayConfig.formatCommandSummary("cal -5").startsWith("Invalid command:"))
        assertTrue(RelayConfig.formatCommandSummary("cal abc").startsWith("Invalid command:"))
        assertEquals("tare", RelayConfig.normalizeCommandInput("TARE"))
        assertEquals("cal 500", RelayConfig.normalizeCommandInput("cal 500"))
        assertEquals("cal 250.5", RelayConfig.normalizeCommandInput("CAL   250.5 "))
        assertNull(RelayConfig.normalizeCommandInput("cal"))
        assertNull(RelayConfig.normalizeCommandInput("cal 0"))
        assertNull(RelayConfig.normalizeCommandInput("cal -5"))
        assertNull(RelayConfig.normalizeCommandInput("cal abc"))
        assertNull(RelayConfig.normalizeCommandInput("cal NaN"))
        assertNull(RelayConfig.normalizeCommandInput("cal Infinity"))
        assertNull(RelayConfig.normalizeCommandInput(""))
        assertNull(RelayConfig.normalizeCommandInput("123"))
        assertNull(RelayConfig.normalizeCommandInput("b "))
        assertNull(RelayConfig.normalizeCommandInput("unknown_cmd"))

        assertEquals("Query modality flags", RelayConfig.formatCommandSummary("modes"))
        assertEquals("Query modality flags", RelayConfig.formatCommandSummary(" STATUS "))
        assertEquals("Toggle mode: all on", RelayConfig.formatCommandSummary("toggle all on"))
        assertEquals("Toggle mode: cam1 off", RelayConfig.formatCommandSummary("TOGGLE CAM1 OFF"))
        assertEquals(
            "Set modes: use_cam1=false,use_weight=true",
            RelayConfig.formatCommandSummary("set_modes use_cam1=false, use_weight=true")
        )
        assertTrue(RelayConfig.formatCommandSummary("toggle").startsWith("Invalid command:"))
        assertTrue(RelayConfig.formatCommandSummary("toggle unknown off").startsWith("Invalid command:"))
        assertTrue(RelayConfig.formatCommandSummary("set_modes").startsWith("Invalid command:"))
        assertTrue(RelayConfig.formatCommandSummary("set_modes cam1=bad").startsWith("Invalid command:"))

        assertEquals("modes", RelayConfig.normalizeCommandInput(" MODES "))
        assertEquals("status", RelayConfig.normalizeCommandInput("Status"))
        assertEquals("toggle all on", RelayConfig.normalizeCommandInput("toggle all on"))
        assertEquals("toggle all", RelayConfig.normalizeCommandInput("TOGGLE ALL"))
        assertEquals("toggle cam1 off", RelayConfig.normalizeCommandInput("TOGGLE  CAM1  OFF"))
        assertEquals("toggle bc", RelayConfig.normalizeCommandInput("toggle bc"))
        assertEquals(
            "set_modes use_cam1=false,use_cam2=false,use_weight=true",
            RelayConfig.normalizeCommandInput("set_modes USE_CAM1=FALSE, use_cam2=false, use_weight=true")
        )
        assertNull(RelayConfig.normalizeCommandInput("toggle"))
        assertNull(RelayConfig.normalizeCommandInput("toggle all off"))
        assertNull(RelayConfig.normalizeCommandInput("toggle badflag on"))
        assertNull(RelayConfig.normalizeCommandInput("set_modes"))
        assertNull(RelayConfig.normalizeCommandInput("set_modes badflag=true"))
        assertNull(RelayConfig.normalizeCommandInput("set_modes use_cam1=maybe"))
    }

    @Test
    fun parsePriceDollarsToCents_andBuildEnrollSkuId_handleValidAndInvalidInputs() {
        assertEquals(350, RelayConfig.parsePriceDollarsToCents("3.50"))
        assertEquals(350, RelayConfig.parsePriceDollarsToCents(" $3.50 "))
        assertEquals(500, RelayConfig.parsePriceDollarsToCents("5"))
        assertEquals(150, RelayConfig.parsePriceDollarsToCents("1.5"))
        assertEquals(99, RelayConfig.parsePriceDollarsToCents(".99"))
        assertEquals(1999, RelayConfig.parsePriceDollarsToCents("19.99"))
        assertEquals(0, RelayConfig.parsePriceDollarsToCents("0"))
        assertEquals(0, RelayConfig.parsePriceDollarsToCents("0.00"))
        assertNull(RelayConfig.parsePriceDollarsToCents(""))
        assertNull(RelayConfig.parsePriceDollarsToCents("   "))
        assertNull(RelayConfig.parsePriceDollarsToCents("$"))
        assertNull(RelayConfig.parsePriceDollarsToCents("-1.50"))
        assertNull(RelayConfig.parsePriceDollarsToCents("1.234"))
        assertNull(RelayConfig.parsePriceDollarsToCents("1."))
        assertNull(RelayConfig.parsePriceDollarsToCents("abc"))
        assertNull(RelayConfig.parsePriceDollarsToCents("9999999999"))

        assertEquals("SKU_COCA_COLA_330ML", RelayConfig.buildEnrollSkuId("Coca-Cola 330ml"))
        assertEquals("SKU_PEPSI_500_ML", RelayConfig.buildEnrollSkuId("  Pepsi! 500 ml "))
        assertEquals("SKU_ITEM", RelayConfig.buildEnrollSkuId(""))
        assertEquals("SKU_ITEM", RelayConfig.buildEnrollSkuId(" --- "))
        val longSku = RelayConfig.buildEnrollSkuId("Very Long Product Name With Many Words 1234567890")
        assertTrue(longSku.startsWith("SKU_"))
        assertFalse(longSku.endsWith("_"))
        assertTrue(longSku.length <= 36)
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

        val twoPhoneHotspot = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = "phone://back",
            cam2Url = "http://192.168.43.10:8085/video"
        )
        assertTrue(twoPhoneHotspot.ok)

        val onePhoneUsbPlusBack = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = RelayConfig.DEFAULT_RTMP_URL,
            cam2Url = "phone://back"
        )
        assertTrue(onePhoneUsbPlusBack.ok)

        val mjpegAndRtsp = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = "mjpeg://192.168.1.20:8085/video",
            cam2Url = "rtsp://192.168.1.30:554/ch1"
        )
        assertTrue(mjpegAndRtsp.ok)

        val frontCamOnly = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = "phone://front",
            cam2Url = null
        )
        assertTrue(frontCamOnly.ok)

        val badCam1Phone = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = "phone://sideways"
        )
        assertFalse(badCam1Phone.ok)

        val badCam2Phone = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = "phone://back",
            cam2Url = "phone://sideways"
        )
        assertFalse(badCam2Phone.ok)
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

    @Test
    fun parseEspEndpoint_validatesWifiAndBluetoothSchemes() {
        assertEquals(EspTransportMode.NONE, RelayConfig.parseEspEndpoint("")?.mode)
        assertEquals(EspTransportMode.NONE, RelayConfig.parseEspEndpoint(null)?.mode)

        val udp = RelayConfig.parseEspEndpoint("udp://8888")!!
        assertEquals(EspTransportMode.UDP, udp.mode)
        assertEquals(8888, udp.port)
        assertEquals("0.0.0.0", udp.host)

        val tcpBare = RelayConfig.parseEspEndpoint("192.168.4.1:81")!!
        assertEquals(EspTransportMode.TCP, tcpBare.mode)
        assertEquals("192.168.4.1", tcpBare.host)
        assertEquals(81, tcpBare.port)

        val http = RelayConfig.parseEspEndpoint("http://192.168.4.1/telemetry")!!
        assertEquals(EspTransportMode.HTTP, http.mode)
        assertEquals("http://192.168.4.1/telemetry", http.normalizedUrl)

        val ws = RelayConfig.parseEspEndpoint("ws://192.168.4.1:81/ws")!!
        assertEquals(EspTransportMode.WEBSOCKET, ws.mode)

        val bt = RelayConfig.parseEspEndpoint("bt://aa:bb:cc:dd:ee:ff")!!
        assertEquals(EspTransportMode.BLUETOOTH_CLASSIC, bt.mode)
        assertEquals("AA:BB:CC:DD:EE:FF", bt.btAddress)

        val btBare = RelayConfig.parseEspEndpoint("11:22:33:44:55:66")!!
        assertEquals(EspTransportMode.BLUETOOTH_CLASSIC, btBare.mode)
        assertEquals("11:22:33:44:55:66", btBare.btAddress)

        val ble = RelayConfig.parseEspEndpoint("ble://aa:bb:cc:dd:ee:ff")!!
        assertEquals(EspTransportMode.BLUETOOTH_BLE, ble.mode)
        assertEquals("AA:BB:CC:DD:EE:FF", ble.btAddress)

        assertNull(RelayConfig.parseEspEndpoint("udp://99999"))
        assertNull(RelayConfig.parseEspEndpoint("bt://not-a-mac"))
        assertNull(RelayConfig.parseEspEndpoint("ftp://192.168.1.1:80"))

        val invalidStart = RelayConfig.validateStart(
            bundleLoaded = true,
            colabUrl = "https://demo.trycloudflare.com/?token=abc",
            rtmpUrl = RelayConfig.DEFAULT_RTMP_URL,
            espEndpoint = "bt://invalid"
        )
        assertFalse(invalidStart.ok)
    }

    @Test
    fun espCommands_andBleChunkFraming_workCleanly() {
        assertEquals("w 250.5", RelayConfig.normalizeCommandInput("w 250.5"))
        assertEquals("raw 84210", RelayConfig.normalizeCommandInput("raw 84210"))
        assertEquals("G:199.5", RelayConfig.normalizeCommandInput("g:199.5"))
        assertEquals("RAW:1234", RelayConfig.normalizeCommandInput("RAW:1234"))
        assertEquals("{\"grams\":100.0}", RelayConfig.normalizeCommandInput("{\"grams\":100.0}"))
        assertTrue(RelayConfig.formatCommandSummary("w 250.5").contains("250.5"))

        val buf = StringBuilder("G:10.0\nG:20.0\n{\"grams\": 30.0}\n")
        val msgs = EspTransportManager.extractCompleteMessages(buf)
        assertEquals(listOf("G:10.0", "G:20.0", "{\"grams\": 30.0}"), msgs)
        assertEquals("", buf.toString())

        val partialJsonNoNewline = StringBuilder("{\"grams\": 30.0}")
        assertTrue(EspTransportManager.extractCompleteMessages(partialJsonNoNewline).isEmpty())
        assertEquals("{\"grams\": 30.0}", partialJsonNoNewline.toString())

        val partial = StringBuilder("{\"grams\": 45")
        assertTrue(EspTransportManager.extractCompleteMessages(partial).isEmpty())
        assertEquals("{\"grams\": 45", partial.toString())
    }

    @Test
    fun bleExtractCompleteMessages_reconstructsMultiChunkMtuPacketsOnlyOnNewline() {
        // Simulate MTU=23 (20-byte BLE notifications) splitting multiple JSON packets
        val stream20 = "{\"raw\":2431224,\"est_g\":125.4,\"hx711_ok\":true}\n" +
            "{\"raw\":2431300,\"est_g\":134.6,\"hx711_ok\":true}\r\n"
        val buf20 = StringBuilder()
        val emitted20 = mutableListOf<String>()
        var idx = 0
        while (idx < stream20.length) {
            val end = minOf(idx + 20, stream20.length)
            buf20.append(stream20.substring(idx, end))
            emitted20.addAll(EspTransportManager.extractCompleteMessages(buf20))
            idx = end
        }
        assertEquals(
            listOf(
                "{\"raw\":2431224,\"est_g\":125.4,\"hx711_ok\":true}",
                "{\"raw\":2431300,\"est_g\":134.6,\"hx711_ok\":true}"
            ),
            emitted20
        )
        assertEquals("", buf20.toString())

        // Simulate MTU=128 notifications with nested braces and partial second packet
        val buf128 = StringBuilder()
        buf128.append("{\"hx711_ok\":false}\n{\"meta\":{\"ch\":1},\"raw\":2431224")
        assertEquals(listOf("{\"hx711_ok\":false}"), EspTransportManager.extractCompleteMessages(buf128))
        assertEquals("{\"meta\":{\"ch\":1},\"raw\":2431224", buf128.toString())

        // Even when closing brace arrives without \n, stay buffered until \n
        buf128.append(",\"est_g\":125.4}")
        assertTrue(EspTransportManager.extractCompleteMessages(buf128).isEmpty())

        buf128.append("\n")
        assertEquals(
            listOf("{\"meta\":{\"ch\":1},\"raw\":2431224,\"est_g\":125.4}"),
            EspTransportManager.extractCompleteMessages(buf128)
        )
        assertEquals("", buf128.toString())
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
