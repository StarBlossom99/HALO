package com.safeshift.app.analysis

import com.safeshift.app.analysis.Fx.objs
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 실측 CSV 에서 Python 과 Kotlin 결과 비교 (step-plan 13단계 완료 기준 1번).
 *
 * 실측 생체 데이터라 기준값·CSV 를 저장소에 두지 않는다. 먼저 Analysis 에서
 *   .\.venv\Scripts\python kotlin_fixture.py --real ../bio_data
 * 로 `Analysis/reports/kotlin_parity/real_fixture.json`(git 제외)을 만들면 이 테스트가 그 파일과 거기 적힌 CSV 를 읽는다.
 * 파일이 없으면 건너뛴다(다른 팀원 PC·CI).
 *
 * 수집 데이터에는 근무 시간표가 없어 Python 이 라벨로 정한 구간·휴식 목록을 그대로 받아(제품 코드에 라벨 방식은 없음) 같은 함수로
 * 1분 요약·휴식 요약·학습 기간·상시 감시·측정 불량을 비교한다. 105/15 로 잰 파일은 09:00–18:00 시간표를 씌워 AnomalyDay 로도 비교한다.
 * 생년은 비교용 임시값(기본 2000)이다.
 */
class AnalyzerRealDataTest {
    private fun fixtureFile(): File? {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, "Analysis/reports/kotlin_parity/real_fixture.json")
            if (f.exists()) return f
            dir = dir.parentFile
        }
        return null
    }

    @Test
    fun realCsvMatchesPython() {
        val file = fixtureFile()
        assumeTrue("실측 기준값 없음 — Analysis 에서 python kotlin_fixture.py --real ../bio_data", file != null)
        val fx = JSONObject(file!!.readText(Charsets.UTF_8))
        val by = fx.getInt("birth_year")
        val d = Diff("실측 CSV")
        var cachedPath = ""
        var cached: List<RawRow> = emptyList()   // 같은 파일의 라벨·시간표 비교가 이어서 오므로 마지막 파일 하나만 둔다
        var rests = 0
        var minutes = 0
        val verdicts = HashMap<String, Int>()
        for (o in objs(fx.getJSONArray("days"))) {
            val path = File(o.getString("file"))
            if (!path.exists()) { d.eq("${path.name} 파일 있음", true, false); continue }
            val date = o.getString("date")
            if (cachedPath != path.path) { cached = emptyList(); cached = Fx.readCsv(path); cachedPath = path.path }
            val all = cached
            val rows = all.filter { WallClock.date(it.t) == date }
            val where = "${path.name.removePrefix("galaxy_watch_full_").removePrefix("HALO_").removeSuffix(".csv")} ${o.getString("mode")}"
            if (o.getString("mode") == "schedule") {
                val end = o.getLong("shift_end")
                val r = AnomalyDay.run(rows, o.getLong("shift_start"), end, o.getInt("work_min"), o.getInt("rest_min"), by,
                    learnedBefore = o.getInt("learned_before"))
                Compare.scheduleDay(d, where, o, r, rows.count { it.t < end })
                rests += r.events.size; minutes += r.minutes.size
                r.events.forEach { verdicts.merge(it.verdict.ifEmpty { "(비움)" }, 1, Int::plus) }
                println("$where: ${Compare.summary(r)}")
                continue
            }
            // 라벨 방식: Python 이 정한 구간·휴식을 그대로 넣는다
            d.eq("$where 줄 수", o.getInt("n_rows"), rows.size)
            val ivs = Fx.intervals(o.getJSONArray("intervals"))
            val restList = Fx.rests(o.getJSONArray("rests"))
            val sig = DaySignals.of(rows, IbiSettings())
            d.eq("$where 박동 수", o.getInt("n_beats"), sig.beats.size)
            d.eq("$where 유효 박동 수", o.getInt("n_valid_beats"), sig.beats.count { it.valid })
            val raw = Recovery.events(Rows(rows), restList, ivs, birthYear = by, signals = sig)
            Compare.events(d, "$where 휴식 요약", o.getJSONArray("events_raw"), raw)
            val w = WindowFeatures.compute(rows, intervals = ivs, birthYear = by)
            Compare.minutes(d, where, o.getJSONArray("minutes"), w)
            val mon = Monitor.events(rows, sig, by, w.associate { it.minute to it.grade }, ivs)
            Compare.monitor(d, where, o.getJSONArray("monitor"), mon)
            val (learnedEv, n) = Recovery.applyLearning(raw, 0, skipDay = mon.isNotEmpty())
            d.eq("$where 학습 셈", o.getInt("learned_after"), n)
            val lunch = o.getLong("lunch_at")
            val ev = Baseline.judgePersonal(Baseline.markNextRest(learnedEv, emptyList(), lunch), null)
            Compare.events(d, "$where 판정", o.getJSONArray("events"), ev)
            val poor = MeasurementPoor.events(ev, sig.beats, rows.lastOrNull()?.t)
            Compare.poor(d, where, o.getJSONArray("poor"), poor)
            rests += ev.size; minutes += w.size
            ev.forEach { verdicts.merge(it.verdict.ifEmpty { "(비움)" }, 1, Int::plus) }
            println("$where: 1분 ${w.size} · 휴식 ${ev.map { it.verdict.ifEmpty { "(비움)" } }} · 상시 감시 ${mon.size} · 측정 불량 ${poor.map { it.action }}")
        }
        println("실측 합계: 하루 ${fx.getJSONArray("days").length()}개 · 1분 $minutes · 휴식 $rests $verdicts · 비교 ${d.checked}개 · 다른 값 ${d.items.size}개")
        d.assertNone()
    }
}
