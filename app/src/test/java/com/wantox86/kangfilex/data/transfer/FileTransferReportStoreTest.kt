package com.wantox86.kangfilex.data.transfer

import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileTransferReportStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file: File get() = File(folder.root, FileTransferReportStore.FILE_NAME)

    private fun store(max: Int = FileTransferReportStore.MAX_REPORTS) =
        FileTransferReportStore({ file }, max)

    private fun report(jobId: String, items: List<String> = listOf("a.txt: gagal")) =
        TransferReport(jobId, "Transfer gagal", "Ringkasan $jobId", items)

    @Test
    fun savedReportIsReadByAnotherInstance() {
        // Di atas batas 65535 byte milik writeUTF, plus karakter non-BMP.
        val original = report("job-1", listOf("foto 😀.jpg", "x".repeat(70_000)))
        store().save(original)

        assertEquals(original, store().find("job-1"))
        assertNull(store().find("job-2"))
        assertFalse(File(file.path + ".tmp").exists())
    }

    @Test
    fun keepsOnlyNewestReportsAndReplacesSameJob() {
        val store = store(max = 3)
        (1..3).forEach { store.save(report("job-$it")) }
        store.save(report("job-1", listOf("baru")))
        store.save(report("job-4"))

        assertNull(store.find("job-2"))
        assertEquals(listOf("baru"), store.find("job-1")?.items)
        assertEquals("job-3", store.find("job-3")?.jobId)
        assertEquals("job-4", store.find("job-4")?.jobId)
    }

    @Test
    fun corruptFileIsTreatedAsEmptyAndOverwritten() {
        store().save(report("job-1"))
        val valid = file.readBytes()
        val hugeLength = valid.copyOf().also { bytes ->
            // Offset 8 = panjang jobId pertama.
            byteArrayOf(0x7F, -1, -1, -1).copyInto(bytes, 8)
        }
        val hugeCount = valid.copyOf().also { byteArrayOf(0x7F, -1, -1, -1).copyInto(it, 4) }
        val corrupted = listOf(
            ByteArray(0),
            "bukan laporan".toByteArray(),
            valid.copyOf(valid.size - 3),
            hugeLength,
            hugeCount
        )

        for (bytes in corrupted) {
            file.writeBytes(bytes)
            assertNull(store().find("job-1"))
            store().save(report("job-2"))
            assertEquals("job-2", store().find("job-2")?.jobId)
        }
    }

    @Test
    fun unwritableLocationDoesNotThrow() {
        val store = FileTransferReportStore({ File(folder.root, "tidak-ada/laporan.bin") })

        store.save(report("job-1"))

        assertNull(store.find("job-1"))
    }

    @Test
    fun persistedReportContainsNoCredentials() {
        val outcome = TransferOutcome.Failed(
            jobId = "job-rahasia",
            message = "Gagal ke ftp://budi:sup3rRahasia@nas.local/data password=kunciLain",
            leftoverPartials = listOf("smb://budi:parsialRahasia@nas/x.bin")
        )
        store().save(TransferOutcomeTexts.report(outcome)!!)

        val raw = file.readBytes().decodeToString()
        assertTrue(raw.contains("nas.local"))
        listOf("sup3rRahasia", "kunciLain", "parsialRahasia").forEach {
            assertFalse("Bocor: $it", raw.contains(it))
        }
    }

    @Test
    fun persistedCompletedErrorsContainNoCredentials() {
        val outcome = TransferOutcome.Completed(
            jobId = "job-sebagian",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 1,
                filesSkipped = 0,
                bytesTransferred = 1L,
                errors = listOf(
                    "Gagal ke ftp://budi:sup3rRahasia@nas.local/data password=kunciLain",
                    TransferOutcomeTexts.PARTIAL_PREFIX + "smb://budi:parsialRahasia@nas/x.bin"
                )
            )
        )
        store().save(TransferOutcomeTexts.report(outcome)!!)

        val raw = file.readBytes().decodeToString()
        assertTrue(raw.contains("nas.local"))
        listOf("sup3rRahasia", "kunciLain", "parsialRahasia").forEach {
            assertFalse("Bocor: $it", raw.contains(it))
        }
    }
}
