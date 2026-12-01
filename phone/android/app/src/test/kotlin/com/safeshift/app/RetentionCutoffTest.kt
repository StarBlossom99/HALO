package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * 원시값 보관 기간 삭제 경계([VitalsStore.retentionCutoff])와 0시 알람 시각([RetentionAlarm.nextMidnight])을 검사한다(2026-12-01).
 * 규칙: 측정한 날짜 + 3일의 0시에 지운다. 12월 1일 값은 12월 4일 0시에 지우고, 12월 3일 23:59에는 남아 있어야 한다.
 */
class RetentionCutoffTest {
    private val seoul = TimeZone.getTimeZone("Asia/Seoul")

    // 서울 시각으로 epoch ms를 만든다.
    private fun at(y: Int, m: Int, d: Int, h: Int = 0, min: Int = 0, s: Int = 0, ms: Int = 0): Long =
        Calendar.getInstance(seoul).apply {
            clear()
            set(y, m - 1, d, h, min, s)
            set(Calendar.MILLISECOND, ms)
        }.timeInMillis

    // [nowMs]에 [measuredAt] 행이 지워지는지(경계보다 먼저 측정했는지).
    private fun deleted(measuredAt: Long, nowMs: Long) = measuredAt < VitalsStore.retentionCutoff(nowMs, seoul)

    @Test
    fun dec1ValuesDeletedAtDec4Midnight() {
        val lastOfDec1 = at(2026, 12, 1, 23, 59, 59, 999)
        val firstOfDec1 = at(2026, 12, 1, 0, 0)
        // 12월 3일 23:59:59.999까지는 남는다.
        assertEquals(false, deleted(lastOfDec1, at(2026, 12, 3, 23, 59, 59, 999)))
        assertEquals(false, deleted(firstOfDec1, at(2026, 12, 3, 23, 59, 59, 999)))
        // 12월 4일 0시 정각부터 지운다(그날 처음 잰 값과 마지막 값 모두).
        assertEquals(true, deleted(lastOfDec1, at(2026, 12, 4, 0, 0)))
        assertEquals(true, deleted(firstOfDec1, at(2026, 12, 4, 0, 0)))
    }

    @Test
    fun dec2ValuesStayOnDec4() {
        // 12월 4일 하루 동안 12월 2일 0시에 잰 값은 남는다(12월 5일 0시에 지움).
        assertEquals(false, deleted(at(2026, 12, 2, 0, 0), at(2026, 12, 4, 23, 59)))
        assertEquals(true, deleted(at(2026, 12, 2, 0, 0), at(2026, 12, 5, 0, 0)))
    }

    @Test
    fun cutoffCrossesMonthEnd() {
        // 12월 1일 오후에는 11월 29일 0시가 경계다(11월 28일 값까지 지움).
        assertEquals(at(2026, 11, 29), VitalsStore.retentionCutoff(at(2026, 12, 1, 16, 35), seoul))
    }

    @Test
    fun nextMidnightIsFollowingDay() {
        assertEquals(at(2026, 12, 2), RetentionAlarm.nextMidnight(at(2026, 12, 1, 16, 35), seoul))
        // 0시 정각에 다시 걸면 오늘 0시가 아니라 다음 날 0시다(같은 알람이 바로 다시 울리지 않게).
        assertEquals(at(2026, 12, 3), RetentionAlarm.nextMidnight(at(2026, 12, 2), seoul))
        assertEquals(at(2027, 1, 1), RetentionAlarm.nextMidnight(at(2026, 12, 31, 23, 59), seoul))
    }
}
