package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.data.net.HostNames
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig

data class ServerFormInput(
    val section: RootNetworkSection,
    val label: String,
    val host: String,
    val protocol: ProtocolType,
    val portText: String,
    val shareName: String,
    val domain: String,
    val anonymous: Boolean,
    val username: String,
    val passiveMode: Boolean,
    val rootPath: String
)

data class ServerFormErrors(
    val label: String? = null,
    val host: String? = null,
    val port: String? = null,
    val shareName: String? = null,
    val rootPath: String? = null
) {
    val hasErrors: Boolean
        get() = label != null ||
            host != null ||
            port != null ||
            shareName != null ||
            rootPath != null
}

object ServerFormValidation {

    fun defaultPort(protocol: ProtocolType): Int = when (protocol) {
        ProtocolType.SMB -> 445
        ProtocolType.FTP, ProtocolType.FTPES -> 21
        ProtocolType.FTPS -> 990
        else -> protocol.defaultPort
    }

    fun validate(input: ServerFormInput): ServerFormErrors {
        val labelError = if (input.label.trim().isEmpty()) {
            "Label server wajib diisi"
        } else {
            null
        }

        val trimmedHost = input.host.trim()
        val hostError = when {
            trimmedHost.isEmpty() -> "Host / IP wajib diisi"
            HostNames.toAscii(trimmedHost) == null -> "Host tidak valid"
            else -> null
        }

        val trimmedPort = input.portText.trim()
        val portError = if (trimmedPort.isNotEmpty()) {
            val parsed = trimmedPort.toIntOrNull()
            if (parsed == null || parsed !in 1..65535) {
                "Port harus berupa angka 1–65535"
            } else {
                null
            }
        } else {
            null
        }

        val isSmb = input.section == RootNetworkSection.SMB || input.protocol == ProtocolType.SMB
        val shareError = if (isSmb && input.shareName.trim().trim('/', '\\').isEmpty()) {
            "Nama share wajib diisi"
        } else {
            null
        }

        val isFtp = input.section == RootNetworkSection.FTP || input.protocol.isFtpFamily
        val rootPathError = if (isFtp && hasParentTraversalSegment(input.rootPath)) {
            "Root path tidak boleh mengandung segmen '..'"
        } else {
            null
        }

        return ServerFormErrors(
            label = labelError,
            host = hostError,
            port = portError,
            shareName = shareError,
            rootPath = rootPathError
        )
    }

    fun buildConfig(
        input: ServerFormInput,
        id: String,
        existing: ServerConfig?
    ): ServerConfig {
        val effectiveProtocol = when (input.section) {
            RootNetworkSection.SMB -> ProtocolType.SMB
            RootNetworkSection.FTP -> if (input.protocol.isFtpFamily) input.protocol else ProtocolType.FTP
            RootNetworkSection.SFTP -> ProtocolType.SFTP
        }

        val isSmb = effectiveProtocol == ProtocolType.SMB
        val trimmedPort = input.portText.trim()
        val resolvedPort = trimmedPort.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: defaultPort(effectiveProtocol)

        val resolvedShareName = if (isSmb) {
            input.shareName.trim().trim('/', '\\').ifEmpty { null }
        } else {
            null
        }

        val resolvedDomain = if (isSmb) {
            input.domain.trim().ifEmpty { null }
        } else {
            null
        }

        val resolvedRootPath = if (isSmb) {
            "/"
        } else {
            normalizeRootPath(input.rootPath)
        }

        val resolvedPassiveMode = if (isSmb) true else input.passiveMode
        val resolvedUsername = if (input.anonymous) {
            null
        } else {
            input.username.trim().ifEmpty { null }
        }
        val resolvedAuthType = if (input.anonymous) {
            AuthType.ANONYMOUS
        } else {
            AuthType.PASSWORD
        }

        return ServerConfig(
            id = id,
            label = input.label.trim(),
            protocol = effectiveProtocol,
            host = input.host.trim(),
            port = resolvedPort,
            rootPath = resolvedRootPath,
            username = resolvedUsername,
            authType = resolvedAuthType,
            shareName = resolvedShareName,
            passiveMode = resolvedPassiveMode,
            domain = resolvedDomain,
            anonymous = input.anonymous,
            createdAt = existing?.createdAt ?: 0L,
            updatedAt = 0L
        )
    }

    private fun hasParentTraversalSegment(rawPath: String): Boolean {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return false
        return trimmed.split('/', '\\').any { it == ".." }
    }

    private fun normalizeRootPath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        val withLeading = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        val collapsed = withLeading.replace(Regex("/+"), "/")
        return if (collapsed.length > 1) collapsed.trimEnd('/') else "/"
    }
}
