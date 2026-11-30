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

    @Test
    fun lunchGraceDoesNotOpenDeviceReasons() {
        // 점심(휴게로 자동 기록됨)에는 벗거나 끊기거나 배터리가 낮아도 새로 열지 않는다(2026-11-13).
        val lunch = normal.copy(phase = WorkPhase.BREAK, lunchGrace = true)
        assertEquals(emptySet<String>(), eval(lunch.copy(worn = false)))
        assertEquals(emptySet<String>(), eval(lunch.copy(batteryPercent = 5)))
        assertEquals(emptySet<String>(), eval(lunch.copy(lastReceivedAt = now - 600_000)))
        // 점심이 끝난 뒤 5분 유예는 단계가 작업 중이어도 같다.
        assertEquals(emptySet<String>(), eval(lunch.copy(phase = WorkPhase.WORKING, worn = false, batteryPercent = 5, lastReceivedAt = null)))
        // 유예가 끝났는데 그대로면 다음 판정에서 모두 연다.
        assertEquals(
            setOf(Reasons.OFF_WRIST, Reasons.LOW_BATTERY, Reasons.WATCH_DISCONNECTED),
            eval(normal.copy(worn = false, batteryPercent = 5, lastReceivedAt = null)),
        )
    }

    @Test
    fun lunchGraceKeepsReasonsOpenedBeforeLunchUntilTheyClear() {
        // 점심 전에 열린 사유는 닫지 않고(C-3 팀 결정 대기), 평소 조건대로 풀리면 닫는다.
        val lunch = normal.copy(phase = WorkPhase.BREAK, lunchGrace = true)
        assertEquals(setOf(Reasons.OFF_WRIST), eval(lunch.copy(worn = false), setOf(Reasons.OFF_WRIST)))
        assertEquals(emptySet<String>(), eval(lunch, setOf(Reasons.OFF_WRIST)))
        assertEquals(emptySet<String>(), eval(lunch.copy(batteryPercent = 5, charging = true), setOf(Reasons.LOW_BATTERY)))
        // 하나가 열려 있다고 다른 사유가 함께 열리지 않는다.
        assertEquals(setOf(Reasons.OFF_WRIST), eval(lunch.copy(worn = false, batteryPercent = 5), setOf(Reasons.OFF_WRIST)))
        // 점심 중에 근무를 끝내면 평소처럼 닫는다.
        assertEquals(emptySet<String>(), eval(lunch.copy(phase = WorkPhase.OFF_WORK, worn = false), setOf(Reasons.OFF_WRIST)))
    }

    // 자동 기록 시험에 쓰는 근무 시작과 현장 시간표(1시간 40분 / 20분)의 휴식·점심.
    private val shiftStart = 1_000_000_000_000L
    private val siteBreaks = DayPlan.breaks(shiftStart, DayPlan.Params(100, 20))

    /** 근무 시작 뒤 [minute]분의 시각. */
    private fun at(minute: Long) = shiftStart + minute * 60_000

    /** [StatusRules.plannedEvents]의 시각을 근무 시작 뒤 분으로 바꾼 목록. */
    private fun planned(phase: WorkPhase, since: Long, now: Long) =
        StatusRules.plannedEvents(phase, since, now, siteBreaks).map { (type, ms) -> type to (ms - shiftStart) / 60_000 }

    @Test
    fun plannedBreakStartsAndEndsAtScheduleTime() {
        assertEquals(emptyList<Any>(), planned(WorkPhase.WORKING, at(0), at(100) - 1))
        assertEquals(listOf(WorkEventType.BREAK_START to 100L), planned(WorkPhase.WORKING, at(0), at(100)))
        // 남긴 뒤(마지막 기록 = 1:40)에는 다시 주지 않는다.
        assertEquals(emptyList<Any>(), planned(WorkPhase.BREAK, at(100), at(119)))
        assertEquals(listOf(WorkEventType.BREAK_END to 120L), planned(WorkPhase.BREAK, at(100), at(121)))
        // 근무 밖이면 없다.
        assertEquals(emptyList<Any>(), planned(WorkPhase.OFF_WORK, at(0), at(300)))
        assertEquals(emptyList<Any>(), planned(WorkPhase.BEFORE_WORK, at(0), at(300)))
    }

    @Test
    fun plannedBreaksMissedWhileTheAppWasDeadAreCaughtUpInOrder() {
        // 근무 시작부터 5시간 10분까지 앱이 죽어 있었어도 시간표의 시각으로 순서대로 남긴다. 3:40 휴식과 점심은 한 휴게로 잇는다.
        assertEquals(
            listOf(
                WorkEventType.BREAK_START to 100L, WorkEventType.BREAK_END to 120L,
                WorkEventType.BREAK_START to 220L, WorkEventType.BREAK_END to 300L,
            ),
            planned(WorkPhase.WORKING, at(0), at(310)),
        )
    }

    @Test
    fun plannedBreakRespectsTheBreakButton() {
        // 휴식 5분 전에 휴게를 눌렀으면 시작은 건너뛰고 끝만 시간표대로 남긴다.
        assertEquals(listOf(WorkEventType.BREAK_END to 120L), planned(WorkPhase.BREAK, at(95), at(125)))
        // 휴식 중에 휴게 끝을 눌렀으면 그 휴식의 끝은 남기지 않고 다음 휴식부터 이어진다.
        assertEquals(listOf(WorkEventType.BREAK_START to 220L), planned(WorkPhase.WORKING, at(110), at(230)))
        // 점심 바로 앞 휴식에서 휴게 끝을 눌렀으면 점심 시작에 다시 휴게가 된다.
        assertEquals(
            listOf(WorkEventType.BREAK_START to 240L, WorkEventType.BREAK_END to 300L),
            planned(WorkPhase.WORKING, at(230), at(300)),
        )
    }

    @Test
    fun plannedBreaksFromFiveSecondTicksAddUpToTheSchedule() {
        // 9시간 근무를 5초마다 판정해도 한꺼번에 본 것과 같고, 휴게 합계는 휴식 4번(80분) + 점심 60분이다.
        var phase = WorkPhase.WORKING
        var since = at(0)
        val all = mutableListOf<Pair<WorkEventType, Long>>()
        var t = at(0)
        while (t <= at(545)) {
            StatusRules.plannedEvents(phase, since, t, siteBreaks).forEach { event ->
                all += event
                phase = event.first.phaseAfter
                since = event.second
            }
            t += 5_000
        }
        assertEquals(StatusRules.plannedEvents(WorkPhase.WORKING, at(0), at(545), siteBreaks), all)
        val total = all.chunked(2).sumOf { (from, to) -> to.second - from.second }
        assertEquals(140 * 60_000L, total)
    }

    /** 자동 기록 [sinceMs] 뒤 [action]을 눌렀을 때의 결과. */
    private fun press(action: WorkAction, phase: WorkPhase, sinceMs: Long?) = StatusRules.breakButton(action, phase, sinceMs)

    @Test
    fun breakButtonPressedJustBeforeTheScreenRefreshCountsAsDone() {
        // PR #171 리뷰 1: 1:40:02에 누르면 자동 기록이 먼저 휴게로 바꾼다. 같은 동작은 거절하지 않고 성공이다.
        assertEquals(StatusRules.BreakButton.ALREADY, press(WorkAction.START_BREAK, WorkPhase.BREAK, 0))
        assertEquals(StatusRules.BreakButton.ALREADY, press(WorkAction.END_BREAK, WorkPhase.WORKING, 2_000))
    }

    @Test
    fun oppositeBreakButtonIsBlockedForAMinuteAfterAPlannedEvent() {
        // PR #171 리뷰 2: 2:00 자동 끝 직후 '휴게 시작'이 되면 점심 끝(5:00)까지 3시간 휴게가 남는다.
        assertEquals(StatusRules.BreakButton.TOO_SOON, press(WorkAction.START_BREAK, WorkPhase.WORKING, 3_000))
        // 반대: 1:40 자동 시작 직후 '휴게 끝'이 되면 그 휴식이 사라진다.
        assertEquals(StatusRules.BreakButton.TOO_SOON, press(WorkAction.END_BREAK, WorkPhase.BREAK, 59_999))
        // 1분이 지나면 평소처럼 받는다.
        assertEquals(StatusRules.BreakButton.PROCEED, press(WorkAction.START_BREAK, WorkPhase.WORKING, 60_000))
        assertEquals(StatusRules.BreakButton.PROCEED, press(WorkAction.END_BREAK, WorkPhase.BREAK, 60_000))
    }

    @Test
    fun breakButtonGuardDoesNotTouchOtherActions() {
        // 자동 기록이 없었으면 버튼은 예전과 같다(맞지 않는 동작은 eventsFor가 거절한다).
        assertEquals(StatusRules.BreakButton.PROCEED, press(WorkAction.START_BREAK, WorkPhase.BREAK, null))
        assertEquals(StatusRules.BreakButton.PROCEED, press(WorkAction.START_BREAK, WorkPhase.WORKING, null))
        // 근무 종료는 자동 기록 직후에도 막지 않는다.
        assertEquals(StatusRules.BreakButton.PROCEED, press(WorkAction.END_WORK, WorkPhase.BREAK, 0))
        assertEquals(StatusRules.BreakButton.PROCEED, press(WorkAction.START_WORK, WorkPhase.OFF_WORK, 0))
        // 근무 밖의 휴게 버튼은 성공으로 돌려주지 않는다.
        assertEquals(StatusRules.BreakButton.PROCEED, press(WorkAction.START_BREAK, WorkPhase.OFF_WORK, 0))
    }

    @Test
    fun heartbeatAfterOutboxOnlyWhenReconnected() {
        // 이슈 #173: 재시도 끝에 보냈거나 마지막 하트비트가 통신 실패였으면 다시 연결된 것이라 바로 하트비트를 보낸다.
        assertEquals(true, StatusRules.heartbeatAfterOutbox(retriedSent = true, heartbeatFailed = false))
        assertEquals(true, StatusRules.heartbeatAfterOutbox(retriedSent = false, heartbeatFailed = true))
        // 평소 보고(한 번에 보냄, 하트비트도 잘 감)는 하트비트를 더 보내지 않는다.
        assertEquals(false, StatusRules.heartbeatAfterOutbox(retriedSent = false, heartbeatFailed = false))
    }

    @Test
    fun workEndedBeforeTodayShowsAsBeforeWork() {
        // 2026-11-30: 어제 이전에 근무를 끝냈으면 작업자 화면은 근무 전이다. 기준은 종료 시각의 현지 날짜다.
        val zone = java.time.ZoneId.of("Asia/Seoul")
        fun at(text: String) = java.time.Instant.parse(text).toEpochMilli()
        val now = at("2026-11-11T03:00:00Z") // 한국 11-11 12:00
        fun shown(phase: WorkPhase, since: Long?) = StatusRules.shownPhase(phase, since, now, zone)

        assertEquals(WorkPhase.BEFORE_WORK, shown(WorkPhase.OFF_WORK, at("2026-11-10T14:59:00Z"))) // 11-10 23:59
        assertEquals(WorkPhase.OFF_WORK, shown(WorkPhase.OFF_WORK, at("2026-11-10T15:00:00Z"))) // 11-11 00:00
        assertEquals(WorkPhase.OFF_WORK, shown(WorkPhase.OFF_WORK, null))
        // 근무 중은 날짜가 바뀌어도 그대로다.
        assertEquals(WorkPhase.WORKING, shown(WorkPhase.WORKING, at("2026-11-09T00:00:00Z")))
        assertEquals(WorkPhase.BREAK, shown(WorkPhase.BREAK, at("2026-11-09T00:00:00Z")))
    }
}
