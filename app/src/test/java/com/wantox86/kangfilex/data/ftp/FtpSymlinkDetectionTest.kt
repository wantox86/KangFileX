package com.wantox86.kangfilex.data.ftp

import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.parser.MLSxEntryParser
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FtpSymlinkDetectionTest {

    @Test
    fun lsStyleSymlinkIsFlagged() {
        val f = FTPFile().apply {
            name = "lnk"
            type = FTPFile.SYMBOLIC_LINK_TYPE
        }
        assertTrue(f.toFtpEntry()!!.isSymlink)
    }

    @Test
    fun mlsxFileAndDirAreNotSymlinks() {
        assertFalse(MLSxEntryParser.parseEntry("type=file;size=10; a.txt")!!.toFtpEntry()!!.isSymlink)
        assertFalse(MLSxEntryParser.parseEntry("type=dir; d")!!.toFtpEntry()!!.isSymlink)
    }

    /** Dokumentasi batas: commons-net membuang entri MLSD `OS.unix=slink`, jadi tidak pernah sampai ke UI/engine. */
    @Test
    fun mlsxUnixSymlinkEntriesAreDroppedByParser() {
        assertNull(MLSxEntryParser.parseEntry("type=OS.unix=slink:/etc;size=4; mylink"))
    }
}
