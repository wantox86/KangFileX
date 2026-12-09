package com.wantox86.kangfilex.domain.vfs

/**
 * Validasi nama entri yang datang dari server/provider yang TIDAK dipercaya (SFTP/FTP/SMB).
 * Mencegah nama seperti `../../x` atau `a/b` dipakai sebagai komponen path tujuan (path traversal).
 */
object EntryNames {

    /** Aman dipakai sebagai SATU komponen path: tidak kosong, bukan `.`/`..`, tanpa `/` dan NUL. */
    fun isSafeComponent(name: String): Boolean {
        if (name.isEmpty() || name == "." || name == "..") return false
        for (c in name) {
            if (c == '/' || c == '\u0000') return false
        }
        return true
    }

    /**
     * Lebih ketat untuk listing SFTP: selain [isSafeComponent], menolak karakter kontrol C0/C1 (termasuk
     * DEL). Nama sebenarnya tidak diubah; tampilan diurus `DisplayNames.safe`.
     */
    fun isSafeListedName(name: String): Boolean {
        if (!isSafeComponent(name)) return false
        for (c in name) {
            if (c < ' ' || c in '\u007F'..'\u009F') return false
        }
        return true
    }
}
