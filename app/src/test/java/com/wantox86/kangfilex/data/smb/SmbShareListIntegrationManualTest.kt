package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Butuh server SMB SEMENTARA (jangan server produksi). Env: KF_SMB_IT_HOST, KF_SMB_IT_PORT, KF_SMB_IT_USER,
 * KF_SMB_IT_PASSWORD, KF_SMB_IT_SHARES (nama yang diharapkan, dipisah koma).
 */
class SmbShareListIntegrationManualTest {

    private fun env(name: String) = System.getenv(name).orEmpty()

    private fun config(anonymous: Boolean) = ServerConfig(
        id = "it",
        label = "it",
        protocol = ProtocolType.SMB,
        host = env("KF_SMB_IT_HOST"),
        port = env("KF_SMB_IT_PORT").toInt(),
        anonymous = anonymous,
        username = if (anonymous) null else env("KF_SMB_IT_USER")
    )

    private val expected get() = env("KF_SMB_IT_SHARES").split(',')

    @Test
    fun listsWithPassword() = runBlocking {
        assertEquals(expected, SmbjShareLister().listShares(config(false), env("KF_SMB_IT_PASSWORD")))
    }

    @Test
    fun listsAsGuest() = runBlocking {
        assertEquals(expected, SmbjShareLister().listShares(config(true), null))
    }

    @Test
    fun wrongPasswordIsAuthFailure() = runBlocking {
        val result = runCatching { SmbjShareLister().listShares(config(false), "salah-sekali") }
        assertEquals(ConnectionErrorKind.AUTH_FAILED, (result.exceptionOrNull() as VfsConnectionException).kind)
    }
}
