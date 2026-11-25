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
        val first = gate.begin()
        assertEquals(true, gate.busy)
        gate.queue()
        assertEquals(true, gate.end(first))
        assertEquals(false, gate.busy)
        // 다시 보낸 것이 끝나면 더 보낼 것이 없다.
        assertEquals(false, gate.end(gate.begin()))
    }

    @Test
    fun gateIgnoresLateReplyOfTimedOutSend() {
        // 시간 제한으로 끝낸 전송의 늦은 답이 다음 전송을 끝난 것으로 만들면 안 된다.
        val gate = WatchSchedule.Gate()
        val first = gate.begin()
        assertEquals(false, gate.end(first))
        val second = gate.begin()
        assertEquals(null, gate.end(first))
        assertEquals(true, gate.busy)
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
