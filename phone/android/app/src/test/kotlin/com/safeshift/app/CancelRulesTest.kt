package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 11단계 생체 이상 10초 취소 규칙: 알릴지, 취소와 마감 중 무엇이 남는지, 쿨다운. */
class CancelRulesTest {
    private val created = 1_000_000L
    private val deadline = created + CancelRules.DEADLINE_MS

    @Test
    fun cancelBeforeDeadlineCancels() {
        // 3초에 취소하면 취소로 남고 관리자에게 가지 않는다.
        assertEquals(CancelRules.CancelOutcome.CANCEL, CancelRules.onCancel(CancelRules.State.PENDING, deadline, created + 3_000))
        // 9.999초도 마감 전이다.
        assertEquals(CancelRules.CancelOutcome.CANCEL, CancelRules.onCancel(CancelRules.State.PENDING, deadline, deadline - 1))
    }

    @Test
    fun cancelAtOrAfterDeadlineSendsFirst() {
        // 마감 처리가 아직 돌지 않았어도 마감 시각이 지났으면 보내고 '이미 전송됨'이다(둘 중 하나만 남음).
        assertEquals(CancelRules.CancelOutcome.SEND_THEN_LATE, CancelRules.onCancel(CancelRules.State.PENDING, deadline, deadline))
        assertEquals(CancelRules.CancelOutcome.SEND_THEN_LATE, CancelRules.onCancel(CancelRules.State.PENDING, deadline, deadline + 50))
    }

    @Test
    fun resolvedAlertsDoNotChangeAgain() {
        assertEquals(CancelRules.CancelOutcome.LATE, CancelRules.onCancel(CancelRules.State.SENT, deadline, created + 3_000))
        assertEquals(
            CancelRules.CancelOutcome.ALREADY_CANCELLED,
            CancelRules.onCancel(CancelRules.State.CANCELLED_BY_WORKER, deadline, deadline + 5_000),
        )
        // 취소된 알림은 마감이 와도 보내지 않는다.
        assertTrue(CancelRules.sendsAtDeadline(CancelRules.State.PENDING))
        assertFalse(CancelRules.sendsAtDeadline(CancelRules.State.CANCELLED_BY_WORKER))
        assertFalse(CancelRules.sendsAtDeadline(CancelRules.State.SENT))
    }

    @Test
    fun cancelAroundDeadlineNeverGivesBoth() {
        // 9.9초 무렵(9.8~10.2초) 취소: 시각마다 결과는 정확히 하나이고, 마감 전이면 취소, 아니면 전송이다.
        for (offset in -200L..200L step 10) {
            val now = deadline + offset
            val outcome = CancelRules.onCancel(CancelRules.State.PENDING, deadline, now)
            val cancelled = outcome == CancelRules.CancelOutcome.CANCEL
            val sent = outcome == CancelRules.CancelOutcome.SEND_THEN_LATE
            assertTrue("offset $offset", cancelled xor sent)
            assertEquals("offset $offset", offset < 0, cancelled)
        }
    }

    @Test
    fun raiseBlockedOffDutyPendingOrOpen() {
        assertNotNull(CancelRules.raiseBlock(onDuty = false, pending = false, reasonOpen = false, lastCancelledAt = null, now = created))
        assertNotNull(CancelRules.raiseBlock(onDuty = true, pending = true, reasonOpen = false, lastCancelledAt = null, now = created))
        assertNotNull(CancelRules.raiseBlock(onDuty = true, pending = false, reasonOpen = true, lastCancelledAt = null, now = created))
        assertNull(CancelRules.raiseBlock(onDuty = true, pending = false, reasonOpen = false, lastCancelledAt = null, now = created))
    }

    @Test
    fun cooldownIsThreeMinutesAfterCancel() {
        val cancelledAt = created
        // 취소 직후와 2분 59.999초 뒤는 막는다.
        assertNotNull(CancelRules.raiseBlock(true, false, false, cancelledAt, cancelledAt + 1))
        assertNotNull(CancelRules.raiseBlock(true, false, false, cancelledAt, cancelledAt + CancelRules.COOLDOWN_MS - 1))
        // 3분이 지나면 다시 알린다.
        assertNull(CancelRules.raiseBlock(true, false, false, cancelledAt, cancelledAt + CancelRules.COOLDOWN_MS))
        // 디버그 반복 시험은 쿨다운을 넘긴다. 다른 조건(대기 중)은 그대로 막는다.
        assertNull(CancelRules.raiseBlock(true, false, false, cancelledAt, cancelledAt + 1, skipCooldown = true))
        assertNotNull(CancelRules.raiseBlock(true, true, false, cancelledAt, cancelledAt + 1, skipCooldown = true))
        // 폰 시계가 뒤로 가 취소 시각이 미래면 쿨다운으로 막지 않는다(영원히 막히지 않게).
        assertNull(CancelRules.raiseBlock(true, false, false, cancelledAt, cancelledAt - 60_000))
    }

    @Test
    fun phonePromptOnlyWhenPendingWithoutAck() {
        assertTrue(CancelRules.needsPhonePrompt(CancelRules.State.PENDING, acked = false, prompted = false))
        assertFalse(CancelRules.needsPhonePrompt(CancelRules.State.PENDING, acked = true, prompted = false))
        assertFalse(CancelRules.needsPhonePrompt(CancelRules.State.PENDING, acked = false, prompted = true))
        assertFalse(CancelRules.needsPhonePrompt(CancelRules.State.CANCELLED_BY_WORKER, acked = false, prompted = false))
    }

    @Test
    fun remainingNeverNegative() {
        assertEquals(4_000L, CancelRules.remainingMs(deadline, deadline - 4_000))
        assertEquals(0L, CancelRules.remainingMs(deadline, deadline + 4_000))
    }
}
