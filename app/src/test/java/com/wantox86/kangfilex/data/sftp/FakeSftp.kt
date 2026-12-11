package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

fun sftpConfig(id: String = "srv1", rootPath: String = "/") = ServerConfig(
    id = id,
    label = "SFTP",
    protocol = ProtocolType.SFTP,
    host = "host.test",
    port = 22,
    rootPath = rootPath,
    username = "user",
    authType = AuthType.PASSWORD
)

/** Filesystem in-memory dipakai bersama oleh semua kanal sebuah sesi palsu. */
class FakeSftpFs {
    class Node(var isDir: Boolean, var data: ByteArray = ByteArray(0), var symlink: Boolean = false, var target: String? = null)

    val nodes = LinkedHashMap<String, Node>().apply { put("/", Node(true)) }
    val ops = CopyOnWriteArrayList<String>()
    /** Entri mentah yang selalu ikut dikembalikan `list()` (mensimulasikan nama hostile dari server). */
    val injected = CopyOnWriteArrayList<SftpEntry>()

    fun dir(path: String) { nodes[path] = Node(true) }
    fun file(path: String, content: String = "") { nodes[path] = Node(false, content.toByteArray()) }
    fun link(path: String, toDir: Boolean, target: String? = null) { nodes[path] = Node(toDir, symlink = true, target = target) }

    /** `false` mensimulasikan server tanpa SSH_FXP_REALPATH (realpath() gagal -> null). */
    @Volatile var realpathEnabled = true

    /** Selesaikan symlink (hanya yang bertarget) per komponen, seperti realpath server. */
    fun resolve(path: String): String {
        var current = "/"
        var hops = 0
        val pending = ArrayDeque(path.split('/').filter { it.isNotEmpty() })
        while (pending.isNotEmpty()) {
            val seg = pending.removeFirst()
            val next = if (current == "/") "/$seg" else "$current/$seg"
            val target = nodes[next]?.target
            if (target != null && hops++ < 20) {
                current = "/"
                pending.addAll(0, target.split('/').filter { it.isNotEmpty() })
            } else {
                current = next
            }
        }
        return current
    }
}

class FakeSftpChannel(
    private val fs: FakeSftpFs,
    private val session: FakeSftpSession
) : SftpChannel {
    var closed = false
    var failNextOpWith: IOException? = null
    /** Bila diisi, `size()` selalu mengembalikan nilai ini (mensimulasikan upload tidak lengkap). */
    var forcedSize: Long? = null
    var sizeThrows: Throwable? = null
    var writeThrows: IOException? = null
    /** `stat` path ini selalu gagal dengan IOException non-koneksi (uji fail-closed `existsStrict`). */
    val failStatPaths = mutableSetOf<String>()

    private fun check(op: String) {
        fs.ops.add(op)
        failNextOpWith?.let { failNextOpWith = null; throw it }
        if (closed) throw SocketException("closed")
    }

    override fun isAlive() = !closed && session.alive

    override fun list(path: String): List<SftpEntry> {
        check("list $path")
        val prefix = if (path == "/") "/" else "$path/"
        if (fs.nodes[path]?.isDir != true) throw FileNotFoundException(path)
        return fs.nodes.entries
            .filter { it.key != path && it.key.startsWith(prefix) && !it.key.removePrefix(prefix).contains('/') }
            .map { (k, n) -> SftpEntry(k.removePrefix(prefix), n.isDir, n.symlink, n.data.size.toLong(), 0L) } + fs.injected
    }

    override fun stat(path: String): SftpEntry? {
        check("stat $path")
        if (path in failStatPaths) throw IOException("izin ditolak")
        val n = fs.nodes[path] ?: return null
        return SftpEntry(path.substringAfterLast('/'), n.isDir, n.symlink, n.data.size.toLong(), 0L)
    }

    override fun mkdir(path: String) { check("mkdir $path"); fs.dir(path) }
    override fun deleteFile(path: String) { check("rm $path"); fs.nodes.remove(path) }
    override fun removeDir(path: String) { check("rmdir $path"); fs.nodes.remove(path) }
    override fun rename(oldPath: String, newPath: String) {
        check("mv $oldPath $newPath")
        val n = fs.nodes.remove(oldPath) ?: throw FileNotFoundException(oldPath)
        fs.nodes[newPath] = n
    }

    override fun openRead(path: String): InputStream {
        check("get $path")
        val n = fs.nodes[path] ?: throw FileNotFoundException(path)
        return ByteArrayInputStream(n.data)
    }

    override fun openWrite(path: String, overwrite: Boolean): OutputStream {
        check("put $path")
        if (!overwrite && fs.nodes.containsKey(path)) throw FileAlreadyExistsException(path)
        val buf = ByteArrayOutputStream()
        return object : OutputStream() {
            override fun write(b: Int) {
                writeThrows?.let { throw it }
                buf.write(b)
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                writeThrows?.let { throw it }
                buf.write(b, off, len)
            }
            override fun close() {
                fs.nodes[path] = FakeSftpFs.Node(false, buf.toByteArray())
            }
        }
    }

    override fun size(path: String): Long {
        fs.ops.add("size $path")
        sizeThrows?.let { throw it }
        forcedSize?.let { return it }
        val n = fs.nodes[path] ?: throw FileNotFoundException(path)
        return n.data.size.toLong()
    }

    override fun realpath(path: String): String? {
        check("realpath $path")
        return if (fs.realpathEnabled) fs.resolve(path) else null
    }

    override fun home(): String? = "/home/user"
    override fun close() { closed = true }
}

class FakeSftpSession(private val fs: FakeSftpFs) : SftpSessionHandle {
    @Volatile var alive = true
    var closed = false
    val channels = CopyOnWriteArrayList<FakeSftpChannel>()
    var failOpenChannel: IOException? = null

    override fun isAlive() = alive && !closed
    override fun openChannel(): SftpChannel {
        failOpenChannel?.let { failOpenChannel = null; throw it }
        if (!isAlive()) throw SocketException("session down")
        return FakeSftpChannel(fs, this).also { channels.add(it) }
    }
    override fun close() { closed = true; alive = false }
}

class FakeSftpConnector(val fs: FakeSftpFs = FakeSftpFs()) : SftpConnector {
    val opens = AtomicInteger()
    val sessions = CopyOnWriteArrayList<FakeSftpSession>()
    var failWith: Throwable? = null
    var lastSecret: String? = null

    override fun open(config: ServerConfig, secret: String?): SftpSessionHandle {
        opens.incrementAndGet()
        lastSecret = secret
        failWith?.let { throw it }
        return FakeSftpSession(fs).also { sessions.add(it) }
    }
}
