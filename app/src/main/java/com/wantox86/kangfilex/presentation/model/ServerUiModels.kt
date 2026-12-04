package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.domain.model.ServerConfig

enum class ServerConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED
}

data class ServerUiItem(
    val config: ServerConfig,
    val status: ServerConnectionStatus = ServerConnectionStatus.DISCONNECTED
)
