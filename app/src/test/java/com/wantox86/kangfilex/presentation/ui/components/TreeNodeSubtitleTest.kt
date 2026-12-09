package com.wantox86.kangfilex.presentation.ui.components

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.presentation.model.TreeNodeUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeNodeSubtitleTest {

    private fun node(f: VfsFile) = TreeNodeUiState("local:${f.path}", f, depth = 1)

    @Test
    fun symlinkGetsTextMarkerInSubtitleAndPlainEntriesDoNot() {
        val plainDir = VfsFile("d", "/d", true, 0L, 0L, "local")
        val linkDir = plainDir.copy(isSymlink = true)
        val linkFile = VfsFile("f", "/f", false, 3L * 1024 * 1024 * 1024, 0L, "local", isSymlink = true)

        assertEquals("Folder", buildSubtitle(node(plainDir)))
        assertEquals("Symlink • Folder", buildSubtitle(node(linkDir)))
        assertTrue(buildSubtitle(node(linkFile)).startsWith("Symlink • 3.0 GB"))
        assertFalse(buildSubtitle(node(VfsFile("f", "/f", false, 1L, 0L, "local"))).contains("Symlink"))
        assertEquals("Symbolic link", SYMLINK_DESCRIPTION)
    }
}
