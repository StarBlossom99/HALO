package com.safeshift.app.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 품질 보류의 유효 IBI 를 회복 시작 + 60초부터 세기 ([Recovery.qualityGate], Python recovery.quality_gate, 2026-12-08).
 * 박동 1초 간격, 회복 시작 0초. 처음 몇 초(테스트마다 다름) 박동은 무효, 그 뒤는 유효.
 * Python 쪽 같은 경우는 tests/test_recovery_events.py 의 test_quality_gate_* (휴식 전체 흐름으로 봄).
 */
class QualityGateTest {
    private val st = RecoverySettings()

    private fun beats(scoredS: Int, badUntilS: Int): List<Beat> = (0 until scoredS).map { s ->
        Beat(t = s * 1000L, chunkT = s * 1000L, chunk = s, chunkSpanMs = 1000.0, ibi = 1000.0, status = 0.0, label = "").apply {
            val good = s >= badUntilS
            okStatus = good; okRange = good; valid = good
        }
    }

    @Test
    fun countsFromSixtySecondsAfterRecoveryStart() {
        val b = beats(310, 100)                                       // 첫 100초 무효
        assertTrue(ratios(b).ratioValid < st.ibiMinValid)            // 채점 구간 전체로 세면 210 / 310 ≈ 68% → 보류였음
        val (g, skipped) = Recovery.qualityGate(b, 0L, 310_000L, st)
        assertTrue(skipped)
        assertEquals(250, g.nBeats)                                   // 60~309초
        assertEquals(210.0 / 250, g.ratioValid, 1e-9)                 // 84% → 통과
        assertTrue(g.ratioValid >= st.ibiMinValid)
    }

    @Test
    fun zeroSkipIsWholeWindow() {
        val b = beats(310, 60)
        val (g, skipped) = Recovery.qualityGate(b, 0L, 310_000L, st.copy(qualitySkipS = 0.0))
        assertFalse(skipped)
        assertEquals(310, g.nBeats)
    }

    @Test
    fun shortPartialScoringUsesWholeWindow() {
        val b = beats(100, 60)                                        // 60초 건너뛰면 40초만 남음 (< qualityMinS 60)
        val (g, skipped) = Recovery.qualityGate(b, 0L, 100_000L, st)
        assertFalse(skipped)
        assertEquals(100, g.nBeats)
        assertEquals(0.4, g.ratioValid, 1e-9)
    }

    @Test
    fun exactlyMinRemainingStillSkips() {
        val b = beats(120, 60)                                        // 60초 건너뛰고 정확히 60초 남음
        val (g, skipped) = Recovery.qualityGate(b, 0L, 120_000L, st)
        assertTrue(skipped)
        assertEquals(60, g.nBeats)
    }
}
