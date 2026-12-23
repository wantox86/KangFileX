package com.wantox86.kangfilex.data.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.share.NamedPipe
import com.hierynomus.smbj.share.PipeShare
import com.wantox86.kangfilex.data.net.HostNames
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/** Mengambil nama share yang bisa dipilih dari sebuah server SMB. [ServerConfig.shareName] diabaikan. */
interface SmbShareLister {
    suspend fun listShares(config: ServerConfig, secret: String?): List<String>
}

/**
 * NetShareEnum lewat named pipe `IPC$\srvsvc` memakai smbj. Kegagalan dilempar sebagai [VfsConnectionException]
 * tanpa memuat kredensial.
 */
class SmbjShareLister(private val dispatcher: CoroutineDispatcher = Dispatchers.IO) : SmbShareLister {

    override suspend fun listShares(config: ServerConfig, secret: String?): List<String> = withContext(dispatcher) {
        val host = HostNames.toAscii(config.host)
            ?: throw VfsConnectionException(ConnectionErrorKind.CONFIG_INVALID, "Host server tidak valid")
        val port = if (config.port > 0) config.port else ProtocolType.SMB.defaultPort
        val client = SMBClient(
            SmbConfig.builder()
                .withTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .withSoTimeout(SO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .withMultiProtocolNegotiate(true)
                .build()
        )
        // I/O smbj memblokir: saat dibatalkan, tutup client supaya panggilan yang menggantung ikut putus.
        val closeOnCancel = closeWhenCancelled(coroutineContext.job) { client.close() }
        var stage = SmbConnectStage.CONNECT
        try {
            // Tanpa close per objek: client.close() di finally menutup semuanya, dan kegagalan logoff tidak
            // boleh membatalkan daftar yang sudah didapat.
            val connection = client.connect(host, port)
            stage = SmbConnectStage.AUTHENTICATE
            val session = authenticateWithFallback(smbAuthAttempts(config, secret)) { connection.authenticate(it) }
            stage = SmbConnectStage.CONNECT_SHARE
            val ipc = session.connectShare("IPC$") as PipeShare
            selectableShareNames(enumerate(openSrvsvc(ipc)))
        } catch (e: Throwable) {
            ensureActive()
            if (e is VfsConnectionException) throw e
            throw mapSmbConnectFailure(e, stage, anonymousMode = config.anonymous)
        } finally {
            closeOnCancel.dispose()
            runCatching { client.close() }
        }
    }

    private fun openSrvsvc(ipc: PipeShare): NamedPipe = ipc.open(
        "srvsvc",
        SMB2ImpersonationLevel.Impersonation,
        EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
        null,
        EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
        SMB2CreateDisposition.FILE_OPEN,
        null
    )

    private fun enumerate(pipe: NamedPipe): List<SmbShareInfo> {
        val read: (ByteArray) -> Int = { pipe.read(it) }
        pipe.write(SrvsvcCodec.bindRequest())
        SrvsvcCodec.checkBindAck(SrvsvcCodec.readPdu(read))
        pipe.write(SrvsvcCodec.shareEnumRequest())
        return SrvsvcCodec.parseShareEnum(SrvsvcCodec.readResponseStub(read))
    }

    @OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
    private fun closeWhenCancelled(job: Job, close: () -> Unit): DisposableHandle =
        job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause != null) {
                // Menutup socket bisa memblokir sebentar; jangan di thread pemanggil cancel().
                Thread { runCatching(close) }.start()
            }
        }

    private companion object {
        const val TIMEOUT_SECONDS = 15L
        const val SO_TIMEOUT_SECONDS = 20L
    }
}
