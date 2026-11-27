package com.safeshift.app.analysis

import com.safeshift.app.analysis.Fx.strings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 상시 감시 알림을 근무 단위로 학습에서 빼는지(2026-11-27). SM-F711N 11-26 에 오전 근무 SOS 로 같은 날 오후 근무의 정상
 * 휴식 4번까지 빠져, 학습 셈은 12인데 기준선이 생기지 않았다. 휴식 요약은 [AnalyzerParityTest] 표 층 기준값(합성)을 쓴다.
 */
class AnalyzerShiftAlertTest {
    private val fx: JSONObject by lazy { JSONObject(Fx.resource("/analysis/analysis_fixture.json").bufferedReader(Charsets.UTF_8).readText()) }
    private val history by lazy { fx.getJSONObject("history") }
    private val days by lazy { strings(history.getJSONArray("work_days")) }
    private val byDate by lazy { Fx.events(history.getJSONArray("events")).groupBy { it.date } }
    private val st = BaselineSettings(minRests = 12)

    private class Shift(val date: String, val events: List<RecoveryEvent>, val alert: Boolean)

    /** 근무일마다 근무 하나, [split] 날만 휴식 1~2(알림 난 근무) / 3~4(알림 없는 근무) 둘로 나눈다. */
    private fun shifts(split: String): List<Shift> = days.flatMap { d ->
        val ev = byDate[d].orEmpty()
        if (d == split) listOf(Shift(d, ev.take(2), true), Shift(d, ev.drop(2), false)) else listOf(Shift(d, ev, false))
    }

    private fun info() = WorkdayInfo(null, Double.NaN, Double.NaN, null, 0)

    private fun result(s: Shift, learnedAfter: Int) = DayResult(s.date, emptyList(), emptyList(), s.events.map { it.copy() },
        emptyList(), emptyList(), info(), learnedAfter, s.alert, emptyList(), null)

    private fun saved(s: Shift, i: Int, learnedAfter: Int) = SavedDay(
        WorkdayRecord(i * 86_400_000L, i * 86_400_000L + 1, s.date, 40, 10, info(), Double.NaN, Double.NaN, s.alert, false,
            0, learnedAfter, null),
        s.events.map { it.copy() }, emptyList())

    @Test
    fun alertShiftOnSameDateKeepsOtherShiftRests() {
        val split = days[8]
        val list = shifts(split)
        val wa = WorkerAnalyzer(null, AnalyzerConfig())
        for (s in list) wa.commit(result(s, 100))   // 학습 기간은 찬 것으로 둔다
        val alertRests = byDate[split].orEmpty().take(2)
        val expected = Baseline.learn(Fx.events(history.getJSONArray("events")).filterNot { e ->
            e.date == split && e.restNo in alertRests.map { it.restNo } }, days, st = st)
        val byDay = Baseline.learn(Fx.events(history.getJSONArray("events")), days, alertDays = setOf(split), st = st)
        assertNotNull(wa.baseline)
        assertEquals(setOf("8"), wa.alertShifts)   // 근무 순번(0부터): split(9번째 날) 의 첫 근무
        assertEquals(setOf(split), wa.alertDays)
        assertEquals(expected!!.nRests, wa.baseline!!.nRests)
        // 알림 난 근무의 휴식 2번만 "상시 감시 알림이 난 근무"로 더 빠지고, 나머지 이유는 그 휴식을 뺀 이력과 같다
        assertEquals(2, wa.baseline!!.excluded["상시 감시 알림이 난 근무"])
        assertEquals(expected.excluded, wa.baseline!!.excluded - "상시 감시 알림이 난 근무")
        // 날짜로 빼면 알림 없는 근무의 판정 가능한 휴식까지 빠진다
        val keptOnSplit = byDate[split].orEmpty().drop(2).count { it.judgeable && it.baselineSource in setOf("근무 시작", "") }
        assertTrue(keptOnSplit > 0)
        assertEquals(expected.nRests - keptOnSplit, byDay!!.nRests)
    }

    @Test
    fun restoreLearnsWhenNoSavedBaselineButLearningIsFull() {
        val list = shifts(days[8])
        val savedDays = list.mapIndexed { i, s -> saved(s, i, 100) }
        val wa = WorkerAnalyzer.restore(null, AnalyzerConfig(), savedDays, null)
        assertTrue(wa.learnedOnRestore)
        assertEquals(list.size - 1, wa.baselineDay)
        val live = WorkerAnalyzer(null, AnalyzerConfig())
        for (s in list) live.commit(result(s, 100))
        assertEquals(live.baseline!!.nRests, wa.baseline!!.nRests)
        assertEquals(live.baseline!!.usual, wa.baseline!!.usual)
        // 다음 되살리기는 저장한 날에서 같은 기준선을 다시 학습한다
        val again = WorkerAnalyzer.restore(null, AnalyzerConfig(), list.mapIndexed { i, s -> saved(s, i, 100) }, list.size - 1)
        assertFalse(again.learnedOnRestore)
        assertEquals(wa.baseline!!.usual, again.baseline!!.usual)
    }

    /** 되살리며 만든 기준선 저장이 실패해도 분석기와 기준선을 그대로 쓴다 (PR #199 리뷰). */
    @Test
    fun restoredBaselineSurvivesSaveFailure() {
        val list = shifts(days[8])
        val wa = WorkerAnalyzer.restore(null, AnalyzerConfig(), list.mapIndexed { i, s -> saved(s, i, 100) }, null)
        var failed: Exception? = null
        val saved = com.safeshift.app.AnalysisStore.saveRestoredBaseline(wa,
            save = { throw IllegalStateException("disk full") }, onFail = { failed = it })
        assertFalse(saved)
        assertTrue(failed is IllegalStateException)
        assertNotNull(wa.baseline)   // 메모리 기준선은 남아 이번 판정에 쓴다
        var written: PersonalBaseline? = null
        assertTrue(com.safeshift.app.AnalysisStore.saveRestoredBaseline(wa, save = { written = it }, onFail = { throw it }))
        assertEquals(wa.baseline, written)
        // 되살리며 학습하지 않았으면 저장하지 않는다
        val none = WorkerAnalyzer.restore(null, AnalyzerConfig(), list.mapIndexed { i, s -> saved(s, i, 5) }, null)
        assertFalse(com.safeshift.app.AnalysisStore.saveRestoredBaseline(none, save = { throw AssertionError() }, onFail = { throw it }))
    }

    @Test
    fun restoreDoesNotLearnBeforeLearningIsFull() {
        val list = shifts(days[8])
        val wa = WorkerAnalyzer.restore(null, AnalyzerConfig(), list.mapIndexed { i, s -> saved(s, i, 5) }, null)
        assertFalse(wa.learnedOnRestore)
        assertNull(wa.baseline)
    }
}
