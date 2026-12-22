package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ServerTestResult

data class ServerFormState(
    val section: RootNetworkSection,
    val editing: ServerConfig? = null
)

/** Status Test Connection form server; disimpan di ViewModel agar bertahan saat activity di-recreate. */
data class ServerTestState(
    val running: Boolean = false,
    val result: ServerTestResult? = null
)
