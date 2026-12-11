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
    val childFileCount: Int? = null,
    /**
     * Identitas folder/file dari server bila tersedia (SMB FileId); `0` = tidak diketahui. `-1` (0xFFFF...) juga
     * dianggap "tidak diketahui" oleh [hasKnownFileId]. Catatan: server dengan inode tak unik antar-volume bisa
     * memberi ID sama untuk entri berbeda; dipakai hanya sebagai penjaga fail-safe (false positive = menolak).
     */
    val fileId: Long = 0L
) {
    val hasKnownFileId: Boolean get() = fileId != 0L && fileId != -1L
}
