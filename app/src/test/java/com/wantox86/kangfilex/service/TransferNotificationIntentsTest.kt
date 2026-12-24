package com.wantox86.kangfilex.service

import com.wantox86.kangfilex.data.transfer.TransferOutcome
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferNotificationIntentsTest {

    private val uuidA = "550e8400-e29b-41d4-a716-446655440000"
    private val uuidB = "6ba7b810-9dad-11d1-80b4-00c04fd430c8"

    @Test
    fun extraKeyMatchesExpectedConstant() {
        assertEquals(
            "com.wantox86.kangfilex.extra.TRANSFER_JOB_ID",
            TransferNotificationIntents.EXTRA_TRANSFER_JOB_ID
        )
    }

    @Test
    fun requestCodeForJobIsDeterministicDistinctPositiveAndAboveReservedCodes() {
        val codeA1 = TransferNotificationIntents.requestCodeForJob(uuidA)
        val codeA2 = TransferNotificationIntents.requestCodeForJob(uuidA)
        val codeB = TransferNotificationIntents.requestCodeForJob(uuidB)

        assertEquals(codeA1, codeA2)
        assertNotEquals(codeA1, codeB)
        assertTrue(codeA1 > 1000)
        assertTrue(codeB > 1000)
        assertNotEquals(101, codeA1)
        assertNotEquals(102, codeA1)
        assertNotEquals(101, codeB)
        assertNotEquals(102, codeB)
    }

    @Test
    fun requestCodeForJobWithNegativeHashIsStillPositiveAndAbove1000() {
        val negativeHashJobId = "zzzzzz"
        assertTrue(
            "Input uji harus memiliki hashCode negatif",
            negativeHashJobId.hashCode() < 0
        )

        val code = TransferNotificationIntents.requestCodeForJob(negativeHashJobId)
        assertTrue(code > 1000)
        assertNotEquals(101, code)
        assertNotEquals(102, code)
    }

    @Test
    fun parseJobIdAcceptsValidIdentifiersAndRejectsInvalidOnes() {
        assertNull(TransferNotificationIntents.parseJobId(null))
        assertNull(TransferNotificationIntents.parseJobId(""))
        assertNull(TransferNotificationIntents.parseJobId("   "))

        assertEquals(uuidA, TransferNotificationIntents.parseJobId(uuidA))

        val valid64 = "aB0._-".repeat(10) + "abcd"
        assertEquals(64, valid64.length)
        assertEquals(valid64, TransferNotificationIntents.parseJobId(valid64))

        val tooLong65 = "a".repeat(65)
        assertNull(TransferNotificationIntents.parseJobId(tooLong65))

        assertNull(TransferNotificationIntents.parseJobId("a b"))
        assertNull(TransferNotificationIntents.parseJobId("../etc/passwd"))
        assertNull(TransferNotificationIntents.parseJobId("id\n"))
    }

    @Test
    fun jobIdToOpenSkipsWhenRecreatedAndValidatesOtherwise() {
        assertNull(TransferNotificationIntents.jobIdToOpen(uuidA, isRecreated = true))
        assertEquals(uuidA, TransferNotificationIntents.jobIdToOpen(uuidA, isRecreated = false))
        assertNull(TransferNotificationIntents.jobIdToOpen(null, isRecreated = false))
    }

    @Test
    fun jobUriStringIsUniquePerJobAndStableForSameJob() {
        val a1 = TransferNotificationIntents.jobUriString(uuidA)
        val a2 = TransferNotificationIntents.jobUriString(uuidA)
        val b = TransferNotificationIntents.jobUriString(uuidB)
        assertEquals("kangfilex-job:$uuidA", a1)
        assertEquals(a1, a2)
        assertNotEquals(a1, b)
    }

    @Test
    fun jobUriStringIsUniqueEvenWhenRequestCodeHashCollides() {
        // "Aa" dan "BB" punya hashCode sama -> requestCode sama, URI tetap beda.
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertEquals(
            TransferNotificationIntents.requestCodeForJob("Aa"),
            TransferNotificationIntents.requestCodeForJob("BB")
        )
        assertNotEquals(
            TransferNotificationIntents.jobUriString("Aa"),
            TransferNotificationIntents.jobUriString("BB")
        )
    }

    @Test
    fun jobUriStringRejectsInvalidJobId() {
        assertNull(TransferNotificationIntents.jobUriString("a/b"))
        assertNull(TransferNotificationIntents.jobUriString(""))
        assertNull(TransferNotificationIntents.jobUriString("x".repeat(65)))
    }

    @Test
    fun isSummaryOrphan_onlyWhenNoOtherChildRemains() {
        assertTrue(TransferNotificationIntents.isSummaryOrphan(emptyList(), "a"))
        assertTrue(TransferNotificationIntents.isSummaryOrphan(listOf("a"), "a"))
        assertFalse(TransferNotificationIntents.isSummaryOrphan(listOf("a", "b"), "a"))
        assertFalse(TransferNotificationIntents.isSummaryOrphan(listOf<String?>(null), "a"))
    }

    @Test
    fun summaryDetailJobId_skipsNewerOutcomeWithoutReport() {
        val failed = TransferOutcome.Failed(jobId = "a", message = "gagal")
        val clean = TransferOutcome.Completed("b", TransferOperation.COPY, TransferResult(1, 0, 4L, emptyList()))
        val cancelled = TransferOutcome.Cancelled(jobId = "c")

        assertEquals("a", TransferNotificationIntents.summaryDetailJobId(emptyList(), listOf(failed, clean, cancelled)))
        assertEquals("a", TransferNotificationIntents.summaryDetailJobId(listOf("a" to true, "b" to false), listOf(clean)))
        assertEquals("a", TransferNotificationIntents.summaryDetailJobId(listOf("old" to true), listOf(failed)))
    }

    @Test
    fun summaryDetailJobId_nullWhenNothingHasReport() {
        val clean = TransferOutcome.Completed("b", TransferOperation.COPY, TransferResult(1, 0, 4L, emptyList()))

        assertNull(TransferNotificationIntents.summaryDetailJobId(listOf("x" to false, null to true), listOf(clean)))
    }

    @Test
    fun jobIdToOpenIgnoresIntentReplayedFromRecents() {
        assertNull(TransferNotificationIntents.jobIdToOpen("job-1", isRecreated = false, fromHistory = true))
        assertEquals("job-1", TransferNotificationIntents.jobIdToOpen("job-1", isRecreated = false, fromHistory = false))
    }

    @Test
    fun resultTapOpensDetailOnlyWhenReportExists() {
        for (hasReport in listOf(true, false)) {
            val opened = mutableListOf<String>()
            val dismissed = mutableListOf<String>()
            TransferNotificationIntents.handleResultTap("job-1", hasReport, { opened.add(it) }, { dismissed.add(it) })

            assertEquals(if (hasReport) listOf("job-1") else emptyList<String>(), opened)
            assertEquals(listOf("job-1"), dismissed)
        }
    }
}
