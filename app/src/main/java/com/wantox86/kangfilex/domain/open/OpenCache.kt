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

    /** Catat pemakaian [file] (dibuka/dibagikan/dibaca aplikasi lain) sehingga TTL dihitung ulang dari sekarang. */
    fun touch(file: File) {
        val dir = file.parentFile ?: return
        if (dir.parentFile?.canonicalPath == root.canonicalPath) dir.setLastModified(clock())
    }

    /**
     * Hapus subfolder yang terakhir DIPAKAI lebih lama dari TTL. Waktu pakai = mtime folder (saat unduhan selesai,
     * lalu diperbarui [touch]). Mengembalikan jumlah folder terhapus.
     */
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
        /** Nama folder di bawah `cacheDir` (harus sama dengan `res/xml/file_paths.xml`). */
        const val DIR_NAME = "open"
        private const val URI_ROOT_NAME = "open_cache"

        /** File cache yang dirujuk segmen URI FileProvider, atau `null` bila bukan milik folder cache ini. */
        fun cachedFileFor(root: File, pathSegments: List<String>): File? {
            if (pathSegments.size != 3 || pathSegments[0] != URI_ROOT_NAME) return null
            if (pathSegments.any { it == ".." }) return null
            return File(File(root, pathSegments[1]), pathSegments[2])
        }

        const val DEFAULT_TTL_MILLIS: Long = 24L * 60 * 60 * 1000

        const val MAX_NAME_BYTES = 200
        private const val MAX_EXT_BYTES = 32

        /** Nama aman: tanpa pemisah path/karakter kontrol, maks [MAX_NAME_BYTES] byte UTF-8, ekstensi dipertahankan. */
        fun safeName(displayName: String): String {
            val sb = StringBuilder()
            displayName.codePoints().forEach { cp ->
                val bad = cp == '/'.code || cp == '\\'.code || Character.isISOControl(cp) ||
                    Character.getType(cp) == Character.FORMAT.toInt() ||
                    cp == 0x2028 || cp == 0x2029 ||
                    // Surrogate tunggal: di UTF-8 jadi byte yang tak sesuai hitungan panjang nama.
                    Character.getType(cp) == Character.SURROGATE.toInt()
                sb.appendCodePoint(if (bad) '_'.code else cp)
            }
            val cleaned = sb.toString().trim()
            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return "file"
            if (utf8Len(cleaned) <= MAX_NAME_BYTES) return cleaned
            val dot = cleaned.lastIndexOf('.')
            var ext = if (dot > 0) cleaned.substring(dot) else ""
            if (utf8Len(ext) > MAX_EXT_BYTES) ext = ""
            val base = cleaned.substring(0, cleaned.length - ext.length)
            val budget = MAX_NAME_BYTES - utf8Len(ext)
            val out = StringBuilder()
            var used = 0
            var i = 0
            while (i < base.length) {
                val cp = base.codePointAt(i)
                val n = utf8Len(String(Character.toChars(cp)))
                if (used + n > budget) break
                out.appendCodePoint(cp)
                used += n
                i += Character.charCount(cp)
            }
            val result = out.toString().trimEnd() + ext
            return if (result.isEmpty() || result == ext && ext.isEmpty()) "file" else result
        }

        private fun utf8Len(s: String) = s.toByteArray(Charsets.UTF_8).size
    }
}
