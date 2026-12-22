package com.wantox86.kangfilex.domain.open

import java.io.File
import java.util.UUID

/**
 * Folder cache khusus untuk file yang dibuka lewat aplikasi lain. Tiap unduhan memakai subfolder acak
 * (nama asli dipertahankan agar aplikasi tujuan melihat ekstensi yang benar, tanpa tabrakan antar-file).
 */
class OpenCache(
    private val root: File,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    /** Path folder unik baru untuk satu file; folder dibuat. Nama disaring dari pemisah path. */
    fun newTarget(displayName: String): File {
        val dir = File(root, UUID.randomUUID().toString())
        check(dir.mkdirs() || dir.isDirectory) { "Gagal membuat folder cache" }
        return File(dir, safeName(displayName))
    }

    /** Hapus subfolder yang terakhir diubah lebih lama dari TTL. Mengembalikan jumlah folder terhapus. */
    fun purgeStale(): Int {
        val children = root.listFiles() ?: return 0
        val limit = clock() - ttlMillis
        var removed = 0
        for (child in children) {
            if (child.lastModified() < limit && child.deleteRecursively()) removed++
        }
        return removed
    }

    /** Hapus folder unduhan milik [target] (best-effort), mis. saat batal/gagal. */
    fun discard(target: File) {
        val dir = target.parentFile ?: return
        if (dir.parentFile?.canonicalPath == root.canonicalPath) dir.deleteRecursively()
    }

    companion object {
        const val DEFAULT_TTL_MILLIS: Long = 24L * 60 * 60 * 1000

        fun safeName(displayName: String): String {
            val cleaned = displayName.replace('/', '_').replace('\\', '_').replace('\u0000', '_').trim()
            return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "file" else cleaned.take(200)
        }
    }
}
