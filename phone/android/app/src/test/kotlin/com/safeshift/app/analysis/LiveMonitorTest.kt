package com.safeshift.app.analysis

import com.safeshift.app.analysis.Fx.objs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 13단계 연결 4단계: 근무 중 1분마다 최근 15분으로 찾은 상시 감시 사건([LiveMonitor])이 하루 전체로 찾은 사건([Monitor.events],
 * Python 과 맞춰 본 것)과 같은지 본다. 근무를 1분씩 흘려 보내며 그때까지의 원시 줄만 넣고, 찾은 사건을 기록에 합친다.
 *
 * - 사건 수·종류·규칙·시작·발생 시각이 하루 전체와 같다(사건 하나가 한 번만 기록됨).
 * - 발생 시각(데이터 시각) 뒤 1분 안에 찾는다.
 * - 하루 전체 사건을 다시 합쳐도 새 사건이 생기지 않고, 그 뒤 끝 시각까지 같다.
 * 1분마다 앞 분의 맥박 소실 셈 시작([LiveMonitor.Scan.pulseCarry])을 넘긴다(AnalysisRunner 와 같게, 2026-12-08).
 */
class LiveMonitorTest {
    private val fx: JSONObject by lazy { JSONObject(Fx.resource("/analysis/analysis_fixture.json").bufferedReader(Charsets.UTF_8).readText()) }

    private class Day(val name: String, val rows: List<RawRow>, val start: Long, val end: Long, val workMin: Int, val restMin: Int, val birthYear: Int)

    private fun fixtureDays(): List<Day> = (objs(fx.getJSONArray("chain")) + objs(fx.getJSONArray("csv_days"))).map { o ->
        val name = o.getString("file")
        Day(name, Fx.readCsv(Fx.resource("/analysis/$name"), name.endsWith(".gz")), o.getLong("shift_start"), o.getLong("shift_end"),
            o.getInt("work_min"), o.getInt("rest_min"), fx.getInt("birth_year"))
    }

    /** 무작위 근무일을 하루씩 읽는다(50일을 한꺼번에 올리면 테스트 JVM 메모리가 모자람). */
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
                                d.getLong("shift_end"), d.getInt("work_min"), d.getInt("rest_min"), o.getInt("birth_year"))
                        }
                    }
            }
            dir = dir.parentFile
        }
        return emptySequence()
    }

    /** (기록, 사건마다 찾은 틱 시각). carry = false 면 앞 분의 맥박 소실 셈 시작을 넘기지 않는다(앱을 막 다시 시작한 것처럼). */
    private fun liveRun(d: Day, carry: Boolean = true): Pair<List<MonitorEvent>, Map<Long, Long>> {
        val times = LongArray(d.rows.size) { d.rows[it].t }
        var recorded = emptyList<MonitorEvent>()
        val foundAt = HashMap<Long, Long>()
        var anchor: Long? = null
        var t = d.start + 60_000L
        while (true) {
            val now = minOf(t, d.end)
            val a = lowerBound(times, LiveMonitor.sliceStart(d.start, now))
            val b = lowerBound(times, now)
            val scan = LiveMonitor.scan(d.rows.subList(a, b), d.start, now, d.workMin, d.restMin, d.birthYear, pulseAnchor = anchor)
            if (carry) anchor = scan.pulseCarry
            val m = LiveMonitor.merge(recorded, scan.events)
            for (e in m.added) foundAt[e.start] = now
            recorded = recorded.map { r -> m.updated.firstOrNull { it.first == r }?.second ?: r } + m.added
            if (now == d.end) break
            t += 60_000L
        }
        return recorded to foundAt
    }

    private fun key(e: MonitorEvent) = listOf(e.kind, e.rule, e.start, e.firedAt)

    // 가장 길게 이어진 최소 안전선(분). 15분이 넘으면 앞이 잘린 구간을 같은 사건으로 합치는 경우까지 본 것이다.
    private var longestMinSafetyMin = 0L

    private fun check(days: Sequence<Day>): Triple<Int, Int, Long> {
        val d = Diff("상시 감시 1분마다")
        longestMinSafetyMin = 0L
        var events = 0
        var minSafety = 0
        var maxDelay = 0L
        for (day in days) {
            val full = AnomalyDay.run(day.rows, day.start, day.end, day.workMin, day.restMin, day.birthYear).monitor
            val (live, foundAt) = liveRun(day)
            d.eq("${day.name} 사건(종류·규칙·시작·발생)", full.map(::key).sortedBy { it.toString() }, live.map(::key).sortedBy { it.toString() })
            for (e in live) maxDelay = maxOf(maxDelay, foundAt.getValue(e.start) - e.firedAt)
            // 하루 전체로 다시 분석한 사건을 합치면(휴식 뒤·근무 종료) 새 사건 없이 끝 시각까지 같아진다.
            val m = LiveMonitor.merge(live, full)
            d.eq("${day.name} 하루 전체를 합쳐도 새 사건 없음", 0, m.added.size)
            val merged = live.map { r -> m.updated.firstOrNull { it.first == r }?.second ?: r }
            d.eq("${day.name} 합친 뒤 끝 시각", full.map { it.start to it.end }.sortedBy { it.first }, merged.map { it.start to it.end }.sortedBy { it.first })
            events += full.size
            minSafety += full.count { it.kind == Monitor.MIN_SAFETY }
            for (e in full) if (e.kind == Monitor.MIN_SAFETY) longestMinSafetyMin = maxOf(longestMinSafetyMin, (e.end!! - e.start) / 60_000L)
        }
        d.assertNone()
        return Triple(events, minSafety, maxDelay)
    }

    @Test
    fun fixtureDaysMatchWholeDayMonitor() {
        val (n, ms, delay) = check(fixtureDays().asSequence())
        println("합성 근무일: 상시 감시 사건 $n 개(최소 안전선 $ms, 가장 긴 것 ${longestMinSafetyMin}분), 발생 뒤 찾기까지 최대 ${delay / 1000}초")
        assertTrue("사건이 있어야 비교가 뜻이 있음", n > 0 && ms > 0 && ms < n)
        assertTrue("발생 뒤 1분 안에 찾음", delay <= 60_000L)
    }

    @Test
    fun randomWorkdaysMatchWholeDayMonitor() {
        val days = randomDays()
        assumeTrue("무작위 기준값 없음", days.any())
        val (n, ms, delay) = check(days)
        println("무작위 근무일 ${days.count()}개: 상시 감시 사건 $n 개(최소 안전선 $ms, 가장 긴 것 ${longestMinSafetyMin}분), 발생 뒤 찾기까지 최대 ${delay / 1000}초")
        assertTrue("발생 뒤 1분 안에 찾음", delay <= 60_000L)
    }

    /**
     * 합성·무작위 근무일의 최소 안전선은 가장 길어야 11분이라, 15분보다 긴 사건을 1분마다 흘려 보는 경우를 따로 만든다.
     * 근무 1시간 중 10~40분에 작업(가속도 큼)하며 심박이 기준(180 − 나이)을 넘고, 45~50분에 한 번 더 넘는다.
     */
    @Test
    fun thirtyMinuteMinSafetyRunIsRecordedOnce() {
        val start = WallClock.parse("2026-11-23T09:00:00.000")
        val rnd = kotlin.random.Random(7)
        val rows = ArrayList<RawRow>()
        var t = start
        while (t < start + 60 * 60_000L) {
            val min = (t - start) / 60_000L
            val amp = if (min in 10 until 40 || min in 45 until 50) 600.0 else 30.0
            if (t % 1000 == 0L) {
                val hr = if (min in 10 until 40 || min in 45 until 50) 175.0 + 5 * rnd.nextDouble() else 95.0 + 5 * rnd.nextDouble()
                rows.add(RawRow(t, 100 + amp * rnd.nextDouble(), 200 + amp * rnd.nextDouble(), 4000 + amp * rnd.nextDouble(),
                    hr = hr, hrStatus = 1.0, ibiList = "%.0f".format(60_000.0 / hr), ibiStatusList = "0"))
            } else {
                rows.add(RawRow(t, 100 + amp * rnd.nextDouble(), 200 + amp * rnd.nextDouble(), 4000 + amp * rnd.nextDouble()))
            }
            t += 40
        }
        val day = Day("합성 30분 최소 안전선", rows, start, start + 60 * 60_000L, 50, 10, 1995)
        val full = AnomalyDay.run(rows, day.start, day.end, 50, 10, 1995).monitor.filter { it.kind == Monitor.MIN_SAFETY }
        assertEquals("하루 전체로는 최소 안전선 2개", 2, full.size)
        assertTrue("첫 사건이 15분보다 김", full[0].end!! - full[0].start > LiveMonitor.LOOKBACK_MS)
        check(sequenceOf(day))
    }

    /**
     * 맥박 소실 다시 보기(2026-12-08): 5분부터 20분 동안 움직이며(계단·운반) 심박을 놓치다가 25분부터 가만히 있다.
     * 하루 전체로는 25분 + 60초 남짓에 RECHECK 가 나고 시작은 마지막 유효 값(5분)이다. 1분마다 최근 15분만 보면 그 시작이
     * 구간 밖이라, 앞 분의 셈 시작을 넘겨야 같은 사건을 찾는다.
     */
    @Test
    fun pulseLossGapLongerThanLookbackIsFoundWithCarry() {
        val start = WallClock.parse("2026-12-08T09:00:00.000")
        val rnd = kotlin.random.Random(11)
        val rows = ArrayList<RawRow>()
        var t = start
        while (t < start + 60 * 60_000L) {
            val min = (t - start) / 60_000L
            val amp = if (min in 5 until 25) 600.0 else 30.0
            val ok = min < 5 || min >= 40
            if (t % 1000 == 0L) {
                val hr = 90.0 + 5 * rnd.nextDouble()
                rows.add(RawRow(t, 100 + amp * rnd.nextDouble(), 200 + amp * rnd.nextDouble(), 4000 + amp * rnd.nextDouble(),
                    hr = hr, hrStatus = if (ok) 1.0 else -10.0, ibiList = if (ok) "%.0f".format(60_000.0 / hr) else "",
                    ibiStatusList = if (ok) "0" else ""))
            } else {
                rows.add(RawRow(t, 100 + amp * rnd.nextDouble(), 200 + amp * rnd.nextDouble(), 4000 + amp * rnd.nextDouble()))
            }
            t += 40
        }
        val day = Day("합성 20분 움직이다 멈춤", rows, start, start + 60 * 60_000L, 50, 10, 1995)
        val full = AnomalyDay.run(rows, day.start, day.end, 50, 10, 1995).monitor.filter { it.kind == Monitor.PULSE_LOSS }
        assertEquals("하루 전체로는 다시 보기 맥박 소실 1개", listOf(Monitor.RECHECK), full.map { it.rule })
        val e = full[0]
        assertTrue("시작은 5분 무렵", e.start in start + 4 * 60_000L..start + 5 * 60_000L)
        assertTrue("가만히 25분 + 60~70초", e.firedAt in start + 26 * 60_000L..start + 26 * 60_000L + 10_000L)
        assertTrue("시작이 최근 15분 밖", e.firedAt - e.start > LiveMonitor.LOOKBACK_MS)
        check(sequenceOf(day))
        val (noCarry, _) = liveRun(day, carry = false)
        assertTrue("넘겨 받지 않으면 구간 안만 봐서 못 찾음", noCarry.none { it.kind == Monitor.PULSE_LOSS })
    }

    /** 15분보다 길게 이어진 최소 안전선은 앞이 잘려 시작이 늦게 나와도 같은 사건이고, 기준 아래로 내려간 뒤의 사건은 따로다. */
    @Test
    fun longMinSafetyRunIsOneIncident() {
        fun ev(start: Long, fired: Long, end: Long?) = MonitorEvent(Monitor.MIN_SAFETY, Monitor.LONG, start, fired, end, Segment.WORK,
            150.0, 170.0, Double.NaN, (fired - start) / 1000.0, 300.0)
        val first = ev(0, 600_000, 660_000)
        val truncated = ev(240_000, 840_000, 1_200_000)   // 15분 뒤 구간: 앞이 잘려 4분부터
        val m = LiveMonitor.merge(listOf(first), listOf(truncated))
        assertEquals(0, m.added.size)
        assertEquals(listOf(first to first.copy(end = 1_200_000)), m.updated)
        val later = ev(1_260_000, 1_860_000, 1_900_000)    // 내려갔다가(20분) 다시 올라간 사건
        assertEquals(listOf(later), LiveMonitor.merge(listOf(first.copy(end = 1_200_000)), listOf(later)).added)
    }

    @Test
    fun pulseLossIsKeyedByItsStart() {
        fun ev(start: Long, fired: Long, end: Long?) = MonitorEvent(Monitor.PULSE_LOSS, Monitor.MEASURED, start, fired, end, Segment.WORK,
            Double.NaN, Double.NaN, 60.0, 61.0, 20.0)
        val open = ev(1_000, 61_000, null)
        val m = LiveMonitor.merge(listOf(open), listOf(ev(1_000, 61_000, 300_000), ev(400_000, 460_000, null)))
        assertEquals(listOf(open to open.copy(end = 300_000)), m.updated)
        assertEquals(listOf(400_000L), m.added.map { it.start })
    }

    @Test
    fun sliceStartsOnShiftMinuteBoundary() {
        val start = 1_000_123L
        assertEquals(start, LiveMonitor.sliceStart(start, start + 5 * 60_000L))
        assertEquals(start + 5 * 60_000L, LiveMonitor.sliceStart(start, start + 20 * 60_000L + 59_000L))
    }
}
