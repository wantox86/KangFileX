package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.model.ServerConfig
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

data class SmbEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    /** Reparse point bertag SYMLINK/MOUNT_POINT (junction). Default `false`. */
    val isSymlink: Boolean = false
)

/**
 * Satu sesi ke satu DiskShare.
 * Path SELALU relatif terhadap root share, memakai '/' sebagai pemisah, tanpa leading slash ("" = root share).
 */
interface SmbShareSession : Closeable {
    val isConnected: Boolean
    fun list(path: String): List<SmbEntry>
    fun openRead(path: String): InputStream
    fun openWrite(path: String, overwrite: Boolean): OutputStream
    fun mkdir(path: String)
    fun delete(path: String, recursive: Boolean)
    fun rename(oldPath: String, newPath: String)
    fun exists(path: String): Boolean
    fun isDirectory(path: String): Boolean
}

fun interface SmbSessionConnector {
    fun connect(config: ServerConfig, secret: String?): SmbShareSession
}
