package com.wantox86.kangfilex.domain.vfs

import java.io.IOException

/**
 * Batas pengaman untuk operasi rekursif (listing/salin/pindah/hapus). Symlink tidak pernah ditelusuri, jadi
 * kedalaman normal jauh di bawah batas ini; batas hanya menghentikan struktur patologis (bind-mount melingkar,
 * hardlink direktori, server nakal) dengan galat jelas, bukan StackOverflow/OOM.
 */
object RecursionLimits {
    const val MAX_DEPTH: Int = 64

    /**
     * Pass perencanaan TANPA menghapus apa pun: telusuri subfolder (bukan symlink) dan lempar
     * [RecursionDepthExceededException] bila kedalaman melewati [MAX_DEPTH]. Dipanggil sebelum hapus rekursif supaya
     * struktur terlalu dalam gagal di awal, bukan setelah sebagian isi terhapus (state parsial).
     */
    fun <T> verifyDepth(node: T, depth: Int = 0, subdirs: (T) -> List<T>) {
        if (depth >= MAX_DEPTH) throw RecursionDepthExceededException()
        for (child in subdirs(node)) verifyDepth(child, depth + 1, subdirs)
    }
}

class RecursionDepthExceededException(
    val maxDepth: Int = RecursionLimits.MAX_DEPTH
) : IOException(
    "Struktur folder terlalu dalam (lebih dari $maxDepth tingkat) atau berputar; operasi dihentikan demi keamanan"
)
