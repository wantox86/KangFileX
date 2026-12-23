package com.wantox86.kangfilex.data.ftp

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.wantox86.kangfilex.data.net.HostNames
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.AbortExecutor
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPCmd
import org.apache.commons.net.ftp.FTPConnectionClosedException
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.FileAlreadyExistsException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertPathBuilderException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.text.Normalizer
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Mengambil [X509TrustManager] default dari platform (trust store CA sistem)
 * agar validasi rantai sertifikat server berjalan penuh, bukan hanya masa berlaku.
 */
internal fun platformTrustManager(): X509TrustManager {
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    tmf.init(null as KeyStore?)
    return tmf.trustManagers
        .filterIsInstance<X509TrustManager>()
        .firstOrNull()
        ?: throw GeneralSecurityException("Trust manager platform tidak tersedia")
}

/**
 * `shutdown(2)` pada fd TCP soket: seketika, tidak lewat lapisan TLS, dan membangunkan read/write yang blocking.
 *
 * Perlu karena soket data FTPS adalah [SSLSocket] itu sendiri (tak ada soket mentah terpisah), dan `close()`
 * milik Conscrypt lebih dulu menguras antrean TLS dengan write blocking tanpa batas (linger 0 tidak berpengaruh):
 * bila server berhenti membaca, `close()` menggantung dan penulis tidak pernah lepas.
 */
internal fun shutdownTcp(socket: Socket) {
    ParcelFileDescriptor.fromSocket(socket)?.use { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) }
}

/**
 * Putus satu soket tanpa pernah memblok pemanggil: [shutdown] TCP dulu (sinkron), lalu `close()` di
 * [AbortExecutor] karena close soket TLS bisa blocking.
 */
internal fun forceClose(socket: Socket, shutdown: (Socket) -> Unit = ::shutdownTcp) {
    runCatching { shutdown(socket) }
    // Linger 0: close() membuang data yang belum terkirim, bukan menunggunya.
    runCatching { socket.setSoLinger(true, 0) }
    AbortExecutor.execute { socket.close() }
}

/**
 * Mencatat SEMUA soket yang dibuat client (kontrol dan data, termasuk yang masih connect, menunggu balasan 150,
 * atau handshake TLS) supaya bisa ditutup dari thread lain.
 *
 * Soket kontrol selalu TCP mentah (lapisan TLS dipasang di atasnya, tak lewat factory). Soket data FTPS dibuat
 * factory milik commons-net yang dipasang saat `PROT P` (langsung [SSLSocket]); karena itu factory tersebut juga
 * dibungkus lewat [wrap].
 */
internal class SocketRegistry(private val shutdown: (Socket) -> Unit = ::shutdownTcp) {
    private val sockets = ArrayList<Socket>(2)
    private var closed = false

    @Synchronized
    private fun track(socket: Socket): Socket {
        sockets.removeAll { it.isClosed }
        if (closed) socket.close() else sockets.add(socket)
        return socket
    }

    /** Tutup semua soket; soket yang dibuat sesudahnya langsung tertutup sehingga connect-nya gagal. */
    fun closeAll() {
        val targets = synchronized(this) {
            closed = true
            sockets.toList().also { sockets.clear() }
        }
        targets.forEach { forceClose(it, shutdown) }
    }

    fun wrap(delegate: SocketFactory): SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket = track(delegate.createSocket())

        override fun createSocket(host: String, port: Int): Socket = track(delegate.createSocket(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            track(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket = track(delegate.createSocket(host, port))

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            track(delegate.createSocket(address, port, localAddress, localPort))
    }
}

/** Client yang soketnya bisa diputus paksa; juga mencatat soket kanal data terakhir. */
internal interface AbortableFtpClient {
    val lastDataSocket: Socket?
    val sockets: SocketRegistry
}

/** [FTPClient] polos yang soketnya bisa ditutup dari thread lain (abort). */
internal class TrackingFtpClient : FTPClient(), AbortableFtpClient {

    override val sockets = SocketRegistry()

    @Volatile
    override var lastDataSocket: Socket? = null
        private set

    init {
        setSocketFactory(SocketFactory.getDefault())
    }

    /** Semua factory yang dipasang (termasuk oleh commons-net saat `PROT P`) dibungkus pencatat. */
    override fun setSocketFactory(factory: SocketFactory?) {
        super.setSocketFactory(factory?.let { sockets.wrap(it) })
    }

    @Throws(IOException::class)
    override fun _openDataConnection_(command: String, arg: String?): Socket? {
        val socket = super._openDataConnection_(command, arg)
        lastDataSocket = socket
        return socket
    }
}

internal class TrackingFtpsClient(implicit: Boolean) : FTPSClient(implicit), AbortableFtpClient {

    override val sockets = SocketRegistry()

    @Volatile
    override var lastDataSocket: Socket? = null
        private set

    init {
        setSocketFactory(SocketFactory.getDefault())
    }

    /** Semua factory yang dipasang (termasuk oleh commons-net saat `PROT P`) dibungkus pencatat. */
    override fun setSocketFactory(factory: SocketFactory?) {
        super.setSocketFactory(factory?.let { sockets.wrap(it) })
    }

    @Throws(IOException::class)
    override fun _openDataConnection_(command: String, arg: String?): Socket? {
        val socket = super._openDataConnection_(command, arg)
        lastDataSocket = socket
        return socket
    }
}

object FtpClientFactory {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val DEFAULT_TIMEOUT_MS = 30_000

    /**
     * Membuat [FTPClient] / [FTPSClient] sesuai protokol pada [config].
     *
     * Untuk FTPES dan FTPS:
     * - `isEndpointCheckingEnabled = true` hanya melindungi kanal kontrol (`sslNegotiation`).
     * - Kanal data dilindungi oleh [HostBoundTrustManager] yang mengikat validasi sertifikat
     *   pada hostname kontrol dalam bentuk ASCII/ACE di atas [baseTrustManager] (default: trust
     *   manager platform).
     */
    fun create(
        config: ServerConfig,
        baseTrustManager: X509TrustManager? = null,
        dataTimeoutMs: Long = FtpTimeouts.DEFAULT_DATA_TIMEOUT_MS
    ): FTPClient {
        val asciiHost = HostNames.toAscii(config.host.trim())
            ?: throw IllegalArgumentException("Host server tidak valid")
        val client: FTPClient = when (config.protocol) {
            ProtocolType.FTP -> TrackingFtpClient()
            ProtocolType.FTPES -> TrackingFtpsClient(false).apply {
                trustManager = HostBoundTrustManager(
                    delegate = baseTrustManager ?: platformTrustManager(),
                    expectedHost = asciiHost
                )
                isEndpointCheckingEnabled = true
            }
            ProtocolType.FTPS -> TrackingFtpsClient(true).apply {
                trustManager = HostBoundTrustManager(
                    delegate = baseTrustManager ?: platformTrustManager(),
                    expectedHost = asciiHost
                )
                isEndpointCheckingEnabled = true
            }
            else -> throw IllegalArgumentException("Protokol ${config.protocol} tidak didukung untuk FTP")
        }
        client.controlEncoding = "UTF-8"
        client.connectTimeout = CONNECT_TIMEOUT_MS
        client.defaultTimeout = DEFAULT_TIMEOUT_MS
        // soTimeout soket data: tanpa ini read pada kanal data menunggu selamanya bila server mati tanpa RST.
        client.setDataTimeout(Duration.ofMillis(dataTimeoutMs.coerceAtLeast(FtpTimeouts.MIN_DATA_TIMEOUT_MS)))
        if (config.passiveMode) {
            client.enterLocalPassiveMode()
        } else {
            client.enterLocalActiveMode()
        }
        return client
    }
}

/**
 * `isSymlink` hanya dari listing `ls -l` (baris berawalan 'l', via [FTPFile.isSymbolicLink]). Listing MLSD
 * (`type=OS.unix=slink`) TIDAK bisa dikenali: `MLSxEntryParser` commons-net membuang entri bertipe tak dikenal
 * (mengembalikan null; dipastikan lewat tes), jadi symlink semacam itu tidak muncul sama sekali. Server yang
 * menyelesaikan link sendiri atau tidak memberi info symlink -> `false` (tak bisa dibedakan dari entri biasa).
 *
 * Keterbatasan diketahui (m8): pada baris `ls -l` untuk symlink, nama diambil sebelum " -> " oleh parser commons-net;
 * nama file biasa yang MEMUAT " -> " dan berupa symlink bisa terpotong. Karena itu pengaman MOVE folder pada FTP tidak
 * bergantung pada path kanonis, melainkan pada deteksi symlink di jalur tujuan (lihat `TransferEngine`).
 */
fun FTPFile.toFtpEntry(): FtpEntry? {
    val entryName = name ?: return null
    if (entryName.isEmpty() || entryName == "." || entryName == "..") return null
    val normalizedSize = size.coerceAtLeast(0L)
    val lastMod = timestamp?.timeInMillis ?: 0L
    return FtpEntry(
        name = entryName,
        isDirectory = isDirectory,
        isSymlink = isSymbolicLink,
        size = normalizedSize,
        lastModified = lastMod
    )
}

internal const val TLS_HOSTNAME_MISMATCH_MESSAGE = "Nama server tidak cocok dengan sertifikat"
internal const val TLS_UNTRUSTED_MESSAGE =
    "Sertifikat server tidak dipercaya (self-signed atau CA tidak dikenal)"
internal const val TLS_EXPIRED_MESSAGE =
    "Sertifikat server sudah kadaluarsa atau belum berlaku"
internal const val TLS_PROTOCOL_MISMATCH_MESSAGE =
    "Server tidak mendukung koneksi aman di port/protokol ini. Periksa tipe (FTP/FTPES/FTPS) dan port."
internal const val TLS_CLOSED_EARLY_MESSAGE =
    "Server menutup koneksi sebelum koneksi aman terbentuk. Pastikan layanan aktif di port ini " +
        "dan tipe (FTP/FTPES/FTPS) sesuai."

class CommonsNetFtpConnector internal constructor(
    private val baseTrustManager: X509TrustManager?,
    private val dataTimeoutMs: Long = FtpTimeouts.DEFAULT_DATA_TIMEOUT_MS
) : FtpConnector {

    constructor() : this(null)

    /** Konektor dengan batas diam kanal data kustom (ms). */
    constructor(dataTimeoutMs: Long) : this(null, dataTimeoutMs)

    override fun open(config: ServerConfig, secret: String?): FtpConnection =
        open(config, secret, FtpAbortSignal())

    override fun open(config: ServerConfig, secret: String?, signal: FtpAbortSignal): FtpConnection {
        val rawHost = config.host.trim()
        if (rawHost.isEmpty()) {
            throw VfsConnectionException(
                ConnectionErrorKind.CONFIG_INVALID,
                "Host server belum diisi"
            )
        }
        val asciiHost = HostNames.toAscii(rawHost)
            ?: throw VfsConnectionException(
                ConnectionErrorKind.CONFIG_INVALID,
                "Host server tidak valid"
            )
        val client = try {
            FtpClientFactory.create(config, baseTrustManager, dataTimeoutMs)
        } catch (e: IllegalArgumentException) {
            throw VfsConnectionException(
                ConnectionErrorKind.CONFIG_INVALID,
                e.message ?: VfsConnectionException.defaultMessage(ConnectionErrorKind.CONFIG_INVALID),
                e
            )
        } catch (e: GeneralSecurityException) {
            throw VfsConnectionException(
                ConnectionErrorKind.TLS_ERROR,
                VfsConnectionException.defaultMessage(ConnectionErrorKind.TLS_ERROR),
                e
            )
        }
        val port = if (config.port > 0) config.port else config.protocol.defaultPort
        // Hanya menutup soket: aman saat thread ini sedang blocking di connect/banner/login/handshake.
        // Resolusi DNS tidak bisa diputus.
        (client as? AbortableFtpClient)?.let { c -> signal.onAbort { c.sockets.closeAll() } }

        try {
            client.connect(asciiHost, port)
            if (client.replyCode == FTPReply.SERVICE_NOT_AVAILABLE) {
                throw VfsConnectionException(
                    ConnectionErrorKind.UNREACHABLE,
                    TOO_MANY_CONNECTIONS_MESSAGE
                )
            }
            if (!FTPReply.isPositiveCompletion(client.replyCode)) {
                throw VfsConnectionException(
                    ConnectionErrorKind.UNREACHABLE,
                    "Server FTP menolak koneksi (${client.replyCode})"
                )
            }

            val username = if (config.anonymous) "anonymous" else config.username.orEmpty()
            val password = if (config.anonymous) "anonymous@" else secret.orEmpty()
            if (!client.login(username, password)) {
                if (client.replyCode == FTPReply.SERVICE_NOT_AVAILABLE) {
                    throw VfsConnectionException(
                        ConnectionErrorKind.UNREACHABLE,
                        TOO_MANY_CONNECTIONS_MESSAGE
                    )
                }
                throw VfsConnectionException(ConnectionErrorKind.AUTH_FAILED)
            }

            // Urutan sesuai contoh commons-net: login dulu (kanal kontrol sudah TLS), lalu PBSZ/PROT untuk kanal data.
            if (client is FTPSClient) {
                client.execPBSZ(0L)
                if (!FTPReply.isPositiveCompletion(client.replyCode)) {
                    throw VfsConnectionException(
                        ConnectionErrorKind.TLS_ERROR,
                        "Server tidak mendukung kanal data terenkripsi (PROT P)"
                    )
                }
                client.execPROT("P")
                if (!FTPReply.isPositiveCompletion(client.replyCode)) {
                    throw VfsConnectionException(
                        ConnectionErrorKind.TLS_ERROR,
                        "Server tidak mendukung kanal data terenkripsi (PROT P)"
                    )
                }
            }

            client.setFileType(FTP.BINARY_FILE_TYPE)
            runCatching { client.sendCommand("OPTS", "UTF8 ON") }
            if (config.passiveMode) {
                client.enterLocalPassiveMode()
            } else {
                client.enterLocalActiveMode()
            }

            return CommonsNetFtpConnection(client, dataTimeoutMs.coerceAtLeast(FtpTimeouts.MIN_DATA_TIMEOUT_MS))
        } catch (e: Throwable) {
            runCatching {
                if (client.isConnected) {
                    client.disconnect()
                }
            }
            if (e is VfsConnectionException) throw e
            throw mapConnectException(e, secret)
        }
    }

    internal fun mapConnectException(error: Throwable, secret: String?): VfsConnectionException {
        val causes = collectCauses(error)
        if (causes.any { isTooManyConnectionsCause(it) }) {
            return VfsConnectionException(
                kind = ConnectionErrorKind.UNREACHABLE,
                message = TOO_MANY_CONNECTIONS_MESSAGE,
                cause = sanitizeCause(error, secret)
            )
        }
        if (causes.any { isHostnameMismatchCause(it) } || isAndroidNoSanMismatch(causes)) {
            return VfsConnectionException(
                kind = ConnectionErrorKind.TLS_ERROR,
                message = TLS_HOSTNAME_MISMATCH_MESSAGE,
                cause = sanitizeCause(error, secret)
            )
        }
        // Kegagalan jaringan murni (ditolak/host tak terjangkau/timeout) yang terbungkus SSLException bukan salah
        // protokol. Tidak berlaku bila rantai memuat galat sertifikat: itu tetap ditangani sebagai galat TLS.
        if (causes.none { isCertificateCause(it) }) {
            val networkKind = when {
                causes.any { isConnectFailureCause(it) } -> ConnectionErrorKind.UNREACHABLE
                causes.any { isTimeoutCause(it) } -> ConnectionErrorKind.TIMEOUT
                else -> null
            }
            if (networkKind != null) {
                return VfsConnectionException(
                    kind = networkKind,
                    message = VfsConnectionException.defaultMessage(networkKind),
                    cause = sanitizeCause(error, secret)
                )
            }
        }
        when (TlsFailureClassifier.classify(causes)) {
            TlsFailureKind.EXPIRED -> return VfsConnectionException(
                kind = ConnectionErrorKind.TLS_ERROR,
                message = TLS_EXPIRED_MESSAGE,
                cause = sanitizeCause(error, secret)
            )
            TlsFailureKind.UNTRUSTED -> return VfsConnectionException(
                kind = ConnectionErrorKind.TLS_ERROR,
                message = TLS_UNTRUSTED_MESSAGE,
                cause = sanitizeCause(error, secret)
            )
            TlsFailureKind.PROTOCOL -> return VfsConnectionException(
                kind = ConnectionErrorKind.TLS_ERROR,
                message = TLS_PROTOCOL_MISMATCH_MESSAGE,
                cause = sanitizeCause(error, secret)
            )
            TlsFailureKind.CLOSED_EARLY -> return VfsConnectionException(
                kind = ConnectionErrorKind.TLS_ERROR,
                message = TLS_CLOSED_EARLY_MESSAGE,
                cause = sanitizeCause(error, secret)
            )
            TlsFailureKind.OTHER -> Unit
        }
        val kind = when {
            causes.any { it is SSLException || it is CertificateException } -> ConnectionErrorKind.TLS_ERROR
            causes.any { isTimeoutCause(it) } -> ConnectionErrorKind.TIMEOUT
            causes.any { isUnreachableCause(it) } -> ConnectionErrorKind.UNREACHABLE
            else -> ConnectionErrorKind.UNKNOWN
        }
        return VfsConnectionException(
            kind = kind,
            message = VfsConnectionException.defaultMessage(kind),
            cause = sanitizeCause(error, secret)
        )
    }

    /**
     * Mengenali kegagalan ketidakcocokan hostname sertifikat TLS dari [HostnameMismatchException]
     * atau pola pesan spesifik milik JDK `sun.security.util.HostnameChecker` (SAN DNS/IP, fallback CN),
     * Conscrypt, dan OkHttp (`Hostname <host> not verified`), serta frasa `hostname`/`host name`
     * yang dipasangkan dengan `does not match`. Substring generik `does not match` tanpa kata kunci
     * host tidak dicocokkan agar error sertifikat lain tidak salah label.
     *
     * Untuk pola Android/Conscrypt `No subjectAltNames on the certificate match` (terbukti dari
     * probe Android QA-H), lihat [isAndroidNoSanMismatch] yang memeriksa konteks seluruh rantai
     * agar error self-signed dan sertifikat kadaluarsa tetap dipetakan ke kategori masing-masing.
     */
    internal fun isHostnameMismatchCause(t: Throwable): Boolean {
        if (t is HostnameMismatchException) return true
        if (
            t is CertificateException ||
            t is SSLHandshakeException ||
            t is javax.net.ssl.SSLPeerUnverifiedException
        ) {
            val message = t.message ?: return false
            if (
                message.contains("No subject alternative DNS name matching", ignoreCase = true) ||
                message.contains("No subject alternative names matching IP address", ignoreCase = true) ||
                message.contains("No subject alternative names present", ignoreCase = true) ||
                message.contains("No name matching", ignoreCase = true)
            ) {
                return true
            }
            val conscryptOkHttpPattern = Regex("""hostname\s+\S+\s+not verified""", RegexOption.IGNORE_CASE)
            val hostDoesNotMatchPattern = Regex(
                """\bhost\s?name\b\s+(?:\S+\s+){0,4}does not match\b""",
                RegexOption.IGNORE_CASE
            )
            return conscryptOkHttpPattern.containsMatchIn(message) ||
                hostDoesNotMatchPattern.containsMatchIn(message)
        }
        return false
    }

    /**
     * Mengenali kegagalan hostname mismatch dan IP tanpa SAN di Android (Conscrypt) yang
     * menghasilkan rantai `SSLHandshakeException <- CertificateException` dengan pesan
     * `No subjectAltNames on the certificate match` (terbukti dari probe Android QA-H).
     *
     * Hanya berlaku bila rantai [causes] tidak memuat [CertPathValidatorException],
     * [CertPathBuilderException], [CertificateExpiredException], atau
     * [CertificateNotYetValidException], sehingga sertifikat self-signed maupun kadaluarsa/belum
     * berlaku tidak pernah salah dipetakan sebagai hostname mismatch.
     */
    internal fun isAndroidNoSanMismatch(causes: List<Throwable>): Boolean {
        if (
            causes.any {
                it is CertPathValidatorException ||
                    it is CertPathBuilderException ||
                    it is CertificateExpiredException ||
                    it is CertificateNotYetValidException
            }
        ) {
            return false
        }
        return causes.any { t ->
            if (
                t is CertificateException ||
                t is SSLHandshakeException ||
                t is javax.net.ssl.SSLPeerUnverifiedException
            ) {
                val message = t.message ?: return@any false
                ANDROID_NO_SAN_MATCH_REGEX.containsMatchIn(message)
            } else {
                false
            }
        }
    }

    private fun isTooManyConnectionsCause(t: Throwable): Boolean {
        return t is FTPConnectionClosedException && t.message?.contains("421") == true
    }

    private fun collectCauses(root: Throwable): List<Throwable> {
        val result = ArrayList<Throwable>(4)
        var current: Throwable? = root
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH && !result.contains(current)) {
            result.add(current)
            current = current.cause
            depth++
        }
        return result
    }

    private fun isTimeoutCause(t: Throwable): Boolean {
        // Hanya kelas JDK; nama kelas pustaka tidak boleh dipakai (R8 me-rename di build release).
        return t is SocketTimeoutException || t is java.util.concurrent.TimeoutException
    }

    private fun isCertificateCause(t: Throwable): Boolean {
        return t is CertificateException ||
            t is CertPathValidatorException ||
            t is CertPathBuilderException
    }

    private fun isConnectFailureCause(t: Throwable): Boolean {
        return t is ConnectException ||
            t is UnknownHostException ||
            t is NoRouteToHostException
    }

    private fun isUnreachableCause(t: Throwable): Boolean {
        return t is ConnectException ||
            t is UnknownHostException ||
            t is NoRouteToHostException ||
            t is SocketException
    }

    private fun sanitizeCause(error: Throwable, secret: String?): Throwable? {
        if (!secret.isNullOrEmpty() && error.message?.contains(secret) == true) {
            return null
        }
        return error
    }

    private companion object {
        const val MAX_CAUSE_DEPTH = 16
        const val TOO_MANY_CONNECTIONS_MESSAGE =
            "Server menolak koneksi tambahan (batas koneksi per IP)"
        val ANDROID_NO_SAN_MATCH_REGEX = Regex(
            """no\s+subjectaltnames\s+on\s+the\s+certificate\s+match""",
            RegexOption.IGNORE_CASE
        )
    }
}

class CommonsNetFtpConnection(
    private val client: FTPClient,
    override val dataTimeoutMs: Long = FtpTimeouts.DEFAULT_DATA_TIMEOUT_MS
) : FtpConnection {

    @Volatile
    private var aborted = false

    /**
     * Putus paksa dari thread mana pun: tutup soket kontrol dan data, tanpa QUIT. Sengaja TIDAK
     * memanggil `client.disconnect()`: itu men-null-kan field internal yang mungkin sedang dibaca thread
     * blocking. Read/write yang menggantung lepas dengan IOException.
     */
    override fun abort() {
        aborted = true
        closed.set(true)
        val abortable = client as? AbortableFtpClient
        if (abortable == null) {
            runCatching { client.disconnect() }
            return
        }
        abortable.sockets.closeAll()
        // Mode aktif saja: soket data hasil accept() tidak dibuat factory.
        if (client.dataConnectionMode == FTPClient.ACTIVE_LOCAL_DATA_CONNECTION_MODE) {
            abortable.lastDataSocket?.let { forceClose(it) }
        }
    }

    private val closed = AtomicBoolean(false)
    private var mlstSupportedCache: Boolean? = null

    override fun isAlive(): Boolean {
        if (closed.get() || !client.isConnected) return false
        return runCatching { client.sendNoOp() }.getOrDefault(false)
    }

    override fun list(path: String): List<FtpEntry> {
        if (supportsMlst()) {
            val mlistFiles: Array<out FTPFile?>? = try {
                client.mlistDir(path)
            } catch (e: IOException) {
                if (isConnectionException(e)) throw e
                null
            }
            if (mlistFiles != null) {
                val code = client.replyCode
                if (code !in UNSUPPORTED_COMMAND_CODES) {
                    return evaluateListResult(path, mlistFiles, code, client.replyString)
                }
            }
        }

        val listFiles: Array<out FTPFile?> = client.listFiles(path) ?: emptyArray()
        return evaluateListResult(path, listFiles, client.replyCode, client.replyString)
    }

    override fun exists(path: String): Boolean {
        val trimmed = path.trimEnd('/')
        if (trimmed.isEmpty()) return true

        if (supportsMlst()) {
            val single = try {
                client.mlistFile(trimmed)
            } catch (e: IOException) {
                if (isConnectionException(e)) throw e
                null
            }
            if (single != null && single.toFtpEntry() != null) {
                return true
            }
        }

        val lastSlash = trimmed.lastIndexOf('/')
        val parent = if (lastSlash <= 0) "/" else trimmed.substring(0, lastSlash)
        val name = trimmed.substring(lastSlash + 1)
        return try {
            list(parent).any { it.name == name }
        } catch (_: FileNotFoundException) {
            false
        }
    }

    override fun mkdir(path: String) {
        if (!client.makeDirectory(path)) {
            throw IOException("Gagal membuat folder di server (${client.replyCode})")
        }
    }

    override fun deleteFile(path: String) {
        if (!client.deleteFile(path)) {
            if (client.replyCode == FTPReply.FILE_UNAVAILABLE) {
                throw FileNotFoundException("File tidak ditemukan: $path")
            }
            throw IOException("Gagal menghapus file di server (${client.replyCode})")
        }
    }

    override fun removeDir(path: String) {
        if (!client.removeDirectory(path)) {
            throw IOException("Gagal menghapus folder di server (${client.replyCode})")
        }
    }

    override fun rename(oldPath: String, newPath: String) {
        if (!client.rename(oldPath, newPath)) {
            if (client.replyCode == FTPReply.FILE_UNAVAILABLE) {
                throw FileNotFoundException("Sumber tidak ditemukan atau tujuan tidak valid: $oldPath")
            }
            throw IOException("Gagal mengganti nama di server (${client.replyCode})")
        }
    }

    override fun retrieveStream(path: String): InputStream {
        val stream = client.retrieveFileStream(path)
        if (stream == null) {
            val code = client.replyCode
            if (code == FTPReply.FILE_UNAVAILABLE) {
                throw FileNotFoundException("File tidak ditemukan di server: $path")
            }
            throw IOException(formatDataChannelFailure("Tidak bisa membuka file di server", code))
        }
        return stream
    }

    override fun storeStream(path: String, overwrite: Boolean): OutputStream {
        if (!overwrite && exists(path)) {
            throw FileAlreadyExistsException(path)
        }
        return client.storeFileStream(path)
            ?: throw IOException(
                formatDataChannelFailure("Tidak bisa menulis file ke server", client.replyCode)
            )
    }

    override fun completePendingCommand(): Boolean {
        if (aborted) throw IOException("Koneksi FTP diputus")
        return client.completePendingCommand()
    }

    /**
     * Memverifikasi ukuran file di server secara bertingkat: `SIZE` -> `MLST` -> listing folder induk.
     *
     * Pada fallback listing induk, mengembalikan `null` ("tak terbukti") bila listing kosong,
     * nama file adalah dotfile, atau nama memuat karakter non-ASCII yang tidak cocok di listing
     * (server dapat mengembalikan nama dengan charset/encoding berbeda seperti UTF-8 vs Latin-1
     * atau listing terbatas). Hanya nama ASCII non-dot yang absen pada listing non-kosong yang
     * melempar [FileNotFoundException].
     */
    override fun size(path: String): Long? {
        val code = client.sendCommand("SIZE", path)
        if (code == FTPReply.FILE_STATUS) {
            parseSizeReply(client.replyString)?.let { return it }
        }

        trySizeViaMlst(path)?.let { return it }

        return verifySizeViaParentListing(path)
    }

    private fun parseSizeReply(replyString: String?): Long? {
        val reply = replyString?.trim() ?: return null
        if (!reply.startsWith("213 ")) return null
        return reply.removePrefix("213 ").trim().toLongOrNull()?.takeIf { it >= 0L }
    }

    private fun trySizeViaMlst(path: String): Long? {
        if (!supportsMlst()) return null
        val file = try {
            client.mlistFile(path)
        } catch (e: IOException) {
            if (isConnectionException(e)) throw e
            return null
        }
        val replyCode = client.replyCode
        if (file != null && FTPReply.isPositiveCompletion(replyCode)) {
            return file.size.takeIf { it >= 0L }
        }
        // Balasan 550 pada MLST bisa ambigu (mis. pembatasan izin); lanjutkan ke listing induk.
        return null
    }

    private fun verifySizeViaParentListing(path: String): Long? {
        val trimmed = path.trimEnd('/')
        if (trimmed.isEmpty()) return null
        val lastSlash = trimmed.lastIndexOf('/')
        val parent = if (lastSlash <= 0) "/" else trimmed.substring(0, lastSlash)
        val name = trimmed.substring(lastSlash + 1)

        val entries = try {
            list(parent)
        } catch (e: IOException) {
            if (isConnectionException(e)) throw e
            runCatching {
                Log.w(TAG, "Gagal memuat daftar folder induk saat verifikasi ukuran file")
            }
            return null
        }

        val match = findMatchingEntry(entries, name)
        if (match == null) {
            if (entries.isEmpty() || name.startsWith('.') || name.any { it.code > 0x7F }) {
                return null
            }
            throw FileNotFoundException("File tidak ditemukan di server: $path")
        }

        if (match.isDirectory) return null
        if (match.size > 0L) return match.size

        // Ukuran 0 di listing hanya dipercaya bila ada file lain berukuran > 0 sebagai bukti pelaporan ukuran.
        val hasOtherSizedFile = entries.any { it !== match && !it.isDirectory && it.size > 0L }
        return if (hasOtherSizedFile) 0L else null
    }

    private fun findMatchingEntry(entries: List<FtpEntry>, name: String): FtpEntry? {
        entries.firstOrNull { it.name == name }?.let { return it }
        entries.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it }
        val normalizedTarget = Normalizer.normalize(name, Normalizer.Form.NFC)
        entries.firstOrNull {
            Normalizer.normalize(it.name, Normalizer.Form.NFC) == normalizedTarget
        }?.let { return it }
        return entries.firstOrNull {
            Normalizer.normalize(it.name, Normalizer.Form.NFC)
                .equals(normalizedTarget, ignoreCase = true)
        }
    }

    /**
     * Mitigasi spekulatif sebelum penutupan kanal data TLS upload: mencoba menguras sisa
     * record/alert TLS secara singkat (hipotesis penyebab RST/truncate di Android belum terbukti).
     *
     * Overhead dibatasi ketat maks ~0,15 detik per upload (bukan ~1 detik;
     * [DATA_DRAIN_READ_TIMEOUT_MS] = 40 ms, [DATA_DRAIN_MAX_ITERATIONS] = 2,
     * [DATA_DRAIN_MAX_DURATION_NANOS] = 150 ms) dan no-op untuk FTP biasa / bukan [SSLSocket] /
     * soket tertutup. Jaring pengaman sebenarnya terhadap upload terpotong adalah verifikasi
     * pasca-upload konservatif SIZE -> MLST -> listing induk di `FtpOutputStream.close()`
     * (menghapus file remote hanya saat ketidakcocokan ukuran terbukti).
     */
    override fun prepareDataClose() {
        val socket = (client as? TrackingFtpsClient)?.lastDataSocket as? SSLSocket ?: return
        if (socket.isClosed) return

        val previousTimeout = runCatching { socket.soTimeout }.getOrNull()
        try {
            socket.soTimeout = DATA_DRAIN_READ_TIMEOUT_MS
            val input = socket.inputStream
            val buf = ByteArray(1024)
            val deadlineNanos = System.nanoTime() + DATA_DRAIN_MAX_DURATION_NANOS
            var iterations = 0
            while (iterations < DATA_DRAIN_MAX_ITERATIONS && System.nanoTime() < deadlineNanos) {
                iterations++
                val read = input.read(buf)
                if (read == -1) break
            }
        } catch (_: Throwable) {
            // Timeout / EOF / kesalahan saat menguras sisa record TLS adalah kondisi normal.
        } finally {
            if (previousTimeout != null) {
                runCatching {
                    if (!socket.isClosed) {
                        socket.soTimeout = previousTimeout
                    }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            if (!aborted && client.isConnected) {
                client.logout()
            }
        }
        runCatching {
            if (client.isConnected) {
                client.disconnect()
            }
        }
    }

    private fun supportsMlst(): Boolean {
        val cached = mlstSupportedCache
        if (cached != null) return cached
        val supported = runCatching { client.hasFeature(FTPCmd.MLST) }.getOrDefault(false)
        mlstSupportedCache = supported
        return supported
    }

    private fun evaluateListResult(
        path: String,
        rawFiles: Array<out FTPFile?>,
        code: Int,
        replyText: String?
    ): List<FtpEntry> {
        if (FTPReply.isPositiveCompletion(code)) {
            return rawFiles.mapNotNull { it?.toFtpEntry() }
        }
        if (isEmptyDirReply(code, replyText)) {
            return emptyList()
        }
        throw listFailure(path, code, replyText)
    }

    private fun isEmptyDirReply(code: Int, replyText: String?): Boolean {
        if (code != REPLY_FILE_ACTION_NOT_TAKEN && code != FTPReply.FILE_UNAVAILABLE) {
            return false
        }
        val text = replyText ?: return false
        return text.contains("no files", ignoreCase = true) ||
            text.contains("empty", ignoreCase = true)
    }

    private fun listFailure(path: String, code: Int, replyText: String?): IOException {
        return when (code) {
            REPLY_TLS_SESSION_REUSE_REQUIRED -> VfsConnectionException(
                kind = ConnectionErrorKind.TLS_ERROR,
                message = "Server menolak daftar folder ($code): ${describeReplyCode(code, replyText)}"
            )
            FTPReply.FILE_UNAVAILABLE -> FileNotFoundException(
                "Folder tidak ditemukan atau tidak bisa diakses: $path"
            )
            FTPReply.SERVICE_NOT_AVAILABLE -> VfsConnectionException(
                kind = ConnectionErrorKind.UNREACHABLE,
                message = "Server menolak daftar folder ($code): ${describeReplyCode(code, replyText)}"
            )
            else -> VfsConnectionException(
                kind = ConnectionErrorKind.UNKNOWN,
                message = "Server menolak daftar folder ($code): ${describeReplyCode(code, replyText)}"
            )
        }
    }

    private fun formatDataChannelFailure(prefix: String, code: Int): String {
        val special = describeSpecialReplyCode(code)
        return if (special != null) {
            "$prefix ($code): $special"
        } else {
            "$prefix ($code)"
        }
    }

    private fun describeReplyCode(code: Int, replyText: String?): String {
        describeSpecialReplyCode(code)?.let { return it }
        val cleaned = sanitizeReplyText(replyText)
        return if (cleaned.isNotEmpty()) cleaned else "kode balasan $code"
    }

    private fun describeSpecialReplyCode(code: Int): String? = when (code) {
        REPLY_TLS_SESSION_REUSE_REQUIRED -> TLS_SESSION_REUSE_HINT
        else -> null
    }

    private fun sanitizeReplyText(replyText: String?): String {
        if (replyText.isNullOrBlank()) return ""
        val cleaned = buildString(replyText.length) {
            for (ch in replyText) {
                when {
                    ch == '\r' || ch == '\n' || ch == '\t' -> append(' ')
                    !ch.isISOControl() -> append(ch)
                }
            }
        }.trim().replace(MULTI_SPACE_REGEX, " ")
        return cleaned.take(MAX_REPLY_SNIPPET_LENGTH)
    }

    private fun isConnectionException(e: IOException): Boolean {
        return e is SocketException ||
            e is EOFException ||
            e is SocketTimeoutException ||
            e is FTPConnectionClosedException
    }

    private companion object {
        const val TAG = "CommonsNetFtp"
        const val DATA_DRAIN_READ_TIMEOUT_MS = 40
        const val DATA_DRAIN_MAX_DURATION_NANOS = 150_000_000L
        const val DATA_DRAIN_MAX_ITERATIONS = 2
        const val REPLY_FILE_ACTION_NOT_TAKEN = 450
        const val REPLY_TLS_SESSION_REUSE_REQUIRED = 522
        const val MAX_REPLY_SNIPPET_LENGTH = 120
        const val TLS_SESSION_REUSE_HINT = "server mensyaratkan reuse sesi TLS (belum didukung)"
        val UNSUPPORTED_COMMAND_CODES = setOf(500, 501, 502, 504)
        val MULTI_SPACE_REGEX = Regex(" {2,}")
    }
}
