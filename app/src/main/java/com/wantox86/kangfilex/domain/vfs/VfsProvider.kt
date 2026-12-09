package com.wantox86.kangfilex.domain.vfs

import com.wantox86.kangfilex.domain.model.VfsFile
import java.io.InputStream
import java.io.OutputStream

interface VfsProvider {
    val providerId: String
    suspend fun connect(): Result<Unit>
    suspend fun disconnect()
    suspend fun isConnected(): Boolean
    suspend fun listFiles(path: String): Result<List<VfsFile>>
    suspend fun openInputStream(path: String): InputStream
    suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream
    suspend fun createDirectory(path: String): Result<Unit>
    suspend fun delete(path: String, recursive: Boolean): Result<Unit>
    suspend fun rename(oldPath: String, newPath: String): Result<Unit>
    suspend fun exists(path: String): Boolean

    /**
     * Bentuk kanonis [path] (symlink diselesaikan) untuk deteksi loop/self-copy. Default: path apa adanya;
     * provider lokal menimpa dengan `File.canonicalPath`. Jangan melempar galat; bila gagal kembalikan [path].
     */
    suspend fun canonicalPath(path: String): String = path

    /**
     * Hitungan anak langsung folder (folder, file) untuk metadata UI, atau `null` bila tidak didukung/tak terbaca.
     * Sengaja terpisah dari [listFiles] agar listing awal tidak diblok oleh N kali listing subfolder.
     */
    suspend fun countChildren(path: String): Pair<Int, Int>? = null
}
