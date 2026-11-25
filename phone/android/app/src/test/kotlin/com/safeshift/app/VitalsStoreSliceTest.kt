package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 원시값을 측정 시각으로 잘라 읽는 구간([VitalsStore.readSlices])을 검사한다(2026-11-25).
 * 구간이 비거나 겹치면 CSV·분석기 입력에서 줄이 빠지거나 두 번 들어가므로, 이어 붙인 구간이 원래 범위와 같은지 본다.
 */
class VitalsStoreSliceTest {
    private val step = VitalsStore.READ_SLICE_MS

    @Test
    fun slicesCoverRangeWithoutGapOrOverlap() {
        val start = 1_764_000_000_123L
        val end = start + 9 * 3_600_000L + 34_567L
        val slices = VitalsStore.readSlices(start, end)
        assertEquals(start, slices.first().first)
        assertEquals(end, slices.last().second)
        for (i in 1 until slices.size) assertEquals(slices[i - 1].second, slices[i].first)
        assertTrue(slices.all { (from, to) -> from < to && to - from <= step })
        // 9시간 34초 남짓을 2분씩: 꽉 찬 270개 + 남은 조각 1개
        assertEquals(271, slices.size)
    }

    @Test
    fun exactMultipleHasNoEmptyTail() {
        val slices = VitalsStore.readSlices(0L, 3 * step)
        assertEquals(listOf(0L to step, step to 2 * step, 2 * step to 3 * step), slices)
    }

    @Test
    fun shortRangeIsOneSlice() {
        assertEquals(listOf(10L to 20L), VitalsStore.readSlices(10L, 20L))
    }

    @Test
    fun emptyOrReversedRangeHasNoSlices() {
        assertTrue(VitalsStore.readSlices(5L, 5L).isEmpty())
        assertTrue(VitalsStore.readSlices(6L, 5L).isEmpty())
    }
}
