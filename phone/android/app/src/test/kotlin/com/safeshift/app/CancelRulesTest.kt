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
    fun helpSendsPendingAlertRightAwayAndOnlyOnce() {
        // C-11 '도움이 필요해요': 대기 중이면 마감 전이라도 바로 보낸다. 이미 보냈거나 끝난 알림은 다시 보내지 않는다.
        assertEquals(CancelRules.HelpOutcome.SEND_NOW, CancelRules.onHelp(CancelRules.State.PENDING))
        assertEquals(CancelRules.HelpOutcome.ALREADY_SENT, CancelRules.onHelp(CancelRules.State.SENT))
        assertEquals(CancelRules.HelpOutcome.ALREADY_CANCELLED, CancelRules.onHelp(CancelRules.State.CANCELLED_BY_WORKER))
        // 만료는 취소와 나눈다. 도움을 청했는데 '취소했어요'가 뜨지 않게 한다(PR #191 리뷰).
        assertEquals(CancelRules.HelpOutcome.EXPIRED, CancelRules.onHelp(CancelRules.State.EXPIRED))
    }

    @Test
    fun watchCheckPendingUntilManagerConfirms() {
        // C-15 워치 홈 '확인 필요': 보낸 생체 이상 사유가 열려 있고 서버 알림이 확인 전(OPEN·아직 모름)일 때만 켠다.
        assertTrue(CancelRules.watchCheckPending(vitalOpen = true, forced = false, serverStatus = null))
        assertTrue(CancelRules.watchCheckPending(vitalOpen = true, forced = false, serverStatus = "OPEN"))
        assertFalse(CancelRules.watchCheckPending(vitalOpen = true, forced = false, serverStatus = "ACKNOWLEDGED"))
        assertFalse(CancelRules.watchCheckPending(vitalOpen = true, forced = false, serverStatus = "RESOLVED"))
        assertFalse(CancelRules.watchCheckPending(vitalOpen = false, forced = false, serverStatus = "OPEN"))
        // 디버그로 강제로 연 사유는 관리자에게 보낸 알림이 아니므로 켜지 않는다.
        assertFalse(CancelRules.watchCheckPending(vitalOpen = true, forced = true, serverStatus = null))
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
    fun vitalAnomalyClosesAtWorkEnd() {
        // PR #83 리뷰 1: 관리자에게 보낸 생체 이상이 근무 종료 뒤·다음 근무까지 경고로 남지 않게 근무 종료 때 닫는다.
        assertTrue(Reasons.VITAL_ANOMALY in Reasons.CLOSED_AT_WORK_END)
        // SOS는 근무 종료로 닫지 않는다(9단계).
        assertFalse(Reasons.SOS in Reasons.CLOSED_AT_WORK_END)
    }

    @Test
    fun recoverOnlySameUserOnDuty() {
        // PR #83 리뷰 2: 앱이 다시 떴을 때 지금 계정이고 근무 중일 때만 이어 처리하고, 나머지는 만료한다.
        assertTrue(CancelRules.recoverKeeps(sameUser = true, onDuty = true))
        assertFalse(CancelRules.recoverKeeps(sameUser = true, onDuty = false))
        assertFalse(CancelRules.recoverKeeps(sameUser = false, onDuty = true))
    }

    @Test
    fun cancelOnExpiredAlertOnlyCloses() {
        // 만료한 알림은 보내지 않았으므로 늦게 온 취소에도 '이미 전송됨'이 아니라 닫기만 한다.
        assertEquals(
            CancelRules.CancelOutcome.ALREADY_CANCELLED,
            CancelRules.onCancel(CancelRules.State.EXPIRED, deadline, created + 3_000),
        )
        assertFalse(CancelRules.sendsAtDeadline(CancelRules.State.EXPIRED))
    }

    @Test
    fun remainingNeverNegative() {
        assertEquals(4_000L, CancelRules.remainingMs(deadline, deadline - 4_000))
        assertEquals(0L, CancelRules.remainingMs(deadline, deadline + 4_000))
    }

    @Test
    fun vitalClosesOnlyOnResolveOfLatestSentAlert() {
        // PR #83 리뷰 1: 관리자 대응 완료면 작업자 폰이 생체 이상을 닫는다. 마지막으로 보낸 알림일 때만 닫는다.
        assertTrue(CancelRules.closesVital("RESOLVED", "k2", open = true, forced = false, latestSentKey = "k2"))
        // 확인만 했으면 닫지 않는다.
        assertFalse(CancelRules.closesVital("ACKNOWLEDGED", "k2", open = true, forced = false, latestSentKey = "k2"))
        // 앞 알림(k1)의 대응 완료가 새로 연 경고(k2)를 닫지 않는다.
        assertFalse(CancelRules.closesVital("RESOLVED", "k1", open = true, forced = false, latestSentKey = "k2"))
        // 이미 닫혔거나 디버그로 강제로 연 것은 두지 않는다.
        assertFalse(CancelRules.closesVital("RESOLVED", "k2", open = false, forced = false, latestSentKey = "k2"))
        assertFalse(CancelRules.closesVital("RESOLVED", "k2", open = true, forced = true, latestSentKey = "k2"))
        assertFalse(CancelRules.closesVital("RESOLVED", null, open = true, forced = false, latestSentKey = null))
    }
}
