package com.wantox86.kangfilex.data.ftp

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPSClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class CommonsNetFtpMappingTest {

    private fun configFor(protocol: ProtocolType, passiveMode: Boolean = true): ServerConfig =
        ServerConfig(
            id = "srv-map-1",
            label = "Uji FTP",
            protocol = protocol,
            host = "ftp.contoh.local",
            port = protocol.defaultPort,
            passiveMode = passiveMode
        )

    @Test
    fun ftpFileToEntryMapsFileDirSymlinkAndFiltersSpecialNames() {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = 1_700_000_123_000L
        }

        val regularFile = FTPFile().apply {
            name = "laporan.pdf"
            type = FTPFile.FILE_TYPE
            size = 4096L
            timestamp = cal
        }
        val fileEntry = regularFile.toFtpEntry()
        assertNotNull(fileEntry)
        assertEquals("laporan.pdf", fileEntry?.name)
        assertFalse(fileEntry!!.isDirectory)
        assertFalse(fileEntry.isSymlink)
        assertEquals(4096L, fileEntry.size)
        assertEquals(1_700_000_123_000L, fileEntry.lastModified)

        val dirFile = FTPFile().apply {
            name = "arsip"
            type = FTPFile.DIRECTORY_TYPE
            size = 0L
            timestamp = cal
        }
        val dirEntry = dirFile.toFtpEntry()
        assertNotNull(dirEntry)
        assertTrue(dirEntry!!.isDirectory)
        assertFalse(dirEntry.isSymlink)

        val symlinkFile = FTPFile().apply {
            name = "tautan"
            type = FTPFile.SYMBOLIC_LINK_TYPE
            size = 12L
            timestamp = cal
        }
        val symlinkEntry = symlinkFile.toFtpEntry()
        assertNotNull(symlinkEntry)
        assertTrue(symlinkEntry!!.isSymlink)
        assertFalse(symlinkEntry.isDirectory)

        // "." , "..", kosong, dan null -> null
        assertNull(FTPFile().apply { name = "." }.toFtpEntry())
        assertNull(FTPFile().apply { name = ".." }.toFtpEntry())
        assertNull(FTPFile().apply { name = "" }.toFtpEntry())
        assertNull(FTPFile().toFtpEntry())

        // Size negatif -> 0, timestamp null -> 0
        val negativeAndNullTs = FTPFile().apply {
            name = "aneh.bin"
            type = FTPFile.FILE_TYPE
            size = -50L
            timestamp = null
        }
        val normalized = negativeAndNullTs.toFtpEntry()
        assertNotNull(normalized)
        assertEquals(0L, normalized!!.size)
        assertEquals(0L, normalized.lastModified)
    }

    @Test
    fun clientFactoryCreatesCorrectClientTypesEncodingAndDataModes() {
        val plainPassive = FtpClientFactory.create(configFor(ProtocolType.FTP, passiveMode = true))
        // KF-36: FTP polos memakai subclass pelacak soket data (agar bisa di-abort); tetap bukan FTPS.
        assertEquals(TrackingFtpClient::class.java, plainPassive.javaClass)
        assertEquals("UTF-8", plainPassive.controlEncoding)
        assertEquals(FTPClient.PASSIVE_LOCAL_DATA_CONNECTION_MODE, plainPassive.dataConnectionMode)

        val plainActive = FtpClientFactory.create(configFor(ProtocolType.FTP, passiveMode = false))
        assertEquals(TrackingFtpClient::class.java, plainActive.javaClass)
        assertEquals(FTPClient.ACTIVE_LOCAL_DATA_CONNECTION_MODE, plainActive.dataConnectionMode)

        val ftpes = FtpClientFactory.create(configFor(ProtocolType.FTPES, passiveMode = true))
        assertTrue(ftpes is FTPSClient)
        assertEquals("UTF-8", ftpes.controlEncoding)
        assertTrue((ftpes as FTPSClient).isEndpointCheckingEnabled)

        val ftps = FtpClientFactory.create(configFor(ProtocolType.FTPS, passiveMode = true))
        assertTrue(ftps is FTPSClient)
        assertEquals("UTF-8", ftps.controlEncoding)
        assertTrue((ftps as FTPSClient).isEndpointCheckingEnabled)
    }

    @Test
    fun clientFactoryRejectsNonFtpProtocols() {
        var threwForSftp = false
        try {
            FtpClientFactory.create(configFor(ProtocolType.SFTP))
        } catch (_: IllegalArgumentException) {
            threwForSftp = true
        }
        assertTrue(threwForSftp)
    }
}
