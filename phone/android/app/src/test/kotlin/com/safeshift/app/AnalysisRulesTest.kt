package com.safeshift.app

import com.safeshift.app.AnalysisRules.Ending
import com.safeshift.app.analysis.WallClock
import org.junit.Assert.assertEquals
import org.junit.Test

class AnalysisRulesTest {
    private val min = 60_000L
    private val start = WallClock.parse("2026-11-23T09:00:00.000")

    /**
     * 1시간 40분 / 20분: 휴식 T = 1:40, 3:40(오전), 6:40(점심 직후), 8:40, 10:40(시간표는 근무 시작 + 12시간까지).
     * 휴식 창은 T + 7분에 끝나고 2분을 더 기다린다.
     */
    @Test
    fun restIsDueTwoMinutesAfterItsWindowEnds() {
        fun due(h: Int, m: Int) = AnalysisRules.dueRests(start, 100, 20, start + (h * 60 + m) * min)
        assertEquals(0, due(1, 48))
        assertEquals(1, due(1, 49))
        assertEquals(1, due(3, 48))
        assertEquals(2, due(3, 49))
        assertEquals(3, due(6, 49))
        assertEquals(4, due(8, 49))
        assertEquals(4, due(10, 48))
        assertEquals(5, due(10, 49))
    }

    /** 기본값 50분 / 10분이면 9시간 근무에 휴식 8번(0:50 ~ 3:50, 점심 4:00 ~ 5:00, 5:50 ~ 8:50). */
    @Test
    fun defaultScheduleHasEightRestsInNineHours() {
        assertEquals(8, AnalysisRules.dueRests(start, 50, 10, start + (8 * 60 + 59) * min))
    }

    private val s = 1_000_000L

    @Test
    fun shiftEndsAtWorkEnd() {
        val ev = listOf(WorkEventType.WORK_START to s, WorkEventType.BREAK_START to s + 10, WorkEventType.WORK_END to s + 99)
        assertEquals(Ending.Ended(s + 99), AnalysisRules.ending(s, ev, active = false, now = s + 200))
    }

    @Test
    fun rejectedStartIsNotAShift() {
        val ev = listOf(WorkEventType.WORK_START to s, WorkEventType.WORK_START_REJECTED to s + 5)
        assertEquals(Ending.Rejected, AnalysisRules.ending(s, ev, active = false, now = s + 200))
    }

    @Test
    fun activeShiftWithoutEndIsOngoingForTwelveHours() {
        val ev = listOf(WorkEventType.WORK_START to s)
        assertEquals(Ending.Ongoing, AnalysisRules.ending(s, ev, active = true, now = s + 5))
        val cap = s + AnalysisRules.MAX_SHIFT_MS
        assertEquals(Ending.Ended(cap), AnalysisRules.ending(s, ev, active = true, now = cap + 1))
    }

    /** 끝 기록이 없는데 진행 중도 아니면(시간표가 지워짐) 지금 끝난 것으로, 다음 근무 시작이 있으면 그때 끝난 것으로 본다. */
    @Test
    fun shiftWithoutEndRecord() {
        assertEquals(Ending.Ended(s + 50), AnalysisRules.ending(s, listOf(WorkEventType.WORK_START to s), active = false, now = s + 50))
        val ev = listOf(WorkEventType.WORK_START to s, WorkEventType.WORK_START to s + 70)
        assertEquals(Ending.Ended(s + 70), AnalysisRules.ending(s, ev, active = false, now = s + 500))
        // 12시간을 넘긴 근무 종료는 12시간에서 자른다.
        val late = listOf(WorkEventType.WORK_START to s, WorkEventType.WORK_END to s + AnalysisRules.MAX_SHIFT_MS + 9)
        assertEquals(Ending.Ended(s + AnalysisRules.MAX_SHIFT_MS), AnalysisRules.ending(s, late, active = false, now = s + 2 * AnalysisRules.MAX_SHIFT_MS))
    }

    /** 근무 시작 기록을 찾지 못하면(기록이 지워짐) 진행 중이 아닌 한 지금 끝난 것으로 본다. */
    @Test
    fun missingStartRecord() {
        assertEquals(Ending.Ongoing, AnalysisRules.ending(s, emptyList(), active = true, now = s + 5))
        assertEquals(Ending.Ended(s + 5), AnalysisRules.ending(s, emptyList(), active = false, now = s + 5))
    }
}
