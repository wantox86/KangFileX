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
     * Seperti [exists] tetapi galat jaringan/IO DILEMPAR (bukan diam-diam `false`). Dipakai penjaga keamanan agar
     * galat jaringan terbaca "tak terverifikasi" (fail-closed), bukan "tidak ada". Default: [exists].
     */
    suspend fun existsStrict(path: String): Boolean = exists(path)

    /**
     * Bentuk kanonis [path] (symlink diselesaikan) untuk deteksi loop/self-copy, atau `null` bila provider TIDAK
     * bisa memastikannya (default; mis. FTP/SMB, atau `realpath` SFTP gagal). `null` BUKAN berarti "path sudah
     * kanonis": pemanggil yang membutuhkan kepastian harus memakai pengaman lain (lihat TransferEngine: tolak MOVE
     * folder bila tujuan dicapai lewat entri symlink). Tidak boleh melempar galat selain pembatalan coroutine.
     */
    suspend fun canonicalPathOrNull(path: String): String? = null

    /** Bentuk kanonis [path], atau [path] apa adanya bila tak diketahui (lihat [canonicalPathOrNull]). */
    suspend fun canonicalPath(path: String): String = canonicalPathOrNull(path) ?: path

    /**
     * `true` bila [canonicalPathOrNull] murah (tanpa round-trip jaringan, mis. lokal) sehingga boleh dipanggil per
     * folder saat perencanaan transfer untuk deteksi siklus. Provider jaringan (SFTP `realpath`) hanya dipanggil
     * beberapa kali per transfer (guard tujuan/sumber dan invarian hapus), tidak per folder.
     */
    val canonicalPathIsCheap: Boolean get() = false

    /** `true` bila provider membandingkan nama tanpa memedulikan huruf besar/kecil (mis. SMB/Windows). */
    val caseInsensitive: Boolean get() = false

    /**
     * Hitungan anak langsung folder (folder, file) untuk metadata UI, atau `null` bila tidak didukung/tak terbaca.
     * Sengaja terpisah dari [listFiles] agar listing awal tidak diblok oleh N kali listing subfolder.
     */
    suspend fun countChildren(path: String): Pair<Int, Int>? = null

    /** `true` bila [countChildren] bisa menghasilkan nilai; `false` (default) = UI tak perlu menjadwalkan hitungan. */
    val supportsChildCounts: Boolean get() = false

    /**
     * Memutus paksa operasi blocking yang sedang berjalan pada koneksi bersama provider (mis. kontrol FTP
     * yang menunggu server mati). Dipakai batas waktu cleanup agar thread blocking cepat gagal dan lock internal
     * terlepas. Aman dipanggil dari thread mana pun, tanpa menunggu server. Operasi berikutnya membuka koneksi
     * baru. Default: tidak melakukan apa-apa.
     */
    fun abortInFlightOperations() {}
}
