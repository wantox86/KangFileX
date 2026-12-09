package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.vfs.RecursionDepthExceededException
import com.wantox86.kangfilex.domain.vfs.RecursionLimits
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Orkestrasi hapus SMB yang AMAN terhadap symlink/junction, di atas primitif [SmbShareSession]
 * (`list`, `delete(path, recursive = false)`, `deleteLink`). Dipisah dari smbj supaya bisa diuji dengan fake.
 *
 * Latar belakang (smbj 0.13.0, diverifikasi dari bytecode `DiskShare`): `folderExists`/`fileExists`/`rm`/`rmdir`
 * membuka entri TANPA `FILE_OPEN_REPARSE_POINT`, sehingga pada server Windows reparse point DIIKUTI dan yang
 * terhapus adalah isi/target-nya, bukan link. Karena itu entri root yang dipilih user diperiksa dulu lewat
 * atribut listing induknya (sumber yang sama dengan `isSymlink`), dan hapus rekursif TIDAK pernah menelusuri link.
 *
 * Keterbatasan: deteksi reparse hanya efektif pada server Windows. Samba/Linux menyelesaikan symlink di sisi
 * server (listing melaporkan target, bukan link), jadi tak ada yang bisa dideteksi dari sisi klien.
 */
internal object SmbDeletePlanner {

    fun delete(session: SmbShareSession, path: String, recursive: Boolean) {
        val entry = lookup(session, path) ?: throw FileNotFoundException("File atau folder tidak ditemukan: /$path")
        when {
            entry.isSymlink && entry.isDirectory -> throw IOException(
                "'${entry.name}' adalah symlink/junction folder; tidak dihapus dari sini karena bisa menghapus isi " +
                    "targetnya. Hapus link itu langsung di server"
            )
            // Link bertipe file: dihapus sebagai LINK (tanpa mengikuti target).
            entry.isSymlink -> session.deleteLink(path)
            !entry.isDirectory -> session.delete(path, recursive = false)
            !recursive -> session.delete(path, recursive = false)
            else -> {
                // Pass perencanaan TANPA menghapus: galat "berisi junction"/"terlalu dalam" muncul sebelum ada
                // yang terhapus (hindari state parsial).
                scan(session, path, depth = 0)
                deleteTree(session, path)
            }
        }
    }

    /** Entri [path] dari listing induknya (nama persis, lalu tak peka huruf bila unik); `null` bila tak ada. */
    private fun lookup(session: SmbShareSession, path: String): SmbEntry? {
        val idx = path.lastIndexOf('/')
        val parent = if (idx < 0) "" else path.substring(0, idx)
        val name = path.substring(idx + 1)
        val siblings = session.list(parent)
        siblings.firstOrNull { it.name == name }?.let { return it }
        val ci = siblings.filter { it.name.equals(name, ignoreCase = true) }
        return ci.singleOrNull()
    }

    private fun childPath(path: String, name: String) = if (path.isEmpty()) name else "$path/$name"

    private fun scan(session: SmbShareSession, path: String, depth: Int) {
        if (depth >= RecursionLimits.MAX_DEPTH) throw RecursionDepthExceededException()
        for (child in session.list(path)) {
            when {
                child.isSymlink && child.isDirectory -> throw IOException(
                    "Folder berisi symlink/junction '${child.name}' yang tidak dihapus demi keamanan; " +
                        "hapus link itu di server dulu. Tidak ada yang dihapus"
                )
                child.isDirectory -> scan(session, childPath(path, child.name), depth + 1)
            }
        }
    }

    private fun deleteTree(session: SmbShareSession, path: String) {
        for (child in session.list(path)) {
            val p = childPath(path, child.name)
            when {
                child.isSymlink && child.isDirectory ->
                    throw IOException("Folder berisi symlink/junction '${child.name}' yang tidak dihapus demi keamanan")
                child.isSymlink -> session.deleteLink(p)
                child.isDirectory -> deleteTree(session, p)
                else -> session.delete(p, recursive = false)
            }
        }
        session.delete(path, recursive = false)
    }
}
