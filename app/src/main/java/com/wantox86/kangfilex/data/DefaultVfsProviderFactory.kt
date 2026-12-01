package com.wantox86.kangfilex.data

import com.wantox86.kangfilex.data.ftp.CommonsNetFtpConnector
import com.wantox86.kangfilex.data.ftp.FtpConnector
import com.wantox86.kangfilex.data.ftp.FtpVfsProvider
import com.wantox86.kangfilex.data.smb.SmbSessionConnector
import com.wantox86.kangfilex.data.smb.SmbVfsProvider
import com.wantox86.kangfilex.data.smb.SmbjSessionConnector
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.domain.vfs.VfsProviderFactory

class DefaultVfsProviderFactory(
    private val smbConnector: SmbSessionConnector = SmbjSessionConnector(),
    private val ftpConnector: FtpConnector = CommonsNetFtpConnector()
) : VfsProviderFactory {

    override fun create(config: ServerConfig, secret: String?): VfsProvider = when (config.protocol) {
        ProtocolType.SMB -> SmbVfsProvider(
            config = config,
            secret = secret,
            connector = smbConnector
        )

        ProtocolType.FTP,
        ProtocolType.FTPES,
        ProtocolType.FTPS -> FtpVfsProvider(
            config = config,
            secret = secret,
            connector = ftpConnector
        )

        ProtocolType.LOCAL,
        ProtocolType.SFTP -> throw UnsupportedOperationException(
            "Protokol ${config.protocol} belum didukung"
        )
    }
}
