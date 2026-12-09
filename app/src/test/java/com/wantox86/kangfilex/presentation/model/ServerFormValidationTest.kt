package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.displayUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerFormValidationTest {

    private fun smbInput(
        label: String = "NAS Rumah",
        host: String = "192.168.1.10",
        portText: String = "445",
        shareName: String = "Media",
        domain: String = "",
        anonymous: Boolean = false,
        username: String = "admin"
    ) = ServerFormInput(
        section = RootNetworkSection.SMB,
        label = label,
        host = host,
        protocol = ProtocolType.SMB,
        portText = portText,
        shareName = shareName,
        domain = domain,
        anonymous = anonymous,
        username = username,
        passiveMode = true,
        rootPath = "/"
    )

    private fun ftpInput(
        label: String = "FTP Kantor",
        host: String = "ftp.example.com",
        protocol: ProtocolType = ProtocolType.FTP,
        portText: String = "21",
        anonymous: Boolean = false,
        username: String = "user1",
        passiveMode: Boolean = true,
        rootPath: String = "/pub"
    ) = ServerFormInput(
        section = RootNetworkSection.FTP,
        label = label,
        host = host,
        protocol = protocol,
        portText = portText,
        shareName = "",
        domain = "",
        anonymous = anonymous,
        username = username,
        passiveMode = passiveMode,
        rootPath = rootPath
    )

    @Test
    fun defaultPortMatchesProtocol() {
        assertEquals(445, ServerFormValidation.defaultPort(ProtocolType.SMB))
        assertEquals(21, ServerFormValidation.defaultPort(ProtocolType.FTP))
        assertEquals(21, ServerFormValidation.defaultPort(ProtocolType.FTPES))
        assertEquals(990, ServerFormValidation.defaultPort(ProtocolType.FTPS))
    }

    @Test
    fun validateRejectsBlankLabelAndHost() {
        val errors = ServerFormValidation.validate(smbInput(label = "   ", host = "\t "))
        assertTrue(errors.hasErrors)
        assertNotNull(errors.label)
        assertNotNull(errors.host)
        assertNull(errors.port)
        assertNull(errors.shareName)
        assertNull(errors.rootPath)
    }

    @Test
    fun validatePortRangeAndNonNumeric() {
        assertNotNull(ServerFormValidation.validate(smbInput(portText = "0")).port)
        assertNotNull(ServerFormValidation.validate(smbInput(portText = "-5")).port)
        assertNotNull(ServerFormValidation.validate(smbInput(portText = "65536")).port)
        assertNotNull(ServerFormValidation.validate(smbInput(portText = "abc")).port)

        assertNull(ServerFormValidation.validate(smbInput(portText = "1")).port)
        assertNull(ServerFormValidation.validate(smbInput(portText = "65535")).port)
        assertNull(ServerFormValidation.validate(smbInput(portText = " 445 ")).port)
        assertNull(ServerFormValidation.validate(smbInput(portText = "")).port)
    }

    @Test
    fun validateSmbRequiresShareName() {
        val blankShare = ServerFormValidation.validate(smbInput(shareName = "   "))
        assertTrue(blankShare.hasErrors)
        assertEquals("Nama share wajib diisi", blankShare.shareName)

        val slashesOnly = ServerFormValidation.validate(smbInput(shareName = "/\\"))
        assertTrue(slashesOnly.hasErrors)
        assertEquals("Nama share wajib diisi", slashesOnly.shareName)

        val validShare = ServerFormValidation.validate(smbInput(shareName = "/Public/"))
        assertFalse(validShare.hasErrors)
    }

    @Test
    fun validateFtpRejectsParentTraversalInRootPath() {
        assertNotNull(ServerFormValidation.validate(ftpInput(rootPath = "..")).rootPath)
        assertNotNull(ServerFormValidation.validate(ftpInput(rootPath = "/../secret")).rootPath)
        assertNotNull(ServerFormValidation.validate(ftpInput(rootPath = "/pub/../etc")).rootPath)
        assertNotNull(ServerFormValidation.validate(ftpInput(rootPath = "/pub/..")).rootPath)
        assertNotNull(ServerFormValidation.validate(ftpInput(rootPath = "\\pub\\..")).rootPath)

        // Valid paths including double-dot inside a normal segment name
        assertFalse(ServerFormValidation.validate(ftpInput(rootPath = "/")).hasErrors)
        assertFalse(ServerFormValidation.validate(ftpInput(rootPath = "")).hasErrors)
        assertFalse(ServerFormValidation.validate(ftpInput(rootPath = "/pub/v1..2/files")).hasErrors)
    }

    @Test
    fun buildConfigSmbTrimsFieldsAndPreservesIdAndCreatedAt() {
        val existing = ServerConfig(
            id = "srv-1",
            label = "Old",
            protocol = ProtocolType.SMB,
            host = "10.0.0.1",
            port = 445,
            shareName = "OldShare",
            createdAt = 123456789L,
            updatedAt = 999999999L
        )
        val config = ServerFormValidation.buildConfig(
            input = smbInput(
                label = "  NAS Utama  ",
                host = "  192.168.1.50  ",
                portText = "",
                shareName = "  /\\ShareData\\/  ",
                domain = "  WORKGROUP  ",
                anonymous = false,
                username = "  budi  "
            ),
            id = existing.id,
            existing = existing
        )

        assertEquals("srv-1", config.id)
        assertEquals("NAS Utama", config.label)
        assertEquals(ProtocolType.SMB, config.protocol)
        assertEquals("192.168.1.50", config.host)
        assertEquals(445, config.port)
        assertEquals("/", config.rootPath)
        assertEquals("ShareData", config.shareName)
        assertEquals("WORKGROUP", config.domain)
        assertFalse(config.anonymous)
        assertEquals("budi", config.username)
        assertEquals(AuthType.PASSWORD, config.authType)
        assertEquals(123456789L, config.createdAt)
        assertEquals(0L, config.updatedAt)
    }

    @Test
    fun buildConfigSmbBlankDomainAndAnonymousClearsCredentials() {
        val config = ServerFormValidation.buildConfig(
            input = smbInput(
                domain = "   ",
                anonymous = true,
                username = "should_be_ignored"
            ),
            id = "srv-anon",
            existing = null
        )

        assertNull(config.domain)
        assertTrue(config.anonymous)
        assertNull(config.username)
        assertEquals(AuthType.ANONYMOUS, config.authType)
        assertEquals(0L, config.createdAt)
        assertEquals(0L, config.updatedAt)
    }

    @Test
    fun buildConfigFtpNormalizesRootPathAndRespectsProtocolAndPassiveMode() {
        val ftps = ServerFormValidation.buildConfig(
            input = ftpInput(
                protocol = ProtocolType.FTPS,
                portText = "",
                passiveMode = false,
                rootPath = "  data//uploads/  ",
                username = "   "
            ),
            id = "ftp-1",
            existing = null
        )

        assertEquals(ProtocolType.FTPS, ftps.protocol)
        assertEquals(990, ftps.port)
        assertEquals("/data/uploads", ftps.rootPath)
        assertFalse(ftps.passiveMode)
        assertNull(ftps.shareName)
        assertNull(ftps.domain)
        assertNull(ftps.username)
        assertEquals(AuthType.PASSWORD, ftps.authType)

        val defaultRoot = ServerFormValidation.buildConfig(
            input = ftpInput(rootPath = "   "),
            id = "ftp-2",
            existing = null
        )
        assertEquals("/", defaultRoot.rootPath)
    }

    @Test
    fun displayUriNeverContainsUsernameOrPassword() {
        val smb = ServerFormValidation.buildConfig(
            input = smbInput(
                host = "192.168.1.20",
                shareName = "Docs",
                username = "secretUser"
            ),
            id = "smb-uri",
            existing = null
        )
        val smbUri = smb.displayUri()
        assertEquals("smb://192.168.1.20/Docs", smbUri)
        assertFalse(smbUri.contains("secretUser"))
        assertFalse(smbUri.contains("@"))

        val ftp = ServerFormValidation.buildConfig(
            input = ftpInput(
                host = "ftp.example.org",
                protocol = ProtocolType.FTPS,
                portText = "990",
                username = "secretUser",
                rootPath = "/pub"
            ),
            id = "ftp-uri",
            existing = null
        )
        val ftpUri = ftp.displayUri()
        assertEquals("ftps://ftp.example.org:990/pub", ftpUri)
        assertFalse(ftpUri.contains("secretUser"))
        assertFalse(ftpUri.contains("@"))
    }

    @Test
    fun validateAcceptsValidUnicodeHostAndRejectsInvalidHost() {
        val unicodeValid = ServerFormValidation.validate(ftpInput(host = "büro.example"))
        assertFalse(unicodeValid.hasErrors)
        assertNull(unicodeValid.host)

        val unicodeJp = ServerFormValidation.validate(smbInput(host = "例え.jp"))
        assertFalse(unicodeJp.hasErrors)
        assertNull(unicodeJp.host)

        // buildConfig tetap menyimpan host Unicode sebagaimana diketik pengguna
        val built = ServerFormValidation.buildConfig(
            input = ftpInput(host = "  büro.example  "),
            id = "ftp-idn",
            existing = null
        )
        assertEquals("büro.example", built.host)

        val invalidHosts = listOf(
            "foo bar.example",
            "http://example.com",
            "user@example.com",
            "a".repeat(64) + ".example",
            "example.com\u0000.evil"
        )
        for (badHost in invalidHosts) {
            val errors = ServerFormValidation.validate(ftpInput(host = badHost))
            assertTrue("Host '$badHost' seharusnya ditolak", errors.hasErrors)
            assertEquals("Host tidak valid", errors.host)
        }
    }

    private fun sftpInput(
        authType: AuthType = AuthType.PASSWORD,
        username: String = "wawan",
        editingAuthType: AuthType? = null,
        passwordEntered: Boolean = true,
        keySelected: Boolean = false,
        passphraseEntered: Boolean = false,
        rootPath: String = "/",
        portText: String = "22"
    ) = ServerFormInput(
        section = RootNetworkSection.SFTP,
        label = "VPS",
        host = "vps.example.com",
        protocol = ProtocolType.SFTP,
        portText = portText,
        shareName = "",
        domain = "",
        anonymous = false,
        username = username,
        passiveMode = true,
        rootPath = rootPath,
        authType = authType,
        editingAuthType = editingAuthType,
        passwordEntered = passwordEntered,
        keySelected = keySelected,
        passphraseEntered = passphraseEntered
    )

    @Test
    fun sftpRequiresUsername() {
        assertNotNull(ServerFormValidation.validate(sftpInput(username = " ")).username)
        assertNull(ServerFormValidation.validate(sftpInput()).username)
    }

    @Test
    fun sftpDefaultPortIs22() {
        assertEquals(22, ServerFormValidation.defaultPort(ProtocolType.SFTP))
    }

    @Test
    fun sftpPasswordRequiredForNewServerButReusableOnEditOfPasswordServer() {
        assertNotNull(ServerFormValidation.validate(sftpInput(passwordEntered = false)).password)
        assertNull(
            ServerFormValidation.validate(
                sftpInput(passwordEntered = false, editingAuthType = AuthType.PASSWORD)
            ).password
        )
        // Edit dari server berkey ke password: secret lama bukan password -> wajib isi.
        assertNotNull(
            ServerFormValidation.validate(
                sftpInput(passwordEntered = false, editingAuthType = AuthType.PRIVATE_KEY)
            ).password
        )
    }

    @Test
    fun sftpKeyRequiredForNewKeyServer() {
        val errors = ServerFormValidation.validate(sftpInput(authType = AuthType.PRIVATE_KEY))
        assertNotNull(errors.privateKey)
        assertTrue(errors.hasErrors)
        assertNull(
            ServerFormValidation.validate(
                sftpInput(authType = AuthType.PRIVATE_KEY, keySelected = true)
            ).privateKey
        )
    }

    @Test
    fun sftpKeyServerEditCanKeepStoredKeyButPassphraseChangeNeedsNewKey() {
        assertNull(
            ServerFormValidation.validate(
                sftpInput(authType = AuthType.PRIVATE_KEY, editingAuthType = AuthType.PRIVATE_KEY)
            ).privateKey
        )
        assertNotNull(
            ServerFormValidation.validate(
                sftpInput(
                    authType = AuthType.PRIVATE_KEY,
                    editingAuthType = AuthType.PRIVATE_KEY,
                    passphraseEntered = true
                )
            ).privateKey
        )
        // Edit dari password ke key tanpa memilih file: wajib pilih.
        assertNotNull(
            ServerFormValidation.validate(
                sftpInput(authType = AuthType.PRIVATE_KEY, editingAuthType = AuthType.PASSWORD)
            ).privateKey
        )
    }

    @Test
    fun sftpRejectsParentTraversalInRootPathAndBadPort() {
        assertNotNull(ServerFormValidation.validate(sftpInput(rootPath = "/a/../b")).rootPath)
        assertNotNull(ServerFormValidation.validate(sftpInput(portText = "70000")).port)
        assertNull(ServerFormValidation.validate(sftpInput(rootPath = "/home/user/Foto Liburan")).rootPath)
    }

    @Test
    fun sftpDoesNotRequireFtpOnlyFieldsAndNonSftpDoesNotRequireUsername() {
        assertFalse(ServerFormValidation.validate(sftpInput()).hasErrors)
        // FTP/SMB tidak terpengaruh aturan username/key SFTP.
        assertFalse(ServerFormValidation.validate(ftpInput(username = "")).hasErrors)
    }

    @Test
    fun buildConfigSftpKeyAuthKeepsAuthTypeAndNeverAnonymous() {
        val cfg = ServerFormValidation.buildConfig(
            sftpInput(authType = AuthType.PRIVATE_KEY, keySelected = true, rootPath = " home/u/ ").copy(anonymous = true),
            id = "id-1",
            existing = null
        )
        assertEquals(ProtocolType.SFTP, cfg.protocol)
        assertEquals(AuthType.PRIVATE_KEY, cfg.authType)
        assertFalse(cfg.anonymous)
        assertEquals("wawan", cfg.username)
        assertEquals("/home/u", cfg.rootPath)
        assertEquals(22, cfg.port)
        assertNull(cfg.shareName)
    }

    @Test
    fun buildConfigSftpPasswordAuth() {
        val cfg = ServerFormValidation.buildConfig(sftpInput(), "id-2", null)
        assertEquals(AuthType.PASSWORD, cfg.authType)
        assertEquals("sftp://vps.example.com:22/", cfg.displayUri())
    }
}
