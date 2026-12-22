package com.safeshift.app.analysis

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.fail
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import kotlin.math.abs

/*
 * Python 기준값(Analysis/kotlin_fixture.py)과 Kotlin 결과를 비교하는 도우미. AnalyzerParityTest(합성)·AnalyzerRealDataTest(실측)가 같이 쓴다.
 * 다른 값을 만나도 멈추지 않고 모두 모아 [Diff.assertNone] 에서 한 번에 보여 준다.
 */

/** 비교 결과 모음. 숫자는 상대 오차 rel(기본 1e-9, 값이 1 보다 작으면 절대 오차)로 본다. */
class Diff(private val title: String) {
    val items = ArrayList<String>()
    var checked = 0
        private set

    fun close(what: String, expected: Double?, actual: Double, rel: Double = 1e-9) {
        checked++
        if (expected == null) {
            if (!actual.isNaN()) items.add("$what: Python 빈칸, Kotlin $actual")
            return
        }
        if (actual.isNaN() || abs(expected - actual) > rel * maxOf(1.0, abs(expected))) items.add("$what: Python $expected, Kotlin $actual")
    }

    fun eq(what: String, expected: Any?, actual: Any?) {
        checked++
        if (expected != actual) items.add("$what: Python $expected, Kotlin $actual")
    }

    fun assertNone() {
        if (items.isNotEmpty()) fail("$title: 다른 값 ${items.size}개 (비교 $checked 개)\n" + items.take(60).joinToString("\n"))
    }
}

object Fx {
    fun JSONObject.keyList(): Set<String> = keys().asSequence().toSet()
    fun dbl(o: JSONObject, k: String): Double? = if (!o.has(k) || o.isNull(k)) null else o.getDouble(k)
    fun lng(o: JSONObject, k: String): Long? = if (!o.has(k) || o.isNull(k)) null else o.getLong(k)
    fun int(o: JSONObject, k: String): Int? = if (!o.has(k) || o.isNull(k)) null else o.getInt(k)
    fun mapDbl(o: JSONObject) = o.keyList().associateWith { o.getDouble(it) }
    fun mapInt(o: JSONObject) = o.keyList().associateWith { o.getInt(it) }
    fun doubles(a: JSONArray) = DoubleArray(a.length()) { a.getDouble(it) }
    fun ints(a: JSONArray) = IntArray(a.length()) { a.getInt(it) }
    fun longs(a: JSONArray) = List(a.length()) { a.getLong(it) }
    fun booleans(a: JSONArray) = List(a.length()) { a.getBoolean(it) }
    fun strings(a: JSONArray) = List(a.length()) { a.getString(it) }
    fun rows(a: JSONArray) = List(a.length()) { doubles(a.getJSONArray(it)) }
    fun objs(a: JSONArray) = List(a.length()) { a.getJSONObject(it) }

    fun intervals(a: JSONArray): List<Interval> = objs(a).map {
        Interval(it.getLong("start"), it.getLong("end"), it.getString("segment"), it.getString("slot"), lng(it, "rest_at"))
    }

    fun rests(a: JSONArray): List<Rest> = objs(a).map {
        Rest(it.getLong("t"), it.getLong("lo"), it.getLong("hi"), it.getLong("end"), it.getString("slot"), lng(it, "search_hi"),
            lng(it, "refind_lo"))
    }

    fun events(a: JSONArray): List<RecoveryEvent> = objs(a).map { p ->
        fun d(k: String) = dbl(p, k) ?: Double.NaN
        RecoveryEvent(restNo = p.getInt("rest_no"), slot = p.getString("slot"), restTime = p.getLong("rest_time"),
            recoveryStart = lng(p, "recovery_start"), startOffsetS = d("start_offset_s"),
            scoredS = d("scored_s"), partial = p.getBoolean("partial"), baselineSource = p.getString("baseline_source"),
            baselineHr = d("baseline_hr"), baselineRmssd = d("baseline_rmssd"), departureHr = d("departure_hr"),
            departureSource = p.getString("departure_source"), departureHrrPct = d("departure_hrr_pct"), hr1min = d("hr_1min"),
            hr3min = d("hr_3min"), hrr60 = d("hrr60"), frac1min = d("frac_1min"), frac3min = d("frac_3min"), drop13 = d("drop_1_3"),
            recoveryIbiValidRatio = d("recovery_ibi_valid_ratio"), recoveryIbiRangeRatio = d("recovery_ibi_range_ratio"),
            recoveryRmssd = d("recovery_rmssd"), rmssdRatio = d("rmssd_ratio"), halfRecoveryS = d("half_recovery_s"),
            halfRecoveryOverS = d("half_recovery_over_s"), restEndHr = d("rest_end_hr"), spo2 = d("spo2"),
            holdReason = p.getString("hold_reason"), verdict = p.getString("verdict"), alerted = p.getString("alerted"),
            testSet = p.getString("test_set"), afterWork = p.optBoolean("after_work", false),
            judgeable = p.getBoolean("judgeable"), learningCount = int(p, "learning_count"),
            notes = p.getString("notes"), date = p.getString("date"), ifCaution = p.getString("if_caution"),
            shift = p.optString("shift", ""))
    }

    fun minutesIf(a: JSONArray): List<MinuteRow> = objs(a).map { p ->
        MinuteRow(p.getLong("minute"), segment = p.getString("segment"), slot = p.getString("slot"), hrMean = p.getDouble("hr_mean"),
            grade = p.getInt("grade"), accLog = p.getDouble("acc_log"), reason = if (p.getBoolean("usable")) "" else "x").also {
            it.date = p.getString("date")
            it.dayBaselineHr = p.getDouble("day_baseline_hr")
            it.dayBaselineFallback = p.getBoolean("day_baseline_fallback")
            it.shift = p.optString("shift", "")
        }
    }

    fun baseline(py: JSONObject, models: Map<Int, IsolationForestModel> = emptyMap()): PersonalBaseline {
        val delta = py.getJSONObject("delta").let { d -> d.keyList().associateWith { mapDbl(d.getJSONObject(it)) } }
        return PersonalBaseline(py.getString("learned_through"), py.getInt("n_rests"), strings(py.getJSONArray("days")),
            mapDbl(py.getJSONObject("usual")), delta, mapInt(py.getJSONObject("slot_n")), dbl(py, "load_mean") ?: Double.NaN,
            mapDbl(py.getJSONObject("beta")), mapDbl(py.getJSONObject("delta_hr")),
            if (py.isNull("cov")) null else rows(py.getJSONArray("cov")).toTypedArray(), py.getInt("mahal_n"),
            dbl(py, "mahal_threshold") ?: Double.NaN,
            mapInt(py.getJSONObject("if_minutes")).mapKeys { it.key.toInt() },
            mapDbl(py.getJSONObject("if_hr_median")).mapKeys { it.key.toInt() },
            mapDbl(py.getJSONObject("if_hr_max")).mapKeys { it.key.toInt() }, models,
            betaOff = py.optJSONObject("beta_off")?.let { mapDbl(it) } ?: emptyMap())
    }

    /** kotlin_fixture.export_forest 로 내보낸 sklearn 숲 {등급: 숲} → Kotlin 모델 (문턱값 = −offset_). */
    fun forests(models: JSONObject): Map<Int, IsolationForestModel> = models.keyList().associate { g ->
        val m = models.getJSONObject(g)
        val trees = objs(m.getJSONArray("trees")).map { t ->
            IsolationTree(ints(t.getJSONArray("left")), ints(t.getJSONArray("right")), ints(t.getJSONArray("feature")),
                doubles(t.getJSONArray("threshold")), ints(t.getJSONArray("n_node_samples")))
        }
        g.toInt() to IsolationForestModel(trees, m.getInt("max_samples"), -m.getDouble("offset"))
    }

    fun resource(path: String): InputStream = Fx::class.java.getResourceAsStream(path)
        ?: error("$path 없음 — Analysis 에서 python kotlin_fixture.py")

    /** 큰따옴표를 지키는 CSV 한 줄 나누기. */
    private fun splitCsv(line: String): List<String> {
        if ('"' !in line) return line.split(",")
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var q = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                q && c == '"' && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                c == '"' -> q = !q
                c == ',' && !q -> { out.add(sb.toString()); sb.clear() }
                else -> sb.append(c)
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    /**
     * 갤럭시워치 CSV(gzip 이어도 됨) → 원시 줄. resilience/loader.load_csv 와 같게: 1행 '#' 메타, 다음 줄 머리줄(단위 꼬리표 뗌),
     * 값은 숫자로 못 바꾸면 빈칸, 시각을 못 읽는 줄은 뺀다, 시각 순 안정 정렬.
     */
    fun readCsv(stream: InputStream, gz: Boolean): List<RawRow> {
        val reader = (if (gz) GZIPInputStream(stream) else stream).bufferedReader(Charsets.UTF_8)
        var first = reader.readLine()?.removePrefix("﻿") ?: return emptyList()
        if (first.startsWith("#")) first = reader.readLine() ?: return emptyList()
        val head = splitCsv(first).map { it.split('[', '(')[0].trim() }
        val col = head.withIndex().associate { it.value to it.index }
        fun idx(k: String) = col[k] ?: -1
        val iT = idx("time"); val ax = idx("acc_x"); val ay = idx("acc_y"); val az = idx("acc_z"); val pg = idx("ppg_green")
        val ps = idx("ppg_green_status"); val h = idx("hr_device"); val hs = idx("hr_device_status"); val il = idx("ibi_list")
        val ist = idx("ibi_status_list"); val to = idx("temp_object"); val ts = idx("temp_status"); val sp = idx("spo2")
        val sps = idx("spo2_status"); val lb = idx("label_block")
        val out = ArrayList<RawRow>()
        reader.forEachLine { line ->
            if (line.isEmpty()) return@forEachLine
            val f = splitCsv(line)
            fun s(i: Int) = if (i < 0 || i >= f.size) "" else f[i].trim()
            fun n(i: Int) = s(i).toDoubleOrNull() ?: Double.NaN
            val t = try { WallClock.parse(s(iT)) } catch (e: Exception) { return@forEachLine }
            out.add(RawRow(t, n(ax), n(ay), n(az), n(pg), n(ps), n(h), n(hs), s(il), s(ist), n(to), n(ts), n(sp), n(sps), s(lb)))
        }
        return out.sortedBy { it.t }
    }

    fun readCsv(file: File): List<RawRow> = readCsv(file.inputStream(), file.name.endsWith(".gz"))
}

/** 비교 함수들 (Python 열 이름 그대로). */
object Compare {
    private val eventNum: List<Pair<String, (RecoveryEvent) -> Double>> = listOf(
        "start_offset_s" to { e -> e.startOffsetS }, "scored_s" to { e -> e.scoredS }, "baseline_hr" to { e -> e.baselineHr },
        "baseline_rmssd" to { e -> e.baselineRmssd }, "departure_hr" to { e -> e.departureHr },
        "departure_hrr_pct" to { e -> e.departureHrrPct }, "hr_1min" to { e -> e.hr1min }, "hr_3min" to { e -> e.hr3min },
        "hrr60" to { e -> e.hrr60 }, "frac_1min" to { e -> e.frac1min }, "frac_3min" to { e -> e.frac3min },
        "drop_1_3" to { e -> e.drop13 }, "recovery_ibi_valid_ratio" to { e -> e.recoveryIbiValidRatio },
        "recovery_ibi_range_ratio" to { e -> e.recoveryIbiRangeRatio }, "recovery_rmssd" to { e -> e.recoveryRmssd },
        "rmssd_ratio" to { e -> e.rmssdRatio }, "half_recovery_s" to { e -> e.halfRecoveryS },
        "half_recovery_over_s" to { e -> e.halfRecoveryOverS }, "rest_end_hr" to { e -> e.restEndHr }, "spo2" to { e -> e.spo2 },
        "score_acc_sd_median" to { e -> e.scoreAccSdMedian }, "rest_acc_sd_median" to { e -> e.restAccSdMedian },
        "rest_active_ratio" to { e -> e.restActiveRatio }, "mahal_d2" to { e -> e.mahalD2 },
    )
    private val eventTxt: List<Pair<String, (RecoveryEvent) -> String>> = listOf(
        "slot" to { e -> e.slot }, "baseline_source" to { e -> e.baselineSource }, "departure_source" to { e -> e.departureSource },
        "hold_reason" to { e -> e.holdReason }, "verdict" to { e -> e.verdict }, "alerted" to { e -> e.alerted },
        "triggers" to { e -> e.triggers }, "if_caution" to { e -> e.ifCaution }, "notes" to { e -> e.notes },
    )

    fun events(d: Diff, where: String, py: JSONArray, kt: List<RecoveryEvent>) {
        d.eq("$where 휴식 수", py.length(), kt.size)
        for (i in 0 until minOf(py.length(), kt.size)) {
            val p = py.getJSONObject(i)
            val e = kt[i]
            val w = "$where 휴식 ${i + 1}"
            d.eq("$w rest_time", p.getLong("rest_time"), e.restTime)
            d.eq("$w recovery_start", Fx.lng(p, "recovery_start"), e.recoveryStart)
            d.eq("$w partial", p.getBoolean("partial"), e.partial)
            d.eq("$w judgeable", p.getBoolean("judgeable"), e.judgeable)
            d.eq("$w after_work", p.optBoolean("after_work", false), e.afterWork)
            if (!p.isNull("learning_count") || e.learningCount != null) d.eq("$w learning_count", Fx.int(p, "learning_count"), e.learningCount)
            for ((k, f) in eventNum) d.close("$w $k", Fx.dbl(p, k), f(e))
            for ((k, f) in eventTxt) d.eq("$w $k", p.getString(k), f(e))
        }
    }

    fun minutes(d: Diff, where: String, py: JSONArray, kt: List<MinuteRow>) {
        d.eq("$where 1분 수", py.length(), kt.size)
        val num: List<Pair<String, (MinuteRow) -> Double>> = listOf(
            "hr_mean" to { m -> m.hrMean }, "hr_rest" to { m -> m.hrRest }, "hr_max" to { m -> m.hrMax }, "hrr_pct" to { m -> m.hrrPct },
            "rmssd" to { m -> m.rmssd }, "ibi_valid_ratio" to { m -> m.ibiValidRatio }, "acc_sd" to { m -> m.accSd },
            "acc_log" to { m -> m.accLog }, "temp_mean" to { m -> m.tempMean })
        val int: List<Pair<String, (MinuteRow) -> Int>> = listOf(
            "hr_n" to { m -> m.hrN }, "ibi_n" to { m -> m.ibiN }, "acc_bins" to { m -> m.accBins }, "grade" to { m -> m.grade },
            "temp_n" to { m -> m.tempN }, "measured_s" to { m -> m.measuredS })
        for (i in 0 until minOf(py.length(), kt.size)) {
            val p = py.getJSONObject(i)
            val m = kt[i]
            val w = "$where ${WallClock.iso(m.minute).substring(11, 16)}"
            d.eq("$w minute", p.getLong("minute"), m.minute)
            d.eq("$w segment", p.getString("segment"), m.segment)
            d.eq("$w slot", p.getString("slot"), m.slot)
            d.eq("$w feature_set", p.getString("feature_set"), m.featureSet)
            d.eq("$w label", p.getString("label"), m.label)
            d.eq("$w reason", p.getString("reason"), m.reason)
            for ((k, f) in num) d.close("$w $k", Fx.dbl(p, k), f(m))
            for ((k, f) in int) d.eq("$w $k", p.getInt(k), f(m))
        }
    }

    fun monitor(d: Diff, where: String, py: JSONArray, kt: List<MonitorEvent>) {
        d.eq("$where 상시 감시 수", py.length(), kt.size)
        for (i in 0 until minOf(py.length(), kt.size)) {
            val p = py.getJSONObject(i)
            val m = kt[i]
            val w = "$where 상시 감시 $i"
            d.eq(w, listOf(p.getString("kind"), p.getString("rule"), p.getLong("start"), p.getLong("fired_at"), Fx.lng(p, "end"),
                p.getString("segment")), listOf(m.kind, m.rule, m.start, m.firedAt, m.end, m.segment))
            d.close("$w threshold", Fx.dbl(p, "threshold"), m.threshold)
            d.close("$w hr_peak", Fx.dbl(p, "hr_peak"), m.hrPeak)
            d.close("$w measured_s", Fx.dbl(p, "measured_s"), m.measuredS)
            d.close("$w wall_s", Fx.dbl(p, "wall_s"), m.wallS)
            d.close("$w acc_sd", Fx.dbl(p, "acc_sd"), m.accSd)
        }
    }

    fun poor(d: Diff, where: String, py: JSONArray, kt: List<PoorEvent>) {
        d.eq("$where 측정 불량 수", py.length(), kt.size)
        for (i in 0 until minOf(py.length(), kt.size)) {
            val p = py.getJSONObject(i)
            d.eq("$where 측정 불량 $i", listOf(p.getLong("at"), p.getString("action"), Fx.int(p, "rest_no"), p.getInt("streak"), p.getString("why")),
                listOf(kt[i].at, kt[i].action, kt[i].restNo, kt[i].streak, kt[i].why))
        }
    }

    fun intervals(d: Diff, where: String, py: JSONArray, kt: List<Interval>) {
        d.eq("$where 구간", Fx.intervals(py), kt)
    }

    /** 개인 기준선. Python 은 유효숫자 10자리로 내보낸다 (baseline._plain). IF 트리는 난수가 달라 비교하지 않는다. */
    fun baseline(d: Diff, where: String, py: JSONObject?, bl: PersonalBaseline?, rel: Double = 1e-8) {
        if (py == null || bl == null) {
            d.eq("$where 기준선 있음", py != null, bl != null)
            return
        }
        with(Fx) {
            d.eq("$where learned_through", py.getString("learned_through"), bl.learnedThrough)
            d.eq("$where n_rests", py.getInt("n_rests"), bl.nRests)
            d.eq("$where days", strings(py.getJSONArray("days")), bl.days)
            d.eq("$where slot_n", mapInt(py.getJSONObject("slot_n")), bl.slotN)
            d.eq("$where excluded", mapInt(py.getJSONObject("excluded")), bl.excluded)
            closeMap(d, "$where usual", py.getJSONObject("usual"), bl.usual, rel)
            closeMap(d, "$where beta", py.getJSONObject("beta"), bl.beta, rel)
            closeMap(d, "$where beta_off", py.getJSONObject("beta_off"), bl.betaOff, rel)
            closeMap(d, "$where delta_hr", py.getJSONObject("delta_hr"), bl.deltaHr, rel)
            val pd = py.getJSONObject("delta")
            d.eq("$where delta 칸", pd.keyList(), bl.delta.keys)
            for (s in pd.keyList()) bl.delta[s]?.let { closeMap(d, "$where delta $s", pd.getJSONObject(s), it, rel) }
            d.close("$where load_mean", dbl(py, "load_mean"), bl.loadMean, rel)
            d.eq("$where mahal_n", py.getInt("mahal_n"), bl.mahalN)
            d.close("$where mahal_threshold", dbl(py, "mahal_threshold"), bl.mahalThreshold, rel)
            if (!py.isNull("cov") && bl.cov != null) {
                rows(py.getJSONArray("cov")).forEachIndexed { i, r -> r.forEachIndexed { j, v -> d.close("$where cov $i$j", v, bl.cov!![i][j], rel) } }
            } else d.eq("$where cov 있음", !py.isNull("cov"), bl.cov != null)
            d.eq("$where if_minutes", mapInt(py.getJSONObject("if_minutes")).mapKeys { it.key.toInt() }, bl.ifMinutes)
            val med = py.getJSONObject("if_hr_median")
            val mx = py.getJSONObject("if_hr_max")
            d.eq("$where IF 등급", med.keyList().map { it.toInt() }.toSet(), bl.ifHrMedian.keys)
            for (g in med.keyList()) {
                d.close("$where if_hr_median $g", med.getDouble(g), bl.ifHrMedian[g.toInt()] ?: Double.NaN, rel)
                d.close("$where if_hr_max $g", mx.getDouble(g), bl.ifHrMax[g.toInt()] ?: Double.NaN, rel)
            }
        }
    }

    private fun closeMap(d: Diff, what: String, py: JSONObject, kt: Map<String, Double>, rel: Double) {
        with(Fx) {
            d.eq("$what 키", py.keyList(), kt.keys)
            for (k in py.keyList()) kt[k]?.let { d.close("$what $k", dbl(py, k), it, rel) }
        }
    }

    /** 시간표 하루(AnomalyDay.run 결과) 전체. */
    fun scheduleDay(d: Diff, where: String, o: JSONObject, r: DayResult, rowsCut: Int) {
        d.eq("$where 줄 수", o.getInt("n_rows"), rowsCut)
        intervals(d, where, o.getJSONArray("intervals"), r.intervals)
        minutes(d, where, o.getJSONArray("minutes"), r.minutes)
        events(d, "$where 판정", o.getJSONArray("events"), r.events)
        monitor(d, where, o.getJSONArray("monitor"), r.monitor)
        poor(d, where, o.getJSONArray("poor"), r.poor)
        d.eq("$where 학습 셈", o.getInt("learned_after"), r.learnedAfter)
        d.eq("$where IF 주의", Fx.longs(o.getJSONArray("cautions")), r.cautions)
        val fb = if (o.isNull("fallback")) null else o.getJSONArray("fallback")
        d.eq("$where 대체 기준선 있음", fb != null, r.fallback != null)
        if (fb != null && r.fallback != null) {
            d.close("$where 대체 HR", if (fb.isNull(0)) null else fb.getDouble(0), r.fallback!!.first)
            d.close("$where 대체 RMSSD", if (fb.isNull(1)) null else fb.getDouble(1), r.fallback!!.second)
        }
        val info = o.getJSONObject("info")
        d.eq("$where 근무 시작", Fx.lng(info, "shift_start"), r.info.shiftStart)
        d.eq("$where 점심", Fx.lng(info, "lunch_start"), r.info.lunchStart)
        d.close("$where 기준선 HR", Fx.dbl(info, "baseline_hr"), r.info.baselineHr)
        d.close("$where 기준선 RMSSD", Fx.dbl(info, "baseline_rmssd"), r.info.baselineRmssd)
        d.eq("$where 넘기지 못한 주의", info.getString("if_caution_dropped"), r.info.ifCautionDropped)
        val counts = info.getJSONObject("counts")
        for (v in Verdict.ALL) d.eq("$where $v 수", counts.getInt(v), r.info.counts[v])
    }

    fun summary(r: DayResult): String = "1분 ${r.minutes.size} · 휴식 ${r.events.map { it.verdict.ifEmpty { "(비움)" } }} · " +
        "상시 감시 ${r.monitor.map { "${it.kind}/${it.rule} ${WallClock.hhmm(it.firedAt)}" }} · 측정 불량 ${r.poor.map { it.action }}"
}
