package com.wantox86.kangfilex.data

import com.wantox86.kangfilex.data.ftp.FtpVfsProvider
import com.wantox86.kangfilex.data.sftp.FakeSftpConnector
import com.wantox86.kangfilex.data.sftp.SftpVfsProvider
import com.wantox86.kangfilex.data.smb.SmbVfsProvider
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultVfsProviderFactoryTest {

    private val factory = DefaultVfsProviderFactory()

    private fun configFor(id: String, protocol: ProtocolType): ServerConfig = ServerConfig(
        id = id,
        label = "Server $id",
        protocol = protocol,
        host = "192.168.1.10",
        port = protocol.defaultPort,
        shareName = if (protocol == ProtocolType.SMB) "Share" else null
    )

    @Test
    fun createsExpectedProviderPerProtocolWithMatchingProviderId() {
        val smb = factory.create(configFor("id-smb", ProtocolType.SMB), "pw-uji")
        assertTrue(smb is SmbVfsProvider)
        assertEquals("id-smb", smb.providerId)

        val ftp = factory.create(configFor("id-ftp", ProtocolType.FTP), "pw-uji")
        assertTrue(ftp is FtpVfsProvider)
        assertEquals("id-ftp", ftp.providerId)

        val ftpes = factory.create(configFor("id-ftpes", ProtocolType.FTPES), "pw-uji")
        assertTrue(ftpes is FtpVfsProvider)
        assertEquals("id-ftpes", ftpes.providerId)

        val ftps = factory.create(configFor("id-ftps", ProtocolType.FTPS), "pw-uji")
        assertTrue(ftps is FtpVfsProvider)
        assertEquals("id-ftps", ftps.providerId)
    }

    @Test
    fun createsSftpProviderWhenConnectorConfigured() {
        val withSftp = DefaultVfsProviderFactory(sftpConnector = FakeSftpConnector())

        val sftp = withSftp.create(configFor("id-sftp", ProtocolType.SFTP), "pw-uji")

        assertTrue(sftp is SftpVfsProvider)
        assertEquals("id-sftp", sftp.providerId)
    }

    @Test
    fun throwsUnsupportedOperationExceptionForSftpAndLocal() {
        var sftpRejected = false
        try {
            factory.create(configFor("id-sftp", ProtocolType.SFTP), "pw-uji")
        } catch (_: UnsupportedOperationException) {
            sftpRejected = true
        }
        assertTrue(sftpRejected)

        var localRejected = false
        try {
            factory.create(configFor("id-local", ProtocolType.LOCAL), null)
        } catch (_: UnsupportedOperationException) {
            localRejected = true
        }
        assertTrue(localRejected)
    }
}
