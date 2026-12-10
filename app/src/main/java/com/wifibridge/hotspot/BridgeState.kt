package com.wifibridge.hotspot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class BridgeStatus {
    STOPPED,
    STARTING,
    RUNNING,
    ERROR
}

data class BridgeUiState(
    val status: BridgeStatus = BridgeStatus.STOPPED,
    val ssid: String = "",
    val passphrase: String = "",
    val proxyHost: String = "192.168.49.1",
    val proxyPort: Int = 8282,
    val activeConnections: Int = 0,
    val statusMessage: String = "Ready to share your Wi-Fi connection"
)

object BridgeState {
    private val _state = MutableStateFlow(BridgeUiState())
    val state: StateFlow<BridgeUiState> = _state.asStateFlow()

    fun update(transform: (BridgeUiState) -> BridgeUiState) {
        _state.update(transform)
    }

    fun reset(message: String = "Bridge stopped") {
        _state.value = BridgeUiState(
            status = BridgeStatus.STOPPED,
            statusMessage = message
        )
    }
}
