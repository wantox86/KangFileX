package com.wantox86.kangfilex.domain.model

enum class ProtocolType {
    LOCAL,
    SMB,
    FTP,
    FTPES,
    FTPS,
    SFTP;

    val defaultPort: Int
        get() = when (this) {
            LOCAL -> 0
            SMB -> 445
            FTP -> 21
            FTPES -> 21
            FTPS -> 990
            SFTP -> 22
        }

    val isFtpFamily: Boolean
        get() = this == FTP || this == FTPES || this == FTPS

    val uriScheme: String
        get() = when (this) {
            LOCAL -> "file"
            SMB -> "smb"
            FTP -> "ftp"
            FTPES -> "ftp"
            FTPS -> "ftps"
            SFTP -> "sftp"
        }
}
