package com.safeshift.app.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 회복 시작 다시 찾기 ([recoveryStart], Python resilience.metrics.recovery_start, PR #135 리뷰).
 * 합성 가속도 25Hz: 걷기 0~20초 → 가만히 선 손 작업 20~100초 → 걷기 100~150초 → 앉음 150~400초. 버튼 300초(150초 늦음).
 * 휴식 창 = 버튼 − 120초 ~ + 60초 (180~360초), 다시 찾기 시작 = 부하 블록 시작 0초.
 * Python 쪽 같은 경우는 tests/test_pipeline.py·test_recovery_events.py 의 늦은 버튼 테스트.
 */
class RecoveryStartTest {
    private val walkStd = 300.0
    private val stillS = 60.0

    private fun rows(noAccFrom: Long? = null, noAccTo: Long? = null): Rows {
        val rnd = kotlin.random.Random(3)
        val out = ArrayList<RawRow>()
        var t = 0L
        while (t < 400_000L) {
            val walking = t < 20_000L || (t in 100_000L until 150_000L)
            val amp = if (walking) 1500.0 else 20.0
            if (noAccFrom != null && t >= noAccFrom && t < noAccTo!!) {
                out.add(RawRow(t, Double.NaN, Double.NaN, Double.NaN))
            } else {
                out.add(RawRow(t, 100 + amp * rnd.nextDouble(), 200 + amp * rnd.nextDouble(), 4000 + amp * rnd.nextDouble()))
            }
            t += 40
        }
        return Rows(out)
    }

    @Test
    fun lateButtonRefindUsesLastWalkNotStillHandWork() {
        val (stop, how) = recoveryStart(rows(), 180_000L, 360_000L, walkStd, 2, stillS, 0L)
        assertEquals(RecoveryStartHow.REFIND, how)
        // 마지막 걷기(100~150초)의 끝. walkStillS 규칙으로 다시 찾으면 손 작업 정지 앞(약 20초)이 잡혔다
        assertTrue("회복 시작 $stop 이 150초 근처", stop!! in 148_000L..150_000L)
        // 같은 데이터를 예전처럼 walkStillS 로 부하 시작부터 찾으면 손 작업 정지가 잡힘 (이 테스트가 막는 경우)
        assertTrue(walkStop(rows(), 0L, 360_000L, walkStd, 2, stillS)!! < 22_000L)
    }

    @Test
    fun noAccInWindowDoesNotRefind() {
        val (stop, how) = recoveryStart(rows(175_000L, 365_000L), 180_000L, 360_000L, walkStd, 2, stillS, 0L)
        assertNull(stop)
        assertEquals(RecoveryStartHow.NO_ACC, how)
    }

    @Test
    fun scheduleRestWithoutRefindLoStaysUnfound() {
        val (stop, how) = recoveryStart(rows(), 180_000L, 360_000L, walkStd, 2, stillS, null)
        assertNull(stop)
        assertEquals(RecoveryStartHow.NONE, how)
    }

    @Test
    fun walkInWindowIsFoundWithoutRefind() {
        val (stop, how) = recoveryStart(rows(), 120_000L, 360_000L, walkStd, 2, stillS, 0L)
        assertEquals(RecoveryStartHow.WINDOW, how)
        assertTrue(stop!! in 148_000L..150_000L)
    }

    @Test
    fun refindNoteMatchesPython() {
        assertEquals("휴식 버튼 150초 전 걷기 끝 → 부하 블록 마지막 걷기로 다시 찾음", refindNote(150.04))
    }
}
