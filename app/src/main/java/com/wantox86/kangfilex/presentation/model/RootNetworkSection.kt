package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.domain.model.ProtocolType

enum class RootNetworkSection(
    val title: String,
    val subtitle: String,
    val protocol: ProtocolType,
    val targetPhase: String,
    val protocols: List<ProtocolType>
) {
    SMB(
        title = "LAN (SMB)",
        subtitle = "Windows Share, NAS, Samba (v2/v3)",
        protocol = ProtocolType.SMB,
        targetPhase = "Phase 3",
        protocols = listOf(ProtocolType.SMB)
    ),
    FTP(
        title = "FTP / FTPS",
        subtitle = "FTP, FTPES Explicit & FTPS Implicit",
        protocol = ProtocolType.FTP,
        targetPhase = "Phase 3",
        protocols = listOf(ProtocolType.FTP, ProtocolType.FTPES, ProtocolType.FTPS)
    ),
    SFTP(
        title = "SSH / SFTP",
        subtitle = "Password & Private Key + TOFU",
        protocol = ProtocolType.SFTP,
        targetPhase = "Phase 4",
        protocols = listOf(ProtocolType.SFTP)
    );

    fun matches(p: ProtocolType): Boolean = p in protocols
}
