package com.wantox86.kangfilex.data.transfer

import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferOutcomeTextTest {

    @Test
    fun completedPureSuccessNotificationAndSnackbarAndNullReport() {
        val outcome = TransferOutcome.Completed(
            jobId = "job-1",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 3,
                filesSkipped = 0,
                bytesTransferred = 2048L,
                errors = emptyList()
            )
        )

        val notif = TransferOutcomeTexts.notification(outcome)
        assertEquals("Penyalinan selesai", notif.title)
        assertEquals("3 file (2.0 KB)", notif.collapsed)
        assertEquals(notif.collapsed, notif.expanded)

        assertEquals("3 file selesai", TransferOutcomeTexts.snackbar(outcome))
        assertNull(TransferOutcomeTexts.report(outcome))
    }

    @Test
    fun completedSuccessWithSkippedPreservesFormat() {
        val outcome = TransferOutcome.Completed(
            jobId = "job-skip",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 2,
                filesSkipped = 1,
                bytesTransferred = 512L,
                errors = emptyList()
            )
        )

        val notif = TransferOutcomeTexts.notification(outcome)
        assertEquals("Penyalinan selesai", notif.title)
        assertEquals("2 file selesai, 1 dilewati (512 B)", notif.collapsed)
        assertEquals(notif.collapsed, notif.expanded)

        assertEquals("2 file selesai (1 dilewati)", TransferOutcomeTexts.snackbar(outcome))
        assertNull(TransferOutcomeTexts.report(outcome))
    }

    @Test
    fun completedWithSingleFailureIncludesReasonInCollapsed() {
        val reason = "Gagal menyalin 'a.txt': Server terputus; transfer dibatalkan"
        val outcome = TransferOutcome.Completed(
            jobId = "job-1fail",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 4,
                filesSkipped = 0,
                bytesTransferred = 1024L,
                errors = listOf(reason)
            )
        )

        val notif = TransferOutcomeTexts.notification(outcome)
        assertEquals("Penyalinan selesai dengan kesalahan", notif.title)
        assertEquals("4 file selesai, 1 gagal: $reason", notif.collapsed)
        assertEquals(
            "4 file selesai, 1 gagal\n\u2022 $reason",
            notif.expanded
        )
        assertEquals("4 file selesai, 1 gagal", TransferOutcomeTexts.snackbar(outcome))
    }

    @Test
    fun completedWithTwoFailuresShowsBothBulletsAndSummaryCollapsed() {
        val outcome = TransferOutcome.Completed(
            jobId = "job-2fail",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 1,
                filesSkipped = 1,
                bytesTransferred = 100L,
                errors = listOf(
                    "Gagal menyalin 'a.txt': Izin ditolak",
                    "Gagal menyalin 'b.txt': Disk penuh"
                )
            )
        )

        val notif = TransferOutcomeTexts.notification(outcome)
        assertEquals("Penyalinan selesai dengan kesalahan", notif.title)
        assertEquals("1 file selesai, 2 gagal, 1 dilewati", notif.collapsed)
        assertEquals(
            listOf(
                "1 file selesai, 2 gagal, 1 dilewati",
                "\u2022 Gagal menyalin 'a.txt': Izin ditolak",
                "\u2022 Gagal menyalin 'b.txt': Disk penuh"
            ).joinToString("\n"),
            notif.expanded
        )
        assertEquals("1 file selesai (1 dilewati), 2 gagal", TransferOutcomeTexts.snackbar(outcome))
    }

    @Test
    fun completedWithFiveFailuresCapsExpandedAtThreeAndShowsRemaining() {
        val errors = (1..5).map { idx -> "Gagal menyalin 'file$idx.txt': kesalahan $idx" }
        val outcome = TransferOutcome.Completed(
            jobId = "job-5fail",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 0,
                filesSkipped = 0,
                bytesTransferred = 0L,
                errors = errors
            )
        )

        val notif = TransferOutcomeTexts.notification(outcome)
        val lines = notif.expanded.split("\n")
        assertEquals(5, lines.size)
        assertEquals("0 file selesai, 5 gagal", lines[0])
        assertEquals("\u2022 ${errors[0]}", lines[1])
        assertEquals("\u2022 ${errors[1]}", lines[2])
        assertEquals("\u2022 ${errors[2]}", lines[3])
        assertEquals("dan 2 lainnya", lines[4])
    }

    @Test
    fun completedWithFailureAndPartialsDoesNotCountPartialsAsFailures() {
        val outcome = TransferOutcome.Completed(
            jobId = "job-partial",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 2,
                filesSkipped = 0,
                bytesTransferred = 500L,
                errors = listOf(
                    "Gagal menyalin 'video.mp4': Server terputus; transfer dibatalkan",
                    "${TransferOutcomeTexts.PARTIAL_PREFIX}video.mp4",
                    "Gagal menyalin 'foto.jpg': Berkas tidak ditemukan",
                    "${TransferOutcomeTexts.PARTIAL_PREFIX}foto.jpg"
                )
            )
        )

        val notif = TransferOutcomeTexts.notification(outcome)
        assertEquals("2 file selesai, 2 gagal", notif.collapsed)
        val lines = notif.expanded.split("\n")
        assertEquals("2 file selesai, 2 gagal", lines[0])
        assertTrue(lines.any { it == "${TransferOutcomeTexts.PARTIAL_PREFIX}video.mp4, foto.jpg" })

        assertEquals("2 file selesai, 2 gagal", TransferOutcomeTexts.snackbar(outcome))

        val report = TransferOutcomeTexts.report(outcome)
        assertNotNull(report)
        assertEquals("2 file selesai, 2 gagal", report!!.summary)
        assertEquals(4, report.items.size)
        assertEquals("${TransferOutcomeTexts.PARTIAL_PREFIX}video.mp4", report.items[2])
        assertEquals("${TransferOutcomeTexts.PARTIAL_PREFIX}foto.jpg", report.items[3])
    }

    @Test
    fun completedLongReasonExceeding120CharsIsTruncatedPerLine() {
        val longReason = "Gagal menyalin 'berkas.bin': " + "x".repeat(200)
        val outcome = TransferOutcome.Completed(
            jobId = "job-long",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 0,
                filesSkipped = 0,
                bytesTransferred = 0L,
                errors = listOf(longReason)
            )
        )

        val notif = TransferOutcomeTexts.notification(outcome)
        assertTrue(notif.collapsed.length <= 160)
        val expandedLines = notif.expanded.split("\n")
        for (line in expandedLines) {
            assertTrue("Line exceeded 120 chars: ${line.length}", line.length <= TransferOutcomeTexts.MAX_LINE_CHARS)
        }
        assertTrue(expandedLines[1].endsWith("\u2026"))
    }

    @Test
    fun credentialsInErrorsAreSanitizedEverywhere() {
        val outcome = TransferOutcome.Completed(
            jobId = "job-secret",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 0,
                filesSkipped = 0,
                bytesTransferred = 0L,
                errors = listOf("Gagal menyalin 'a.txt': ftp://alice:supersecret@nas.local/a.txt")
            )
        )

        val notif = TransferOutcomeTexts.notification(outcome)
        val snackbar = TransferOutcomeTexts.snackbar(outcome)
        val report = TransferOutcomeTexts.report(outcome)!!

        val combined = listOf(notif.title, notif.collapsed, notif.expanded, snackbar) + report.items
        for (text in combined) {
            assertFalse(text.contains("supersecret"))
            assertFalse(text.contains("alice"))
        }
        assertTrue(notif.expanded.contains("ftp://***@nas.local/a.txt"))
        assertTrue(report.items.first().contains("ftp://***@nas.local/a.txt"))
    }

    @Test
    fun moveOperationUsesPemindahanTitle() {
        val success = TransferOutcome.Completed(
            jobId = "job-move-ok",
            operation = TransferOperation.MOVE,
            result = TransferResult(1, 0, 10L, emptyList())
        )
        assertEquals("Pemindahan selesai", TransferOutcomeTexts.notification(success).title)

        val withError = TransferOutcome.Completed(
            jobId = "job-move-err",
            operation = TransferOperation.MOVE,
            result = TransferResult(0, 0, 0L, listOf("Gagal menyalin 'a.txt': kesalahan I/O"))
        )
        assertEquals("Pemindahan selesai dengan kesalahan", TransferOutcomeTexts.notification(withError).title)
    }

    @Test
    fun failedWithAndWithoutPartials() {
        val noPartials = TransferOutcome.Failed(
            jobId = "job-fail-1",
            message = "Server terputus; transfer dibatalkan"
        )
        val notif1 = TransferOutcomeTexts.notification(noPartials)
        assertEquals("Transfer gagal", notif1.title)
        assertEquals("Server terputus; transfer dibatalkan", notif1.collapsed)
        assertEquals("Server terputus; transfer dibatalkan", notif1.expanded)
        assertEquals("Server terputus; transfer dibatalkan", TransferOutcomeTexts.snackbar(noPartials))

        val report1 = TransferOutcomeTexts.report(noPartials)
        assertNotNull(report1)
        assertEquals("job-fail-1", report1!!.jobId)
        assertEquals("Transfer gagal", report1.title)
        assertEquals("Transfer gagal", report1.summary)
        assertEquals(listOf("Server terputus; transfer dibatalkan"), report1.items)

        val withPartials = TransferOutcome.Failed(
            jobId = "job-fail-2",
            message = "Koneksi hilang",
            leftoverPartials = listOf("a.bin", "b.bin", "c.bin", "d.bin", "e.bin")
        )
        val notif2 = TransferOutcomeTexts.notification(withPartials)
        assertEquals(
            "Koneksi hilang. File parsial tertinggal di tujuan: a.bin, b.bin, c.bin dan 2 lainnya",
            notif2.collapsed
        )
        assertEquals(
            "Koneksi hilang\nFile parsial tertinggal di tujuan: a.bin, b.bin, c.bin dan 2 lainnya",
            notif2.expanded
        )
        assertEquals(
            "Koneksi hilang. File parsial tertinggal di tujuan: a.bin, b.bin, c.bin dan 2 lainnya",
            TransferOutcomeTexts.snackbar(withPartials)
        )

        val report2 = TransferOutcomeTexts.report(withPartials)!!
        assertEquals(6, report2.items.size)
        assertEquals("Koneksi hilang", report2.items[0])
        assertEquals("${TransferOutcomeTexts.PARTIAL_PREFIX}a.bin", report2.items[1])
    }

    @Test
    fun cancelledWithAndWithoutPartials() {
        val noPartials = TransferOutcome.Cancelled(jobId = "job-cancel-1")
        val notif1 = TransferOutcomeTexts.notification(noPartials)
        assertEquals("Transfer dibatalkan", notif1.title)
        assertEquals("Operasi transfer dihentikan oleh pengguna", notif1.collapsed)
        assertEquals("Operasi transfer dihentikan oleh pengguna", notif1.expanded)
        assertEquals("Transfer dibatalkan", TransferOutcomeTexts.snackbar(noPartials))
        assertNull(TransferOutcomeTexts.report(noPartials))

        val withPartials = TransferOutcome.Cancelled(
            jobId = "job-cancel-2",
            leftoverPartials = listOf("part1.dat", "part2.dat")
        )
        val notif2 = TransferOutcomeTexts.notification(withPartials)
        assertEquals(
            "Operasi transfer dihentikan oleh pengguna. File parsial tertinggal di tujuan: part1.dat, part2.dat",
            notif2.collapsed
        )
        assertEquals(
            "Operasi transfer dihentikan oleh pengguna\nFile parsial tertinggal di tujuan: part1.dat, part2.dat",
            notif2.expanded
        )
        assertEquals(
            "Transfer dibatalkan. File parsial tertinggal di tujuan: part1.dat, part2.dat",
            TransferOutcomeTexts.snackbar(withPartials)
        )

        val report2 = TransferOutcomeTexts.report(withPartials)
        assertNotNull(report2)
        assertEquals("Transfer dibatalkan", report2!!.title)
        assertEquals("Transfer dibatalkan", report2.summary)
        assertEquals(
            listOf(
                "${TransferOutcomeTexts.PARTIAL_PREFIX}part1.dat",
                "${TransferOutcomeTexts.PARTIAL_PREFIX}part2.dat"
            ),
            report2.items
        )
    }

    @Test
    fun reportCapsItemsAtMaxReportItemsAndTruncatesLongItem() {
        val total = TransferOutcomeTexts.MAX_REPORT_ITEMS + 5
        val errors = (1..total).map { idx ->
            if (idx == 1) "a".repeat(TransferOutcomeTexts.MAX_REPORT_ITEM_CHARS + 50) else "Gagal #$idx"
        }
        val outcome = TransferOutcome.Completed(
            jobId = "job-many",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 0,
                filesSkipped = 0,
                bytesTransferred = 0L,
                errors = errors
            )
        )

        val report = TransferOutcomeTexts.report(outcome)
        assertNotNull(report)
        assertEquals(TransferOutcomeTexts.MAX_REPORT_ITEMS, report!!.items.size)
        assertEquals(TransferOutcomeTexts.MAX_REPORT_ITEM_CHARS, report.items.first().length)
        assertTrue(report.items.first().endsWith("\u2026"))
        assertEquals("dan 6 lainnya", report.items.last())
    }

    @Test
    fun reportOverCapKeepsFailuresBeforePartialsLikeUnderCap() {
        val errors = listOf("${TransferOutcomeTexts.PARTIAL_PREFIX}parsial.bin") +
            (1..(TransferOutcomeTexts.MAX_REPORT_ITEMS + 5)).map { "Gagal #$it" }
        val outcome = TransferOutcome.Completed(
            jobId = "job-order",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 0,
                filesSkipped = 0,
                bytesTransferred = 0L,
                errors = errors
            )
        )

        val items = TransferOutcomeTexts.report(outcome)!!.items
        assertEquals(TransferOutcomeTexts.MAX_REPORT_ITEMS, items.size)
        assertEquals("Gagal #1", items.first())
        val partialIndex = items.indexOfFirst { it.startsWith(TransferOutcomeTexts.PARTIAL_PREFIX) }
        assertTrue(partialIndex > 0)
        assertEquals(TransferOutcomeTexts.MAX_REPORT_ITEMS - 2, partialIndex)
    }

    @Test
    fun completedWithPartialsOnlyDoesNotSayZeroGagal() {
        val outcome = TransferOutcome.Completed(
            jobId = "job-partial-only",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 5,
                filesSkipped = 0,
                bytesTransferred = 1024L,
                errors = listOf("File parsial tertinggal di tujuan: a.bin")
            )
        )

        val expectedSummary = "5 file selesai, 1 file parsial tertinggal di tujuan"
        val notif = TransferOutcomeTexts.notification(outcome)
        assertEquals("Penyalinan selesai dengan kesalahan", notif.title)
        assertTrue(notif.collapsed.contains(expectedSummary))
        assertFalse(notif.collapsed.contains("0 gagal"))

        val report = TransferOutcomeTexts.report(outcome)
        assertNotNull(report)
        assertEquals(expectedSummary, report!!.summary)

        assertEquals("5 file selesai, 1 file parsial tertinggal", TransferOutcomeTexts.snackbar(outcome))
    }

    @Test
    fun completedWithPartialsOnlyAndSkippedIncludesSkipped() {
        val outcome = TransferOutcome.Completed(
            jobId = "job-partial-only-skip",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 5,
                filesSkipped = 2,
                bytesTransferred = 2048L,
                errors = listOf(
                    "File parsial tertinggal di tujuan: a.bin",
                    "File parsial tertinggal di tujuan: b.bin"
                )
            )
        )

        val expectedSummary = "5 file selesai, 2 file parsial tertinggal di tujuan, 2 dilewati"
        val notif = TransferOutcomeTexts.notification(outcome)
        assertEquals(expectedSummary, notif.collapsed)
        assertFalse(notif.collapsed.contains("0 gagal"))

        val report = TransferOutcomeTexts.report(outcome)
        assertNotNull(report)
        assertEquals(expectedSummary, report!!.summary)

        assertEquals(
            "5 file selesai (2 dilewati), 2 file parsial tertinggal",
            TransferOutcomeTexts.snackbar(outcome)
        )
    }

    @Test
    fun failedSnackbarTruncatesLongMessageTo160Chars() {
        val longMessage = "x".repeat(500)
        val noPartials = TransferOutcome.Failed(
            jobId = "job-fail-long-1",
            message = longMessage
        )
        val snackbarNoPartials = TransferOutcomeTexts.snackbar(noPartials)
        assertTrue(snackbarNoPartials.length <= 160)
        assertTrue(snackbarNoPartials.endsWith("\u2026"))

        val withPartials = TransferOutcome.Failed(
            jobId = "job-fail-long-2",
            message = longMessage,
            leftoverPartials = listOf("a.bin")
        )
        val snackbarWithPartials = TransferOutcomeTexts.snackbar(withPartials)
        val expectedSuffix = ". ${TransferOutcomeTexts.PARTIAL_PREFIX}a.bin"
        assertTrue(snackbarWithPartials.endsWith(expectedSuffix))
        val messagePart = snackbarWithPartials.removeSuffix(expectedSuffix)
        assertTrue(messagePart.length <= 160)
        assertTrue(messagePart.endsWith("\u2026"))

        val shortFailed = TransferOutcome.Failed(
            jobId = "job-fail-short",
            message = "Koneksi terputus"
        )
        assertEquals("Koneksi terputus", TransferOutcomeTexts.snackbar(shortFailed))
    }

    @Test
    fun reportPrioritizesPartialsWhenExceedingMaxItems() {
        val failures = (1..250).map { idx -> "Gagal #$idx" }
        val partials = (1..3).map { idx -> "${TransferOutcomeTexts.PARTIAL_PREFIX}p$idx.bin" }
        val outcome = TransferOutcome.Completed(
            jobId = "job-prio-partials",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 0,
                filesSkipped = 0,
                bytesTransferred = 0L,
                errors = failures + partials
            )
        )

        val report = TransferOutcomeTexts.report(outcome)!!
        assertEquals(TransferOutcomeTexts.MAX_REPORT_ITEMS, report.items.size)
        for (partial in partials) {
            assertTrue("Expected partial in report: $partial", report.items.contains(partial))
        }
        assertEquals("dan 54 lainnya", report.items.last())
    }

    @Test
    fun reportPreservesFailuresBeforePartialsWhenUnderMaxItems() {
        val failures = (1..5).map { idx -> "Gagal #$idx" }
        val partials = (1..30).map { idx -> "${TransferOutcomeTexts.PARTIAL_PREFIX}p$idx.bin" }
        val outcome = TransferOutcome.Completed(
            jobId = "job-under-max",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 0,
                filesSkipped = 0,
                bytesTransferred = 0L,
                errors = failures + partials
            )
        )

        val report = TransferOutcomeTexts.report(outcome)!!
        assertEquals(35, report.items.size)
        assertEquals(failures, report.items.take(5))
        assertEquals(partials, report.items.drop(5))
    }

    @Test
    fun reportCapsMixedLargeFailuresAndPartialsAtMaxItems() {
        val failures150 = (1..150).map { idx -> "Gagal #$idx" }
        val partials100 = (1..100).map { idx -> "${TransferOutcomeTexts.PARTIAL_PREFIX}p$idx.bin" }
        val outcome150 = TransferOutcome.Completed(
            jobId = "job-mixed-150-100",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 0,
                filesSkipped = 0,
                bytesTransferred = 0L,
                errors = failures150 + partials100
            )
        )

        val report150 = TransferOutcomeTexts.report(outcome150)!!
        assertEquals(TransferOutcomeTexts.MAX_REPORT_ITEMS, report150.items.size)
        val keptPartials150 = report150.items.count { it.startsWith(TransferOutcomeTexts.PARTIAL_PREFIX) }
        assertTrue(keptPartials150 >= 20)
        assertEquals(49, keptPartials150)
        assertEquals("dan 51 lainnya", report150.items.last())

        val failures200 = (1..200).map { idx -> "Gagal #$idx" }
        val outcome200 = TransferOutcome.Completed(
            jobId = "job-mixed-200-100",
            operation = TransferOperation.COPY,
            result = TransferResult(
                filesTransferred = 0,
                filesSkipped = 0,
                bytesTransferred = 0L,
                errors = failures200 + partials100
            )
        )

        val report200 = TransferOutcomeTexts.report(outcome200)!!
        assertEquals(TransferOutcomeTexts.MAX_REPORT_ITEMS, report200.items.size)
        val keptPartials200 = report200.items.count { it.startsWith(TransferOutcomeTexts.PARTIAL_PREFIX) }
        assertEquals(20, keptPartials200)
        assertEquals("dan 101 lainnya", report200.items.last())
    }
}
