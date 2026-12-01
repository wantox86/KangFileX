package com.wantox86.kangfilex.domain.vfs

import com.wantox86.kangfilex.domain.model.ServerConfig

fun interface VfsProviderFactory {
    fun create(config: ServerConfig, secret: String?): VfsProvider
}
