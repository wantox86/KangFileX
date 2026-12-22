package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.vfs.TransferStalledException
import org.junit.Assert.assertEquals
import org.junit.Test

class TransferStalledMessageTest {
    @Test
    fun stalledTransferGetsSpecificMessageNotGenericDisconnect() {
        val msg = TransferFailureMessages.describeCopyFailure(TransferStalledException(45_000L), "video.mp4")
        assertEquals(
            "Gagal menyalin 'video.mp4': Transfer terhenti: tidak ada data dari server selama 45 detik",
            msg
        )
    }
}
