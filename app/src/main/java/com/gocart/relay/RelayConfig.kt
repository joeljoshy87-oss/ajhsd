package com.gocart.relay

import java.net.URI

data class StartValidationResult(
    val ok: Boolean,
    val errorMessage: String? = null
)

/**
 * Pure-JVM Kotlin configuration, URL, and command helpers testable directly via JUnit4
 * without Robolectric or Android framework dependencies.
 */
object RelayConfig {
    const val DEFAULT_RTMP_URL = "rtmp://127.0.0.1:1935/live"

    private val ALLOWED_COLAB_SCHEMES = setOf("https", "http", "wss", "ws")
    private val ALLOWED_STREAM_SCHEMES = setOf("rtmp", "rtmps", "http", "https", "file")
    private val SCHEME_PREFIX_REGEX = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://.*")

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
     * Validates an RTMP (or HTTP/HTTPS/file) video source URL without Android framework dependencies.
     */
    fun validateRtmpUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme !in ALLOWED_STREAM_SCHEMES) return false
        if (scheme == "file") return !uri.path.isNullOrBlank()
        val authority = uri.rawAuthority ?: return false
        val host = uri.host ?: authority.substringBefore(':')
        return host.isNotBlank() && !authority.any { it.isWhitespace() }
    }

    fun isValidStreamUrl(rawUrl: String): Boolean = validateRtmpUrl(rawUrl)

    /**
     * Formats a 1-line command bar entry into a concise human-readable summary string.
     * Returns `""` for blank input.
     */
    fun formatCommandSummary(rawLine: String): String {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return ""
        val lower = trimmed.lowercase()
        return when {
            lower in setOf("q", "quit", "exit") -> "Quit relay"
            lower in setOf("r", "reset") -> "Reset session"
            lower in setOf("f", "flush") -> "Flush evidence"
            lower.startsWith("b ") || lower.startsWith("b\t") -> {
                val code = trimmed.substring(2).trim()
                if (code.isNotEmpty()) "Barcode: $code" else "Invalid command: missing barcode"
            }
            lower.startsWith("barcode ") || lower.startsWith("barcode\t") -> {
                val code = trimmed.substring(8).trim()
                if (code.isNotEmpty()) "Barcode: $code" else "Invalid command: missing barcode"
            }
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
        val lower = trimmed.lowercase()
        if (lower in setOf("q", "quit", "exit", "r", "reset", "f", "flush")) {
            return lower
        }
        if (lower.startsWith("b ") || lower.startsWith("b\t")) {
            val code = trimmed.substring(2).trim()
            return if (code.isNotEmpty()) "b $code" else null
        }
        if (lower.startsWith("barcode ") || lower.startsWith("barcode\t")) {
            val code = trimmed.substring(8).trim()
            return if (code.isNotEmpty()) "b $code" else null
        }
        if (trimmed.length >= 4 && trimmed.all { it in '0'..'9' }) {
            return trimmed
        }
        return null
    }

    fun validateStart(
        bundleLoaded: Boolean,
        colabUrl: String,
        rtmpUrl: String,
        cam2Url: String? = null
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
                errorMessage = "Enter a valid RTMP link (e.g. $DEFAULT_RTMP_URL)."
            )
        }
        val cam2 = cam2Url?.trim().orEmpty()
        if (cam2.isNotEmpty() && !validateRtmpUrl(cam2)) {
            return StartValidationResult(
                ok = false,
                errorMessage = "Optional Cam 2 URL is invalid."
            )
        }
        return StartValidationResult(ok = true)
    }
}
