package com.wantox86.kangfilex.domain.model

data class VfsFile(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    /** Ukuran byte. Untuk symlink yang targetnya tak diketahui (mis. di luar anggaran stat SFTP) bernilai `-1`. */
    val size: Long,
    val lastModified: Long,
    val providerId: String,
    val isSymlink: Boolean = false,
    val childDirCount: Int? = null,
    val childFileCount: Int? = null
)
