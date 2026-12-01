package com.safeshift.app

import com.safeshift.app.AnalysisRules.Ending
import com.safeshift.app.analysis.Monitor
import com.safeshift.app.analysis.MonitorEvent
import com.safeshift.app.analysis.RecoveryEvent
import com.safeshift.app.analysis.Segment
import com.safeshift.app.analysis.Verdict
import com.safeshift.app.analysis.WallClock
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    // ------------------------------------------------------------ 알림(5단계)

    private fun rest(no: Int, t: Long, verdict: String = Verdict.CANDIDATE) =
        RecoveryEvent(restNo = no, restTime = t, verdict = verdict, triggers = "회복 규칙")

    private fun watch(kind: String, start: Long, fired: Long) =
        MonitorEvent(kind, Monitor.LONG, start, fired, null, Segment.WORK, 150.0, Double.NaN, Double.NaN, 600.0, 300.0)

    /** 회복 판정 후보는 휴식 창 끝(T + 7분), 상시 감시는 발생 시각 순으로 하나씩. 후보가 아닌 휴식은 알리지 않는다. */
    @Test
    fun alertsInOrderOfWhenTheyHappened() {
        val t = start
        val plan = AnalysisRules.planAlerts(
            listOf(rest(1, t), rest(2, t + 30 * min, Verdict.NORMAL)),
            listOf(watch(Monitor.MIN_SAFETY, t - 20 * min, t + 3 * min)),
            nowWall = t + 9 * min,
        )
        assertEquals(emptyList<AnalysisRules.AlertItem>(), plan.stale)
        assertEquals(AnalysisRules.AlertItem.Watch(watch(Monitor.MIN_SAFETY, t - 20 * min, t + 3 * min)), plan.next)
        assertEquals("MIN_SAFETY", plan.next!!.source)
        val only = AnalysisRules.planAlerts(listOf(rest(1, t)), emptyList(), t + 9 * min).next as AnalysisRules.AlertItem.Recovery
        assertEquals(t + 7 * min, only.at)
        assertEquals(AnalysisRules.SOURCE_RECOVERY, only.source)
    }

    /** 생긴 지 10분이 넘으면 늦게 울리지 않고 '지남'이다. */
    @Test
    fun staleAlertsAreNotRaised() {
        val t = start
        val plan = AnalysisRules.planAlerts(listOf(rest(1, t)), listOf(watch(Monitor.PULSE_LOSS, t + 15 * min, t + 16 * min)), t + 18 * min)
        assertEquals(listOf(1), plan.stale.map { (it as AnalysisRules.AlertItem.Recovery).event.restNo })
        assertEquals(t + 16 * min, plan.next!!.at)
        assertEquals(10 * min, AnalysisRules.STALE_MS)
    }

    @Test
    fun alertedReflectsWhatHappened() {
        assertEquals(Verdict.ALERT_SENT, AnalysisRules.alertedOf(AnalysisRules.RESULT_RAISED, CancelRules.State.PENDING))
        assertEquals(Verdict.ALERT_SENT, AnalysisRules.alertedOf(AnalysisRules.RESULT_RAISED, CancelRules.State.SENT))
        assertEquals(Verdict.ALERT_CANCELLED, AnalysisRules.alertedOf(AnalysisRules.RESULT_RAISED, CancelRules.State.CANCELLED_BY_WORKER))
        assertEquals(Verdict.ALERT_NONE, AnalysisRules.alertedOf(AnalysisRules.blocked("생체 이상 사유가 이미 열려 있습니다"), null))
        assertEquals(Verdict.ALERT_NONE, AnalysisRules.alertedOf(AnalysisRules.RESULT_STALE, null))
    }

    /**
     * 작업자가 취소한 맥박 신호 소실만 그 근무를 학습에서 빼는 이유로 치지 않는다(2026-12-01). 최소 안전선은 취소해도,
     * 맥박 신호 소실도 관리자에게 갔거나 올리지 못했으면 그대로 뺀다.
     */
    @Test
    fun onlyCancelledPulseLossKeepsLearning() {
        val raised = AnalysisRules.RESULT_RAISED
        val cancelled = CancelRules.State.CANCELLED_BY_WORKER
        assertTrue(AnalysisRules.cancelKeepsLearning(Monitor.PULSE_LOSS, raised, cancelled))
        assertEquals(false, AnalysisRules.cancelKeepsLearning(Monitor.MIN_SAFETY, raised, cancelled))
        assertEquals(false, AnalysisRules.cancelKeepsLearning(Monitor.PULSE_LOSS, raised, CancelRules.State.SENT))
        assertEquals(false, AnalysisRules.cancelKeepsLearning(Monitor.PULSE_LOSS, raised, CancelRules.State.PENDING))
        assertEquals(false, AnalysisRules.cancelKeepsLearning(Monitor.PULSE_LOSS, AnalysisRules.RESULT_STALE, null))
        assertEquals(false, AnalysisRules.cancelKeepsLearning(Monitor.PULSE_LOSS, null, null))
    }

    /** 맥박 신호 소실 알림이 아직 취소 창 안이면 근무 확정을 기다리되, 근무 끝 + 10분 뒤에는 기다리지 않는다(PR #237 리뷰 1). */
    @Test
    fun commitWaitsWhilePulseLossCanStillBeCancelled() {
        val end = start
        val pending = listOf(CancelRules.State.SENT, CancelRules.State.PENDING)
        assertTrue(AnalysisRules.waitForPendingCancel(pending, end + 2 * min, end))
        assertEquals(false, AnalysisRules.waitForPendingCancel(pending, end + AnalysisRules.PENDING_CANCEL_WAIT_MS, end))
        assertEquals(false, AnalysisRules.waitForPendingCancel(listOf(CancelRules.State.CANCELLED_BY_WORKER, CancelRules.State.SENT, null), end + 2 * min, end))
        assertEquals(false, AnalysisRules.waitForPendingCancel(emptyList(), end + 2 * min, end))
    }

    /** 다시 분석해 찾은 맥박 신호 소실은 시작 시각이 같으면 취소한 그 사건이다. 다른 시작·다른 종류는 아니다. */
    @Test
    fun cancelledIncidentMatchesPulseLossByStart() {
        val t = start
        val cancelled = listOf(watch(Monitor.PULSE_LOSS, t, t + min))
        assertTrue(AnalysisRules.cancelledIncident(watch(Monitor.PULSE_LOSS, t, t + 2 * min), cancelled))
        assertEquals(false, AnalysisRules.cancelledIncident(watch(Monitor.PULSE_LOSS, t + 5 * min, t + 6 * min), cancelled))
        assertEquals(false, AnalysisRules.cancelledIncident(watch(Monitor.MIN_SAFETY, t, t + min), cancelled))
        assertEquals(false, AnalysisRules.cancelledIncident(watch(Monitor.PULSE_LOSS, t, t + min), emptyList()))
    }

    /** 상시 감시 사건은 잠깐 막힌 경우(다른 알림 대기·취소 직후 3분)에만 다시 올리고, 회복 판정 후보는 버린다(PR #132 리뷰 3). */
    @Test
    fun onlyMonitorEventsRetryAfterTemporaryBlocks() {
        val now = 10_000_000L
        val cooldown = CancelRules.raiseBlock(onDuty = true, pending = false, reasonOpen = false, lastCancelledAt = now - 60_000, now = now)!!
        val pending = CancelRules.raiseBlock(onDuty = true, pending = true, reasonOpen = false, lastCancelledAt = null, now = now)!!
        val open = CancelRules.raiseBlock(onDuty = true, pending = false, reasonOpen = true, lastCancelledAt = null, now = now)!!
        val offDuty = CancelRules.raiseBlock(onDuty = false, pending = false, reasonOpen = false, lastCancelledAt = null, now = now)!!
        val pulse = AnalysisRules.AlertItem.Watch(watch(Monitor.PULSE_LOSS, start, start + min))
        val recovery = AnalysisRules.AlertItem.Recovery(rest(1, start))
        assertEquals(listOf(true, true, false, false), listOf(cooldown, pending, open, offDuty).map { AnalysisRules.retriesAfterBlock(pulse, it) })
        assertEquals(false, AnalysisRules.retriesAfterBlock(recovery, cooldown))
    }

    /** 착용 안내는 휴식 창 끝(T + 7분)에 생긴 것으로 본다. 회복 시작을 못 찾아 판정 시각이 T여도 휴식 뒤 분석 때 빠지지 않는다(리뷰 2). */
    @Test
    fun poorGuideCountsFromTheRestWindowEnd() {
        val t = start
        val guide = com.safeshift.app.analysis.PoorEvent(t, com.safeshift.app.analysis.MeasurementPoor.GUIDE, 2, 2, Verdict.HOLD_CONTACT)
        assertEquals(t + 7 * min, AnalysisRules.poorGuideAt(guide, mapOf(2 to t)))
        // 휴식 뒤 다시 분석(T + 10분)에도 10분 안이라 안내를 띄운다.
        assertTrue(t + 10 * min - AnalysisRules.poorGuideAt(guide, mapOf(2 to t)) <= AnalysisRules.STALE_MS)
        assertEquals(t, AnalysisRules.poorGuideAt(guide, emptyMap()))
    }

    @Test
    fun sosInsideTheShiftOnly() {
        assertEquals(true, AnalysisRules.sosInShift(s + 5, s, s + 10))
        assertEquals(false, AnalysisRules.sosInShift(s - 1, s, s + 10))
        assertEquals(false, AnalysisRules.sosInShift(null, s, s + 10))
    }

    /** 판정 근거는 JSON 이고 값이 없으면 null 이다(NaN 을 넣으면 JSONObject 가 예외를 냄). */
    @Test
    fun evidenceIsJsonWithoutNan() {
        val r = JSONObject(AnalysisRules.evidence(AnalysisRules.AlertItem.Recovery(rest(3, start))))
        assertEquals("RECOVERY", r.getString("type"))
        assertEquals(3, r.getInt("restNo"))
        assertEquals("회복 규칙", r.getString("triggers"))
        assertTrue(r.isNull("frac1min"))
        val w = JSONObject(AnalysisRules.evidence(AnalysisRules.AlertItem.Watch(watch(Monitor.MIN_SAFETY, start, start + 10 * min))))
        assertEquals("MIN_SAFETY", w.getString("type"))
        assertEquals(150.0, w.getDouble("threshold"), 0.0)
        assertTrue(w.isNull("hrPeak"))
    }

    /** 근무 시작 기록을 찾지 못하면(기록이 지워짐) 진행 중이 아닌 한 지금 끝난 것으로 본다. */
    @Test
    fun missingStartRecord() {
        assertEquals(Ending.Ongoing, AnalysisRules.ending(s, emptyList(), active = true, now = s + 5))
        assertEquals(Ending.Ended(s + 5), AnalysisRules.ending(s, emptyList(), active = false, now = s + 5))
    }
}
