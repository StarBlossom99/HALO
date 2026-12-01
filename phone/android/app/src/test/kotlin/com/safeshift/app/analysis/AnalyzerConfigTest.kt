package com.safeshift.app.analysis

import org.junit.Assert.assertEquals
import org.junit.Test

/** AnalyzerConfig.of: 앞 설정(학습 기간·가속도 경계)을 바꾸면 따라가는 값도 다시 맞춘다 (PR #126 승인 리뷰 제안). */
class AnalyzerConfigTest {
    @Test
    fun defaultsAreTheSameAsTheConstructor() {
        assertEquals(AnalyzerConfig(), AnalyzerConfig.of())
    }

    @Test
    fun learningRestsSetBaselineMinRests() {
        val cfg = AnalyzerConfig.of(recovery = RecoverySettings(learningRests = 6), baseline = BaselineSettings(seed = 3))
        assertEquals(6, cfg.baseline.minRests)
        assertEquals(3L, cfg.baseline.seed)   // 넘긴 기준선 설정의 다른 값은 그대로
        assertEquals(1, AnalyzerConfig.of(recovery = RecoverySettings(learningRests = 0)).baseline.minRests)
    }

    @Test
    fun accelEdgesSetMonitorStillSd() {
        val cfg = AnalyzerConfig.of(accel = AccelSettings(gradeEdges = 80.0 to 300.0), monitor = MonitorSettings(longS = 600.0))
        assertEquals(80.0, cfg.monitor.stillSd, 0.0)
        assertEquals(600.0, cfg.monitor.longS, 0.0)   // 기본값(300)이 아닌 값을 넘겨 그대로인지 본다
    }

    /** copy 는 따라가는 값을 다시 맞추지 않는다 — 그래서 설정을 바꿀 때는 of 를 쓴다. */
    @Test
    fun copyKeepsTheOldDerivedValues() {
        val copied = AnalyzerConfig().copy(recovery = RecoverySettings(learningRests = 6))
        assertEquals(12, copied.baseline.minRests)
    }
}
