package com.wantox86.kangfilex.service

import com.wantox86.kangfilex.data.transfer.TransferOutcome

internal object TransferNotificationPublicText {
    const val RUNNING = "Transfer berjalan"
    const val COMPLETED = "Transfer selesai"
    const val COMPLETED_WITH_ERRORS = "Transfer selesai dengan kesalahan"
    const val FAILED = "Transfer gagal"
    const val CANCELLED = "Transfer dibatalkan"

    fun forOutcome(outcome: TransferOutcome): String = when (outcome) {
        is TransferOutcome.Completed ->
            if (outcome.result.errors.isNotEmpty()) COMPLETED_WITH_ERRORS else COMPLETED
        is TransferOutcome.Failed -> FAILED
        is TransferOutcome.Cancelled -> CANCELLED
    }
}
