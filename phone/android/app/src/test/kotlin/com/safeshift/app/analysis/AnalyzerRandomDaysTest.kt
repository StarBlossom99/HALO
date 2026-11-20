package com.safeshift.app.analysis

import com.safeshift.app.analysis.Fx.objs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 무작위 합성 근무일 여러 날을 이어서 Python 과 Kotlin 결과 비교 (step-plan 13단계 완료 기준 1번 보강).
 *
 * 실측 수집은 사람마다 판정 가능한 휴식이 2~4개뿐이라 실측 비교가 우연히 맞았을 수 있다. 그래서 8시간 근무(점심 포함 9시간)
 * 10일을 시드마다 무작위로 만들어(시간표·회복 모양·품질·상시 감시 사건을 섞음) 학습 기간 → 개인 기준선(IF 포함) → 판정까지 비교한다.
 * 먼저 Analysis 에서
 *   .\.venv\Scripts\python kotlin_fixture.py --random 1 2 3 4 5
 * 로 `Analysis/reports/kotlin_parity/random_s<시드>/`(git 제외)를 만든다. 없으면 건너뛴다.
 *
 * 두 가지로 돌린다.
 *  - 이식 비교(assert): Isolation Forest 는 학습 난수가 sklearn 과 달라 트리가 다르므로, 날마다 Python 이 학습한 sklearn 숲을
 *    Kotlin 기준선에 넣고(나머지 기준선은 Kotlin 이 직접 학습) 모든 값이 같은지 본다.
 *  - 폰 동작(출력만): WorkerAnalyzer 가 숲까지 직접 학습할 때 IF 표시·주의·판정이 Python 과 얼마나 같은지 센다.
 */
class AnalyzerRandomDaysTest {
    private fun folders(): List<File> {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, "Analysis/reports/kotlin_parity")
            if (f.isDirectory) {
                return f.listFiles { x -> x.isDirectory && x.name.startsWith("random_s") && File(x, "random_fixture.json").exists() }
                    ?.sortedBy { it.name.removePrefix("random_s").toIntOrNull() ?: 0 }.orEmpty()
            }
            dir = dir.parentFile
        }
        return emptyList()
    }

    private fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }
    private fun fixture(folder: File) = JSONObject(File(folder, "random_fixture.json").readText(Charsets.UTF_8))

    /** 이식 비교: 숲만 Python 것을 쓰고 나머지(하루 분석·학습 셈·δ·β·Σ·IF 학습 분)는 Kotlin 이 계산한다. WorkerAnalyzer.runDay 와 같은 순서. */
    @Test
    fun randomWorkdaysMatchPythonWithSameForest() {
        val list = folders()
        assumeTrue("무작위 기준값 없음 — Analysis 에서 python kotlin_fixture.py --random 1 2 3 4 5", list.isNotEmpty())
        val d = Diff("무작위 근무일 (같은 숲)")
        val cfg = AnalyzerConfig()
        val verdicts = HashMap<String, Int>()
        var days = 0
        var rests = 0
        var minutes = 0
        var ifMinutes = 0
        var ifAgree = 0
        var flagsPy = 0
        var flagsKt = 0
        for (folder in list) {
            val fx = fixture(folder)
            val seed = fx.getInt("seed")
            val by = fx.getInt("birth_year")
            var learned = 0
            var bl: PersonalBaseline? = null       // Kotlin 기준선 + sklearn 숲
            var blKt: PersonalBaseline? = null     // Kotlin 기준선 + Kotlin 숲 (IF 표시 일치율만 잼)
            val history = ArrayList<RecoveryEvent>()
            val mins = ArrayList<MinuteRow>()
            val workDays = ArrayList<String>()
            val infos = ArrayList<WorkdayInfo>()
            val alertDays = LinkedHashSet<String>()
            val before = d.items.size
            for (o in objs(fx.getJSONArray("chain"))) {
                val where = "시드 $seed ${o.getString("date")}"
                val rows = Fx.readCsv(File(folder, o.getString("file")))
                val end = o.getLong("shift_end")
                val r = AnomalyDay.run(rows, o.getLong("shift_start"), end, o.getInt("work_min"), o.getInt("rest_min"), by, infos,
                    learned, bl, false, cfg)
                Compare.scheduleDay(d, where, o, r, rows.count { it.t < end })
                if (bl != null && blKt != null && bl.models.isNotEmpty()) {
                    val a = Baseline.ifFlags(r.minutes, bl)
                    val b = Baseline.ifFlags(r.minutes, blKt)
                    ifMinutes += a.size; ifAgree += a.indices.count { a[it] == b[it] }
                    flagsPy += a.count { it }; flagsKt += b.count { it }
                }
                learned = r.learnedAfter
                if (r.alertDay) alertDays.add(r.date)
                infos.add(r.info); history.addAll(r.events); workDays.add(r.date); mins.addAll(r.minutes)
                val keep = Baseline.windowDays(workDays, cfg.baseline)
                mins.removeAll { it.date !in keep }
                if (learned >= cfg.recovery.learningRests && history.isNotEmpty()) {
                    Baseline.learn(history, workDays, mins, alertDays, cfg.baseline)?.let { k ->
                        blKt = k
                        bl = k.withIf(k.ifMinutes, k.ifHrMedian, k.ifHrMax, Fx.forests(o.getJSONObject("models_after")))
                    }
                }
                d.eq("$where 알림 난 날", strings(o.getJSONArray("alert_days")), alertDays.toList())
                Compare.baseline(d, "$where 뒤 기준선", if (o.isNull("baseline_after")) null else o.getJSONObject("baseline_after"), bl)
                days++; rests += r.events.size; minutes += r.minutes.size
                r.events.forEach { verdicts.merge(it.verdict.ifEmpty { "(비움)" }, 1, Int::plus) }
                println("$where ${o.getInt("work_min")}/${o.getInt("rest_min")}: ${Compare.summary(r)} · 판정 근거 ${r.events.map { it.triggers }} · IF 주의 ${r.cautions.size}")
            }
            println("시드 $seed: 생년 $by · 학습 셈 $learned · 기준선 휴식 ${bl?.nRests} · 다른 값 ${d.items.size - before}개")
        }
        println("무작위 합계 (같은 숲): 시드 ${list.size}개 · 근무일 $days · 1분 $minutes · 휴식 $rests $verdicts · 비교 ${d.checked}개 · 다른 값 ${d.items.size}개")
        if (ifMinutes > 0) println("같은 기준선에서 Kotlin 이 학습한 숲의 IF 표시 일치율 ${"%.3f".format(ifAgree.toDouble() / ifMinutes)} " +
            "(작업·점심 분 $ifMinutes, 표시 sklearn $flagsPy · Kotlin $flagsKt)")
        d.assertNone()
    }

    /**
     * 폰 동작: WorkerAnalyzer 가 숲도 직접 학습. IF 난수 차이가 판정까지 얼마나 번지는지 Kotlin 시드 0~3 으로 센다 (assert 없음).
     * 같은 날들을 sklearn 시드 0 과 1~3 으로 돌린 차이(11-20: 판정 같음 274·274·272/274, IF 주의 시각 172 중 겹침 127·136·140)와 견준다.
     */
    @Test
    fun randomWorkdaysWithKotlinForest() {
        val list = folders()
        assumeTrue("무작위 기준값 없음", list.isNotEmpty())
        val seeds = listOf(0L, 1L, 2L, 3L)
        val rests = IntArray(seeds.size)
        val same = IntArray(seeds.size)
        val cautionKt = IntArray(seeds.size)
        val cautionBoth = IntArray(seeds.size)
        var cautionPy = 0
        val pairs = List(seeds.size) { HashMap<String, Int>() }
        for (folder in list) {
            val fx = fixture(folder)
            val was = seeds.map { s ->
                val base = AnalyzerConfig()
                WorkerAnalyzer(fx.getInt("birth_year"), base.copy(baseline = base.baseline.copy(seed = s)))
            }
            for (o in objs(fx.getJSONArray("chain"))) {
                val rows = Fx.readCsv(File(folder, o.getString("file")))
                val py = objs(o.getJSONArray("events"))
                val pyC = Fx.longs(o.getJSONArray("cautions")).toSet()
                cautionPy += pyC.size
                for ((k, wa) in was.withIndex()) {
                    val r = wa.runDay(rows, o.getLong("shift_start"), o.getLong("shift_end"), o.getInt("work_min"), o.getInt("rest_min"))
                    cautionKt[k] += r.cautions.size; cautionBoth[k] += r.cautions.count { it in pyC }
                    for ((i, e) in r.events.withIndex()) {
                        if (i >= py.size) break
                        val pv = py[i].getString("verdict")
                        rests[k]++
                        if (pv == e.verdict) same[k]++ else pairs[k].merge("${pv.ifEmpty { "(비움)" }}→${e.verdict.ifEmpty { "(비움)" }}", 1, Int::plus)
                    }
                }
            }
        }
        for ((k, s) in seeds.withIndex()) {
            println("Kotlin 숲 시드 $s (폰 동작): 휴식 ${rests[k]} 중 판정 같음 ${same[k]} · 다른 쌍(Python→Kotlin) ${pairs[k]} · " +
                "IF 주의 시각 Python $cautionPy · Kotlin ${cautionKt[k]} · 겹침 ${cautionBoth[k]}")
        }
    }
}
