package com.safeshift.app.analysis

import com.safeshift.app.analysis.Fx.objs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 13단계 연결 6단계: 폰이 측정 불량 사건을 남기는 방식이 하루 전체 분석([MeasurementPoor.events], Python 과 맞춰 본 것)과 같은지 본다.
 *
 * 근무를 1분씩 흘리며 폰 실행기처럼 한다: 휴식 창이 끝나고 2분 뒤마다 그때까지로 다시 분석해 사건을 남기고(근무 중이라 '근무 종료'
 * 닫힘은 뺌, [LiveMonitor.poorToRecord]), 측정 불량이 열려 있으면 1분마다 최근 몇 분으로 '다시 착용 1분'을 보고([LiveMonitor.rewear]),
 * 근무가 끝나면 하루 전체로 확정한다. 남긴 사건(시각·동작)이 하루 전체와 같아야 한다.
 */
class LivePoorTest {
    private val fx: JSONObject by lazy { JSONObject(Fx.resource("/analysis/analysis_fixture.json").bufferedReader(Charsets.UTF_8).readText()) }

    private class Day(val name: String, val rows: List<RawRow>, val start: Long, val end: Long, val workMin: Int, val restMin: Int)

    private fun fixtureDays(): Sequence<Day> = (objs(fx.getJSONArray("chain")) + objs(fx.getJSONArray("csv_days"))).asSequence().map { o ->
        val name = o.getString("file")
        Day(name, Fx.readCsv(Fx.resource("/analysis/$name"), name.endsWith(".gz")), o.getLong("shift_start"), o.getLong("shift_end"),
            o.getInt("work_min"), o.getInt("rest_min"))
    }

    private fun randomDays(): Sequence<Day> {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, "Analysis/reports/kotlin_parity")
            if (f.isDirectory) {
                return f.listFiles { x -> x.isDirectory && x.name.startsWith("random_s") && File(x, "random_fixture.json").exists() }
                    .orEmpty().sortedBy { it.name }.asSequence().flatMap { folder ->
                        val o = JSONObject(File(folder, "random_fixture.json").readText(Charsets.UTF_8))
                        objs(o.getJSONArray("chain")).asSequence().map { d ->
                            Day("${folder.name}/${d.getString("file")}", Fx.readCsv(File(folder, d.getString("file"))), d.getLong("shift_start"),
                                d.getLong("shift_end"), d.getInt("work_min"), d.getInt("rest_min"))
                        }
                    }
            }
            dir = dir.parentFile
        }
        return emptySequence()
    }

    private fun key(e: PoorEvent) = e.at to e.action

    /** 폰처럼 흘려 남긴 사건. */
    private fun liveRun(d: Day): List<PoorEvent> {
        val times = LongArray(d.rows.size) { d.rows[it].t }
        val recorded = LinkedHashMap<Pair<Long, String>, PoorEvent>()
        fun add(events: List<PoorEvent>) { for (e in events) recorded.putIfAbsent(key(e), e) }
        fun openSince(): Long? = recorded.values.filter { it.action != MeasurementPoor.GUIDE }.maxByOrNull { it.at }
            ?.takeIf { it.action == MeasurementPoor.OPEN }?.at
        val restEnds = Schedule.day(d.start, d.workMin, d.restMin, d.end).filter { it.segment == Segment.REST_WINDOW }.map { it.end }
        var due = 0
        var t = d.start + 60_000L
        while (t < d.end) {
            val upTo = lowerBound(times, t)
            val nowDue = restEnds.count { it + 2 * 60_000L <= t }
            if (nowDue > due) {
                due = nowDue
                add(LiveMonitor.poorToRecord(AnomalyDay.run(d.rows.subList(0, upTo), d.start, t, d.workMin, d.restMin, null).poor, ongoing = true))
            }
            val opened = openSince()
            if (opened != null) {
                val a = lowerBound(times, maxOf(d.start, LiveMonitor.rewearSliceStart(opened, t)))
                LiveMonitor.rewear(d.rows.subList(a, upTo), opened)?.let { add(listOf(PoorEvent(it, MeasurementPoor.CLOSE, null, 0, MeasurementPoor.CLOSE_REWEAR))) }
            }
            t += 60_000L
        }
        add(LiveMonitor.poorToRecord(AnomalyDay.run(d.rows, d.start, d.end, d.workMin, d.restMin, null).poor, ongoing = false))
        return recorded.values.sortedBy { it.at }
    }

    private fun check(days: Sequence<Day>): Map<String, Int> {
        val d = Diff("측정 불량 1분마다")
        val counts = linkedMapOf("days" to 0, "open" to 0, "closeRest" to 0, "closeRewear" to 0, "closeDayEnd" to 0, "guide" to 0)
        for (day in days) {
            val full = AnomalyDay.run(day.rows, day.start, day.end, day.workMin, day.restMin, null).poor
            val live = liveRun(day)
            d.eq("${day.name} 측정 불량 사건(시각·동작)", full.map(::key).sortedBy { it.first }, live.map(::key).sortedBy { it.first })
            counts.merge("days", 1, Int::plus)
            for (e in full) {
                val k = when {
                    e.action == MeasurementPoor.GUIDE -> "guide"
                    e.action == MeasurementPoor.OPEN -> "open"
                    e.why == MeasurementPoor.CLOSE_REST -> "closeRest"
                    e.why == MeasurementPoor.CLOSE_REWEAR -> "closeRewear"
                    else -> "closeDayEnd"
                }
                counts.merge(k, 1, Int::plus)
            }
        }
        d.assertNone()
        return counts
    }

    @Test
    fun fixtureDaysMatchWholeDay() {
        val c = check(fixtureDays())
        println("합성 근무일 측정 불량: $c")
        assertTrue("측정 불량이 열려야 비교가 뜻이 있음", c.getValue("open") > 0)
    }

    @Test
    fun randomWorkdaysMatchWholeDay() {
        val days = randomDays()
        assumeTrue("무작위 기준값 없음", days.any())
        println("무작위 근무일 측정 불량: ${check(days)}")
    }

    /** 근무 중 다시 분석한 결과의 '근무 종료' 닫힘은 기록하지 않는다(근무가 끝난 것이 아님). 확정 때는 기록한다. */
    @Test
    fun dayEndCloseOnlyAtCommit() {
        val events = listOf(
            PoorEvent(1, MeasurementPoor.OPEN, 3, 3, Verdict.HOLD_CONTACT),
            PoorEvent(9, MeasurementPoor.CLOSE, null, 0, MeasurementPoor.CLOSE_DAY_END),
        )
        assertEquals(listOf(MeasurementPoor.OPEN), LiveMonitor.poorToRecord(events, ongoing = true).map { it.action })
        assertEquals(events, LiveMonitor.poorToRecord(events, ongoing = false))
    }
}
