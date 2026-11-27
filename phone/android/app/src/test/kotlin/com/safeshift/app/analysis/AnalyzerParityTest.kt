package com.safeshift.app.analysis

import com.safeshift.app.analysis.Fx.booleans
import com.safeshift.app.analysis.Fx.doubles
import com.safeshift.app.analysis.Fx.longs
import com.safeshift.app.analysis.Fx.objs
import com.safeshift.app.analysis.Fx.rows
import com.safeshift.app.analysis.Fx.strings
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 13단계 분석기 Kotlin 이식이 Python(Analysis/anomaly/)과 같은 값을 내는지 검사한다 (step-plan 13단계 완료 기준 1번:
 * 같은 CSV 에서 중간 값이 허용 오차 안이고 후보 판정이 같다). 실측 CSV 비교는 AnalyzerRealDataTest.
 *
 * 기준값은 `Analysis/` 에서 `python kotlin_fixture.py` 로 만든 합성 데이터다(실측 생체 데이터 아님).
 *   CSV 층: 합성 근무일 2개 → 1분 요약·휴식 요약·학습 기간·상시 감시·측정 불량·근무일 정보·개인 기준선 판정
 *   여러 날 이어 붙이기: 가상 근무일 4개를 WorkerAnalyzer 로 → 학습 기간 끝 → 개인 기준선(IF 포함) 학습 → IF 주의·추세 판정
 *   표 층: 휴식 요약 이력 → 개인 기준선(δ·β·Σ·F 문턱값) 학습 → 3일 판정(회복 규칙·마할라노비스·추세·IF 주의 넘기기)
 *   IF 층: sklearn 에서 내보낸 트리로 같은 표시·주의, Kotlin 으로 학습한 숲은 일치율
 * Python 분석 코드를 고치면 기준값을 다시 만들고 이 테스트를 돌린다.
 */
class AnalyzerParityTest {
    private val fx: JSONObject by lazy { JSONObject(Fx.resource("/analysis/analysis_fixture.json").bufferedReader(Charsets.UTF_8).readText()) }
    private val birthYear by lazy { fx.getInt("birth_year") }

    private fun historyBaseline(): PersonalBaseline {
        val h = fx.getJSONObject("history")
        return Baseline.learn(Fx.events(h.getJSONArray("events")), strings(h.getJSONArray("work_days")),
            alertDays = strings(h.getJSONArray("alert_days")).toSet(), st = BaselineSettings(minRests = 12))!!
    }

    private fun csv(name: String) = Fx.readCsv(Fx.resource("/analysis/$name"), name.endsWith(".gz"))

    // ------------------------------------------------------------ 함수 층

    /** Python f"{x:.1f}"·f"{x:.0%}"·f"{x:+.0%}" 결과 (NaN·무한대에서 예외 없이 같은 글자, PR #126 리뷰 1번). */
    @Test
    fun pythonNumberFormatsIncludingNanAndInfinity() {
        val d = Diff("Python 숫자 포맷")
        val cases = listOf(
            Triple(Double.NaN, "nan", listOf("nan%", "+nan%")),
            Triple(Double.POSITIVE_INFINITY, "inf", listOf("inf%", "+inf%")),
            Triple(Double.NEGATIVE_INFINITY, "-inf", listOf("-inf%", "-inf%")),
            Triple(0.415, "0.4", listOf("42%", "+42%")),
            Triple(-0.004, "-0.0", listOf("-0%", "-0%")),
        )
        for ((x, f1, pct) in cases) {
            d.eq("$x :.1f", f1, PyFmt.f(x, 1))
            d.eq("$x :.0%", pct[0], PyFmt.pct(x))
            d.eq("$x :+.0%", pct[1], PyFmt.pct(x, sign = true))
        }
        d.assertNone()
    }

    /** pandas Timestamp 처럼 초·소수 초가 없거나 빈칸·시간대가 붙은 문자열도 읽는다 (PR #126 리뷰 3번). */
    @Test
    fun wallClockParsesPandasStyleStrings() {
        val t = WallClock.parse("2026-11-23T09:00:00.000")
        val d = Diff("시각 읽기")
        for (s in listOf("2026-11-23T09:00", "2026-11-23T09:00:00", "2026-11-23 09:00:00.0", "2026-11-23T09:00:00.000000",
                "2026-11-23T09:00:00+09:00")) d.eq(s, t, WallClock.parse(s))
        d.eq("밀리초", t + 123, WallClock.parse("2026-11-23T09:00:00.1239"))
        d.assertNone()
    }

    @Test
    fun mahalanobisThresholdMatchesScipyF() {
        val d = Diff("F 분포 문턱값")
        for (o in objs(fx.getJSONArray("mahal_threshold"))) d.close("n=${o.getInt("n")}", Fx.dbl(o, "value"), Baseline.mahalThreshold(o.getInt("n"), 3, 0.99))
        d.assertNone()
    }

    @Test
    fun leastSquaresMatchesNumpy() {
        val o = fx.getJSONObject("lstsq")
        val coef = LinAlg.lstsq(rows(o.getJSONArray("x")).toTypedArray(), doubles(o.getJSONArray("y")))
        val d = Diff("최소제곱")
        doubles(o.getJSONArray("coef")).forEachIndexed { i, v -> d.close("coef $i", v, coef[i]) }
        d.assertNone()
    }

    // ------------------------------------------------------------ 표 층

    @Test
    fun personalBaselineLearningMatchesPython() {
        val d = Diff("개인 기준선 학습")
        Compare.baseline(d, "표 층", fx.getJSONObject("history").getJSONObject("baseline"), historyBaseline())
        d.assertNone()
    }

    @Test
    fun personalJudgementMatchesPython() {
        val bl = historyBaseline()
        val d = Diff("개인 기준선 판정")
        for (o in objs(fx.getJSONArray("judge_days"))) {
            val ev = Fx.events(o.getJSONArray("input"))
            val cautions = longs(o.getJSONArray("cautions"))
            val lunch = o.getLong("lunch_at")
            val (_, dropped) = Baseline.placeCautions(ev, cautions, lunch)
            val pyDropped = o.getJSONArray("dropped").let { a -> (0 until a.length()).map { a.getJSONArray(it).let { x -> x.getLong(0) to x.getString(1) } } }
            d.eq("${o.getString("date")} 못 적은 주의", pyDropped, dropped)
            Compare.events(d, o.getString("date"), o.getJSONArray("output"), Baseline.judgePersonal(Baseline.markNextRest(ev, cautions, lunch), bl))
        }
        d.assertNone()
    }

    // ------------------------------------------------------------ IF 층

    @Test
    fun exportedSklearnForestGivesSameFlagsAndCautions() {
        val o = fx.getJSONObject("iforest")
        val forests = Fx.forests(o.getJSONObject("models"))
        val bl = Fx.baseline(o.getJSONObject("baseline"), forests)
        val test = Fx.minutesIf(o.getJSONArray("test"))
        val d = Diff("sklearn 트리")
        d.eq("표시", booleans(o.getJSONArray("flags")), Baseline.ifFlags(test, bl).toList())
        d.eq("주의", longs(o.getJSONArray("cautions")), Baseline.ifCautions(test, bl))
        d.assertNone()
    }

    /** 같은 날 근무가 둘이고 한 근무에만 상시 감시 알림이 났을 때 그 근무의 휴식·분만 뺀다 (2026-11-27, 근무 단위). */
    @Test
    fun alertShiftExcludesOnlyThatShiftLikePython() {
        val h = fx.getJSONObject("history_shift")
        val bl = Baseline.learn(Fx.events(h.getJSONArray("events")), strings(h.getJSONArray("work_days")),
            Fx.minutesIf(h.getJSONArray("minutes")), st = BaselineSettings(minRests = 12),
            alertShifts = strings(h.getJSONArray("alert_shifts")).toSet())!!
        val d = Diff("근무 단위 알림 제외")
        Compare.baseline(d, "근무 단위", h.getJSONObject("baseline"), bl)
        d.assertNone()
    }

    @Test
    fun kotlinTrainedForestAgreesWithSklearn() {
        val o = fx.getJSONObject("iforest")
        val h = fx.getJSONObject("history")
        val bl = Baseline.learn(Fx.events(h.getJSONArray("events")), strings(h.getJSONArray("work_days")), Fx.minutesIf(o.getJSONArray("train")),
            strings(h.getJSONArray("alert_days")).toSet(), BaselineSettings(minRests = 12))!!
        val d = Diff("Kotlin 학습 IF")
        // 학습 분 수·작업 분 hr_excess 중앙값·최댓값은 결정적이라 같아야 한다 (트리는 난수가 달라 비교 안 함)
        Compare.baseline(d, "IF 층", o.getJSONObject("baseline"), bl)
        d.assertNone()
        val test = Fx.minutesIf(o.getJSONArray("test"))
        val mine = Baseline.ifFlags(test, bl)
        val theirs = booleans(o.getJSONArray("flags"))
        val agree = theirs.indices.count { theirs[it] == mine[it] }.toDouble() / theirs.size
        println("IF 표시 일치율 ${"%.3f".format(agree)} · Python 표시 ${theirs.count { it }}분 · Kotlin ${mine.count { it }}분 · " +
            "주의 Python ${longs(o.getJSONArray("cautions")).map { WallClock.hhmm(it) }} · Kotlin ${Baseline.ifCautions(test, bl).map { WallClock.hhmm(it) }}")
        assertTrue("IF 표시 일치율 $agree", agree >= 0.95)
    }

    // ------------------------------------------------------------ CSV 층

    @Test
    fun csvDaysMatchPython() {
        val bl = historyBaseline()
        val prior = ArrayList<WorkdayInfo>()
        val d = Diff("합성 근무일")
        for (o in objs(fx.getJSONArray("csv_days"))) {
            val date = o.getString("date")
            val rows = csv(o.getString("file"))
            val end = o.getLong("shift_end")
            val cut = rows.filter { it.t < end }
            val ivs = Schedule.day(o.getLong("shift_start"), o.getInt("work_min"), o.getInt("rest_min"), end)
            val sig = DaySignals.of(cut, IbiSettings())
            d.eq("$date 박동 수", o.getInt("n_beats"), sig.beats.size)
            d.eq("$date 유효 박동 수", o.getInt("n_valid_beats"), sig.beats.count { it.valid })
            // 학습 기간·판정 전 휴식 요약과 학습 기간 셈 경우들
            val raw = Recovery.events(Rows(cut), Recovery.restsFromSchedule(ivs), ivs, birthYear = birthYear, signals = sig,
                fallback = Baseline.startBaselineFallback(prior))
            Compare.events(d, "$date 휴식 요약", o.getJSONArray("events_raw"), raw)
            if (prior.isEmpty()) {
                for ((i, c) in objs(fx.getJSONArray("learning")).withIndex()) {
                    val (ev, n) = Recovery.applyLearning(raw, c.getInt("done_before"), skipDay = c.getBoolean("skip_day"))
                    d.eq("학습 경우 $i 셈", c.getInt("after"), n)
                    Compare.events(d, "학습 경우 $i", c.getJSONArray("events"), ev)
                }
            }
            val r = AnomalyDay.run(rows, o.getLong("shift_start"), end, o.getInt("work_min"), o.getInt("rest_min"), birthYear, prior,
                o.getInt("learned_before"), if (o.getBoolean("use_baseline")) bl else null)
            Compare.scheduleDay(d, date, o, r, cut.size)
            println("$date: ${Compare.summary(r)}")
            prior.add(r.info)
        }
        d.assertNone()
    }

    @Test
    fun multiDayChainMatchesPython() {
        val wa = WorkerAnalyzer(birthYear)
        val d = Diff("여러 날 이어 붙이기")
        for (o in objs(fx.getJSONArray("chain"))) {
            val date = o.getString("date")
            val rows = csv(o.getString("file"))
            val end = o.getLong("shift_end")
            val r = wa.runDay(rows, o.getLong("shift_start"), end, o.getInt("work_min"), o.getInt("rest_min"))
            Compare.scheduleDay(d, date, o, r, rows.count { it.t < end })
            d.eq("$date 알림 난 날", strings(o.getJSONArray("alert_days")), wa.alertDays.toList())
            Compare.baseline(d, "$date 뒤 기준선", if (o.isNull("baseline_after")) null else o.getJSONObject("baseline_after"), wa.baseline)
            println("$date: ${Compare.summary(r)} · 판정 근거 ${r.events.map { it.triggers }} · IF 주의 ${r.cautions.map { WallClock.hhmm(it) }}")
        }
        d.assertNone()
    }
}
