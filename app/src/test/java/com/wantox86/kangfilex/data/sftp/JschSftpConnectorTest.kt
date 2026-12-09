package com.wantox86.kangfilex.data.sftp

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.wantox86.kangfilex.data.ssh.FakeKnownHostStore
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hanya jalur yang gagal SEBELUM menyentuh jaringan (validasi config & pemuatan key). Key dibangkitkan runtime;
 * tidak ada fixture key di repo.
 */
class JschSftpConnectorTest {

    private val prompts = AtomicInteger()
    private val connector = JschSftpConnector(
        FakeKnownHostStore(),
        { _: HostKeyPrompt -> prompts.incrementAndGet(); HostKeyDecision.TRUST },
        connectTimeoutMillis = 200,
        socketTimeoutMillis = 200
    )

    private fun keyConfig() = sftpConfig().copy(authType = AuthType.PRIVATE_KEY)

    private fun genKey(passphrase: String?): ByteArray {
        val pair = KeyPair.genKeyPair(JSch(), KeyPair.RSA, 2048)
        val out = ByteArrayOutputStream()
        if (passphrase == null) pair.writePrivateKey(out) else pair.writePrivateKey(out, passphrase.toByteArray())
        pair.dispose()
        return out.toByteArray()
    }

    private fun failure(config: com.wantox86.kangfilex.domain.model.ServerConfig, secret: String?): VfsConnectionException =
        assertThrows(VfsConnectionException::class.java) { connector.open(config, secret) }

    @Test
    fun blankHostAndUsernameAreRejectedBeforeNetwork() {
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, failure(sftpConfig().copy(host = " "), "pw").kind)
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, failure(sftpConfig().copy(username = " "), "pw").kind)
    }

    @Test
    fun invalidHostIsConfigInvalidNotRawFallback() {
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, failure(sftpConfig().copy(host = "bad host name"), "pw").kind)
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, failure(sftpConfig().copy(host = "a@b"), "pw").kind)
        assertEquals("tak boleh ada prompt/koneksi", 0, prompts.get())
    }

    @Test
    fun missingPasswordIsRejected() {
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, failure(sftpConfig(), null).kind)
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, failure(sftpConfig(), "").kind)
    }

    @Test
    fun keyAuthWithoutKeySecretIsRejected() {
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, failure(keyConfig(), null).kind)
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, failure(keyConfig(), "bukan-bundel-key").kind)
    }

    @Test
    fun garbageKeyIsRejectedWithClearMessageAndNoLeak() {
        val secret = SftpSecret.encodeKey("-----BEGIN OPENSSH PRIVATE KEY-----\nbukan-key\n-----END OPENSSH PRIVATE KEY-----".toByteArray(), "pp-rahasia")
        val e = failure(keyConfig(), secret)
        assertEquals(ConnectionErrorKind.CONFIG_INVALID, e.kind)
        assertEquals(SftpErrors.PRIVATE_KEY_INVALID_MESSAGE, e.message)
        assertFalse(e.message.orEmpty().contains("pp-rahasia"))
    }

    @Test
    fun encryptedKeyWithoutPassphraseAsksForPassphrase() {
        val e = failure(keyConfig(), SftpSecret.encodeKey(genKey("benar"), null))
        assertEquals(ConnectionErrorKind.AUTH_FAILED, e.kind)
        assertEquals(SftpErrors.PASSPHRASE_REQUIRED_MESSAGE, e.message)
    }

    @Test
    fun encryptedKeyWithWrongPassphraseIsReported() {
        val e = failure(keyConfig(), SftpSecret.encodeKey(genKey("benar"), "salah"))
        assertEquals(ConnectionErrorKind.AUTH_FAILED, e.kind)
        assertEquals(SftpErrors.PASSPHRASE_WRONG_MESSAGE, e.message)
    }

    @Test
    fun validKeyReachesNetworkStageWithoutEverTrustingAnything() {
        // Port 1 di localhost ditolak cepat -> UNREACHABLE (bukan galat key), dan tak ada prompt/trust.
        val cfg = keyConfig().copy(host = "127.0.0.1", port = 1)
        val e = failure(cfg, SftpSecret.encodeKey(genKey(null), null))
        assertTrue(e.kind == ConnectionErrorKind.UNREACHABLE || e.kind == ConnectionErrorKind.TIMEOUT)
        assertEquals(0, prompts.get())
    }

    @Test
    fun validEncryptedKeyWithRightPassphraseLoadsAndReachesNetworkStage() {
        val cfg = keyConfig().copy(host = "127.0.0.1", port = 1)
        val e = failure(cfg, SftpSecret.encodeKey(genKey("benar"), "benar"))
        assertTrue(e.kind == ConnectionErrorKind.UNREACHABLE || e.kind == ConnectionErrorKind.TIMEOUT)
    }
}
