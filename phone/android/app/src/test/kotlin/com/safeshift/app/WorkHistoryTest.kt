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

    /** 따로 적지 않으면 진행 중인 근무 없이, 마지막 기록 조금 뒤에 묶는다. */
    private fun pair(events: List<WorkHistory.Event>, activeStart: Long? = null, now: Long = 1_000) =
        WorkHistory.pairShifts(events, activeStart, now)

    @Test
    fun pairsStartWithNextEndNewestFirst() {
        val shifts = pair(listOf(ev(1, WORK_START, 100), ev(2, WORK_END, 200), ev(3, WORK_START, 300), ev(4, WORK_END, 400)))
        assertEquals(
            listOf(WorkHistory.Shift(3, 300, 400, ongoing = false), WorkHistory.Shift(1, 100, 200, ongoing = false)),
            shifts,
        )
    }

    @Test
    fun lastStartWithoutEndIsOngoingOnlyWhileActive() {
        val events = listOf(ev(1, WORK_START, 100), ev(2, WORK_END, 200), ev(3, WORK_START, 300))
        assertEquals(WorkHistory.Shift(3, 300, null, ongoing = true), pair(events, activeStart = 300).first())
        // 종료 없이 로그아웃하는 등 진행 중인 근무가 아니면 끝 시각을 모르는 지난 근무다(PR #230 리뷰).
        assertEquals(WorkHistory.Shift(3, 300, null, ongoing = false), pair(events, activeStart = null).first())
        assertEquals(WorkHistory.Shift(3, 300, null, ongoing = false), pair(events, activeStart = 100).first())
    }

    @Test
    fun openShiftEndsAfterMaxShiftLikeAnalyzer() {
        // 분석 실행기(AnalysisRules.ending)처럼 시작 + 12시간이 지나면 근무 중이 아니다.
        val events = listOf(ev(1, WORK_START, 300))
        val cap = 300 + AnalysisRules.MAX_SHIFT_MS
        assertEquals(true, pair(events, activeStart = 300, now = cap - 1).first().ongoing)
        assertEquals(false, pair(events, activeStart = 300, now = cap).first().ongoing)
    }

    @Test
    fun startFollowedByStartHasNoEnd() {
        // 앱이 죽어 근무 종료가 남지 않고 다음 근무를 시작한 경우: 앞 근무는 끝 시각을 모르는 지난 근무다.
        val shifts = pair(listOf(ev(1, WORK_START, 100), ev(2, WORK_START, 300), ev(3, WORK_END, 400)))
        assertEquals(
            listOf(WorkHistory.Shift(2, 300, 400, ongoing = false), WorkHistory.Shift(1, 100, null, ongoing = false)),
            shifts,
        )
    }

    @Test
    fun rejectedStartIsNotAShift() {
        val shifts = pair(listOf(ev(1, WORK_START, 100), ev(2, WORK_START_REJECTED, 110), ev(3, WORK_START, 300), ev(4, WORK_END, 400)))
        assertEquals(listOf(WorkHistory.Shift(3, 300, 400, ongoing = false)), shifts)
    }

    @Test
    fun endWithoutStartIsIgnored() {
        // 동의 철회 뒤에 남기는 근무 종료 하나(근무 시작 없음)는 근무가 아니다.
        assertEquals(emptyList<WorkHistory.Shift>(), pair(listOf(ev(1, WORK_END, 100))))
    }

    @Test
    fun restMapCarriesAlertStateForScreen() {
        // 화면은 복사해 둔 alerted보다 알림의 지금 상태를 먼저 본다(PR #230 리뷰).
        val r = WorkHistory.Rest(1, WallClock.parse("2026-11-30T14:00:00"), "후보", null, "hr", "알림", "RAISED", alertKey = "k1")
        val m = WorkHistory.restMap(r, CancelRules.State.CANCELLED_BY_WORKER.name)
        assertEquals("CANCELLED_BY_WORKER", m["alertState"])
        assertEquals("알림", m["alerted"])
        assertEquals("14:00", m["clock"])
        assertEquals(null, WorkHistory.restMap(r)["alertState"])
    }

    @Test
    fun slowReasonReadsRuleMetricFromItsOwnNote() {
        // 회복 규칙: "개인 기준 대비 …" 항목의 지표로 까닭을 고른다(PersonalBaseline이 why에 "개인 " + Recovery.judge 문구를 넣음).
        assertEquals("hr", WorkHistory.slowReason("회복 규칙", "개인 기준 대비 frac_1min -25%"))
        assertEquals("rmssd", WorkHistory.slowReason("회복 규칙", "개인 기준 대비 rmssd_ratio -31%"))
        assertEquals("both", WorkHistory.slowReason("회복 규칙;추세", "개인 기준 대비 rmssd_ratio -31%, frac_1min -22%; 추세: frac_1min …"))
        // 추세 항목의 지표 이름은 회복 규칙 까닭으로 세지 않는다.
        assertEquals("rmssd", WorkHistory.slowReason("회복 규칙;추세", "개인 기준 대비 rmssd_ratio -31%; 추세: frac_1min 연속 2회 하락"))
        assertEquals("rule", WorkHistory.slowReason("회복 규칙", ""))
        // 회복 규칙이 아니면 추세, 그다음 마할라노비스.
        assertEquals("trend", WorkHistory.slowReason("마할라노비스;추세", "추세: rmssd_ratio 연속 2회 하락"))
        assertEquals("pattern", WorkHistory.slowReason("마할라노비스", "마할라노비스 d² 14.2 > 11.34"))
        assertEquals(null, WorkHistory.slowReason("", "기준 대비 frac_1min -25%"))
        assertEquals(null, WorkHistory.slowReason(null, null))
    }

    @Test
    fun clockIsWallClockTime() {
        assertEquals("14:05", WorkHistory.clock(WallClock.parse("2026-11-30T14:05:59")))
        assertEquals("09:00", WorkHistory.clock(WallClock.parse("2026-11-30T09:00:00")))
    }
}
