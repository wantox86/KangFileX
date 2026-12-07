package com.wantox86.kangfilex.service

import com.wantox86.kangfilex.data.transfer.TransferOutcome
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TransferNotificationPublicTextTest {

    @Test
    fun completedWithoutErrorsReturnsCompletedConstant() {
        val outcome = TransferOutcome.Completed(
            jobId = "job-ok",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 3,
                filesSkipped = 0,
                bytesTransferred = 2048L,
                errors = emptyList()
            )
        )

        val publicText = TransferNotificationPublicText.forOutcome(outcome)
        assertEquals(TransferNotificationPublicText.COMPLETED, publicText)
    }

    @Test
    fun completedWithErrorsReturnsCompletedWithErrorsAndHidesDetails() {
        val outcome = TransferOutcome.Completed(
            jobId = "job-err",
            operation = TransferOperation.MOVE,
            result = TransferResult(
                filesTransferred = 1,
                filesSkipped = 0,
                bytesTransferred = 512L,
                errors = listOf("Gagal menyalin 'rahasia.pdf': Izin ditolak oleh server")
            )
        )

        val publicText = TransferNotificationPublicText.forOutcome(outcome)
        assertEquals(TransferNotificationPublicText.COMPLETED_WITH_ERRORS, publicText)
        assertFalse(publicText.contains("rahasia.pdf"))
        assertFalse(publicText.contains("Izin ditolak"))
    }

    @Test
    fun failedReturnsFailedConstantAndHidesFilenameAndCredentials() {
        val outcome = TransferOutcome.Failed(
            jobId = "job-fail",
            message = "Gagal membaca rahasia.pdf dengan password=hunter2",
            leftoverPartials = listOf("rahasia.pdf")
        )

        val publicText = TransferNotificationPublicText.forOutcome(outcome)
        assertEquals(TransferNotificationPublicText.FAILED, publicText)
        assertFalse(publicText.contains("rahasia.pdf"))
        assertFalse(publicText.contains("password=hunter2"))
        assertFalse(publicText.contains("hunter2"))
    }

    @Test
    fun cancelledWithLeftoverPartialsReturnsCancelledConstantAndHidesFilenames() {
        val outcome = TransferOutcome.Cancelled(
            jobId = "job-cancel",
            leftoverPartials = listOf("rahasia.pdf", "laporan_keuangan.xlsx")
        )

        val publicText = TransferNotificationPublicText.forOutcome(outcome)
        assertEquals(TransferNotificationPublicText.CANCELLED, publicText)
        assertFalse(publicText.contains("rahasia.pdf"))
        assertFalse(publicText.contains("laporan_keuangan.xlsx"))
    }
}
