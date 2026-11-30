package com.gocart.relay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

enum class RelayStatus(val label: String) {
    IDLE("IDLE"),
    CONNECTING("CONNECTING"),
    LIVE("LIVE"),
    RECONNECTING("RECONNECTING"),
    ERROR("ERROR"),
    STOPPED("STOPPED")
}

data class RelayUiState(
    val isRunning: Boolean = false,
    val isWsConnected: Boolean = false,
    val status: RelayStatus = RelayStatus.IDLE,
    val bundleLoaded: Boolean = false,
    val bundleDir: String = "",
    val fps: Double = 0.0,
    val inferMs: Double = 0.0,
    val droppedFrames: Int = 0,
    val cartItems: Int = 0,
    val cartTotalCents: Int = 0,
    val espConnected: Boolean = false,
    val espStatusText: String = "ESP: OFF",
    val lastEventMessage: String = "",
    val logs: List<String> = emptyList(),
    val enrollInProgress: Boolean = false,
    val enrollStatusText: String = "",
    val scaleFeedbackText: String = "",
    val modalities: Map<String, Boolean> = emptyMap(),
    val modesBadgeText: String = "ALL ON"
) {
    fun formatStatusLine(): String {
        val dollars = formatCents(cartTotalCents)
        return String.format(
            Locale.US,
            "%s | %.1f fps | %.0f ms | Cart: %d (%s)",
            status.label,
            fps,
            inferMs,
            cartItems,
            dollars
        )
    }

    fun formatNotificationText(): String {
        val dollars = formatCents(cartTotalCents)
        return String.format(
            Locale.US,
            "%s | %.1f fps | Cart: %d (%s)",
            status.label,
            fps,
            cartItems,
            dollars
        )
    }

    companion object {
        fun formatCents(cents: Int): String {
            val negative = cents < 0
            val absCents = kotlin.math.abs(cents)
            val whole = absCents / 100
            val frac = absCents % 100
            val sign = if (negative) "-" else ""
            return String.format(Locale.US, "%s$%d.%02d", sign, whole, frac)
        }
    }
}

object RelayStateRepository {
    private const val MAX_LOG_LINES = 120

    private val _uiState = MutableStateFlow(RelayUiState())
    val uiState: StateFlow<RelayUiState> = _uiState.asStateFlow()

    fun update(transform: (RelayUiState) -> RelayUiState) {
        _uiState.update(transform)
    }

    fun appendLog(line: String) {
        val trimmed = line.trimEnd()
        if (trimmed.isEmpty()) return
        _uiState.update { cur ->
            val next = if (cur.logs.size >= MAX_LOG_LINES) {
                cur.logs.drop(cur.logs.size - MAX_LOG_LINES + 1) + trimmed
            } else {
                cur.logs + trimmed
            }
            cur.copy(logs = next)
        }
    }

    fun clearLogs() {
        _uiState.update { it.copy(logs = emptyList()) }
    }
}
