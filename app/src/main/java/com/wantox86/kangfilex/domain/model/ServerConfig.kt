package com.wantox86.kangfilex.domain.model

data class ServerConfig(
    val id: String,
    val label: String,
    val protocol: ProtocolType,
    val host: String,
    val port: Int,
    val rootPath: String = "/",
    val username: String? = null,
    val authType: AuthType = AuthType.PASSWORD,
    val shareName: String? = null,
    val passiveMode: Boolean = true,
    val domain: String? = null,
    val anonymous: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
)

/** URI tampilan (tanpa credential), mis. smb://192.168.1.5/Share/docs atau ftp://host:21/pub */
fun ServerConfig.displayUri(path: String = rootPath): String {
    val normalizedPath = normalizeDisplayPath(path)
    return when (protocol) {
        ProtocolType.SMB -> {
            val portPart = if (port != ProtocolType.SMB.defaultPort && port > 0) ":$port" else ""
            val cleanShare = shareName?.trim()?.trim('/')
            val sharePart = if (!cleanShare.isNullOrEmpty()) "/$cleanShare" else ""
            val pathPart = if (normalizedPath == "/") "" else normalizedPath
            "${protocol.uriScheme}://$host$portPart$sharePart$pathPart"
        }

        ProtocolType.FTP,
        ProtocolType.FTPES,
        ProtocolType.FTPS,
        ProtocolType.SFTP -> {
            "${protocol.uriScheme}://$host:$port$normalizedPath"
        }

        ProtocolType.LOCAL -> {
            "${protocol.uriScheme}://$normalizedPath"
        }
    }
}

private fun normalizeDisplayPath(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed == "/") return "/"
    val withLeading = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    val collapsed = withLeading.replace(Regex("/+"), "/")
    return if (collapsed.length > 1) collapsed.trimEnd('/') else "/"
}
