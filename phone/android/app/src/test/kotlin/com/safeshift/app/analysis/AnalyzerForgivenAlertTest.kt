package com.safeshift.app.analysis

import com.safeshift.app.analysis.Fx.objs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 작업자가 취소한 맥박 신호 소실은 그 근무를 '알림 난 근무'로 세지 않는다(2026-12-01, 폰 규칙). 분석기에는 세지 않을 사건을
 * 고르는 `forgiven` 만 넘기고, 기본값(모두 셈)은 Python 과 같다([AnalyzerParityTest]).
 * 합성 기준값(`kotlin_fixture.py`)의 여러 날 이어 붙이기를 두 분석기로 돌려 비교한다(실측 생체 데이터 아님).
 */
class AnalyzerForgivenAlertTest {
    private val fx: JSONObject by lazy { JSONObject(Fx.resource("/analysis/analysis_fixture.json").bufferedReader(Charsets.UTF_8).readText()) }
    private val birthYear by lazy { fx.getInt("birth_year") }

    private fun csv(name: String) = Fx.readCsv(Fx.resource("/analysis/$name"), name.endsWith(".gz"))

    @Test
    fun forgivingAllMonitorEventsClearsAlertDayAndKeepsLearning() {
        val plain = WorkerAnalyzer(birthYear)
        val forgiving = WorkerAnalyzer(birthYear)
        var alertDays = 0
        for (o in objs(fx.getJSONArray("chain"))) {
            val rows = csv(o.getString("file"))
            val start = o.getLong("shift_start")
            val end = o.getLong("shift_end")
            val a = plain.preview(rows, start, end, o.getInt("work_min"), o.getInt("rest_min"))
            val b = forgiving.preview(rows, start, end, o.getInt("work_min"), o.getInt("rest_min")) { true }
            // 찾은 상시 감시 사건 자체는 같다(알림은 그대로 울린다). 학습에서 뺄지만 다르다.
            assertEquals(a.monitor, b.monitor)
            assertFalse(b.alertDay)
            if (a.alertDay) {
                alertDays++
                assertTrue("${a.date}: 봐준 근무는 학습 셈이 같거나 많아야 함", b.learnedAfter >= a.learnedAfter)
            } else {
                assertEquals(a.learnedAfter - plain.learned, b.learnedAfter - forgiving.learned)
            }
            plain.commit(a)
            forgiving.commit(b)
        }
        assertTrue("기준값에 상시 감시 알림이 난 날이 있어야 이 검사가 의미 있음", alertDays > 0)
        assertTrue(plain.alertDays.isNotEmpty())
        assertTrue(forgiving.alertDays.isEmpty())
        assertTrue(forgiving.learned >= plain.learned)
    }

    /** 기본값은 아무것도 봐주지 않는다. 상시 감시 사건이 있는 날로 봐야 의미가 있다(PR #237 리뷰 4). */
    @Test
    fun defaultForgivesNothing() {
        val o = objs(fx.getJSONArray("chain")).first { o ->
            val rows = csv(o.getString("file"))
            WorkerAnalyzer(birthYear).preview(rows, o.getLong("shift_start"), o.getLong("shift_end"), o.getInt("work_min"), o.getInt("rest_min"))
                .monitor.isNotEmpty()
        }
        val rows = csv(o.getString("file"))
        val start = o.getLong("shift_start")
        val end = o.getLong("shift_end")
        val a = WorkerAnalyzer(birthYear).preview(rows, start, end, o.getInt("work_min"), o.getInt("rest_min"))
        val b = WorkerAnalyzer(birthYear).preview(rows, start, end, o.getInt("work_min"), o.getInt("rest_min")) { false }
        assertTrue(a.monitor.isNotEmpty())
        assertTrue(a.alertDay)
        assertEquals(a.alertDay, b.alertDay)
        assertEquals(a.learnedAfter, b.learnedAfter)
    }
}
