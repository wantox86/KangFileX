package com.wantox86.kangfilex.service

/**
 * Helper murni untuk intent notifikasi hasil transfer agar logika validasi dan
 * pemetaan request code dapat diuji di JVM tanpa ketergantungan kelas Android.
 */
object TransferNotificationIntents {

    const val EXTRA_TRANSFER_JOB_ID = "com.wantox86.kangfilex.extra.TRANSFER_JOB_ID"

    private const val MAX_JOB_ID_LENGTH = 64

    /**
     * Menghasilkan request code PendingIntent yang deterministik dan selalu
     * positif besar (rentang 0x40000000..0x7FFFFFFF) sehingga tidak bertabrakan dengan
     * request code konstan (seperti 101/102) maupun menimpa notifikasi hasil dari job lain.
     */
    fun requestCodeForJob(jobId: String): Int =
        0x40000000 or (jobId.hashCode() and 0x3FFFFFFF)

    /**
     * Memvalidasi nilai extra jobId yang diterima Activity (termasuk kemungkinan dari
     * intent eksternal karena MainActivity bersifat exported). Mengembalikan null jika
     * kosong, melebihi 64 karakter, atau memuat karakter di luar `[A-Za-z0-9._-]`.
     */
    fun parseJobId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        if (raw.length > MAX_JOB_ID_LENGTH) return null
        if (!raw.all(::isAllowedJobIdChar)) return null
        return raw
    }

    /**
     * Menentukan jobId yang perlu dibuka dialog detailnya dari extra intent.
     * Mengembalikan null saat Activity sedang di-recreate (misalnya rotasi layar)
     * agar extra yang sama tidak diproses ulang.
     */
    fun jobIdToOpen(rawExtra: String?, isRecreated: Boolean): String? =
        if (isRecreated) null else parseJobId(rawExtra)

    private fun isAllowedJobIdChar(ch: Char): Boolean =
        ch in 'A'..'Z' ||
            ch in 'a'..'z' ||
            ch in '0'..'9' ||
            ch == '.' ||
            ch == '_' ||
            ch == '-'
}
