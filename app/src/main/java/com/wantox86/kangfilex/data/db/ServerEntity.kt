package com.wantox86.kangfilex.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig

@Entity(tableName = "servers")
data class ServerEntity(
    @PrimaryKey val id: String,
    val label: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val rootPath: String,
    val username: String?,
    val authType: String,
    val shareName: String?,
    val domain: String?,
    val anonymous: Boolean,
    val passiveMode: Boolean,
    val createdAt: Long,
    val updatedAt: Long
)

fun ServerEntity.toConfig(): ServerConfig? {
    val parsedProtocol = runCatching { ProtocolType.valueOf(protocol) }.getOrNull() ?: return null
    val parsedAuthType = runCatching { AuthType.valueOf(authType) }.getOrDefault(AuthType.PASSWORD)
    return ServerConfig(
        id = id,
        label = label,
        protocol = parsedProtocol,
        host = host,
        port = port,
        rootPath = rootPath,
        username = username,
        authType = parsedAuthType,
        shareName = shareName,
        passiveMode = passiveMode,
        domain = domain,
        anonymous = anonymous,
        createdAt = createdAt,
        updatedAt = updatedAt
    )
}

fun ServerConfig.toEntity(): ServerEntity = ServerEntity(
    id = id,
    label = label,
    protocol = protocol.name,
    host = host,
    port = port,
    rootPath = rootPath,
    username = username,
    authType = authType.name,
    shareName = shareName,
    domain = domain,
    anonymous = anonymous,
    passiveMode = passiveMode,
    createdAt = createdAt,
    updatedAt = updatedAt
)
