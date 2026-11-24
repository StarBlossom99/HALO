package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertEquals(ConsentWithdraw.TEXT_UNREACHABLE, ConsentWithdraw.failureText(SendReply(SendResult.RETRY)))
        assertEquals(ConsentWithdraw.TEXT_NO_SESSION, ConsentWithdraw.failureText(SendReply(SendResult.NO_SESSION)))
    }

    @Test
    fun onDutyConflictTellsToEndWorkFirst() {
        assertEquals(ConsentWithdraw.TEXT_ON_DUTY, ConsentWithdraw.failureText(SendReply(SendResult.DROPPED, 409, onDutyBody)))
        // 다른 거절은 상태 코드를 보여 준다(관리자 계정 토큰 등).
        assertEquals("철회하지 못했어요(서버 응답 403).", ConsentWithdraw.failureText(SendReply(SendResult.DROPPED, 403, null)))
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
