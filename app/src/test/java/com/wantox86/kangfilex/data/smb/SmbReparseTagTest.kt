package com.wantox86.kangfilex.data.smb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbReparseTagTest {
    @Test
    fun onlySymlinkAndMountPointTagsAreLinks() {
        assertTrue(isLinkReparseTag(0xA000000CL)) // IO_REPARSE_TAG_SYMLINK
        assertTrue(isLinkReparseTag(0xA0000003L)) // IO_REPARSE_TAG_MOUNT_POINT (junction)
        assertTrue("WSL symlink", isLinkReparseTag(0xA000001DL)) // IO_REPARSE_TAG_LX_SYMLINK
        assertFalse("dedup", isLinkReparseTag(0x80000013L))
        assertFalse("OneDrive/cloud files", isLinkReparseTag(0x9000001AL))
        assertFalse(isLinkReparseTag(0L))
    }
}
