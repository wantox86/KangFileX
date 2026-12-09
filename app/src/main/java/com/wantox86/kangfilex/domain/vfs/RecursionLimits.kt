package com.wantox86.kangfilex.domain.vfs

import java.io.IOException

/**
 * Batas pengaman untuk operasi rekursif (listing/salin/pindah/hapus). Symlink tidak pernah ditelusuri, jadi
 * kedalaman normal jauh di bawah batas ini; batas hanya menghentikan struktur patologis (bind-mount melingkar,
 * hardlink direktori, server nakal) dengan galat jelas, bukan StackOverflow/OOM.
 */
object RecursionLimits {
    const val MAX_DEPTH: Int = 64
}

class RecursionDepthExceededException(
    val maxDepth: Int = RecursionLimits.MAX_DEPTH
) : IOException(
    "Struktur folder terlalu dalam (lebih dari $maxDepth tingkat) atau berputar; operasi dihentikan demi keamanan"
)
