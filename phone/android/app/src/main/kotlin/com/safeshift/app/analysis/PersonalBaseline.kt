package com.safeshift.app.analysis

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.sqrt

/*
 * 개인 기준선 학습과 판정 (Python Analysis/anomaly/baseline.py, step-plan 13-B 4~6번).
 * 학습: ① 지표별 평소 값·칸별 δ ② 부하 보정 β (최소제곱) ③ 마할라노비스 Σ·F 분포 문턱값 ④ 활동 등급별 Isolation Forest.
 * 판정: 회복 규칙 · 마할라노비스 · 추세 중 하나면 후보, IF '주의'는 다음 휴식 기준을 10%로 낮춘다.
 * 학습에 쓰는 휴식·규칙의 근거는 Python 쪽 맨 위 설명.
 */

data class BaselineSettings(
    val minRests: Int = 12,
    val recentDays: Int = 20,
    val fallbackDays: Int = 5,
    val anchorDays: Int = 28,
    val minSlotRests: Int = 3,
    val minBetaRests: Int = 10,
    val minLoadSd: Double = 10.0,
    val deltaHrCap: Double = 10.0,
    val mahalLevel: Double = 0.99,
    val ifMinMinutes: Int = 30,
    val ifTrees: Int = 100,
    val ifContamination: Double = 0.05,
    val seed: Long = 0,
    val cautionWindowMin: Int = 5,
    val cautionMinFlags: Int = 3,
    val cautionRuleDrop: Double = 0.10,
    val trendMinRests: Int = 3,
    val trendDrops: Int = 2,
    val trendDrop: Double = 0.15,
    val trendOverloadAfterWork: Int = 2,   // 과부하 날: 그날 작업 뒤 휴식이 이만큼 이상이면 작업 뒤 휴식도 추세 순서에 넣음 (11-23), 0 이면 끔
)

data class PersonalBaseline(
    val learnedThrough: String,
    val nRests: Int,
    val days: List<String>,
    val usual: Map<String, Double>,
    val delta: Map<String, Map<String, Double>>,
    val slotN: Map<String, Int>,
    val loadMean: Double,
    val beta: Map<String, Double>,
    val deltaHr: Map<String, Double>,
    val cov: Array<DoubleArray>?,
    val mahalN: Int,
    val mahalThreshold: Double,
    val ifMinutes: Map<Int, Int> = emptyMap(),
    val ifHrMedian: Map<Int, Double> = emptyMap(),
    val ifHrMax: Map<Int, Double> = emptyMap(),
    val models: Map<Int, IsolationForestModel> = emptyMap(),
    val excluded: Map<String, Int> = emptyMap(),
    val betaOff: Map<String, Double> = emptyMap(),   // 방향이 반대라 끈 지표 → 끈 β 값 (학습 기록에 남김, PR #279)
)   // data class: 단계마다 copy(…) 로 바꾼 필드만 넘긴다 (손으로 모든 필드를 넘기지 않음, PR #126 리뷰)

object Baseline {
    val MAHAL_FEATURES = listOf("frac_1min", "ln_rmssd_ratio", "frac_3min")
    val FIT_METRICS = DIRECTIONS.keys.toList() + "ln_rmssd_ratio"
    val GRADES = listOf(0, 1, 2)
    const val RULE = "회복 규칙"
    const val MAHAL = "마할라노비스"
    const val TREND = "추세"
    const val CAUTION_LUNCH = "점심 전"
    const val CAUTION_LAST = "마지막 휴식 뒤"
    const val BETA_EPS = 1e-9   // 이보다 작은 β 는 방향을 따지지 않음 (계산 오차, wrongDirectionBeta)

    /**
     * β 가 설계와 반대 방향인지 (baseline.wrong_direction_beta): 클수록 좋은 지표(DIRECTIONS +1, ln_rmssd_ratio)는 β > 0,
     * 작을수록 좋은 지표는 β < 0 = '부하가 클수록 회복이 좋다'. 그런 β 는 쓰지 않는다 (PR #279 팀 동의, 2026-12-22).
     * |β| ≤ BETA_EPS 는 계산 오차로 본다 (값이 모두 같은 지표의 β 는 ±1e-17 쯤이고 부호가 계산 순서에 따라 달라짐).
     */
    fun wrongDirectionBeta(metric: String, b: Double?): Boolean = b != null && b * (DIRECTIONS[metric] ?: 1) > BETA_EPS

    /** 학습 기간의 근무일 = 최근 recentDays 근무일 + 첫 근무일부터 anchorDays 일. */
    fun windowDays(workDays: Collection<String>, st: BaselineSettings): Set<String> {
        val days = workDays.toSortedSet().toList()
        if (days.isEmpty()) return emptySet()
        val first = LocalDate.parse(days[0])
        return days.takeLast(st.recentDays).toSet() + days.filter { LocalDate.parse(it) < first.plusDays(st.anchorDays.toLong()) }
    }

    /** 대체 기준선: 앞 근무일들의 근무 시작 기준선 HR·RMSSD 를 따로, 잰 최근 fallbackDays 일의 중앙값. 하나도 없으면 null. */
    fun startBaselineFallback(days: List<WorkdayInfo>, st: BaselineSettings = BaselineSettings()): Pair<Double, Double>? {
        fun recent(f: (WorkdayInfo) -> Double): Double = Stats.median(days.map(f).filter { !it.isNaN() }.takeLast(st.fallbackDays))
        val hr = recent { it.baselineHr }
        val rm = recent { it.baselineRmssd }
        return if (hr.isNaN() && rm.isNaN()) null else hr to rm
    }

    /**
     * 학습에 쓸 휴식과 뺀 이유별 개수 (baseline.training_rests). history 는 date 가 채워진 휴식 요약.
     * 상시 감시 알림은 근무 단위로 뺀다(2026-11-27): [alertShifts] 는 알림이 난 근무(휴식의 [RecoveryEvent.shift]),
     * [alertDays] 는 하루 한 근무인 데이터에서 그 날짜. 폰 WorkerAnalyzer 는 [alertShifts] 만 쓴다.
     */
    fun trainingRests(history: List<RecoveryEvent>, workDays: List<String>, alertDays: Set<String> = emptySet(),
                      st: BaselineSettings = BaselineSettings(), alertShifts: Set<String> = emptySet()): Pair<List<RecoveryEvent>, Map<String, Int>> {
        if (history.isEmpty()) return emptyList<RecoveryEvent>() to emptyMap()
        val window = windowDays(workDays, st)
        val excluded = LinkedHashMap<String, Int>()
        val keep = ArrayList<RecoveryEvent>()
        for (e in history) {
            val why = exclusionReason(e, window, alertDays, alertShifts)
            if (why == null) keep.add(e) else excluded[why] = (excluded[why] ?: 0) + 1
        }
        // 이유 순서를 Python(이유마다 차례로 셈)과 같게
        val ordered = LinkedHashMap<String, Int>()
        for ((why, _) in TRAINING_EXCLUSIONS) excluded[why]?.let { ordered[why] = it }
        return keep to ordered
    }

    /** [trainingRests] 에서 휴식 [e] 를 뺀 첫 이유. 학습에 쓰면 null. [window] 는 [windowDays] 결과. */
    fun exclusionReason(e: RecoveryEvent, window: Set<String>, alertDays: Set<String> = emptySet(),
                        alertShifts: Set<String> = emptySet()): String? {
        val ctx = ExclusionContext(window, alertDays, alertShifts)
        return TRAINING_EXCLUSIONS.firstOrNull { it.second(e, ctx) }?.first
    }

    /** 휴식·1분 요약이 알림 난 근무에 속하는지. 근무 표시가 없으면 날짜만 본다. */
    private fun inAlert(date: String, shift: String, alertDays: Set<String>, alertShifts: Set<String>): Boolean =
        date in alertDays || (shift != "" && shift in alertShifts)

    private class ExclusionContext(val window: Set<String>, val alertDays: Set<String>, val alertShifts: Set<String>)

    private val TRAINING_EXCLUSIONS: List<Pair<String, (RecoveryEvent, ExclusionContext) -> Boolean>> = listOf(
        "판정 못 함 (휴식 미확인·보류·부하 미달·기준선 없음)" to { e, _ -> !e.judgeable },
        "시험 세트 (시범·가벼운 부하 L1·L2)" to { e, _ -> e.testSet != "" },
        "작업 뒤 휴식 (긴 작업 세트·과부하 날)" to { e, _ -> e.afterWork },
        "대체 기준선으로 계산한 휴식" to { e, _ -> e.baselineSource !in setOf("근무 시작", "") },
        "상시 감시 알림이 난 근무" to { e, c -> inAlert(e.date, e.shift, c.alertDays, c.alertShifts) },
        "후보·알림·취소된 휴식" to { e, _ -> e.alerted in setOf(Verdict.ALERT_SENT, Verdict.ALERT_CANCELLED) || e.verdict == Verdict.CANDIDATE },
        "학습 기간 밖 (최근 근무일·첫 4주 아님)" to { e, c -> e.date !in c.window },
    )

    private fun okSlots(slots: List<String>, mask: List<Boolean>, st: BaselineSettings): List<String> {
        val n = LinkedHashMap<String, Int>()
        for (i in slots.indices) if (mask[i]) n[slots[i]] = (n[slots[i]] ?: 0) + 1
        return n.filterValues { it >= st.minSlotRests }.keys.toList()
    }

    /** 지표 하나: 지표 = 칸 값[칸] + β × (출발 %HRR − 평균) 최소제곱. (칸 값, β 또는 null) */
    private fun fitMetric(values: List<Double>, slots: List<String>, centered: List<Double>?, st: BaselineSettings): Pair<Map<String, Double>, Double?> {
        var has = values.map { !it.isNaN() }
        var ok = okSlots(slots, has, st)
        var useBeta = false
        if (centered != null) {
            val hb = has.indices.map { has[it] && !centered[it].isNaN() }
            val okB = okSlots(slots, hb, st)
            val mb = hb.indices.filter { hb[it] && slots[it] in okB }
            if (okB.isNotEmpty() && mb.size >= st.minBetaRests && Stats.std(mb.map { centered[it] }.toDoubleArray(), 1) >= st.minLoadSd) {
                ok = okB; has = hb; useBeta = true
            }
        }
        val m = has.indices.filter { has[it] && slots[it] in ok }
        if (m.isEmpty()) return emptyMap<String, Double>() to null
        val p = ok.size + if (useBeta) 1 else 0
        val x = Array(m.size) { r -> DoubleArray(p) { c -> if (c < ok.size) (if (slots[m[r]] == ok[c]) 1.0 else 0.0) else centered!![m[r]] } }
        val coef = LinAlg.lstsq(x, DoubleArray(m.size) { values[m[it]] })
        return ok.indices.associate { ok[it] to coef[it] } to (if (useBeta) coef[p - 1] else null)
    }

    /** Σ 를 n 개 휴식으로 추정했을 때 새 휴식 d² 의 예측 구간 문턱값 (Hotelling T², F 분포). n ≤ p 면 NaN. */
    fun mahalThreshold(n: Int, p: Int = 3, level: Double = 0.99): Double {
        if (n <= p) return Double.NaN
        return p.toDouble() * (n + 1) * (n - 1) / (n.toDouble() * (n - p)) * FDist.ppf(level, p.toDouble(), (n - p).toDouble())
    }

    /** 한 작업자의 휴식 요약 이력 → 개인 기준선. 학습 휴식이 minRests 개 미만이면 null. minutes 가 있으면 IF 도 학습. */
    fun learn(history: List<RecoveryEvent>, workDays: List<String>, minutes: List<MinuteRow>? = null,
              alertDays: Set<String> = emptySet(), st: BaselineSettings = BaselineSettings(),
              alertShifts: Set<String> = emptySet()): PersonalBaseline? {
        val (tr, excluded) = trainingRests(history, workDays, alertDays, st, alertShifts)
        if (tr.size < st.minRests) return null
        val slots = tr.map { it.slot }
        val counts = LinkedHashMap<String, Int>()
        for (s in slots) counts[s] = (counts[s] ?: 0) + 1

        val load = tr.map { it.departureHrrPct }
        val loads = load.filter { !it.isNaN() }
        var loadMean = if (loads.isNotEmpty()) loads.sum() / loads.size else Double.NaN
        val centered = if (loads.isNotEmpty()) load.map { it - loadMean } else null

        val usual = LinkedHashMap<String, Double>()
        val delta = LinkedHashMap<String, LinkedHashMap<String, Double>>()
        val beta = LinkedHashMap<String, Double>()
        val betaOff = LinkedHashMap<String, Double>()
        for (k in FIT_METRICS) {
            val v = tr.map { it.metric(k) }
            val present = v.filter { !it.isNaN() }
            if (present.isEmpty()) continue
            usual[k] = present.sum() / present.size
            var (perSlot, b) = fitMetric(v, slots, centered, st)
            if (wrongDirectionBeta(k, b)) {   // β 없이 다시 맞춤 (출발 %HRR 이 없는 휴식도 칸 값에 다시 들어감)
                betaOff[k] = b!!
                perSlot = fitMetric(v, slots, null, st).first
                b = null
            }
            for ((s, value) in perSlot) delta.getOrPut(s) { LinkedHashMap() }[k] = value - usual[k]!!
            if (b != null) beta[k] = b
        }
        if (beta.isEmpty()) loadMean = Double.NaN

        val rise = tr.map { it.restEndHr - it.baselineHr }
        val riseOk = okSlots(slots, rise.map { !it.isNaN() }, st)
        val deltaHr = LinkedHashMap<String, Double>()
        for (s in riseOk) {
            val med = Stats.median(rise.indices.filter { slots[it] == s && !rise[it].isNaN() }.map { rise[it] })
            if (!med.isNaN()) deltaHr[s] = minOf(med, st.deltaHrCap)
        }

        var bl = PersonalBaseline(
            learnedThrough = workDays.ifEmpty { history.map { it.date } }.max(),
            nRests = tr.size, days = tr.map { it.date }.toSortedSet().toList(), usual = usual,
            delta = delta.filterValues { it.isNotEmpty() }, slotN = counts, loadMean = loadMean, beta = beta,
            deltaHr = deltaHr, cov = null, mahalN = 0, mahalThreshold = Double.NaN, excluded = excluded,
            betaOff = betaOff)

        // ③ 마할라노비스: 칸 값·β 를 뺀 잔차의 공분산
        val res = tr.mapNotNull { e ->
            val ex = expected(bl, e.slot, e.departureHrrPct)
            val x = DoubleArray(3) { j -> e.metric(MAHAL_FEATURES[j]) - (ex?.get(MAHAL_FEATURES[j]) ?: Double.NaN) }
            if (x.any { it.isNaN() }) null else x
        }
        if (res.size > MAHAL_FEATURES.size) {
            val n = res.size
            val mean = DoubleArray(3) { j -> res.sumOf { it[j] } / n }
            val c = Array(3) { i -> DoubleArray(3) { j -> res.sumOf { (it[i] - mean[i]) * (it[j] - mean[j]) } / (n - 1) } }
            if (LinAlg.rankSymmetric(c) == 3) {
                bl = bl.copy(cov = c, mahalN = n, mahalThreshold = mahalThreshold(n, 3, st.mahalLevel))
            }
        }

        // ④ Isolation Forest (활동 등급별)
        if (!minutes.isNullOrEmpty()) {
            val kept = if (alertShifts.isEmpty()) minutes else minutes.filter { !inAlert("", it.shift, emptySet(), alertShifts) }
            bl = fitIforests(kept, windowDays(workDays, st) - alertDays, bl, st)
        }
        return bl
    }

    /** IF 특징: (심박 − 기대 안정 심박, acc_log). 기대 안정 심박 = 그날 근무 시작 기준선 + δ_hr[칸] (없으면 0). */
    fun ifFeatures(m: MinuteRow, bl: PersonalBaseline): DoubleArray =
        doubleArrayOf(m.hrMean - (m.dayBaselineHr + (bl.deltaHr[m.slot] ?: 0.0)), m.accLog)

    private fun fitIforests(minutes: List<MinuteRow>, trainDays: Set<String>, bl: PersonalBaseline, st: BaselineSettings): PersonalBaseline {
        val m = minutes.filter {
            (it.segment == Segment.WORK || it.segment == Segment.REST_LATE) && it.usable && it.date in trainDays &&
                !it.dayBaselineFallback && !it.testSetMinute
        }
        val models = LinkedHashMap<Int, IsolationForestModel>()
        val counts = LinkedHashMap<Int, Int>()
        val med = LinkedHashMap<Int, Double>()
        val max = LinkedHashMap<Int, Double>()
        for (g in GRADES) {
            val sel = m.filter { it.grade == g }.map { it to ifFeatures(it, bl) }.filter { (_, x) -> !x[0].isNaN() && !x[1].isNaN() }
            counts[g] = sel.size
            if (sel.size >= st.ifMinMinutes) {
                models[g] = IsolationForestModel.fit(sel.map { it.second }, st.ifTrees, 256, st.seed, st.ifContamination)!!
                val hw = sel.filter { it.first.segment == Segment.WORK }.map { it.second[0] }
                if (hw.isNotEmpty()) { med[g] = Stats.median(hw); max[g] = hw.max() }
            }
        }
        return bl.copy(ifMinutes = counts, ifHrMedian = med, ifHrMax = max, models = models)
    }

    /** 작업(WORK) 1분마다 '움직임에 비해 심박이 높음' 표시. */
    fun ifFlags(minutes: List<MinuteRow>, bl: PersonalBaseline): BooleanArray {
        val flags = BooleanArray(minutes.size)
        if (bl.models.isEmpty() || minutes.isEmpty()) return flags
        for ((i, m) in minutes.withIndex()) {
            if (m.segment != Segment.WORK || !m.usable) continue
            val model = bl.models[m.grade] ?: continue
            val x = ifFeatures(m, bl)
            if (x[0].isNaN() || x[1].isNaN()) continue
            val odd = model.isOutlier(x) || x[0] > (bl.ifHrMax[m.grade] ?: Double.POSITIVE_INFINITY)
            val high = x[0] > (bl.ifHrMedian[m.grade] ?: Double.POSITIVE_INFINITY)
            flags[i] = odd && high
        }
        return flags
    }

    /** 하루 1분 요약 → IF '주의' 시각. 최근 cautionWindowMin 분(지금 분 포함) 중 표시된 분이 cautionMinFlags 개 이상, 이어지면 첫 분만. */
    fun ifCautions(minutes: List<MinuteRow>, bl: PersonalBaseline, st: BaselineSettings = BaselineSettings()): List<Long> {
        val flags = ifFlags(minutes, bl)
        if (flags.none { it }) return emptyList()
        val order = minutes.indices.sortedBy { minutes[it].minute }
        val t = LongArray(order.size) { minutes[order[it]].minute }
        val f = BooleanArray(order.size) { flags[order[it]] }
        val win = st.cautionWindowMin * 60_000L
        val out = ArrayList<Long>()
        var prevHit = false
        var lo = 0
        var sum = 0
        for (i in t.indices) {
            if (f[i]) sum++
            while (t[lo] <= t[i] - win) { if (f[lo]) sum--; lo++ }
            val hit = sum >= st.cautionMinFlags
            if (hit && !prevHit) out.add(t[i])
            prevHit = hit
        }
        return out
    }

    /** 주의마다 적을 휴식: 주의 뒤 첫 휴식. lunchAt 전에 난 주의는 그 전 휴식에만. ({휴식 번호(0부터): [주의]}, [(못 적은 주의, 이유)]) */
    fun placeCautions(events: List<RecoveryEvent>, cautions: List<Long>, lunchAt: Long?): Pair<Map<Int, List<Long>>, List<Pair<Long, String>>> {
        val placed = LinkedHashMap<Int, MutableList<Long>>()
        val dropped = ArrayList<Pair<Long, String>>()
        for (c in cautions) {
            var nxt = events.indices.filter { events[it].restTime >= c }
            var why = CAUTION_LAST
            if (lunchAt != null && c < lunchAt) {
                if (nxt.isNotEmpty() && nxt.none { events[it].restTime < lunchAt }) why = CAUTION_LUNCH
                nxt = nxt.filter { events[it].restTime < lunchAt }
            }
            if (nxt.isNotEmpty()) placed.getOrPut(nxt.minBy { events[it].restTime }) { ArrayList() }.add(c)
            else dropped.add(c to why)
        }
        return placed to dropped
    }

    fun formatDropped(dropped: List<Pair<Long, String>>): String = dropped.joinToString(",") { "${WallClock.hhmm(it.first)}(${it.second})" }

    /** 주의가 난 뒤 첫 휴식의 ifCaution 에 주의 시각 'HH:MM' 을 적는다. */
    fun markNextRest(events: List<RecoveryEvent>, cautions: List<Long>, lunchAt: Long?): List<RecoveryEvent> {
        val ev = events.map { it.copy().also { e -> e.ifCaution = "" } }
        if (ev.isEmpty() || cautions.isEmpty()) return ev
        val (placed, _) = placeCautions(ev, cautions, lunchAt)
        for ((i, cs) in placed) ev[i].ifCaution = cs.joinToString(",") { WallClock.hhmm(it) }
        return ev
    }

    /** 그 칸·출발 %HRR 에서 기대하는 지표 값. 그 칸 δ 가 없으면 null. */
    fun expected(bl: PersonalBaseline, slot: String, load: Double): Map<String, Double>? {
        val d = bl.delta[slot] ?: return null
        val out = LinkedHashMap<String, Double>()
        for ((k, u) in bl.usual) {
            val dk = d[k] ?: continue
            var v = u + dk
            val b = bl.beta[k]
            if (b != null && b != 0.0 && !load.isNaN() && !bl.loadMean.isNaN()) v += b * (load - bl.loadMean)
            out[k] = v
        }
        return out
    }

    private fun mahalResidual(bl: PersonalBaseline, e: RecoveryEvent): DoubleArray? {
        if (bl.cov == null) return null
        val ex = expected(bl, e.slot, e.departureHrrPct) ?: return null
        val x = DoubleArray(3) { e.metric(MAHAL_FEATURES[it]) - (ex[MAHAL_FEATURES[it]] ?: Double.NaN) }
        return if (x.any { it.isNaN() }) null else x
    }

    fun mahalanobisD2(bl: PersonalBaseline, e: RecoveryEvent): Double {
        val x = mahalResidual(bl, e) ?: return Double.NaN
        val inv = LinAlg.invert(bl.cov!!)
        var s = 0.0
        for (i in 0 until 3) for (j in 0 until 3) s += x[i] * inv[i][j] * x[j]
        return s
    }

    fun mahalanobisWorse(bl: PersonalBaseline, e: RecoveryEvent): Boolean {
        val x = mahalResidual(bl, e) ?: return false
        return (0 until 3).sumOf { x[it] / sqrt(bl.cov!![it][it]) } < 0
    }

    private fun trendHit(points: List<Pair<Double, Double>>, k: String, bst: BaselineSettings): String {
        fun ok(v: Double, e: Double) = !v.isNaN() && !e.isNaN() && e != 0.0
        if (points.size < bst.trendMinRests || !ok(points.last().first, points.last().second)) return ""
        val ratios = points.filter { ok(it.first, it.second) }.map { it.first / it.second }
        if (ratios.size < bst.trendDrops + 1) return ""
        val d = DIRECTIONS[k] ?: 1
        val tail = ratios.takeLast(bst.trendDrops + 1)
        val falling = (1 until tail.size).all { (tail[it] - tail[it - 1]) * d < 0 }
        val change = (ratios.last() - ratios[0]) / abs(ratios[0]) * d
        if (falling && PyFmt.round(change, 9) <= -bst.trendDrop) return "$k ${bst.trendDrops}번 연속 하락, 첫 휴식 대비 ${PyFmt.pct(change, sign = true)}"
        return ""
    }

    private fun split(notes: String) = notes.split("; ").filter { it != "" }

    /**
     * 학습 기간이 끝난 판정 가능한 휴식을 개인 기준선으로 판정 (회복 규칙 · 마할라노비스 · 추세).
     * events 는 한 작업자의 하루 휴식 요약(시간 순, ifCaution 은 markNextRest 로 채움).
     */
    fun judgePersonal(events: List<RecoveryEvent>, bl: PersonalBaseline?, st: RecoverySettings = RecoverySettings(),
                      bst: BaselineSettings = BaselineSettings()): List<RecoveryEvent> {
        val ev = events.map { it.copy() }
        val todo = ev.map { it.judgeable && it.verdict == "" }
        // 과부하 날(작업 뒤 휴식 trendOverloadAfterWork 번 이상)은 작업 뒤 휴식도 추세 순서에 넣음 (11-23 팀 회의, 학습·IF 주의는 그대로)
        // 시험 세트 휴식은 추세에 넣지 않으므로 과부하 날을 셀 때도 뺀다 (PR #134 리뷰 2번). 앱에서는 afterWork 가 늘 거짓이라
        // preview 도중 과부하 여부가 바뀌는 일(리뷰 nit)은 수집 데이터 분석에서만 생긴다
        val nAfter = ev.count { it.afterWork && it.testSet == "" }
        val overload = bst.trendOverloadAfterWork > 0 && nAfter >= bst.trendOverloadAfterWork
        val judged = ArrayList<Pair<RecoveryEvent, Map<String, Double>>>()
        var carry = listOf<String>()
        var carryAm = false
        for ((i, e) in ev.withIndex()) {
            val slotI = e.slot
            if (carry.isNotEmpty() && carryAm && slotI != Slot.AM) {
                e.notes = (split(e.notes) + "점심 전 IF 주의 ${carry.joinToString(",")} → 점심 뒤로 넘기지 않음").joinToString("; ")
                carry = emptyList()
            }
            // 부하가 표준과 다른 휴식(시험 세트·작업 뒤 휴식, 수집 데이터만): 판정은 하되 추세 순서·IF 주의에 넣지 않음 (PR #106·#123)
            val oddI = if (e.testSet != "") "시험 세트라" else if (e.afterWork) "작업 뒤 휴식이라" else ""
            val own = e.ifCaution.split(",").filter { it != "" }
            var tags = carry + own.filter { it !in carry }
            val ref = if (todo[i] && bl != null) expected(bl, e.slot, e.departureHrrPct) else null
            if (ref == null) {
                if (tags.isNotEmpty()) {
                    carry = tags; carryAm = slotI == Slot.AM
                    e.ifCaution = tags.joinToString(",")
                    e.notes = (split(e.notes) + "IF 주의 ${tags.joinToString(",")} → 이 휴식은 판정 못 해 다음 휴식으로 넘김").joinToString("; ")
                }
                if (!todo[i]) continue
            } else if (oddI != "" && tags.isNotEmpty()) {
                carry = tags; carryAm = slotI == Slot.AM
                e.ifCaution = tags.joinToString(",")
                e.notes = (split(e.notes) + "IF 주의 ${tags.joinToString(",")} → $oddI 다음 휴식으로 넘김").joinToString("; ")
                tags = emptyList()
            } else {
                carry = emptyList()
                e.ifCaution = tags.joinToString(",")
            }
            val notes = split(e.notes).filter { it != Verdict.NO_REFERENCE_NOTE }
            val hits = ArrayList<String>()
            val why = ArrayList<String>()
            var verdict: String
            if (bl == null) {
                verdict = ""
                why.add("개인 기준선 아직 없음 (근무 종료 뒤 학습, 다음 근무일부터 판정)")
            } else if (ref == null) {
                verdict = ""
                why.add("이 시간대(${e.slot.ifEmpty { "칸 없음" }}) 개인 기준값 없음 (학습 휴식 ${bl.slotN[e.slot] ?: 0}개)")
            } else {
                var rst = st
                if (tags.isNotEmpty()) {
                    rst = st.copy(ruleDrop = minOf(st.ruleDrop, bst.cautionRuleDrop))
                    why.add("IF 주의 ${tags.joinToString(",")} → 회복 규칙 기준 ${PyFmt.pct(rst.ruleDrop)}")
                }
                val (v, w) = Recovery.judge(e, ref, rst)
                verdict = v
                if (verdict == "" && tags.isNotEmpty()) {
                    carry = tags; carryAm = slotI == Slot.AM
                    why.add("IF 주의 ${tags.joinToString(",")} → 판정 지표를 못 구해 다음 휴식으로 넘김")
                }
                // "개인 " + note와 triggers 이름(RULE·MAHAL·TREND)은 폰 '내 기록' 문구가 읽는다(`WorkHistory.slowReason`, `WorkHistoryTest`).
                if (verdict == Verdict.CANDIDATE) { hits.add(RULE); why.add("개인 $w") } else if (w != "") why.add(w)
                val d2 = mahalanobisD2(bl, e)
                e.mahalD2 = d2
                if (verdict != "" && !d2.isNaN() && d2 > bl.mahalThreshold && mahalanobisWorse(bl, e)) {
                    hits.add(MAHAL)
                    why.add("마할라노비스 d² ${PyFmt.f(d2, 1)} > ${PyFmt.f(bl.mahalThreshold, 2)}")
                }
                val trendOdd = oddI != "" && !(e.afterWork && e.testSet == "" && overload)
                if (verdict != "" && trendOdd) {
                    why.add("$oddI 추세 규칙에 안 넣음")
                } else if (verdict != "") {
                    if (oddI != "") why.add("과부하 날(작업 뒤 휴식 ${nAfter}번)이라 작업 뒤 휴식도 추세 규칙에 넣음")
                    judged.add(e to ref)
                    for (k in st.ruleMetrics) {
                        val t = trendHit(judged.map { (r, x) -> r.metric(k) to (x[k] ?: Double.NaN) }, k, bst)
                        if (t != "") { hits.add(TREND); why.add("추세: $t"); break }
                    }
                }
                if (hits.isNotEmpty()) verdict = Verdict.CANDIDATE
            }
            e.verdict = verdict
            e.alerted = if (verdict == Verdict.CANDIDATE) Verdict.ALERT_SENT else if (verdict != "") Verdict.ALERT_NONE else ""
            e.triggers = hits.joinToString(";")
            e.notes = (notes + why).joinToString("; ")
        }
        return ev
    }
}
