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
import javax.net.SocketFactory
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Mengambil nama share yang bisa dipilih dari sebuah server SMB. [ServerConfig.shareName] diabaikan. */
interface SmbShareLister {
    suspend fun listShares(config: ServerConfig, secret: String?): List<String>
}

/**
 * NetShareEnum lewat named pipe `IPC$\srvsvc` memakai smbj. Kegagalan dilempar sebagai [VfsConnectionException]
 * tanpa memuat kredensial.
 */
class SmbjShareLister(
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val totalTimeoutMillis: Long = TOTAL_TIMEOUT_MILLIS,
    private val newSocket: () -> Socket = ::Socket
) : SmbShareLister {

    override suspend fun listShares(config: ServerConfig, secret: String?): List<String> = withContext(dispatcher) {
        // Batas total: timeout per paket saja tidak menghentikan server yang menjawab tanpa habis.
        withTimeoutOrNull(totalTimeoutMillis) { fetch(config, secret, coroutineContext.job) }
            ?: throw VfsConnectionException(
                ConnectionErrorKind.TIMEOUT,
                VfsConnectionException.defaultMessage(ConnectionErrorKind.TIMEOUT)
            )
    }

    private fun fetch(config: ServerConfig, secret: String?, job: Job): List<String> {
        val host = HostNames.toAscii(config.host)
            ?: throw VfsConnectionException(ConnectionErrorKind.CONFIG_INVALID, "Host server tidak valid")
        val port = if (config.port > 0) config.port else ProtocolType.SMB.defaultPort
        val sockets = TrackingSocketFactory(CONNECT_TIMEOUT_MILLIS, newSocket)
        val client = SMBClient(
            SmbConfig.builder()
                .withSocketFactory(sockets)
                .withTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .withSoTimeout(SO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .withMultiProtocolNegotiate(true)
                .build()
        )
        // I/O smbj memblokir (termasuk negosiasi di dalam connect()): saat dibatalkan, tutup socket-nya
        // supaya panggilan yang menggantung ikut selesai.
        val closeOnCancel = closeWhenCancelled(job) { sockets.closeAll() }
        var stage = SmbConnectStage.CONNECT
        try {
            // Tanpa close per objek: client.close() di finally menutup semuanya, dan kegagalan logoff tidak
            // boleh membatalkan daftar yang sudah didapat.
            val (_, session) = connectThenAuthenticate(
                job = job,
                connect = { client.connect(host, port) },
                authenticate = { connection ->
                    stage = SmbConnectStage.AUTHENTICATE
                    connection to authenticateWithFallback(smbAuthAttempts(config, secret)) {
                        connection.authenticate(it)
                    }
                }
            )
            stage = SmbConnectStage.CONNECT_SHARE
            job.ensureActive()
            val ipc = session.connectShare("IPC$") as PipeShare
            return selectableShareNames(enumerate(openSrvsvc(ipc), job))
        } catch (e: Throwable) {
            job.ensureActive()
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

    private fun enumerate(pipe: NamedPipe, job: Job): List<SmbShareInfo> {
        val read: (ByteArray) -> Int = {
            job.ensureActive()
            pipe.read(it)
        }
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
        const val CONNECT_TIMEOUT_MILLIS = 15_000
        const val SO_TIMEOUT_SECONDS = 20L
        const val TOTAL_TIMEOUT_MILLIS = 45_000L
    }
}

/** [authenticate] (mengirim kredensial) hanya dijalankan bila [job] belum dibatalkan selama [connect]. */
internal fun <C, S> connectThenAuthenticate(job: Job, connect: () -> C, authenticate: (C) -> S): S {
    val connection = connect()
    job.ensureActive()
    return authenticate(connection)
}

/**
 * Socket untuk smbj yang bisa ditutup dari luar kapan pun. smbj 0.13.0 memanggil `createSocket(host, port)` yang
 * sekaligus connect, jadi socket harus dicatat SEBELUM connect; menutupnya lalu membangunkan thread yang
 * tertahan di connect. Connect juga diberi batas waktu (default OS bisa lebih dari 2 menit).
 */
private class TrackingSocketFactory(
    private val connectTimeoutMillis: Int,
    private val newSocket: () -> Socket
) : SocketFactory() {
    private val sockets = CopyOnWriteArrayList<Socket>()

    @Volatile
    private var closed = false

    fun closeAll() {
        closed = true
        sockets.forEach { runCatching { it.close() } }
    }

    private fun track(): Socket {
        val socket = newSocket()
        sockets.add(socket)
        // Dibatalkan tepat sebelum socket tercatat: tutup di sini supaya connect langsung gagal.
        if (closed) socket.close()
        return socket
    }

    private fun connected(remote: InetSocketAddress, local: InetSocketAddress? = null): Socket {
        val socket = track()
        try {
            if (local != null) socket.bind(local)
            socket.connect(remote, connectTimeoutMillis)
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw e
        }
        return socket
    }

    override fun createSocket(): Socket = track()

    override fun createSocket(host: String, port: Int): Socket = connected(InetSocketAddress(host, port))

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        connected(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

    override fun createSocket(host: InetAddress, port: Int): Socket = connected(InetSocketAddress(host, port))

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        connected(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))
}
