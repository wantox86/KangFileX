package com.wantox86.kangfilex.service

import com.wantox86.kangfilex.data.transfer.TransferOutcome
import com.wantox86.kangfilex.data.transfer.TransferOutcomeTexts

/**
 * Helper murni untuk intent notifikasi hasil transfer agar logika validasi dan
 * pemetaan request code dapat diuji di JVM tanpa ketergantungan kelas Android.
 */
object TransferNotificationIntents {

    const val EXTRA_TRANSFER_JOB_ID = "com.wantox86.kangfilex.extra.TRANSFER_JOB_ID"

    /** True bila job punya laporan Detail; dipasang di extras notifikasi dan Intent tap-nya. */
    const val EXTRA_HAS_REPORT = "com.wantox86.kangfilex.extra.HAS_REPORT"

    private const val MAX_JOB_ID_LENGTH = 64

    /** Skema URI pembeda Intent notifikasi hasil per job. */
    const val JOB_URI_SCHEME = "kangfilex-job"

    /**
     * Menghasilkan request code PendingIntent yang deterministik dan selalu
     * positif besar (rentang 0x40000000..0x7FFFFFFF) sehingga tidak bertabrakan dengan
     * request code konstan (seperti 101/102). Hash 30-bit TIDAK menjamin keunikan antar job;
     * keunikan PendingIntent dijamin oleh `Intent.data` ([jobUriString]) karena
     * `Intent.filterEquals` mengabaikan extras tetapi membandingkan data.
     */
    fun requestCodeForJob(jobId: String): Int =
        0x40000000 or (jobId.hashCode() and 0x3FFFFFFF)

    /**
     * String URI `kangfilex-job:<jobId>` (setara `Uri.fromParts(JOB_URI_SCHEME, jobId, null)`)
     * yang dipasang sebagai `Intent.data` agar dua job berbeda tidak pernah `filterEquals`.
     * Mengembalikan null bila [jobId] tidak lolos [parseJobId] (karakter hanya `[A-Za-z0-9._-]`
     * sehingga aman sebagai scheme-specific part tanpa encoding).
     */
    fun jobUriString(jobId: String): String? =
        parseJobId(jobId)?.let { "$JOB_URI_SCHEME:$it" }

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
     * Mengembalikan null saat Activity sedang di-recreate (misalnya rotasi layar) atau dibuka
     * lagi dari Recents (Intent lama beserta extra-nya diputar ulang oleh sistem), agar extra
     * yang sama tidak diproses ulang.
     */
    fun jobIdToOpen(rawExtra: String?, isRecreated: Boolean, fromHistory: Boolean = false): String? =
        if (isRecreated || fromHistory) null else parseJobId(rawExtra)

    fun hasReport(outcome: TransferOutcome): Boolean = TransferOutcomeTexts.report(outcome) != null

    /**
     * Tindakan saat notifikasi hasil di-tap. Detail hanya dibuka bila memang pernah ada laporan
     * (sukses/batal bersih cukup membuka aplikasi), sedangkan ringkasan yatim selalu dibereskan.
     */
    fun handleResultTap(
        jobId: String,
        hasReport: Boolean,
        openDetail: (String) -> Unit,
        dismissOrphanSummary: (String) -> Unit
    ) {
        if (hasReport) openDetail(jobId)
        dismissOrphanSummary(jobId)
    }

    /** True bila tidak ada notifikasi anak selain milik job yang baru dibuka. */
    fun isSummaryOrphan(childJobIds: List<String?>, openedJobId: String): Boolean =
        childJobIds.all { it == openedJobId }

    /**
     * Job yang Detail-nya dibuka ringkasan grup: yang terbaru di antara yang punya laporan.
     * [activeChildren] (terlama dulu) adalah notifikasi yang masih tampil; [batch] adalah outcome
     * yang baru saja di-post sehingga lebih baru. Null bila tak satu pun punya laporan.
     */
    fun summaryDetailJobId(
        activeChildren: List<Pair<String?, Boolean>>,
        batch: List<TransferOutcome>
    ): String? =
        batch.lastOrNull(::hasReport)?.jobId
            ?: activeChildren.lastOrNull { (jobId, hasReport) -> hasReport && jobId != null }?.first

    private fun isAllowedJobIdChar(ch: Char): Boolean =
        ch in 'A'..'Z' ||
            ch in 'a'..'z' ||
            ch in '0'..'9' ||
            ch == '.' ||
            ch == '_' ||
            ch == '-'
}
