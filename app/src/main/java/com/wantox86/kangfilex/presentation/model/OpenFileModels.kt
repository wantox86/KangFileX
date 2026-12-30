package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.open.OpenRequest

/** Dialog yang terkait alur "ketuk file = buka dengan aplikasi lain" (KF-37). */
sealed interface OpenFileUiState {
    data class ConfirmLarge(val file: VfsFile) : OpenFileUiState

    /** Video di server yang bisa di-stream: putar langsung atau unduh dulu. */
    data class ChooseStream(val file: VfsFile) : OpenFileUiState

    /** Menyambung dan memeriksa berkas sebelum player diluncurkan. */
    data class PreparingStream(val fileName: String) : OpenFileUiState

    /** [totalBytes] < 0 = ukuran tak diketahui (progres tak tentu). */
    data class Downloading(val fileName: String, val bytesDone: Long, val totalBytes: Long) : OpenFileUiState

    data class NoApp(val request: OpenRequest) : OpenFileUiState
}
