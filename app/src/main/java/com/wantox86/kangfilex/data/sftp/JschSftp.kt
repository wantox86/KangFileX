package com.wantox86.kangfilex.data.sftp

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.UserInfo
import com.wantox86.kangfilex.data.net.HostNames
import com.wantox86.kangfilex.data.ssh.KnownHostStore
import com.wantox86.kangfilex.data.ssh.TofuHostKeyRepository
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.EntryNames
import com.wantox86.kangfilex.domain.vfs.HostKeyConfirmer
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException

/** Konfigurasi algoritma SSH yang kita izinkan secara eksplisit (tanpa SHA-1/DSA). */
internal object SftpAlgorithms {
    /** Urutan default host key; tipe blob `ssh-rsa` hanya boleh bertanda tangan rsa-sha2-*. */
    private val DEFAULT_HOST_KEY = listOf(
        "ssh-ed25519",
        "ecdsa-sha2-nistp256",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "rsa-sha2-512",
        "rsa-sha2-256"
    )

    const val PUBKEY_ACCEPTED =
        "ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256"

    private fun algsFor(blobType: String): List<String> = when (blobType) {
        "ssh-rsa" -> listOf("rsa-sha2-512", "rsa-sha2-256")
        else -> listOf(blobType)
    }

    /** Tipe key yang sudah dipercaya untuk host ini didahulukan agar server menyajikan key yang sama. */
    fun hostKeyOrder(trustedBlobTypes: List<String>): String {
        val preferred = trustedBlobTypes.flatMap(::algsFor).filter { it in DEFAULT_HOST_KEY }
        return (preferred + DEFAULT_HOST_KEY).distinct().joinToString(",")
    }
}

/** Escape karakter glob JSch (`* ? [ ]`) dan `\` supaya nama file literal tidak ditafsirkan sebagai pola. */
internal fun quoteSftpPath(path: String): String {
    if (path.none { it == '\\' || it == '*' || it == '?' || it == '[' || it == ']' }) return path
    val sb = StringBuilder(path.length + 4)
    for (c in path) {
        if (c == '\\' || c == '*' || c == '?' || c == '[' || c == ']') sb.append('\\')
        sb.append(c)
    }
    return sb.toString()
}

/**
 * Konektor SFTP berbasis JSch (fork mwiede). Verifikasi host key SELALU lewat [TofuHostKeyRepository]
 * dengan `StrictHostKeyChecking=yes` (JSch tidak pernah menambah key sendiri).
 */
class JschSftpConnector(
    private val knownHosts: KnownHostStore,
    private val confirmer: HostKeyConfirmer,
    private val connectTimeoutMillis: Int = 15_000,
    private val socketTimeoutMillis: Int = 30_000
) : SftpConnector {

    override fun open(config: ServerConfig, secret: String?): SftpSessionHandle {
        val host = config.host.trim()
        if (host.isEmpty()) {
            throw VfsConnectionException(ConnectionErrorKind.CONFIG_INVALID, "Host server belum diisi")
        }
        val asciiHost = HostNames.toAscii(host)
            ?: throw VfsConnectionException(ConnectionErrorKind.CONFIG_INVALID, "Host server tidak valid")
        val user = config.username?.trim().orEmpty()
        if (user.isEmpty()) {
            throw VfsConnectionException(ConnectionErrorKind.CONFIG_INVALID, "Username belum diisi")
        }
        val useKey = config.authType == AuthType.PRIVATE_KEY
        val repo = TofuHostKeyRepository(asciiHost, config.port, knownHosts, confirmer)
        var key: SftpSecret.KeyMaterial? = null
        var session: Session? = null
        try {
            val jsch = JSch()
            jsch.setHostKeyRepository(repo)
            val passwordBytes: ByteArray?
            if (useKey) {
                key = SftpSecret.decodeKey(secret)
                    ?: throw VfsConnectionException(
                        ConnectionErrorKind.CONFIG_INVALID,
                        "Private key belum diatur untuk server ini, pilih ulang file key"
                    )
                loadIdentity(jsch, key)
                passwordBytes = null
            } else {
                val pw = secret
                if (pw.isNullOrEmpty()) {
                    throw VfsConnectionException(
                        ConnectionErrorKind.CONFIG_INVALID,
                        "Password belum diatur untuk server ini"
                    )
                }
                passwordBytes = pw.toByteArray(Charsets.UTF_8)
            }
            val s = jsch.getSession(user, asciiHost, config.port)
            session = s
            s.setConfig("StrictHostKeyChecking", "yes")
            s.setConfig("server_host_key", SftpAlgorithms.hostKeyOrder(repo.trustedKeyTypes()))
            s.setConfig("PubkeyAcceptedAlgorithms", SftpAlgorithms.PUBKEY_ACCEPTED)
            s.setConfig(
                "PreferredAuthentications",
                if (useKey) "publickey" else "password,keyboard-interactive"
            )
            s.setConfig("MaxAuthTries", "3")
            if (passwordBytes != null) {
                s.setPassword(passwordBytes)
                s.setUserInfo(PasswordOnlyUserInfo(String(passwordBytes, Charsets.UTF_8)))
            } else {
                s.setUserInfo(NoPromptUserInfo)
            }
            s.setDaemonThread(true)
            s.setTimeout(socketTimeoutMillis)
            s.setServerAliveInterval(20_000)
            s.setServerAliveCountMax(3)
            s.connect(connectTimeoutMillis)
            return JschSessionHandle(s)
        } catch (t: Throwable) {
            runCatching { session?.disconnect() }
            if (t is InterruptedException) Thread.currentThread().interrupt()
            if (t is VfsConnectionException) throw t
            if (t is java.util.concurrent.CancellationException) throw t
            throw SftpErrors.mapConnectFailure(t, repo.failure, useKey, repo.trustedByUser)
        } finally {
            key?.privateKey?.fill(0)
            key?.passphrase?.fill(0)
        }
    }

    private fun loadIdentity(jsch: JSch, key: SftpSecret.KeyMaterial) {
        val pair = try {
            KeyPair.load(jsch, key.privateKey, null)
        } catch (e: JSchException) {
            throw VfsConnectionException(
                ConnectionErrorKind.CONFIG_INVALID,
                keyLoadMessage(e),
                e
            )
        } ?: throw VfsConnectionException(ConnectionErrorKind.CONFIG_INVALID, SftpErrors.PRIVATE_KEY_INVALID_MESSAGE)
        try {
            if (pair.isEncrypted) {
                val pass = key.passphrase
                    ?: throw VfsConnectionException(
                        ConnectionErrorKind.AUTH_FAILED,
                        SftpErrors.PASSPHRASE_REQUIRED_MESSAGE
                    )
                if (!pair.decrypt(pass)) {
                    throw VfsConnectionException(
                        ConnectionErrorKind.AUTH_FAILED,
                        SftpErrors.PASSPHRASE_WRONG_MESSAGE
                    )
                }
            }
        } finally {
            pair.dispose()
        }
        try {
            jsch.addIdentity("kangfilex-key", key.privateKey, null, key.passphrase)
        } catch (e: JSchException) {
            throw VfsConnectionException(ConnectionErrorKind.CONFIG_INVALID, keyLoadMessage(e), e)
        }
    }

    private fun keyLoadMessage(e: JSchException): String {
        val m = e.message.orEmpty().lowercase()
        return if (m.contains("ed25519") || m.contains("ed448") || m.contains("eddsa") || m.contains("not available")) {
            SftpErrors.KEY_ALGORITHM_UNSUPPORTED_MESSAGE
        } else {
            SftpErrors.PRIVATE_KEY_INVALID_MESSAGE
        }
    }

    /** Menjawab prompt password/keyboard-interactive dengan password; SEMUA prompt yes/no (host key) ditolak. */
    private class PasswordOnlyUserInfo(private val password: String) : UserInfo {
        override fun getPassphrase(): String? = null
        override fun getPassword(): String = password
        override fun promptPassword(message: String?): Boolean = true
        override fun promptPassphrase(message: String?): Boolean = false
        override fun promptYesNo(message: String?): Boolean = false
        override fun showMessage(message: String?) = Unit
    }

    private object NoPromptUserInfo : UserInfo {
        override fun getPassphrase(): String? = null
        override fun getPassword(): String? = null
        override fun promptPassword(message: String?): Boolean = false
        override fun promptPassphrase(message: String?): Boolean = false
        override fun promptYesNo(message: String?): Boolean = false
        override fun showMessage(message: String?) = Unit
    }
}

internal class JschSessionHandle(private val session: Session) : SftpSessionHandle {
    override fun isAlive(): Boolean = session.isConnected

    override fun openChannel(): SftpChannel {
        try {
            val ch = session.openChannel("sftp") as ChannelSftp
            ch.connect(15_000)
            ch.setFilenameEncoding("UTF-8")
            return JschSftpChannel(ch)
        } catch (e: JSchException) {
            throw SftpErrors.mapOperation(e, "/")
        } catch (e: SftpException) {
            throw SftpErrors.mapOperation(e, "/")
        }
    }

    override fun close() {
        runCatching { session.disconnect() }
    }
}

internal class JschSftpChannel(private val ch: ChannelSftp) : SftpChannel {

    override fun isAlive(): Boolean = ch.isConnected && !ch.isClosed

    private inline fun <T> op(path: String, block: () -> T): T = try {
        block()
    } catch (e: SftpException) {
        throw SftpErrors.mapOperation(e, path)
    } catch (e: JSchException) {
        throw SftpErrors.mapOperation(e, path)
    }

    override fun list(path: String): List<SftpEntry> = op(path) {
        val raw = ArrayList<ChannelSftp.LsEntry>()
        ch.ls(quoteSftpPath(path)) { entry ->
            raw.add(entry)
            ChannelSftp.LsEntrySelector.CONTINUE
        }
        val parent = if (path.endsWith("/")) path else "$path/"
        var statBudget = MAX_SYMLINK_TARGET_STATS
        raw.filter { EntryNames.isSafeListedName(it.filename) }.map { e ->
            val a = e.attrs
            if (a.isLink) {
                // `ls` memberi lstat (isLink akurat). Target di-stat HANYA untuk symlink, dengan anggaran per
                // listing: folder berisi ribuan symlink tidak boleh jadi ribuan round-trip. Di luar anggaran,
                // target dianggap tak diketahui (tampil sebagai file-link; tetap ber-badge, tak pernah ditelusuri).
                // Symlink rusak/dangling/loop (`a -> a`) -> stat gagal -> target null, aman. Target tak diketahui
                // (di luar anggaran, atau gagal) dilaporkan size = -1 dan isDirectory = false: UI menampilkan
                // "\u2014" (bukan "0 B"); jenis target (file/folder) memang tidak diketahui, tapi link tak pernah ditelusuri.
                val target = if (statBudget > 0) {
                    statBudget--
                    try {
                        ch.stat(quoteSftpPath(parent + e.filename))
                    } catch (_: SftpException) {
                        null
                    }
                } else {
                    null
                }
                SftpEntry(
                    name = e.filename,
                    isDirectory = target?.isDir == true,
                    isSymlink = true,
                    size = target?.size ?: -1L,
                    lastModified = epochMillis((target ?: a).mTime)
                )
            } else {
                a.toEntry(e.filename, false)
            }
        }
    }

    override fun stat(path: String): SftpEntry? {
        val name = path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }
        return try {
            ch.stat(quoteSftpPath(path)).toEntry(name, false)
        } catch (e: SftpException) {
            if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw SftpErrors.mapOperation(e, path)
            try {
                ch.lstat(quoteSftpPath(path)).toEntry(name, true)
            } catch (e2: SftpException) {
                if (e2.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw SftpErrors.mapOperation(e2, path)
            } catch (e2: JSchException) {
                throw SftpErrors.mapOperation(e2, path)
            }
        } catch (e: JSchException) {
            throw SftpErrors.mapOperation(e, path)
        }
    }

    // ChannelSftp.mkdir (jsch 2.x) TIDAK meng-unquote glob: path dikirim apa adanya ke server. Jangan di-quote.
    override fun mkdir(path: String) = op(path) { ch.mkdir(path) }
    override fun deleteFile(path: String) = op(path) { ch.rm(quoteSftpPath(path)) }
    override fun removeDir(path: String) = op(path) { ch.rmdir(quoteSftpPath(path)) }
    override fun rename(oldPath: String, newPath: String) =
        op(oldPath) { ch.rename(quoteSftpPath(oldPath), quoteSftpPath(newPath)) }

    override fun openRead(path: String): InputStream = op(path) { ch.get(quoteSftpPath(path)) }

    override fun openWrite(path: String, overwrite: Boolean): OutputStream {
        if (!overwrite && stat(path) != null) throw FileAlreadyExistsException(path)
        return op(path) { ch.put(quoteSftpPath(path), ChannelSftp.OVERWRITE) }
    }

    override fun size(path: String): Long =
        stat(path)?.size ?: throw FileNotFoundException("File tidak ditemukan: $path")

    // ChannelSftp.realpath (jsch 2.28.9) TIDAK meng-unquote glob (diverifikasi dari bytecode: hanya
    // remoteAbsolutePath + SSH_FXP_REALPATH), jadi path dikirim apa adanya, JANGAN di-quote (sama seperti mkdir).
    override fun realpath(path: String): String? = try {
        ch.realpath(path)
    } catch (_: SftpException) {
        null
    } catch (_: JSchException) {
        null
    }

    override fun home(): String? = try {
        ch.getHome()
    } catch (_: Exception) {
        null
    }

    override fun close() {
        runCatching { ch.disconnect() }
    }

    private fun SftpATTRS.toEntry(name: String, symlink: Boolean) = SftpEntry(
        name = name,
        isDirectory = isDir,
        isSymlink = symlink || isLink,
        size = size,
        lastModified = epochMillis(mTime)
    )
}

/** Batas stat target symlink per satu listing folder (lihat [JschSftpChannel.list]). */
internal const val MAX_SYMLINK_TARGET_STATS = 128

/** mtime SFTP v3 adalah uint32 detik; JSch mengembalikan Int bertanda. */
internal fun epochMillis(mTimeSeconds: Int): Long = (mTimeSeconds.toLong() and 0xFFFFFFFFL) * 1000L
