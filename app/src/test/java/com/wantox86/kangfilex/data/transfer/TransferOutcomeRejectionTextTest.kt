package com.wantox86.kangfilex.data.transfer

import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferResult
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ronde 5: penolakan OVERWRITE/MOVE (galat per-item) harus punya teks alasan di notifikasi, snackbar, dan Detail. */
class TransferOutcomeRejectionTextTest {

    private val reason =
        "Tidak bisa menimpa 'S': folder tujuan sama dengan/di dalam folder sumber (alias server atau FileId tak unik). " +
            "Tidak ada yang ditulis; pilih tujuan lain"

    private fun outcome() = TransferOutcome.Completed(
        jobId = "j",
        operation = TransferOperation.MOVE,
        result = TransferResult(
            filesTransferred = 0,
            filesSkipped = 0,
            bytesTransferred = 0L,
            errors = listOf(reason)
        )
    )

    @Test
    fun notificationCarriesTheRejectionReasonInCollapsedAndExpandedText() {
        val text = TransferOutcomeTexts.notification(outcome())
        assertTrue(text.collapsed, text.collapsed.contains("Tidak bisa menimpa 'S'"))
        assertTrue(text.expanded, text.expanded.contains("Tidak bisa menimpa 'S'"))
        assertTrue(text.collapsed.isNotBlank() && text.expanded.isNotBlank())
    }

    @Test
    fun reportDetailListsTheFullReason() {
        val report = TransferOutcomeTexts.report(outcome())!!
        assertTrue(report.items.single().contains("Pilih tujuan lain".lowercase()) || report.items.single().contains("pilih tujuan lain"))
    }

    @Test
    fun failedOutcomeFromTransferExceptionHasSameTextPath() {
        val failed = TransferOutcome.Failed("j", reason)
        val text = TransferOutcomeTexts.notification(failed)
        assertTrue(text.collapsed.contains("Tidak bisa menimpa 'S'"))
        assertTrue(TransferOutcomeTexts.snackbar(failed).contains("Tidak bisa menimpa 'S'"))
    }
}
