package com.safeshift.app

import com.safeshift.app.WorkEventType.WORK_END
import com.safeshift.app.WorkEventType.WORK_START
import com.safeshift.app.WorkEventType.WORK_START_REJECTED
import com.safeshift.app.analysis.WallClock
import org.junit.Assert.assertEquals
import org.junit.Test

/** '내 기록' 지난 근무: 근무 기록을 근무 한 번씩으로 묶는 규칙([WorkHistory.pairShifts])과 휴식 시각 글자. */
class WorkHistoryTest {

    private fun ev(id: Long, type: WorkEventType, at: Long) = WorkHistory.Event(id, type, at)

    @Test
    fun pairsStartWithNextEndNewestFirst() {
        val shifts = WorkHistory.pairShifts(listOf(ev(1, WORK_START, 100), ev(2, WORK_END, 200), ev(3, WORK_START, 300), ev(4, WORK_END, 400)))
        assertEquals(
            listOf(WorkHistory.Shift(3, 300, 400, ongoing = false), WorkHistory.Shift(1, 100, 200, ongoing = false)),
            shifts,
        )
    }

    @Test
    fun lastStartWithoutEndIsOngoing() {
        val shifts = WorkHistory.pairShifts(listOf(ev(1, WORK_START, 100), ev(2, WORK_END, 200), ev(3, WORK_START, 300)))
        assertEquals(WorkHistory.Shift(3, 300, null, ongoing = true), shifts.first())
    }

    @Test
    fun startFollowedByStartHasNoEnd() {
        // 앱이 죽어 근무 종료가 남지 않고 다음 근무를 시작한 경우: 앞 근무는 끝 시각을 모르는 지난 근무다.
        val shifts = WorkHistory.pairShifts(listOf(ev(1, WORK_START, 100), ev(2, WORK_START, 300), ev(3, WORK_END, 400)))
        assertEquals(
            listOf(WorkHistory.Shift(2, 300, 400, ongoing = false), WorkHistory.Shift(1, 100, null, ongoing = false)),
            shifts,
        )
    }

    @Test
    fun rejectedStartIsNotAShift() {
        val shifts = WorkHistory.pairShifts(listOf(ev(1, WORK_START, 100), ev(2, WORK_START_REJECTED, 110), ev(3, WORK_START, 300), ev(4, WORK_END, 400)))
        assertEquals(listOf(WorkHistory.Shift(3, 300, 400, ongoing = false)), shifts)
    }

    @Test
    fun endWithoutStartIsIgnored() {
        // 동의 철회 뒤에 남기는 근무 종료 하나(근무 시작 없음)는 근무가 아니다.
        assertEquals(emptyList<WorkHistory.Shift>(), WorkHistory.pairShifts(listOf(ev(1, WORK_END, 100))))
    }

    @Test
    fun clockIsWallClockTime() {
        assertEquals("14:05", WorkHistory.clock(WallClock.parse("2026-11-30T14:05:59")))
        assertEquals("09:00", WorkHistory.clock(WallClock.parse("2026-11-30T09:00:00")))
    }
}
