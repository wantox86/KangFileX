package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.VfsFile

enum class TransferOperation {
    COPY,
    MOVE
}

enum class ConflictAction {
    OVERWRITE,
    SKIP,
    AUTO_RENAME
}

data class ConflictDecision(
    val action: ConflictAction,
    val applyToAll: Boolean = false
)

data class ConflictInfo(
    val sourceFile: VfsFile,
    val destPath: String,
    val existingDest: VfsFile?
)

data class TransferProgress(
    val jobId: String,
    val operation: TransferOperation,
    val currentFileName: String,
    val filesCompleted: Int,
    val totalFiles: Int,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long
)

data class TransferRequest(
    val jobId: String,
    val operation: TransferOperation,
    val sources: List<VfsFile>,
    val destDirPath: String,
    val destProviderId: String? = null
)

data class TransferResult(
    val filesTransferred: Int,
    val filesSkipped: Int,
    val bytesTransferred: Long,
    val errors: List<String>,
    /** Jumlah symlink yang dilewati (tidak ditelusuri/disalin/dihapus); TIDAK ikut [filesSkipped] maupun [errors]. */
    val symlinksSkipped: Int = 0,
    /** Contoh nama symlink yang dilewati (tersanitasi, dibatasi [MAX_SKIPPED_SYMLINK_NAMES]). */
    val skippedSymlinkNames: List<String> = emptyList()
) {
    companion object {
        const val MAX_SKIPPED_SYMLINK_NAMES = 20
    }
}

class TransferException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)
