package com.wantox86.kangfilex.data.transfer

import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferOutcomeSymlinkTextTest {

    private fun completed(symlinks: Int, names: List<String> = emptyList(), errors: List<String> = emptyList(), skipped: Int = 0) =
        TransferOutcome.Completed(
            "j", TransferOperation.COPY,
            TransferResult(2, skipped, 2048L, errors, symlinks, names)
        )

    @Test
    fun symlinkCountAppearsSeparatelyInSnackbarAndNotification() {
        val o = completed(3, listOf("up", "self", "x"))
        assertEquals("2 file selesai, 3 symlink dilewati", TransferOutcomeTexts.snackbar(o))
        assertEquals("2 file (2.0 KB), 3 symlink dilewati", TransferOutcomeTexts.notification(o).collapsed)
    }

    @Test
    fun noSymlinkMeansNoSuffixAndNoReport() {
        val o = completed(0)
        assertEquals("2 file selesai", TransferOutcomeTexts.snackbar(o))
        assertNull(TransferOutcomeTexts.report(o))
    }

    @Test
    fun reportListsSkippedSymlinkNamesWithoutFailureFraming() {
        val r = TransferOutcomeTexts.report(completed(2, listOf("up", "self")))
        assertNotNull(r)
        assertEquals("Penyalinan selesai", r!!.title)
        assertEquals(2, r.items.size)
        assertTrue(r.items.all { it.startsWith("Symlink dilewati") })
        assertTrue(r.summary.contains("2 symlink dilewati"))
    }

    @Test
    fun symlinkIsNotDoubleCountedWithSkippedFilesOrFailures() {
        val o = completed(1, listOf("l"), errors = listOf("Gagal menyalin 'a'"), skipped = 1)
        val text = TransferOutcomeTexts.snackbar(o)
        // satu kategori per item: dilewati, symlink, gagal masing-masing dihitung sendiri
        assertEquals("2 file selesai (1 dilewati), 1 symlink dilewati, 1 gagal", text)
    }
}
