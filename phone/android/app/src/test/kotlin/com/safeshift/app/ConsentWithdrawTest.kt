package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 동의 철회(14단계) 서버 응답 해석을 검사한다. 서버가 받지 않았는데 성공으로 보면 서버 동의는 그대로인 채 폰 데이터만 지워지고,
 * 하트비트가 1분 안에 폰 동의를 되돌려 철회가 없던 일이 된다.
 */
class ConsentWithdrawTest {

    // 서버 ApiException(409, ON_DUTY)이 만드는 응답 본문 모양.
    private val onDutyBody = """{"success":false,"message":"근무 중에는 동의를 철회할 수 없습니다","data":{"code":"ON_DUTY"}}"""

    @Test
    fun onlySentIsSuccess() {
        assertNull(ConsentWithdraw.failureText(SendReply(SendResult.SENT, 200, """{"success":true,"data":null}""")))
        assertEquals(ConsentWithdraw.TEXT_CHECKING, ConsentWithdraw.failureText(SendReply(SendResult.RETRY)))
        assertEquals(ConsentWithdraw.TEXT_NO_SESSION, ConsentWithdraw.failureText(SendReply(SendResult.NO_SESSION)))
    }

    @Test
    fun onDutyConflictTellsToEndWorkFirst() {
        assertEquals(ConsentWithdraw.TEXT_ON_DUTY, ConsentWithdraw.failureText(SendReply(SendResult.DROPPED, 409, onDutyBody)))
        // 다른 거절은 상태 코드를 보여 준다(관리자 계정 토큰 등).
        assertEquals("철회하지 못했어요(서버 응답 403).", ConsentWithdraw.failureText(SendReply(SendResult.DROPPED, 403, null)))
    }

    /** 응답을 받지 못하면 서버가 철회했을 수도 있으므로 요청 표시를 남긴다. 분명한 거절에서만 지운다(PR #145 리뷰). */
    @Test
    fun requestMarkIsKeptUnlessServerClearlyRefused() {
        assertEquals(ConsentWithdraw.Step.WIPE, ConsentWithdraw.afterReply(SendReply(SendResult.SENT, 200, null)))
        assertEquals(ConsentWithdraw.Step.CLEAR, ConsentWithdraw.afterReply(SendReply(SendResult.DROPPED, 409, onDutyBody)))
        assertEquals(ConsentWithdraw.Step.KEEP, ConsentWithdraw.afterReply(SendReply(SendResult.RETRY)))
        assertEquals(ConsentWithdraw.Step.KEEP, ConsentWithdraw.afterReply(SendReply(SendResult.NO_SESSION)))
    }

    private val requestedAt = 5_000_000L
    private val requested = ConsentWithdraw.Pending(1L, ConsentWithdraw.Stage.REQUESTED, requestedAt)
    private val serverDone = requested.copy(stage = ConsentWithdraw.Stage.SERVER_DONE)

    /** 응답을 잃었는데 서버가 동의 거짓이라고 하면 철회된 것이므로 지운다. */
    @Test
    fun requestedIsWipedOnlyWhenServerSaysNotAgreed() {
        assertEquals(ConsentWithdraw.Step.WIPE, ConsentWithdraw.onServerConsent(requested, agreed = false, askedAt = requestedAt + 1))
        // 요청 전에 물은 값, 서버에 묻지 않은 폰 복사본으로는 지우지 않는다.
        assertEquals(ConsentWithdraw.Step.KEEP, ConsentWithdraw.onServerConsent(requested, agreed = false, askedAt = requestedAt))
        assertEquals(ConsentWithdraw.Step.KEEP, ConsentWithdraw.onServerConsent(requested, agreed = false, askedAt = null))
        assertEquals(ConsentWithdraw.Step.KEEP, ConsentWithdraw.onServerConsent(null, agreed = false, askedAt = requestedAt + 1))
    }

    /** 서버가 동의 참이라고 하면 근무 중이 아니어도 표시를 지운다. 바로 뒤에 물은 참은 처리 중일 수 있어 남긴다. */
    @Test
    fun requestedIsClearedWhenServerStillAgrees() {
        val late = requestedAt + ConsentWithdraw.CLEAR_AFTER_MS + 1
        assertEquals(ConsentWithdraw.Step.CLEAR, ConsentWithdraw.onServerConsent(requested, agreed = true, askedAt = late))
        assertEquals(ConsentWithdraw.Step.KEEP, ConsentWithdraw.onServerConsent(requested, agreed = true, askedAt = requestedAt + 1))
        assertEquals(ConsentWithdraw.Step.KEEP, ConsentWithdraw.onServerConsent(requested, agreed = true, askedAt = null))
    }

    /** 서버가 철회한 뒤에는 서버 값과 상관없이(인터넷이 없어도) 마저 지운다. */
    @Test
    fun serverDoneIsAlwaysWiped() {
        assertEquals(ConsentWithdraw.Step.WIPE, ConsentWithdraw.onServerConsent(serverDone, agreed = true, askedAt = null))
        assertEquals(ConsentWithdraw.Step.WIPE, ConsentWithdraw.onServerConsent(serverDone, agreed = false, askedAt = null))
        assertEquals(ConsentWithdraw.Step.WIPE, ConsentWithdraw.onServerConsent(serverDone, agreed = true, askedAt = requestedAt + 1))
    }

    /** 철회한 뒤 옛 복사본(동의함)이 다시 들어와도 참으로 두지 않고, 철회 뒤 서버에 물은 참이면 받는다. */
    @Test
    fun staleAgreedCopyIsIgnoredAfterWithdraw() {
        assertFalse(ConsentWithdraw.effectiveConsent(1L, withdrawnAt, 1L, consent = true, askedAt = null))
        assertFalse(ConsentWithdraw.effectiveConsent(1L, withdrawnAt, 1L, consent = true, askedAt = withdrawnAt))
        assertTrue(ConsentWithdraw.effectiveConsent(1L, withdrawnAt, 1L, consent = true, askedAt = withdrawnAt + 1))
        // 철회한 적이 없거나 다른 계정이면 복사본도 그대로 쓴다.
        assertTrue(ConsentWithdraw.effectiveConsent(null, null, 1L, consent = true, askedAt = null))
        assertTrue(ConsentWithdraw.effectiveConsent(2L, withdrawnAt, 1L, consent = true, askedAt = null))
        // 거짓은 언제나 거짓이다.
        assertFalse(ConsentWithdraw.effectiveConsent(null, null, 1L, consent = false, askedAt = withdrawnAt + 1))
    }

    // 철회한 시각과 시계 차이 여유.
    private val withdrawnAt = 1_000_000_000L
    private val slack = DutyWindows.CLOCK_SLACK_MS

    private fun row(type: String, at: Long) = VitalsStore.Row(at, type, v1 = 1.0)

    /** 워치가 들고 있던 철회 전 값은 다시 동의한 뒤에 와도 저장하지 않는다. 배터리·착용도 철회 때 지운 것이라 함께 버린다. */
    @Test
    fun rowsMeasuredBeforeWithdrawAreDropped() {
        val rows = listOf(
            row("hr_device", withdrawnAt - 12 * 60 * 60_000L),
            row("wear", withdrawnAt - 1),
            row("acc", withdrawnAt + slack - 1),
            row("acc", withdrawnAt + slack),
            row("hr_device", withdrawnAt + 60 * 60_000L),
        )
        assertEquals(
            listOf(withdrawnAt + slack, withdrawnAt + 60 * 60_000L),
            ConsentWithdraw.keepAfter(rows, withdrawnAt).map { it.measuredAt },
        )
    }

    /** 철회한 적이 없는 폰은 아무것도 버리지 않는다. */
    @Test
    fun nothingIsDroppedWithoutWithdraw() {
        val rows = listOf(row("hr_device", 1L), row("ppg_green", withdrawnAt))
        assertEquals(rows, ConsentWithdraw.keepAfter(rows, null))
    }
}
