package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressMathTest {

    @Test
    fun percentIsCorrectAroundIntAndUintBoundaries() {
        val gib = 1L shl 30
        assertEquals(50, ProgressMath.percent(2 * gib, 4 * gib))
        assertEquals(50, ProgressMath.percent((1L shl 31), (1L shl 32)))
        assertEquals(99, ProgressMath.percent(5 * gib - 1, 5 * gib))
        assertEquals(100, ProgressMath.percent(5 * gib, 5 * gib))
        assertEquals(0, ProgressMath.percent(0, 5 * gib))
        assertEquals(0, ProgressMath.percent(1, 0))
        assertEquals("dijepit ke total", 100, ProgressMath.percent(9 * gib, 5 * gib))
        assertEquals("negatif dijepit", 0, ProgressMath.percent(-5, 100))
    }

    @Test
    fun percentDoesNotOverflowNearLongMax() {
        // done*100 akan meluap Long untuk nilai ini bila dihitung naif
        val total = Long.MAX_VALUE
        assertEquals(50, ProgressMath.percent(total / 2, total))
        assertEquals(100, ProgressMath.percent(total, total))
        val naive = (total / 2) * 100L / total
        assertTrue("sanity: perhitungan naif memang salah", naive != 50L)
        val big = (1L shl 60)
        assertEquals(25, ProgressMath.percent(big / 4, big))
    }

    @Test
    fun fractionIsPreciseAndClamped() {
        val total = 8L * (1L shl 30)
        assertEquals(0.5, ProgressMath.fraction(total / 2, total), 1e-12)
        assertEquals(0.0, ProgressMath.fraction(5, 0), 0.0)
        assertEquals(1.0, ProgressMath.fraction(total * 2, total), 0.0)
    }

    @Test
    fun storageVolumeUsedFractionHandlesTerabytes() {
        val tb = 1L shl 40
        val v = StorageVolumeInfo("v", "l", "/", 4 * tb, 3 * tb, tb)
        assertEquals(0.75f, v.usedFraction, 1e-6f)
        assertEquals(1f, StorageVolumeInfo("v", "l", "/", 10, 99, 0).usedFraction, 0f)
    }
}
