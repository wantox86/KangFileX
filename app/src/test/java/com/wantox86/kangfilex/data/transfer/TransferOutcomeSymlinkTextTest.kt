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

    @Test
    fun reportMentionsRemainingSymlinksBeyondNamedSample() {
        val names = (1..20).map { "l$it" }
        val r = TransferOutcomeTexts.report(completed(35, names))!!
        assertEquals(21, r.items.size)
        assertEquals("\u2026dan 15 symlink lainnya dilewati", r.items.last())
    }

    @Test
    fun moveWithSkippedSymlinksSaysSourceFolderIsKept() {
        val o = TransferOutcome.Completed("j", TransferOperation.MOVE, TransferResult(2, 0, 2048L, emptyList(), 2, listOf("a", "b")))
        assertEquals("2 file selesai, 2 symlink dilewati (tetap di sumber)", TransferOutcomeTexts.snackbar(o))
        val r = TransferOutcomeTexts.report(o)!!
        assertTrue(r.items.last().contains("folder sumber"))
        // COPY tidak mendapat catatan itu
        assertTrue(TransferOutcomeTexts.report(completed(1, listOf("a")))!!.items.none { it.contains("folder sumber") })
    }

    @Test
    fun subtitleShowsDashForSymlinkWithUnknownTarget() {
        val f = com.wantox86.kangfilex.domain.model.VfsFile("l", "/l", false, -1L, 0L, "p", isSymlink = true)
        val node = com.wantox86.kangfilex.presentation.model.TreeNodeUiState("p:/l", f, depth = 1)
        val s = com.wantox86.kangfilex.presentation.ui.components.buildSubtitle(node, "Tautan simbolis")
        assertTrue(s, s.startsWith("Tautan simbolis \u2022 \u2014"))
        assertTrue(!s.contains("0 B"))
    }
}

