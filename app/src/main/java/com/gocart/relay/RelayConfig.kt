package com.gocart.relay

import java.net.URI
import java.util.Locale

data class StartValidationResult(
    val ok: Boolean,
    val errorMessage: String? = null
)

enum class EspTransportMode {
    NONE,
    UDP,
    TCP,
    HTTP,
    WEBSOCKET,
    BLUETOOTH_CLASSIC,
    BLUETOOTH_BLE
}

data class EspEndpointSpec(
    val mode: EspTransportMode,
    val normalizedUrl: String,
    val host: String = "",
    val port: Int = 0,
    val btAddress: String = ""
)

/**
 * Pure-JVM Kotlin configuration, URL, and command helpers testable directly via JUnit4
 * without Robolectric or Android framework dependencies.
 */
object RelayConfig {
    const val DEFAULT_RTMP_URL = "rtmp://127.0.0.1:1935/live"
    const val DEFAULT_ESP_UDP_URL = "udp://8888"

    private val ALLOWED_COLAB_SCHEMES = setOf("https", "http", "wss", "ws")
    private val ALLOWED_STREAM_SCHEMES = setOf("rtmp", "rtmps", "http", "https", "file", "rtsp", "mjpeg", "phone")
    private val SCHEME_PREFIX_REGEX = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://.*")
    private val BT_MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
    private val PRICE_INPUT_REGEX = Regex("^(?:\\d+(?:\\.\\d{1,2})?|\\.\\d{1,2})$")
    private val SKU_SANITIZE_REGEX = Regex("[^A-Z0-9]+")
    private val MODALITY_FLAG_KEYS = setOf(
        "use_weight",
        "use_cam1",
        "use_cam2",
        "use_barcode",
        "use_visual",
        "use_ocr",
        "allow_show_and_put",
        "allow_toss_in",
        "enable_clump_guard",
        "enable_tamper_guard",
        "weight",
        "cam1",
        "cam",
        "cam2",
        "dual",
        "ocr",
        "barcode",
        "bc",
        "visual",
        "art",
        "show",
        "way1",
        "toss",
        "way2",
        "clump",
        "stack",
        "tamper"
    )
    private val MODALITY_BOOL_VALUES = setOf("on", "off", "1", "0", "true", "false")

    /**
     * Normalizes `https://host/?token=abc`, `http://host/?token=abc`, `wss://host/ws/cart?token=abc`,
     * `ws://host/ws/cart?token=abc`, or bare `host/?token=abc` to `ws(s)://<host>/ws/cart?...`.
     * Preserves `ws://` ONLY for explicit `http://` or `ws://` schemes.
     *
     * @throws IllegalArgumentException if [rawUrl] is blank, has an unsupported scheme, or lacks a valid host.
     */
    fun normalizeColabWsUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Colab URL must not be empty")
        }

        val match = SCHEME_PREFIX_REGEX.matchEntire(trimmed)
        val rawScheme = match?.groupValues?.getOrNull(1)?.lowercase()
        if (rawScheme != null && rawScheme !in ALLOWED_COLAB_SCHEMES) {
            throw IllegalArgumentException("Unsupported Colab URL scheme: $rawScheme")
        }

        val targetScheme = when (rawScheme) {
            null, "https", "wss" -> "wss"
            "http", "ws" -> "ws"
            else -> throw IllegalArgumentException("Unsupported Colab URL scheme: $rawScheme")
        }

        val parseInput = if (rawScheme == null) {
            "https://$trimmed"
        } else {
            rawScheme + trimmed.substring(rawScheme.length)
        }

        val uri = try {
            URI(parseInput)
        } catch (exc: Exception) {
            throw IllegalArgumentException("Invalid Colab URL: $rawUrl", exc)
        }

        val authority = uri.rawAuthority?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Colab URL is missing host: $rawUrl")
        val host = uri.host?.takeIf { it.isNotBlank() }
            ?: authority.substringBefore(':').takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Colab URL is missing host: $rawUrl")
        if (host.any { it.isWhitespace() } || authority.any { it.isWhitespace() }) {
            throw IllegalArgumentException("Colab URL host contains whitespace: $rawUrl")
        }

        val strippedPath = (uri.rawPath ?: "").trimEnd('/')
        val normPath = when {
            strippedPath.isEmpty() -> "/ws/cart"
            strippedPath.endsWith("/ws/cart") -> strippedPath
            else -> "$strippedPath/ws/cart"
        }

        val query = uri.rawQuery?.takeIf { it.isNotEmpty() }
        return if (query != null) {
            "$targetScheme://$authority$normPath?$query"
        } else {
            "$targetScheme://$authority$normPath"
        }
    }

    /**
     * Null-returning wrapper around [normalizeColabWsUrl] for UI form validation.
     */
    fun normalizeColabUrl(rawUrl: String): String? =
        try {
            normalizeColabWsUrl(rawUrl)
        } catch (_: IllegalArgumentException) {
            null
        }

    fun isValidColabUrl(rawUrl: String): Boolean = normalizeColabUrl(rawUrl) != null

    /**
     * Normalizes stream URLs for consistent validation and source routing:
     * - Converts `mjpeg://...` to `http://...`
     * - Normalizes `phone://back` / `phone://front` case-insensitively
     */
    fun normalizeStreamUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val lower = trimmed.lowercase(Locale.US)
        return when {
            lower.startsWith("mjpeg://") -> "http://" + trimmed.substring(8)
            lower == "phone://back" || lower == "phone://back/" -> "phone://back"
            lower == "phone://front" || lower == "phone://front/" -> "phone://front"
            else -> trimmed
        }
    }

    /**
     * Validates a video source URL (RTMP/RTMPS, RTSP, HTTP/HTTPS/MJPEG, file, or `phone://back`/`phone://front`)
     * without Android framework dependencies.
     */
    fun validateRtmpUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val normalized = normalizeStreamUrl(trimmed)
        if (normalized.isEmpty()) return false
        val uri = try {
            URI(normalized)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme !in ALLOWED_STREAM_SCHEMES) return false
        if (scheme == "file") return !uri.path.isNullOrBlank()
        if (scheme == "phone") {
            val host = uri.host?.lowercase(Locale.US) ?: return false
            val authority = uri.rawAuthority?.lowercase(Locale.US) ?: return false
            return authority == host &&
                (host == "back" || host == "front") &&
                uri.rawPath.isNullOrEmpty() &&
                uri.rawQuery == null &&
                uri.rawFragment == null
        }
        val authority = uri.rawAuthority ?: return false
        val host = uri.host ?: authority.substringBefore(':')
        return host.isNotBlank() && !authority.any { it.isWhitespace() }
    }

    fun isValidStreamUrl(rawUrl: String): Boolean = validateRtmpUrl(rawUrl)

    fun isPhoneCameraUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val normalized = normalizeStreamUrl(trimmed)
        return normalized == "phone://back" || normalized == "phone://front"
    }

    fun isPhoneFrontUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return normalizeStreamUrl(trimmed) == "phone://front"
    }

    fun usesLocalCameraSource(cam1Url: String?, cam2Url: String? = null): Boolean =
        isPhoneCameraUrl(cam1Url) || isPhoneCameraUrl(cam2Url)

    /**
     * Validates a UDP LAN discovery beacon payload (`GOCART_CAM2 http://<ip>:8085/video`)
     * and returns the trimmed HTTP(S) URL, or `null` if malformed.
     */
    fun parseCam2BeaconPayload(raw: String): String? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("GOCART_CAM2")) return null
        val rest = trimmed.removePrefix("GOCART_CAM2")
        if (rest.isEmpty() || !rest[0].isWhitespace()) return null
        val url = rest.trim()
        if (url.isEmpty() || url.any { it.isWhitespace() }) return null
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http") return null
        val authority = uri.rawAuthority?.takeIf { it.isNotBlank() } ?: return null
        if (authority.any { it.isWhitespace() }) return null
        val host = uri.host?.takeIf { it.isNotBlank() }
            ?: authority.substringBefore(':').takeIf { it.isNotBlank() }
            ?: return null
        if (host.any { it.isWhitespace() }) return null
        val port = uri.port
        if (port != -1 && port !in 1..65535) return null
        return "http://" + url.substring("http://".length)
    }

    /**
     * Parses and validates an optional ESP32 telemetry endpoint:
     * - Blank / null -> `EspTransportMode.NONE`
     * - `udp://8888` or `udp://0.0.0.0:8888`
     * - `tcp://192.168.4.1:81` or bare `192.168.4.1:81`
     * - `http://192.168.4.1/telemetry` / `https://...`
     * - `ws://192.168.4.1:81` / `wss://...`
     * - `bt://AA:BB:CC:DD:EE:FF` or bare MAC `AA:BB:CC:DD:EE:FF`
     * - `ble://AA:BB:CC:DD:EE:FF`
     *
     * Returns `null` if invalid.
     */
    fun parseEspEndpoint(rawEndpoint: String?): EspEndpointSpec? {
        val trimmed = rawEndpoint?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return EspEndpointSpec(mode = EspTransportMode.NONE, normalizedUrl = "")
        }
        if (trimmed.any { it.isWhitespace() }) {
            return null
        }
        if (BT_MAC_REGEX.matches(trimmed)) {
            val mac = trimmed.uppercase()
            return EspEndpointSpec(
                mode = EspTransportMode.BLUETOOTH_CLASSIC,
                normalizedUrl = "bt://$mac",
                btAddress = mac
            )
        }

        val schemeMatch = SCHEME_PREFIX_REGEX.matchEntire(trimmed)
        val rawScheme = schemeMatch?.groupValues?.getOrNull(1)?.lowercase()
        if (rawScheme == "bt" || rawScheme == "ble") {
            val mac = trimmed.substring(rawScheme.length + 3).uppercase()
            if (!BT_MAC_REGEX.matches(mac)) return null
            val mode = if (rawScheme == "ble") {
                EspTransportMode.BLUETOOTH_BLE
            } else {
                EspTransportMode.BLUETOOTH_CLASSIC
            }
            return EspEndpointSpec(
                mode = mode,
                normalizedUrl = "$rawScheme://$mac",
                btAddress = mac
            )
        }

        val parseInput = if (rawScheme == null) "tcp://$trimmed" else trimmed
        val uri = try {
            URI(parseInput)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        val authority = uri.rawAuthority?.takeIf { it.isNotBlank() } ?: return null

        return when (scheme) {
            "udp" -> {
                val port = when {
                    authority.all { it in '0'..'9' } -> authority.toIntOrNull()
                    uri.port in 1..65535 -> uri.port
                    else -> null
                } ?: return null
                if (port !in 1..65535) return null
                val host = if (authority.all { it in '0'..'9' }) {
                    "0.0.0.0"
                } else {
                    uri.host?.takeIf { it.isNotBlank() } ?: "0.0.0.0"
                }
                EspEndpointSpec(
                    mode = EspTransportMode.UDP,
                    normalizedUrl = "udp://$host:$port",
                    host = host,
                    port = port
                )
            }
            "tcp" -> {
                val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
                val port = uri.port
                if (port !in 1..65535) return null
                EspEndpointSpec(
                    mode = EspTransportMode.TCP,
                    normalizedUrl = "tcp://$host:$port",
                    host = host,
                    port = port
                )
            }
            "http", "https" -> {
                val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
                val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
                val path = uri.rawPath.orEmpty().ifEmpty { "/" }
                val query = uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
                val portSuffix = if (uri.port > 0) ":${uri.port}" else ""
                EspEndpointSpec(
                    mode = EspTransportMode.HTTP,
                    normalizedUrl = "$scheme://$host$portSuffix$path$query",
                    host = host,
                    port = port
                )
            }
            "ws", "wss" -> {
                val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
                val port = if (uri.port > 0) uri.port else if (scheme == "wss") 443 else 80
                EspEndpointSpec(
                    mode = EspTransportMode.WEBSOCKET,
                    normalizedUrl = trimmed,
                    host = host,
                    port = port
                )
            }
            else -> null
        }
    }

    fun isValidEspEndpoint(rawEndpoint: String?): Boolean = parseEspEndpoint(rawEndpoint) != null

    private fun normalizeToggleArgs(rawArg: String): String? {
        val parts = rawArg.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.size > 2) return null
        val flag = parts[0].lowercase(Locale.US)
        if (flag == "all") {
            if (parts.size == 1) return "all"
            val value = parts[1].lowercase(Locale.US)
            return if (value in setOf("on", "1", "true")) "all $value" else null
        }
        if (flag !in MODALITY_FLAG_KEYS) return null
        if (parts.size == 1) return flag
        val value = parts[1].lowercase(Locale.US)
        return if (value in MODALITY_BOOL_VALUES) "$flag $value" else null
    }

    private fun normalizeSetModesArgs(rawArg: String): String? {
        val trimmed = rawArg.trim()
        if (trimmed.isEmpty()) return null
        val items = trimmed.split(',')
        val normalizedPairs = ArrayList<String>(items.size)
        for (rawItem in items) {
            val item = rawItem.trim()
            val eqIdx = item.indexOf('=')
            if (eqIdx <= 0 || eqIdx == item.lastIndex) return null
            val key = item.substring(0, eqIdx).trim().lowercase(Locale.US)
            val value = item.substring(eqIdx + 1).trim().lowercase(Locale.US)
            if (key !in MODALITY_FLAG_KEYS || value !in MODALITY_BOOL_VALUES) return null
            normalizedPairs.add("$key=$value")
        }
        return normalizedPairs.joinToString(",")
    }

    /**
     * Formats a 1-line command bar entry into a concise human-readable summary string.
     * Returns `""` for blank input.
     */
    fun formatCommandSummary(rawLine: String): String {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return ""
        val lower = trimmed.lowercase(Locale.US)
        return when {
            lower in setOf("q", "quit", "exit") -> "Quit relay"
            lower in setOf("r", "reset") -> "Reset session"
            lower in setOf("f", "flush") -> "Flush evidence"
            lower == "tare" -> "Tare scale"
            lower in setOf("modes", "status") -> "Query modality flags"
            lower == "toggle" -> "Invalid command: missing toggle flag"
            lower.startsWith("toggle ") || lower.startsWith("toggle\t") -> {
                val norm = normalizeToggleArgs(trimmed.substring(7))
                if (norm != null) "Toggle mode: $norm" else "Invalid command: $trimmed"
            }
            lower == "set_modes" -> "Invalid command: missing modality pairs"
            lower.startsWith("set_modes ") || lower.startsWith("set_modes\t") -> {
                val norm = normalizeSetModesArgs(trimmed.substring(10))
                if (norm != null) "Set modes: $norm" else "Invalid command: $trimmed"
            }
            lower == "cal" -> "Invalid command: missing calibration weight"
            lower.startsWith("cal ") || lower.startsWith("cal\t") -> {
                val v = trimmed.substring(4).trim()
                val grams = v.toDoubleOrNull()
                if (grams != null && grams.isFinite() && grams > 0.0) {
                    "Calibrate scale: $v g"
                } else {
                    "Invalid command: invalid calibration weight"
                }
            }
            lower.startsWith("b ") || lower.startsWith("b\t") -> {
                val code = trimmed.substring(2).trim()
                if (code.isNotEmpty()) "Barcode: $code" else "Invalid command: missing barcode"
            }
            lower.startsWith("barcode ") || lower.startsWith("barcode\t") -> {
                val code = trimmed.substring(8).trim()
                if (code.isNotEmpty()) "Barcode: $code" else "Invalid command: missing barcode"
            }
            lower.startsWith("w ") || lower.startsWith("w\t") ||
                lower.startsWith("g ") || lower.startsWith("g\t") -> {
                val v = trimmed.substring(2).trim()
                if (v.isNotEmpty()) "ESP Weight: $v" else "Invalid command: missing weight"
            }
            lower.startsWith("raw ") || lower.startsWith("raw\t") -> {
                val v = trimmed.substring(4).trim()
                if (v.isNotEmpty()) "ESP Raw: $v" else "Invalid command: missing raw value"
            }
            lower.startsWith("g:") || lower.startsWith("raw:") -> "ESP Telemetry: $trimmed"
            trimmed.startsWith("{") && trimmed.endsWith("}") -> "ESP JSON: $trimmed"
            trimmed.length >= 4 && trimmed.all { it in '0'..'9' } -> "Barcode: $trimmed"
            else -> "Invalid command: $trimmed"
        }
    }

    /**
     * Normalizes a 1-line command for dispatch to `bridge_runner.send_command`, or `null` if invalid/blank.
     */
    fun normalizeCommandInput(rawLine: String): String? {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.US)
        if (lower in setOf("q", "quit", "exit", "r", "reset", "f", "flush", "tare", "modes", "status")) {
            return lower
        }
        if (lower.startsWith("toggle ") || lower.startsWith("toggle\t")) {
            val norm = normalizeToggleArgs(trimmed.substring(7))
            return norm?.let { "toggle $it" }
        }
        if (lower.startsWith("set_modes ") || lower.startsWith("set_modes\t")) {
            val norm = normalizeSetModesArgs(trimmed.substring(10))
            return norm?.let { "set_modes $it" }
        }
        if (lower.startsWith("cal ") || lower.startsWith("cal\t")) {
            val arg = trimmed.substring(4).trim()
            val grams = arg.toDoubleOrNull()
            return if (grams != null && grams.isFinite() && grams > 0.0) "cal $arg" else null
        }
        if (lower.startsWith("b ") || lower.startsWith("b\t")) {
            val code = trimmed.substring(2).trim()
            return if (code.isNotEmpty()) "b $code" else null
        }
        if (lower.startsWith("barcode ") || lower.startsWith("barcode\t")) {
            val code = trimmed.substring(8).trim()
            return if (code.isNotEmpty()) "b $code" else null
        }
        if (lower.startsWith("w ") || lower.startsWith("w\t") ||
            lower.startsWith("g ") || lower.startsWith("g\t")
        ) {
            val arg = trimmed.substring(2).trim()
            if (arg.isEmpty()) return null
            if (arg.startsWith("{") || arg.contains(":")) return "w $arg"
            return if (arg.toDoubleOrNull()?.isFinite() == true) "w $arg" else null
        }
        if (lower.startsWith("raw ") || lower.startsWith("raw\t")) {
            val arg = trimmed.substring(4).trim()
            return if (arg.toLongOrNull() != null) "raw $arg" else null
        }
        if (lower.startsWith("g:")) {
            val num = trimmed.substring(2).trim()
            return if (num.toDoubleOrNull()?.isFinite() == true) "G:$num" else null
        }
        if (lower.startsWith("raw:")) {
            val num = trimmed.substring(4).trim()
            return if (num.toLongOrNull() != null) "RAW:$num" else null
        }
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            return trimmed
        }
        if (trimmed.length >= 4 && trimmed.all { it in '0'..'9' }) {
            return trimmed
        }
        return null
    }

    /**
     * Parses a dollar price string (e.g. `"3.50"`, `"$3.50"`, `"5"`, `".99"`) into integer cents.
     * Returns `null` if blank, negative, malformed, or having more than 2 decimal places.
     */
    fun parsePriceDollarsToCents(raw: String): Int? {
        val cleaned = raw.trim().removePrefix("$").trim()
        if (!PRICE_INPUT_REGEX.matches(cleaned)) return null
        val bd = cleaned.toBigDecimalOrNull() ?: return null
        return try {
            val cents = bd.movePointRight(2).intValueExact()
            if (cents >= 0) cents else null
        } catch (_: ArithmeticException) {
            null
        }
    }

    /**
     * Builds a deterministic uppercase SKU ID from a product name (e.g. `"SKU_COCA_COLA_330ML"`).
     */
    fun buildEnrollSkuId(name: String): String {
        val slug = SKU_SANITIZE_REGEX
            .replace(name.trim().uppercase(Locale.US), "_")
            .trim('_')
            .take(32)
            .trim('_')
        return if (slug.isEmpty()) "SKU_ITEM" else "SKU_$slug"
    }

    fun validateStart(
        bundleLoaded: Boolean,
        colabUrl: String,
        rtmpUrl: String,
        cam2Url: String? = null,
        espEndpoint: String? = null
    ): StartValidationResult {
        if (!bundleLoaded) {
            return StartValidationResult(
                ok = false,
                errorMessage = "Bundle not loaded. Upload mobile_part.zip first."
            )
        }
        if (!isValidColabUrl(colabUrl)) {
            return StartValidationResult(
                ok = false,
                errorMessage = "Enter a valid Colab link (https://.../?token=... or wss://...)."
            )
        }
        if (!validateRtmpUrl(rtmpUrl)) {
            return StartValidationResult(
                ok = false,
                errorMessage = "Enter a valid Cam 1 source (rtmp://, rtsp://, http://, mjpeg://, phone://back, or phone://front)."
            )
        }
        val cam2 = cam2Url?.trim().orEmpty()
        if (cam2.isNotEmpty() && !validateRtmpUrl(cam2)) {
            return StartValidationResult(
                ok = false,
                errorMessage = "Optional Cam 2 URL is invalid."
            )
        }
        val esp = espEndpoint?.trim().orEmpty()
        if (esp.isNotEmpty() && parseEspEndpoint(esp) == null) {
            return StartValidationResult(
                ok = false,
                errorMessage = "ESP endpoint invalid. Use udp://8888, tcp://ip:port, http://ip/telemetry, ws://ip:port, bt://MAC, or ble://MAC."
            )
        }
        return StartValidationResult(ok = true)
    }
}
