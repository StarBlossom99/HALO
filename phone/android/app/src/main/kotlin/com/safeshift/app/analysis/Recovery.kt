package com.safeshift.app.analysis

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/*
 * 휴식 요약(recovery_events), 회복 규칙 판정, 학습 기간 (Python Analysis/anomaly/recovery.py).
 * 휴식 하나를 채점하는 순서·열 정의는 Python 쪽 맨 위 설명과 같다.
 */

object Verdict {
    const val NORMAL = "정상"
    const val CANDIDATE = "후보"
    const val HOLD = "보류"
    const val LOW_LOAD = "부하 미달"
    const val NO_REST = "휴식 미확인"
    const val LEARNING = "학습 중"
    val ALL = listOf(NORMAL, CANDIDATE, HOLD, LOW_LOAD, NO_REST, LEARNING)

    const val HOLD_CONTACT = "접촉"
    const val HOLD_IRREGULAR = "박동 불규칙"
    const val HOLD_OFF_WRIST = "미착용"

    const val ALERT_NONE = "없음"
    const val ALERT_CANCELLED = "취소"
    const val ALERT_SENT = "알림"

    const val NO_REFERENCE_NOTE = "기준값 없음 (정상/후보 판정 안 함)"
}

/** 판정 지표의 좋은 방향 (+1 = 클수록 좋음). */
val DIRECTIONS: Map<String, Int> = linkedMapOf(
    "rmssd_ratio" to 1, "frac_1min" to 1, "frac_3min" to 1, "hrr60" to 1, "drop_1_3" to 1, "half_recovery_s" to -1,
)

/** 채점할 휴식 하나. refindLo: 라벨 휴식만, 창에 걷기가 없을 때 다시 찾는 시작(바로 앞 부하 블록 시작). 시간표 휴식은 null (PR #135 리뷰) */
data class Rest(val t: Long, val lo: Long, val hi: Long, val end: Long, val slot: String = "", val searchHi: Long? = null,
                val refindLo: Long? = null)

data class RecoverySettings(
    val scoreS: Double = 310.0,
    val minScoreS: Double? = null,
    val baselineTailS: Double = 90.0,
    val restEndS: Double = 30.0,
    val minHrrPct: Double = 30.0,
    val ibiMinValid: Double = 0.7,
    /** 품질 보류의 유효 IBI 는 회복 시작 + 이 초부터 센다 (2026-12-08, Python quality_skip_s). 0 이면 채점 구간 전체. */
    val qualitySkipS: Double = 60.0,
    /** 건너뛰고 남는 구간이 이보다 짧으면(부분 채점) 채점 구간 전체로 센다 (Python quality_min_s). */
    val qualityMinS: Double = 60.0,
    val offWristRatio: Double = 0.5,
    val ruleMetrics: List<String> = listOf("rmssd_ratio", "frac_1min"),
    val ruleDrop: Double = 0.20,
    val spo2OkStatus: Double = 2.0,
    val learningRests: Int = 12,
)

/**
 * 휴식 요약 한 줄 (recovery.COLUMNS + 개인 기준선 판정 열). 값이 없으면 NaN / null / 빈 문자열.
 * data class 라 copy() 가 모든 필드를 옮긴다 (손으로 넘기면 새 필드를 빠뜨려도 컴파일러가 못 잡음, PR #126 리뷰).
 */
data class RecoveryEvent(
    var restNo: Int = 0,
    var slot: String = "",
    var restTime: Long = 0,
    var recoveryStart: Long? = null,
    var startOffsetS: Double = Double.NaN,
    var scoredS: Double = Double.NaN,
    var partial: Boolean = false,
    var baselineSource: String = "",
    var baselineHr: Double = Double.NaN,
    var baselineRmssd: Double = Double.NaN,
    var departureHr: Double = Double.NaN,
    var departureSource: String = "",
    var departureHrrPct: Double = Double.NaN,
    var hr1min: Double = Double.NaN,
    var hr3min: Double = Double.NaN,
    var hrr60: Double = Double.NaN,
    var frac1min: Double = Double.NaN,
    var frac3min: Double = Double.NaN,
    var drop13: Double = Double.NaN,
    var recoveryIbiValidRatio: Double = Double.NaN,
    var recoveryIbiRangeRatio: Double = Double.NaN,
    var recoveryRmssd: Double = Double.NaN,
    var rmssdRatio: Double = Double.NaN,
    var halfRecoveryS: Double = Double.NaN,
    var halfRecoveryOverS: Double = Double.NaN,
    var restEndHr: Double = Double.NaN,
    var spo2: Double = Double.NaN,
    var scoreAccSdMedian: Double = Double.NaN,
    var restAccSdMedian: Double = Double.NaN,
    var restActiveRatio: Double = Double.NaN,
    var holdReason: String = "",
    var verdict: String = "",
    var alerted: String = "",
    var testSet: String = "",
    var afterWork: Boolean = false,   // 작업 뒤 휴식 (수집 데이터만, 11-20~ 긴 작업 세트). 학습에서 빼고 추세·IF 주의에 넣지 않음
    var judgeable: Boolean = false,
    var learningCount: Int? = null,
    var notes: String = "",
    // 개인 기준선 판정 (baseline.judge_personal)·이력
    var date: String = "",
    var mahalD2: Double = Double.NaN,
    var triggers: String = "",
    var ifCaution: String = "",
    // 근무 표시: WorkerAnalyzer 가 붙인다(저장하지 않음). 상시 감시 알림이 난 근무의 휴식만 학습에서 뺄 때 쓴다 (2026-11-27)
    var shift: String = "",
) {
    /** 이름으로 지표 값 (Python 열 이름). ln_rmssd_ratio 는 rmssd_ratio 에서 계산. */
    fun metric(name: String): Double = when (name) {
        "rmssd_ratio" -> rmssdRatio
        "frac_1min" -> frac1min
        "frac_3min" -> frac3min
        "hrr60" -> hrr60
        "drop_1_3" -> drop13
        "half_recovery_s" -> halfRecoveryS
        "ln_rmssd_ratio" -> if (rmssdRatio > 0) ln(rmssdRatio) else Double.NaN
        "departure_hrr_pct" -> departureHrrPct
        "rest_end_hr" -> restEndHr
        "baseline_hr" -> baselineHr
        else -> error("모르는 지표 $name")
    }
}

/** 하루 HR(hr_series)과 필터한 박동. 휴식 요약·근무일 정보·상시 감시가 한 번만 만들어 같이 쓴다. */
class DaySignals(val hr: List<HrSample>, val beats: List<Beat>) {
    companion object {
        fun of(rows: List<RawRow>, ibi: IbiSettings): DaySignals = DaySignals(hrSeries(rows), applyFilters(extractBeats(rows), ibi))
    }
}

/** 근무일 정보 1행 (recovery.workday_info). baselineHr·baselineRmssd 는 그날 잰 값만 (대체 값은 넣지 않음). */
class WorkdayInfo(
    val shiftStart: Long?,
    val baselineHr: Double,
    val baselineRmssd: Double,
    val lunchStart: Long?,
    val rests: Int,
    val counts: MutableMap<String, Int> = linkedMapOf(),
    var ifCautionDropped: String = "",
)

object Recovery {
    private class Base(val start: Long?, var hr: Double, var rmssd: Double, val notes: MutableList<String>)

    /** day_schedule 구간에서 휴식 목록. 휴식 끝 = 휴식 창 뒤로 이어지는 SpO2·휴식 후반 구간의 끝. */
    fun restsFromSchedule(intervals: List<Interval>): List<Rest> {
        val out = ArrayList<Rest>()
        for ((i, iv) in intervals.withIndex()) {
            if (iv.segment != Segment.REST_WINDOW) continue
            var end = iv.end
            var j = i + 1
            while (j < intervals.size && intervals[j].segment in setOf(Segment.SPO2, Segment.REST_LATE) && intervals[j].start == end) {
                end = intervals[j].end
                j++
            }
            out.add(Rest(iv.restAt ?: (iv.start + 120_000), iv.start, iv.end, end, iv.slot))
        }
        return out
    }

    /** 그날 첫 BASELINE 구간(근무 시작 기준선)의 마지막 tailS 초 HR 중앙값·RMSSD. t 전에 끝나야 한다. */
    private fun baselineBefore(t: Long, intervals: List<Interval>, hr: List<HrSample>, beats: List<Beat>,
                               tailS: Double, minPairs: Int, minRatio: Double): Base {
        val bases = intervals.filter { it.segment == Segment.BASELINE }
        val iv = bases.minByOrNull { it.start }
        if (iv == null || iv.end > t) return Base(null, Double.NaN, Double.NaN, mutableListOf("앞에 기준선 구간 없음"))
        val a = maxOf(iv.start, iv.end - secMs(tailS))
        val hw = hr.between(a, iv.end)
        val bw = beats.between(a, iv.end)
        val r = rmssd(bw, minPairs).first
        val (h, src, ratio) = baselineHrOrIbi(hw, bw.filter { it.valid }, minRatio)
        val b = Base(iv.start, h, r, mutableListOf())
        if (src == "ibi") b.notes.add("기준선 유효 워치 HR ${PyFmt.pct(ratio)} → 기준선 HR 은 IBI 심박")
        else if (src == "") b.notes.add("기준선 유효 HR 없음")
        return b
    }

    /**
     * 품질 보류에 쓰는 유효 IBI 비율과 건너뛰었는지 (Python recovery.quality_gate, 2026-12-08). scoreBeats 는 채점 구간 박동.
     * 회복 시작 + qualitySkipS 부터 센다. 남는 구간이 qualityMinS 보다 짧으면(부분 채점) 채점 구간 전체로 센다.
     */
    fun qualityGate(scoreBeats: List<Beat>, stop: Long, scoreEnd: Long, st: RecoverySettings): Pair<IbiRatios, Boolean> {
        val from = stop + secMs(maxOf(0.0, st.qualitySkipS))
        return if (from > stop && scoreEnd - from >= secMs(st.qualityMinS)) ratios(scoreBeats.between(from, scoreEnd)) to true
        else ratios(scoreBeats) to false
    }

    /**
     * 회복 규칙: 판정 지표 중 하나라도 기준값 대비 ruleDrop 이상 나쁘면 후보. (verdict, note)
     * note("기준 대비 <지표> …")는 폰 '내 기록' 문구가 읽는다(`WorkHistory.slowReason`). 바꾸면 `WorkHistoryTest`도 같이 본다.
     */
    fun judge(row: RecoveryEvent, reference: Map<String, Double>?, st: RecoverySettings): Pair<String, String> {
        if (reference.isNullOrEmpty()) return "" to Verdict.NO_REFERENCE_NOTE
        val worse = ArrayList<String>()
        var used = 0
        for (k in st.ruleMetrics) {
            val v = row.metric(k)
            val ref = reference[k] ?: continue
            if (v.isNaN() || ref.isNaN() || ref == 0.0) continue
            used++
            val change = (v - ref) / abs(ref) * (DIRECTIONS[k] ?: 1)
            if (PyFmt.round(change, 9) <= -st.ruleDrop) worse.add("$k ${PyFmt.pct(change, sign = true)}")
        }
        if (used == 0) return "" to "판정 지표를 못 구함"
        return if (worse.isNotEmpty()) Verdict.CANDIDATE to "기준 대비 " + worse.joinToString(", ") else Verdict.NORMAL to ""
    }

    /**
     * 원시 줄 + 휴식 목록 → 휴식 1행 (recovery.recovery_events).
     * reference: 칸 → 지표 → 기준값 (직업군 기준선, 지금 앱은 쓰지 않음). 없으면 정상/후보를 비운다.
     * fallback: 대체 기준선 (HR, RMSSD). 근무 시작 기준선을 재지 못했을 때만 쓴다.
     */
    fun events(
        rowsIn: Rows,
        rests: List<Rest>,
        intervals: List<Interval>,
        ibi: IbiSettings = IbiSettings(),
        w: WindowsSettings = WindowsSettings(),
        birthYear: Int? = null,
        reference: Map<String, Map<String, Double>>? = null,
        st: RecoverySettings = RecoverySettings(),
        signals: DaySignals? = null,
        accel: AccelSettings = AccelSettings(),
        baselineNote: String = "",
        fallback: Pair<Double, Double>? = null,
        acc10: Bins? = null,   // 이미 구한 10초 가속도 SD (AnomalyDay 가 하루 한 번 구해 상시 감시와 같이 씀)
    ): List<RecoveryEvent> {
        val rows = rowsIn.list
        val sig = signals ?: DaySignals.of(rows, ibi)
        val hr = sig.hr
        val beats = sig.beats
        val hrOk = hr.filter { it.usable }
        val spo2Rows = rows.filter { it.spo2 > 0 && it.spo2Status == st.spo2OkStatus }
        val half = w.hr1minHalfwidthS
        val minScore = st.minScoreS ?: (w.hr1minS + half)
        val activeSd = accel.gradeEdges.second
        val acc = acc10 ?: accStdBins(rows, accel.binS, accel.minSamples)

        val out = ArrayList<RecoveryEvent>()
        for ((idx, r) in rests.withIndex()) {
            val notes = ArrayList<String>()
            val row = RecoveryEvent(restNo = idx + 1, slot = r.slot, restTime = r.t)
            val tail = hrOk.filter { it.t >= r.end - secMs(st.restEndS) && it.t < r.end }.map { it.hr }
            row.restEndHr = Stats.median(tail)
            row.spo2 = spo2Rows.lastOrNull { it.t >= r.lo && it.t < r.end }?.spo2 ?: Double.NaN
            val ra = acc.valuesIn(r.lo, r.end)
            if (ra.isNotEmpty()) {
                row.restAccSdMedian = Stats.median(ra)
                row.restActiveRatio = ra.count { it >= activeSd }.toDouble() / ra.size
            }

            fun finish(verdict: String, why: String = "", hold: String = "") {
                row.verdict = verdict
                row.holdReason = hold
                row.alerted = if (verdict == Verdict.CANDIDATE) Verdict.ALERT_SENT else if (verdict != "") Verdict.ALERT_NONE else ""
                if (why != "") notes.add(why)
                row.notes = notes.joinToString("; ")
                out.add(row)
            }

            // 1. 미착용
            val winHr = hr.between(r.lo, r.hi)
            if (winHr.isNotEmpty() && winHr.count { it.status == OFF_BODY_STATUS }.toDouble() / winHr.size >= st.offWristRatio) {
                finish(Verdict.HOLD, "휴식 창 대부분 미착용", Verdict.HOLD_OFF_WRIST)
                continue
            }

            // 2. 회복 시작
            // 라벨 휴식은 창에 걷기가 없으면 부하 블록 마지막 걷기로 다시 찾는다 (Python metrics.recovery_start, PR #135 리뷰)
            val (stop, how) = recoveryStart(rowsIn, r.lo, r.searchHi ?: r.hi, w.walkStd, w.walkMinBins, w.walkStillS, r.refindLo)
            if (stop == null) {
                finish(Verdict.NO_REST, if (how == RecoveryStartHow.NO_ACC) "휴식 창 안에 가속도 없음 (회복 시작을 찾지 않음)"
                                        else "휴식 창 안에서 걷기가 끝난 시각을 못 찾음")
                continue
            }
            if (how == RecoveryStartHow.REFIND) notes.add(refindNote((r.t - stop) / 1000.0))
            row.recoveryStart = stop
            row.startOffsetS = (stop - r.t) / 1000.0
            val scoreEnd = min(stop + secMs(st.scoreS), r.hi)
            val scored = (scoreEnd - stop) / 1000.0
            row.scoredS = scored
            row.partial = scored < st.scoreS
            val sa = acc.valuesIn(stop, scoreEnd)
            if (sa.isNotEmpty()) row.scoreAccSdMedian = Stats.median(sa)
            if (scored < minScore) {
                finish(Verdict.NO_REST, "회복 시작 뒤 ${PyFmt.f(scored, 0)}초만 남음 (1분 심박에 ${PyFmt.f(minScore, 0)}초 필요)")
                continue
            }
            if (row.partial) notes.add("부분 채점 ${PyFmt.f(scored, 0)}초")

            // 3. 지표
            val base = baselineBefore(stop, intervals, hr, beats, st.baselineTailS, ibi.minPairs, w.baselineHrMinRatio)
            notes.addAll(base.notes.filter { it.startsWith("기준선 유효 워치 HR") })
            var src = if (!base.hr.isNaN()) "근무 시작" else ""
            if (fallback != null) {
                val (fHr, fRmssd) = fallback
                if (base.hr.isNaN() && !fHr.isNaN()) {
                    val why = base.notes.joinToString(", ").ifEmpty { "기준선 값 없음" }
                    base.hr = fHr; base.rmssd = fRmssd; src = "대체"
                    notes.add("대체 기준선 (근무 시작 기준선 없음: $why; 앞 근무일 중앙값, 학습에 안 셈)")
                } else if (src != "" && base.rmssd.isNaN() && !fRmssd.isNaN()) {
                    base.rmssd = fRmssd; src = "RMSSD 대체"
                    notes.add("기준선 RMSSD 만 대체 (근무 시작 RMSSD 없음; 앞 근무일 중앙값, 학습에 안 셈)")
                }
            }
            row.baselineSource = src
            row.baselineHr = base.hr
            row.baselineRmssd = base.rmssd
            if (baselineNote != "" && base.start != null) notes.add(baselineNote)
            val (la, lb, ibiLb) = departureWindow(stop, w, scoreEnd)
            val dp = departurePeak(hr, beats, la, lb, stop, w, ibiLb)
            val dep = dp.peak
            row.departureHr = dep
            row.departureSource = dp.source
            if (dp.why == "late") notes.add("출발 심박은 IBI 심박 (워치 HR 늦게 잡힘)")
            else if (dp.why == "low") notes.add("출발 심박은 IBI 심박 (워치 최고가 IBI 심박보다 ${trimPyNumber(w.peakWatchLowBpm)}bpm 넘게 낮음)")
            row.departureHrrPct = loadHrrPct(dep, base.hr, birthYear, WallClock.year(stop))

            val hw = hr.between(stop, scoreEnd)
            val halfMs = secMs(half)
            for ((key, sec) in listOf("hr_1min" to w.hr1minS, "hr_3min" to w.hr3minS)) {
                val c = stop + secMs(sec)
                val v = if (c + halfMs <= scoreEnd) hrAt(hw, c, half) else Double.NaN
                if (key == "hr_1min") row.hr1min = v else row.hr3min = v
            }
            row.hrr60 = dep - row.hr1min
            row.frac1min = recoveryFraction(dep, row.hr1min, base.hr, w.fracMinRiseBpm)
            row.frac3min = recoveryFraction(dep, row.hr3min, base.hr, w.fracMinRiseBpm)
            row.drop13 = row.hr1min - row.hr3min

            val bb = beats.between(stop, scoreEnd)
            val q = ratios(bb)
            row.recoveryIbiValidRatio = q.ratioValid
            row.recoveryIbiRangeRatio = q.ratioStatusRange
            val rr = bb.between(stop + secMs(w.recoveryRmssdStartS), scoreEnd)
            row.recoveryRmssd = rmssd(rr, ibi.minPairs).first
            row.rmssdRatio = if (!base.rmssd.isNaN() && base.rmssd != 0.0) row.recoveryRmssd / base.rmssd else Double.NaN

            if (!dep.isNaN() && !base.hr.isNaN()) {
                val target = dep - (dep - base.hr) * w.recoveredFraction
                val tHalf = timeToTarget(hw, stop, target, dp.time, dp.source, w)
                row.halfRecoveryS = tHalf
                if (tHalf.isNaN()) {
                    val endOk = hrOk.any { it.t >= scoreEnd - secMs(st.restEndS) && it.t < scoreEnd }
                    if (endOk) row.halfRecoveryOverS = scored else notes.add("심박이 끝까지 없어 절반 회복 모름")
                }
            }

            // 4. 판정 (품질은 회복 시작 + qualitySkipS 부터, qualityGate)
            val (g, skipped) = qualityGate(bb, stop, scoreEnd, st)
            val valid = g.ratioValid
            if (g.nBeats == 0 || !(valid >= st.ibiMinValid)) {
                val contact = g.nBeats == 0 || !(g.ratioStatusRange >= st.ibiMinValid)
                val where = if (skipped) " (회복 +${st.qualitySkipS.toInt()}초부터)" else ""
                finish(Verdict.HOLD, "유효 IBI ${PyFmt.pct(if (g.nBeats == 0) 0.0 else valid)}$where",
                    if (contact) Verdict.HOLD_CONTACT else Verdict.HOLD_IRREGULAR)
                continue
            }
            if (base.hr.isNaN()) {
                finish("", "근무 시작 기준선 없음 (${base.notes.joinToString(", ").ifEmpty { "기준선 값 없음" }}) → 회복 판정 보류")
                continue
            }
            if (row.departureHrrPct.isNaN()) {
                notes.add("출발 %HRR 없음 (출발 심박·생년 중 빈 값) → 부하 확인 안 함")
            } else if (row.departureHrrPct < st.minHrrPct) {
                finish(Verdict.LOW_LOAD, "출발 %HRR ${PyFmt.f(row.departureHrrPct, 0)}%")
                continue
            }
            row.judgeable = st.ruleMetrics.any { !row.metric(it).isNaN() }
            if (reference != null && reference[r.slot].isNullOrEmpty()) {
                finish("", "이 시간대(${r.slot.ifEmpty { "칸 없음" }}) 기준값 없음 → 정상/후보 판정 안 함")
                continue
            }
            val (verdict, why) = judge(row, reference?.get(r.slot), st)
            finish(verdict, why)
        }
        return out
    }

    private fun trimPyNumber(v: Double): String = if (v == Math.floor(v)) v.toLong().toString() else v.toString()

    /**
     * 학습 기간 적용 (recovery.apply_learning). 판정 가능한 휴식만 센다. 학습 기간 안이면 '학습 중'·'없음'.
     * skipDay(상시 감시 알림이 난 날)·대체 기준선·시험 세트 휴식은 세지 않는다. (바뀐 목록, 이 목록까지 쌓인 수)
     */
    fun applyLearning(events: List<RecoveryEvent>, doneBefore: Int, st: RecoverySettings = RecoverySettings(),
                      skipDay: Boolean = false): Pair<List<RecoveryEvent>, Int> {
        val ev = events.map { it.copy() }
        var n = doneBefore
        for (e in ev) {
            if (!e.judgeable) { e.learningCount = n; continue }
            val substitute = e.baselineSource !in setOf("근무 시작", "")
            val test = e.testSet != ""
            if (skipDay || substitute || test || e.afterWork) {
                e.learningCount = n
                if (n < st.learningRests) {
                    e.verdict = Verdict.LEARNING
                    e.alerted = Verdict.ALERT_NONE
                    val why = if (skipDay) "상시 감시 알림이 난 날" else if (substitute) "대체 기준선"
                        else if (test) "시험 세트(${e.testSet})" else "작업 뒤 휴식"
                    val note = "학습 $n/${st.learningRests} (${why}이라 안 셈, 알림 없음)"
                    e.notes = if (e.notes == "") note else "$note; ${e.notes}"
                }
                continue
            }
            n++
            e.learningCount = n
            if (n <= st.learningRests) {
                e.verdict = Verdict.LEARNING
                e.alerted = Verdict.ALERT_NONE
                val note = "학습 $n/${st.learningRests} (알림 없음)"
                e.notes = if (e.notes == "") note else "$note; ${e.notes}"
            }
        }
        return ev to n
    }

    /** 근무일 정보: 시작 기준선(첫 BASELINE 마지막 90초 HR·RMSSD), 점심 시작, 휴식 수, 판정별 수. */
    fun workdayInfo(intervals: List<Interval>, events: List<RecoveryEvent>, sig: DaySignals, ibi: IbiSettings = IbiSettings(),
                    st: RecoverySettings = RecoverySettings(), w: WindowsSettings = WindowsSettings()): WorkdayInfo {
        val bases = intervals.filter { it.segment == Segment.BASELINE }.sortedBy { it.start }
        val lunch = intervals.firstOrNull { it.segment == Segment.LUNCH }
        var hr = Double.NaN
        var rm = Double.NaN
        if (bases.isNotEmpty()) {
            val b = baselineBefore(bases[0].end, intervals, sig.hr, sig.beats, st.baselineTailS, ibi.minPairs, w.baselineHrMinRatio)
            hr = b.hr; rm = b.rmssd
        }
        val info = WorkdayInfo(bases.firstOrNull()?.start, hr, rm, lunch?.start, events.size)
        countVerdicts(info, events)
        return info
    }

    fun countVerdicts(info: WorkdayInfo, events: List<RecoveryEvent>) {
        for (v in Verdict.ALL) info.counts[v] = events.count { it.verdict == v }
    }
}
