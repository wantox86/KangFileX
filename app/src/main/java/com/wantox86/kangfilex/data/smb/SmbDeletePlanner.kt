package com.wantox86.kangfilex.data.smb

import com.wantox86.kangfilex.domain.transfer.TransferFailureMessages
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
 * Keterbatasan (SMB/Samba symlink): deteksi reparse hanya efektif pada server Windows. Samba/Linux menyelesaikan
 * symlink di sisi server (listing melaporkan target, bukan link), jadi symlink-ke-folder tampil sebagai folder
 * biasa dan penelusuran menghapus isi TARGET. Mitigasi yang murah: [scan] menolak bila satu folder (FileId sama)
 * muncul dua kali dalam pohon (symlink ke folder di dalam pohon yang sama / loop). FileId folder saudara (induk yang sama) ikut dibandingkan, jadi `tree/lnk -> ../saudara` terdeteksi,
 * begitu juga root yang dipilih yang ITU SENDIRI alias saudara (`L -> S`, hapus `L`: ditolak). Konsekuensi: menghapus
 * folder asli `S` ketika ada link saudara `L -> S` juga ditolak (tak bisa dibedakan dari klien). FileId tak unik pada
 * server tertentu (inode antar-volume) bisa memicu penolakan palsu (fail-safe). Symlink ke
 * folder di tempat LAIN (bukan saudara) tidak bisa dideteksi andal dari klien (identitas target tak terlihat); UI memberi peringatan
 * eksplisit untuk hapus folder di server SMB.
 */
internal object SmbDeletePlanner {

    fun delete(session: SmbShareSession, path: String, recursive: Boolean) {
        val siblings = ArrayList<SmbEntry>()
        val entry = lookup(session, path, siblings) ?: throw FileNotFoundException("File atau folder tidak ditemukan: /$path")
        when {
            entry.isSymlink && entry.isDirectory -> throw IOException(
                "'${shown(entry.name)}' adalah symlink/junction folder; tidak dihapus dari sini karena bisa menghapus isi " +
                    "targetnya. Hapus link itu langsung di server"
            )
            // Link bertipe file: dihapus sebagai LINK (tanpa mengikuti target).
            entry.isSymlink -> session.deleteLink(path)
            !entry.isDirectory -> session.deleteFile(path)
            !recursive -> session.deleteDir(path)
            else -> {
                // Pass perencanaan TANPA menghapus: galat "berisi junction"/"terlalu dalam" muncul sebelum ada
                // yang terhapus (hindari state parsial).
                // Identitas folder saudara (induk yang sama) ikut dicatat: symlink di dalam pohon yang menunjuk ke
                // folder saudara (kasus umum `tree/lnk -> ../outside`) tampil di Samba sebagai folder biasa dengan
                // FileId target, jadi terdeteksi sebagai duplikat tanpa biaya listing tambahan.
                val ids = HashMap<Long, String>()
                for (sib in siblings) {
                    if (!sib.isDirectory || !knownId(sib.fileId) || sib === entry) continue
                    // Root yang dipilih ITU SENDIRI bisa alias folder saudara (Samba `L -> S`: L tampil sebagai folder
                    // biasa ber-FileId S). Tanpa pemeriksaan ini, scan(L) lolos dan deleteTree(L) menghapus isi S.
                    if (knownId(entry.fileId) && sib.fileId == entry.fileId) throw IOException(
                        "Folder '${shown(entry.name)}' tampak sama dengan folder saudara '${shown(sib.name)}' " +
                            "(kemungkinan salah satunya symlink yang diselesaikan server, atau server memberi ID tak unik); " +
                            "tidak ada yang dihapus demi keamanan. Hapus link-nya langsung di server, atau hapus isi folder " +
                            "per subfolder"
                    )
                    ids[sib.fileId] = childPathOf(path, sib.name)
                }
                if (knownId(entry.fileId)) ids[entry.fileId] = path
                scan(session, path, depth = 0, seenIds = ids)
                deleteTree(session, path)
            }
        }
    }

    /** Entri [path] dari listing induknya (nama persis, lalu tak peka huruf bila unik); `null` bila tak ada. */
    private fun lookup(session: SmbShareSession, path: String, siblingsOut: MutableList<SmbEntry>? = null): SmbEntry? {
        val idx = path.lastIndexOf('/')
        val parent = if (idx < 0) "" else path.substring(0, idx)
        val name = path.substring(idx + 1)
        val siblings = session.list(parent)
        siblingsOut?.addAll(siblings)
        siblings.firstOrNull { it.name == name }?.let { return it }
        val ci = siblings.filter { it.name.equals(name, ignoreCase = true) }
        return ci.singleOrNull()
    }

    /** Path saudara di induk yang sama dengan [path]. */
    private fun childPathOf(path: String, siblingName: String): String {
        val idx = path.lastIndexOf('/')
        return if (idx < 0) siblingName else path.substring(0, idx + 1) + siblingName
    }

    /** FileId `0` dan `-1` (0xFFFF...) = "tak diketahui" (bukan identitas): jangan dipakai membandingkan. */
    private fun knownId(id: Long): Boolean = id != 0L && id != -1L

    private fun childPath(path: String, name: String) = if (path.isEmpty()) name else "$path/$name"

    private fun shown(name: String): String =
        TransferFailureMessages.truncateName(TransferFailureMessages.sanitize(name))

    private fun scan(session: SmbShareSession, path: String, depth: Int, seenIds: MutableMap<Long, String>) {
        if (depth >= RecursionLimits.MAX_DEPTH) throw RecursionDepthExceededException()
        for (child in session.list(path)) {
            when {
                child.isSymlink && child.isDirectory -> throw IOException(
                    "Folder berisi symlink/junction '${shown(child.name)}' yang tidak dihapus demi keamanan; " +
                        "hapus link itu di server dulu. Tidak ada yang dihapus"
                )
                child.isDirectory -> {
                    // Dua path dengan FileId folder yang sama = symlink/hardlink-dir yang diselesaikan server
                    // (Samba): fail-safe, jangan telusuri (bisa menghapus isi target dua kali / di luar maksud).
                    if (knownId(child.fileId)) {
                        val earlier = seenIds.put(child.fileId, childPath(path, child.name))
                        if (earlier != null) throw IOException(
                            "Folder '${shown(child.name)}' tampak sama dengan folder lain di dalam pohon ini " +
                                "(kemungkinan symlink yang diselesaikan server; bisa juga menunjuk ke folder saudara di luar pohon); " +
                                "tidak ada yang dihapus demi keamanan. Bila server ini memberi ID tak unik (bukan symlink), " +
                                "hapus per subfolder atau lewat server"
                        )
                    }
                    scan(session, childPath(path, child.name), depth + 1, seenIds)
                }
            }
        }
    }

    private fun deleteTree(session: SmbShareSession, path: String) {
        for (child in session.list(path)) {
            val p = childPath(path, child.name)
            when {
                child.isSymlink && child.isDirectory ->
                    throw IOException(
                        "Folder berisi symlink/junction '${shown(child.name)}' yang tidak dihapus demi keamanan " +
                            "(muncul di tengah penghapusan; sebagian isi mungkin sudah terhapus, periksa folder ini)"
                    )
                child.isSymlink -> session.deleteLink(p)
                child.isDirectory -> deleteTree(session, p)
                else -> session.deleteFile(p)
            }
        }
        session.deleteDir(path)
    }
}
