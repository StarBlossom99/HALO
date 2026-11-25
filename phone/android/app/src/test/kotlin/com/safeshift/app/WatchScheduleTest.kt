package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 워치에 보낼 일정 고르기([WatchSchedule])를 검사한다. 잘못 고르면 근무 밖에 재거나 하루 시간표가 지워진다. */
class WatchScheduleTest {
    /** [phase]에서 고른 일정. 나머지 값의 기본은 시간표가 있고 워치가 하루 시간표를 아는 보통 경우다. */
    private fun choose(phase: WorkPhase, hasPlan: Boolean = true, info: Boolean = true, dayPlan: Boolean = true) =
        WatchSchedule.choose(phase.collecting, hasPlan, info, dayPlan)

    @Test
    fun offDutyIsAlwaysIdle() {
        // 근무 종료 뒤뿐 아니라 근무를 한 번도 시작하지 않은 때도 센서를 켜지 않는다(2026-11-25).
        for (phase in listOf(WorkPhase.BEFORE_WORK, WorkPhase.OFF_WORK)) {
            assertEquals(WatchSchedule.Choice.IDLE, choose(phase))
            assertEquals(WatchSchedule.Choice.IDLE, choose(phase, hasPlan = false, info = false, dayPlan = false))
        }
    }

    @Test
    fun onDutyWithPlanSendsDayPlan() {
        assertEquals(WatchSchedule.Choice.DAY_PLAN, choose(WorkPhase.WORKING))
        assertEquals(WatchSchedule.Choice.DAY_PLAN, choose(WorkPhase.BREAK))
    }

    @Test
    fun waitsForWatchInfoInsteadOfErasingThePlan() {
        // 근무 중 폰 앱이 다시 켜져 워치 정보를 아직 모르면, 운영 일정으로 워치의 하루 시간표를 지우지 않는다.
        assertEquals(WatchSchedule.Choice.WAIT_FOR_INFO, choose(WorkPhase.WORKING, info = false, dayPlan = false))
    }

    @Test
    fun oldWatchOrNoPlanUsesOperatingSchedule() {
        assertEquals(WatchSchedule.Choice.OPERATING, choose(WorkPhase.WORKING, dayPlan = false))
        assertEquals(WatchSchedule.Choice.OPERATING, choose(WorkPhase.WORKING, hasPlan = false, info = false))
    }

    @Test
    fun gateSendsOneAtATimeAndChoosesAgain() {
        // PR #155 리뷰 1: 센서 없는 일정을 보내는 사이 근무를 시작하면, 끝난 뒤 다시 골라 하루 시간표를 보내야 한다.
        val gate = WatchSchedule.Gate()
        val first = gate.begin("idle")
        assertEquals(true, gate.busy)
        gate.queue()
        assertEquals(true, gate.end(first))
        assertEquals(false, gate.busy)
        // 다시 보낸 것이 끝나면 더 보낼 것이 없다.
        assertEquals(false, gate.end(gate.begin("plan 1")))
    }

    @Test
    fun lateIdleAfterPlanMustSendThePlanAgain() {
        // 시간 제한을 넘긴 센서 없는 일정이 하루 시간표보다 늦게 닿으면 시간표가 지워진다. 지금 일정을 다시 보내야 한다.
        val gate = WatchSchedule.Gate()
        val idle = gate.begin("idle")
        gate.queue()
        assertEquals(true, gate.timeout(idle))
        val plan = gate.begin("plan 1")
        // 늦은 답은 보내는 중인 시간표를 끝난 것으로 만들지 않는다.
        assertEquals(null, gate.end(idle))
        assertEquals(true, gate.busy)
        assertEquals(WatchSchedule.Late.STALE, gate.late(idle))
        // 다시 보낼 것이 줄을 서고, 시간표 전송이 끝나면 한 번 더 보낸다.
        gate.queue()
        assertEquals(true, gate.end(plan))
        assertEquals(false, gate.end(gate.begin("plan 1")))
        // 같은 늦은 답을 두 번 처리하지 않는다.
        assertEquals(WatchSchedule.Late.NONE, gate.late(idle))
    }

    @Test
    fun lateReplyOfTheSameScheduleIsNotSentAgain() {
        // 느린 연결에서 같은 시간표를 끝없이 다시 보내지 않는다.
        val gate = WatchSchedule.Gate()
        val first = gate.begin("plan 1")
        assertEquals(false, gate.timeout(first))
        val second = gate.begin("plan 1")
        assertEquals(WatchSchedule.Late.SAME, gate.late(first))
        assertEquals(false, gate.timeout(second))
        // 그 뒤에 보낸 것이 없어도 같다.
        assertEquals(WatchSchedule.Late.SAME, gate.late(second))
    }

    @Test
    fun timeoutAfterReplyDoesNothing() {
        // 답이 먼저 왔으면 시간 제한은 아무 일도 하지 않고, 다음 전송을 끝내지도 않는다.
        val gate = WatchSchedule.Gate()
        val first = gate.begin("idle")
        assertEquals(false, gate.end(first))
        val second = gate.begin("plan 1")
        assertEquals(null, gate.timeout(first))
        assertEquals(true, gate.busy)
        assertEquals(WatchSchedule.Late.NONE, gate.late(first))
        assertEquals(false, gate.end(second))
    }

    @Test
    fun firstWorkStartChangesCollecting() {
        // StatusEngine은 collecting이 바뀔 때 일정을 다시 보낸다. 첫 근무(BEFORE_WORK → WORKING)에서도 바뀌어야
        // 하루 시간표가 간다(2026-11-24 시범에서 빠진 원인으로 봄).
        assertNotEquals(WorkPhase.BEFORE_WORK.collecting, WorkPhase.WORKING.collecting)
        assertNotEquals(WorkPhase.OFF_WORK.collecting, WorkPhase.WORKING.collecting)
        assertEquals(WorkPhase.WORKING.collecting, WorkPhase.BREAK.collecting)
    }
}
