package com.wantox86.kangfilex.domain.model

import com.wantox86.kangfilex.presentation.model.RootNetworkSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerModelsTest {

    @Test
    fun protocolTypePropertiesMatchSpecification() {
        assertEquals(0, ProtocolType.LOCAL.defaultPort)
        assertEquals(445, ProtocolType.SMB.defaultPort)
        assertEquals(21, ProtocolType.FTP.defaultPort)
        assertEquals(21, ProtocolType.FTPES.defaultPort)
        assertEquals(990, ProtocolType.FTPS.defaultPort)
        assertEquals(22, ProtocolType.SFTP.defaultPort)

        assertFalse(ProtocolType.LOCAL.isFtpFamily)
        assertFalse(ProtocolType.SMB.isFtpFamily)
        assertTrue(ProtocolType.FTP.isFtpFamily)
        assertTrue(ProtocolType.FTPES.isFtpFamily)
        assertTrue(ProtocolType.FTPS.isFtpFamily)
        assertFalse(ProtocolType.SFTP.isFtpFamily)

        assertEquals("file", ProtocolType.LOCAL.uriScheme)
        assertEquals("smb", ProtocolType.SMB.uriScheme)
        assertEquals("ftp", ProtocolType.FTP.uriScheme)
        assertEquals("ftp", ProtocolType.FTPES.uriScheme)
        assertEquals("ftps", ProtocolType.FTPS.uriScheme)
        assertEquals("sftp", ProtocolType.SFTP.uriScheme)
    }

    @Test
    fun displayUriForSmbHandlesDefaultPortCustomPortShareAndSubfolder() {
        val smbDefault = ServerConfig(
            id = "smb-1",
            label = "NAS",
            protocol = ProtocolType.SMB,
            host = "192.168.1.5",
            port = 445,
            username = "admin",
            shareName = "Share"
        )
        assertEquals("smb://192.168.1.5/Share", smbDefault.displayUri())
        assertEquals("smb://192.168.1.5/Share", smbDefault.displayUri(""))
        assertEquals("smb://192.168.1.5/Share/docs", smbDefault.displayUri("/docs"))
        assertEquals("smb://192.168.1.5/Share/docs/2026", smbDefault.displayUri("docs/2026/"))
        assertFalse(smbDefault.displayUri().contains("admin"))

        val smbCustomPort = smbDefault.copy(port = 4455)
        assertEquals("smb://192.168.1.5:4455/Share", smbCustomPort.displayUri())
        assertEquals("smb://192.168.1.5:4455/Share/docs", smbCustomPort.displayUri("/docs"))

        val smbNoShare = smbDefault.copy(shareName = null)
        assertEquals("smb://192.168.1.5", smbNoShare.displayUri("/"))
        assertEquals("smb://192.168.1.5/docs", smbNoShare.displayUri("/docs"))

        val smbBlankShare = smbDefault.copy(shareName = "   ")
        assertEquals("smb://192.168.1.5", smbBlankShare.displayUri())
    }

    @Test
    fun displayUriForFtpFamilyAndSftpAlwaysIncludesPortAndNeverCredentials() {
        val ftp = ServerConfig(
            id = "ftp-1",
            label = "FTP",
            protocol = ProtocolType.FTP,
            host = "ftp.example.com",
            port = 21,
            username = "user1"
        )
        assertEquals("ftp://ftp.example.com:21/", ftp.displayUri())
        assertEquals("ftp://ftp.example.com:21/pub", ftp.displayUri("/pub"))
        assertEquals("ftp://ftp.example.com:21/pub", ftp.displayUri("pub"))
        assertFalse(ftp.displayUri().contains("user1"))

        val ftpes = ftp.copy(protocol = ProtocolType.FTPES)
        assertEquals("ftp://ftp.example.com:21/pub", ftpes.displayUri("/pub"))

        val ftps = ftp.copy(protocol = ProtocolType.FTPS, port = 990)
        assertEquals("ftps://ftp.example.com:990/", ftps.displayUri("/"))
        assertEquals("ftps://ftp.example.com:990/backup", ftps.displayUri("/backup"))

        val sftp = ftp.copy(protocol = ProtocolType.SFTP, port = 22)
        assertEquals("sftp://ftp.example.com:22/", sftp.displayUri(""))
        assertEquals("sftp://ftp.example.com:22/home/data", sftp.displayUri("/home/data"))
    }

    @Test
    fun rootNetworkSectionMatchesExpectedProtocols() {
        assertTrue(RootNetworkSection.SMB.matches(ProtocolType.SMB))
        assertFalse(RootNetworkSection.SMB.matches(ProtocolType.FTP))
        assertFalse(RootNetworkSection.SMB.matches(ProtocolType.SFTP))

        assertTrue(RootNetworkSection.FTP.matches(ProtocolType.FTP))
        assertTrue(RootNetworkSection.FTP.matches(ProtocolType.FTPES))
        assertTrue(RootNetworkSection.FTP.matches(ProtocolType.FTPS))
        assertFalse(RootNetworkSection.FTP.matches(ProtocolType.SMB))
        assertFalse(RootNetworkSection.FTP.matches(ProtocolType.SFTP))

        assertTrue(RootNetworkSection.SFTP.matches(ProtocolType.SFTP))
        assertFalse(RootNetworkSection.SFTP.matches(ProtocolType.FTP))
        assertFalse(RootNetworkSection.SFTP.matches(ProtocolType.SMB))
    }
}
