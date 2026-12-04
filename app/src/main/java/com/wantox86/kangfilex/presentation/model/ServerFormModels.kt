package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.domain.model.ServerConfig

data class ServerFormState(
    val section: RootNetworkSection,
    val editing: ServerConfig? = null
)
