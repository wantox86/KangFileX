package com.wantox86.kangfilex.domain.vfs

import java.io.IOException

/**
 * Upload selesai tapi keberadaan/ukuran file tidak dapat dibuktikan; tidak ada yang pasti parsial,
 * jadi pemanggil TIDAK boleh menghapus berkas tujuan.
 */
class UploadUnverifiedException(
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)
