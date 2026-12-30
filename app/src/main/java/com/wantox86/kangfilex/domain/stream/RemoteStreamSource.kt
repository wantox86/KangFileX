package com.wantox86.kangfilex.domain.stream

import com.wantox86.kangfilex.domain.thumbnail.RemoteFile
import java.io.IOException

/** Sumber file server yang bisa dibaca acak untuk streaming. */
interface RemoteStreamSource {
    /** Blocking. Semua berkas dari sumber yang sama berbagi satu koneksi; [RemoteFile.close] idempoten. */
    @Throws(IOException::class)
    fun openStream(path: String): RemoteFile

    /** true setelah server diputus/diubah/dihapus: semua stream sumber ini harus berhenti. */
    val streamsClosed: Boolean

    /** [listener] dipanggil sekali saat sumber ditutup (langsung, bila sudah tertutup). */
    fun addStreamsClosedListener(listener: () -> Unit)
}
