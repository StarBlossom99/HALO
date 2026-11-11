package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 규칙 사유 3개(배터리, 미착용, 연결 끊김)와 근무 버튼 전환을 검사한다(6단계, [StatusRules]).
 * 잘못 열면 관리자에게 헛알림이 가고, 잘못 닫으면 근무 중 위험을 놓친다.
 */
class StatusRulesTest {
    private val now = 1_000_000_000L

    // 근무 중, 배터리 충분, 착용, 방금 수신한 기본 상태.
    private val normal = StatusInputs(
        phase = WorkPhase.WORKING,
        batteryPercent = 80,
        charging = false,
        worn = true,
        lastReceivedAt = now - 1_000,
        watchSince = now - 600_000,
        now = now,
    )

    private fun eval(inputs: StatusInputs, open: Set<String> = emptySet()) = StatusRules.evaluate(open, inputs)

    @Test
    fun normalWorkHasNoReason() {
        assertEquals(emptySet<String>(), eval(normal))
    }

    @Test
    fun workStartNeedsConnectedAndWornWatch() {
        // 시안 v6(2026-11-11): 20초 안에 받았고 착용이면 시작할 수 있다.
        assertNull(StatusRules.watchStartProblem(true, now - 20_000, now))
        // 받은 적이 없거나 20초를 넘겼으면 연결 문구.
        assertEquals(true, StatusRules.watchStartProblem(true, null, now)?.contains("연결"))
        assertEquals(true, StatusRules.watchStartProblem(true, now - 20_001, now)?.contains("연결"))
        // 연결돼 있어도 착용을 모르거나 벗었으면 시작하지 않는다.
        assertEquals(true, StatusRules.watchStartProblem(null, now - 1_000, now)?.contains("아직"))
        assertEquals(true, StatusRules.watchStartProblem(false, now - 1_000, now)?.contains("착용"))
    }

    @Test
    fun lowBatteryOpensAtTenAndClosesAtFifteenOrCharging() {
        assertEquals(setOf(Reasons.LOW_BATTERY), eval(normal.copy(batteryPercent = 10)))
        assertEquals(emptySet<String>(), eval(normal.copy(batteryPercent = 11)))
        // 10~15% 사이에서는 지금 상태를 유지한다.
        assertEquals(setOf(Reasons.LOW_BATTERY), eval(normal.copy(batteryPercent = 12), setOf(Reasons.LOW_BATTERY)))
        assertEquals(emptySet<String>(), eval(normal.copy(batteryPercent = 15), setOf(Reasons.LOW_BATTERY)))
        assertEquals(emptySet<String>(), eval(normal.copy(batteryPercent = 5, charging = true), setOf(Reasons.LOW_BATTERY)))
    }

    @Test
    fun lowBatteryIsNotOpenedOffDuty() {
        assertEquals(emptySet<String>(), eval(normal.copy(phase = WorkPhase.OFF_WORK, batteryPercent = 5)))
        assertEquals(emptySet<String>(), eval(normal.copy(phase = WorkPhase.BEFORE_WORK, batteryPercent = 5)))
    }

    // PR #37 리뷰: 낮은 배터리로 퇴근해도 퇴근한 작업자가 경고로 남지 않게 근무 밖이면 닫는다.
    @Test
    fun lowBatteryIsClosedOffDutyEvenIfStillLow() {
        val open = setOf(Reasons.LOW_BATTERY)
        assertEquals(emptySet<String>(), eval(normal.copy(phase = WorkPhase.OFF_WORK, batteryPercent = 5), open))
        assertEquals(emptySet<String>(), eval(normal.copy(phase = WorkPhase.OFF_WORK, batteryPercent = null, charging = null), open))
        assertEquals(true, Reasons.LOW_BATTERY in Reasons.CLOSED_AT_WORK_END)
    }

    @Test
    fun offWristOpensOnDutyIncludingBreakOnly() {
        assertEquals(setOf(Reasons.OFF_WRIST), eval(normal.copy(worn = false)))
        assertEquals(setOf(Reasons.OFF_WRIST), eval(normal.copy(phase = WorkPhase.BREAK, worn = false)))
        assertEquals(emptySet<String>(), eval(normal.copy(phase = WorkPhase.OFF_WORK, worn = false)))
        // 다시 차면 닫는다.
        assertEquals(emptySet<String>(), eval(normal, setOf(Reasons.OFF_WRIST)))
    }

    @Test
    fun unknownValuesKeepTheCurrentState() {
        val unknown = normal.copy(batteryPercent = null, charging = null, worn = null)
        assertEquals(setOf(Reasons.LOW_BATTERY, Reasons.OFF_WRIST), eval(unknown, setOf(Reasons.LOW_BATTERY, Reasons.OFF_WRIST)))
        assertEquals(emptySet<String>(), eval(unknown))
    }

    @Test
    fun disconnectedOpensAfterSixtySecondsWithoutData() {
        assertEquals(emptySet<String>(), eval(normal.copy(lastReceivedAt = now - 59_999)))
        assertEquals(setOf(Reasons.WATCH_DISCONNECTED), eval(normal.copy(lastReceivedAt = now - 60_000)))
        assertEquals(setOf(Reasons.WATCH_DISCONNECTED), eval(normal.copy(lastReceivedAt = null)))
        // 데이터가 다시 들어오면 닫는다.
        assertEquals(emptySet<String>(), eval(normal, setOf(Reasons.WATCH_DISCONNECTED)))
    }

    @Test
    fun disconnectedCountsFromWorkStartOrEngineStart() {
        // 근무를 막 시작했거나 앱이 막 켜졌으면 그 전의 공백은 세지 않는다.
        assertEquals(emptySet<String>(), eval(normal.copy(lastReceivedAt = null, watchSince = now - 30_000)))
        assertEquals(emptySet<String>(), eval(normal.copy(phase = WorkPhase.OFF_WORK, lastReceivedAt = null)))
    }

    @Test
    fun closingOneOfTwoReasonsKeepsTheOther() {
        val both = eval(normal.copy(batteryPercent = 8, worn = false))
        assertEquals(setOf(Reasons.LOW_BATTERY, Reasons.OFF_WRIST), both)
        assertEquals(setOf(Reasons.LOW_BATTERY), eval(normal.copy(batteryPercent = 8), both))
    }

    @Test
    fun workButtonsFollowThePhase() {
        assertEquals(listOf(WorkEventType.WORK_START), StatusRules.eventsFor(WorkPhase.BEFORE_WORK, WorkAction.START_WORK))
        assertEquals(listOf(WorkEventType.WORK_START), StatusRules.eventsFor(WorkPhase.OFF_WORK, WorkAction.START_WORK))
        assertNull(StatusRules.eventsFor(WorkPhase.WORKING, WorkAction.START_WORK))
        assertEquals(listOf(WorkEventType.BREAK_START), StatusRules.eventsFor(WorkPhase.WORKING, WorkAction.START_BREAK))
        assertNull(StatusRules.eventsFor(WorkPhase.BREAK, WorkAction.START_BREAK))
        assertEquals(listOf(WorkEventType.BREAK_END), StatusRules.eventsFor(WorkPhase.BREAK, WorkAction.END_BREAK))
        // 휴게 중에 근무를 끝내면 휴게 끝을 먼저 남긴다.
        assertEquals(
            listOf(WorkEventType.BREAK_END, WorkEventType.WORK_END),
            StatusRules.eventsFor(WorkPhase.BREAK, WorkAction.END_WORK),
        )
        assertNull(StatusRules.eventsFor(WorkPhase.OFF_WORK, WorkAction.END_WORK))
    }

    @Test
    fun phaseComesFromTheLastEvent() {
        assertEquals(WorkPhase.BEFORE_WORK, StatusRules.phaseOf(null))
        assertEquals(WorkPhase.BREAK, StatusRules.phaseOf(WorkEventType.BREAK_START))
        assertEquals(WorkPhase.WORKING, StatusRules.phaseOf(WorkEventType.BREAK_END))
        assertEquals(WorkPhase.OFF_WORK, StatusRules.phaseOf(WorkEventType.WORK_END))
    }

    @Test
    fun retryDelayDoublesUpToFiveMinutes() {
        assertEquals(5_000L, StatusRules.retryDelayMs(1))
        assertEquals(10_000L, StatusRules.retryDelayMs(2))
        assertEquals(300_000L, StatusRules.retryDelayMs(7))
        assertEquals(300_000L, StatusRules.retryDelayMs(100))
    }

    @Test
    fun rejectedWorkStartReturnsToBeforeWork() {
        // 서버가 근무 시작을 동의 없음으로 거절하면 이 기록이 마지막이 되고, 다시 근무를 시작할 수 있어야 한다(7단계).
        assertEquals(WorkPhase.BEFORE_WORK, StatusRules.phaseOf(WorkEventType.WORK_START_REJECTED))
        assertEquals(listOf(WorkEventType.WORK_START), StatusRules.eventsFor(WorkPhase.BEFORE_WORK, WorkAction.START_WORK))
    }

    @Test
    fun onlyWorkStartReportCountsAsRejectedWorkStart() {
        // PR #51 리뷰 1: 403 CONSENT_REQUIRED를 받은 보고가 근무 시작일 때만 폰 근무를 되돌린다.
        val start = """{"phase":"WORKING","workEvent":"WORK_START","changedAt":"2026-11-11T04:57:45.917Z","clientEventId":"a"}"""
        val breakEnd = """{"phase":"WORKING","workEvent":"BREAK_END","changedAt":"2026-11-11T05:10:00Z","clientEventId":"b"}"""
        val oldApp = """{"phase":"WORKING","changedAt":"2026-11-11T05:10:00Z","clientEventId":"c"}"""

        assertEquals(java.time.Instant.parse("2026-11-11T04:57:45.917Z").toEpochMilli(), StatusRules.workStartAtOf(start))
        assertNull(StatusRules.workStartAtOf(breakEnd))
        assertNull(StatusRules.workStartAtOf(oldApp))
        assertNull(StatusRules.workStartAtOf("not json"))
    }

    @Test
    fun onlyReportsOfTheRejectedShiftAreDropped() {
        // PR #51 리뷰 2: 오프라인 근무 A가 늦게 거절돼도, 그 뒤 새로 시작한 근무 B의 보고는 지우지 않는다.
        val later = listOf(
            11L to "BREAK_START",
            12L to "BREAK_END",
            13L to "WORK_END",
            14L to "WORK_START",
            15L to "WORK_END",
        )
        assertEquals(listOf(11L, 12L, 13L), StatusRules.reportsOfRejectedShift(later))
        // 버튼 값이 없는 보고(7단계 이전)도 다음 근무 시작 전까지는 같은 근무로 본다.
        assertEquals(listOf(21L), StatusRules.reportsOfRejectedShift(listOf(21L to null, 22L to "WORK_START")))
        assertEquals(emptyList<Long>(), StatusRules.reportsOfRejectedShift(listOf(31L to "WORK_START")))
    }
}
