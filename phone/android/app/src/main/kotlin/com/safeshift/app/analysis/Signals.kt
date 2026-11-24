package com.safeshift.app.analysis

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * 원시 줄·HR·IBI 박동·가속도 SD 와 회복 지표 함수. Python Analysis/resilience/ibi.py·metrics.py 의 13단계 분석기가 쓰는
 * 부분을 옮겼다(계단 세트 전용 set_metrics·anchor_recovery 등은 빼고). 정의·근거는 Python 쪽 주석에 있다.
 */

const val OFF_BODY_STATUS = -3.0

/**
 * 원시 측정 한 줄(CSV 한 행, 폰 raw_samples 한 행). 값이 없으면 NaN / 빈 문자열.
 * 목록은 [t] 순서(같은 시각이면 들어온 순서)로 넘긴다.
 *
 * 폰은 근무 하루치(9시간이면 80만 줄 안팎)를 메모리에 올리므로 줄 하나를 작게 둔다(13단계 연결 3단계): 25Hz 로 오는 가속도·PPG 는
 * 줄에 바로 두고, 드문 HR·IBI·온도·SpO2·라벨은 값이 있을 때만 [Extra] 하나에 담는다. 읽는 쪽에서는 전과 같은 속성이다.
 */
class RawRow(
    val t: Long,
    val accX: Double = Double.NaN,
    val accY: Double = Double.NaN,
    val accZ: Double = Double.NaN,
    val ppgGreen: Double = Double.NaN,
    val ppgGreenStatus: Double = Double.NaN,
    hr: Double = Double.NaN,
    hrStatus: Double = Double.NaN,
    ibiList: String = "",
    ibiStatusList: String = "",
    tempObject: Double = Double.NaN,
    tempStatus: Double = Double.NaN,
    spo2: Double = Double.NaN,
    spo2Status: Double = Double.NaN,
    label: String = "",
) {
    private class Extra(
        val hr: Double, val hrStatus: Double, val ibiList: String, val ibiStatusList: String,
        val tempObject: Double, val tempStatus: Double, val spo2: Double, val spo2Status: Double, val label: String,
    )

    private val extra: Extra? =
        if (hr.isNaN() && hrStatus.isNaN() && ibiList.isEmpty() && ibiStatusList.isEmpty() && tempObject.isNaN() &&
            tempStatus.isNaN() && spo2.isNaN() && spo2Status.isNaN() && label.isEmpty()
        ) null else Extra(hr, hrStatus, ibiList, ibiStatusList, tempObject, tempStatus, spo2, spo2Status, label)

    // 상자에 넣지 않게(?: 쓰지 않음) 값마다 따로 읽는다.
    val hr: Double get() { val e = extra; return if (e == null) Double.NaN else e.hr }
    val hrStatus: Double get() { val e = extra; return if (e == null) Double.NaN else e.hrStatus }
    val ibiList: String get() = extra?.ibiList ?: ""
    val ibiStatusList: String get() = extra?.ibiStatusList ?: ""
    val tempObject: Double get() { val e = extra; return if (e == null) Double.NaN else e.tempObject }
    val tempStatus: Double get() { val e = extra; return if (e == null) Double.NaN else e.tempStatus }
    val spo2: Double get() { val e = extra; return if (e == null) Double.NaN else e.spo2 }
    val spo2Status: Double get() { val e = extra; return if (e == null) Double.NaN else e.spo2Status }
    val label: String get() = extra?.label ?: ""

    val hasAcc3: Boolean get() = !accX.isNaN() && !accY.isNaN() && !accZ.isNaN()
    val hasAnyAcc: Boolean get() = !accX.isNaN() || !accY.isNaN() || !accZ.isNaN()
}

/** config ibi (Analysis/config.yaml 과 같은 기본값). */
data class IbiSettings(
    val minMs: Double = 300.0,
    val maxMs: Double = 2000.0,
    val maxChange: Double = 0.20,
    val maxChunkGapS: Double = 5.0,
    val minPairs: Int = 10,
)

/** config accel. gradeEdges = 10초 SD 중앙값 정지 < 60 ≤ 가벼움 < 300 ≤ 활동. */
data class AccelSettings(
    val binS: Int = 10,
    val minSamples: Int = 25,
    val gradeEdges: Pair<Double, Double> = 60.0 to 300.0,
) {
    init {
        require(gradeEdges.first > 0 && gradeEdges.first < gradeEdges.second) { "gradeEdges: 0 < 앞 값 < 뒤 값이어야 함" }
    }
}

/** config windows 중 휴식 요약이 쓰는 값. */
data class WindowsSettings(
    val walkStd: Double = 300.0,
    val walkMinBins: Int = 2,
    val walkStillS: Double? = 60.0,
    val peakBeforeS: Double = 10.0,
    val peakAfterS: Double = 30.0,
    val peakIbiAfterS: Double = 38.0,   // IBI 보완 창만 멈춘 뒤 38초까지 (11-19 IBI 묶음 시각 고침, PR #121)
    val peakUseIbi: Boolean = true,
    val peakHrLateS: Double = 10.0,
    val peakWatchLowBpm: Double = 25.0,
    val baselineHrMinRatio: Double = 0.5,
    val hr1minS: Double = 60.0,
    val hr1minHalfwidthS: Double = 5.0,
    val hr3minS: Double = 180.0,
    val recoveryRmssdStartS: Double = 120.0,
    val recoveredFraction: Double = 0.5,
    val fracMinRiseBpm: Double = 10.0,
    val hrSmoothSamples: Int = 5,
)

internal fun secMs(s: Double): Long = Math.round(s * 1000)

/** 정렬된 [times] 에서 a ≤ t < b 인 범위 [from, to). */
internal fun rangeOf(times: LongArray, a: Long, b: Long): IntRange {
    val from = lowerBound(times, a)
    val to = lowerBound(times, b)
    return from until max(from, to)
}

internal fun lowerBound(times: LongArray, x: Long): Int {
    var lo = 0
    var hi = times.size
    while (lo < hi) {
        val m = (lo + hi) ushr 1
        if (times[m] < x) lo = m + 1 else hi = m
    }
    return lo
}

internal fun upperBound(times: LongArray, x: Long): Int {
    var lo = 0
    var hi = times.size
    while (lo < hi) {
        val m = (lo + hi) ushr 1
        if (times[m] <= x) lo = m + 1 else hi = m
    }
    return lo
}

/** 줄 목록과 시각 배열(이진 탐색용). */
class Rows(val list: List<RawRow>) {
    val t: LongArray = LongArray(list.size) { list[it].t }
    val size: Int get() = list.size
    fun between(a: Long, b: Long): List<RawRow> = rangeOf(t, a, b).let { r -> if (r.isEmpty()) emptyList() else list.subList(r.first, r.last + 1) }
    fun from(a: Long): List<RawRow> = list.subList(lowerBound(t, a), list.size)
    fun before(b: Long): List<RawRow> = list.subList(0, lowerBound(t, b))
}

// ---------------------------------------------------------------- HR

class HrSample(val t: Long, val hr: Double, val status: Double) {
    val usable: Boolean = status == 1.0 && hr > 0
}

/** resilience.metrics.hr_series: HR 값이 있는 줄, usable = status 1 이고 > 0. */
fun hrSeries(rows: List<RawRow>): List<HrSample> = rows.filter { !it.hr.isNaN() }.map { HrSample(it.t, it.hr, it.hrStatus) }

@JvmName("hrBetween")
internal fun List<HrSample>.between(a: Long, b: Long) = filter { it.t >= a && it.t < b }

/** c ± halfS 초 안 유효 워치 HR 중앙값 (resilience.metrics.hr_at). */
fun hrAt(hw: List<HrSample>, c: Long, halfS: Double): Double {
    val h = secMs(halfS)
    return Stats.median(hw.filter { it.usable && it.t >= c - h && it.t < c + h }.map { it.hr })
}

/** 유효 HR 의 가운데 맞춘 이동 중앙값 (pandas rolling(n, center=True, min_periods=1).median()). (시각, 값) */
internal fun smooth(hw: List<HrSample>, n: Int): List<Pair<Long, Double>> {
    val u = hw.filter { it.usable }
    val out = ArrayList<Pair<Long, Double>>(u.size)
    // pandas: 끝 = i + (n − 1) / 2, 시작 = 끝 − n + 1 (n = 5 면 i − 2 ~ i + 2)
    for (i in u.indices) {
        val end = i + (n - 1) / 2
        val hi = min(u.size - 1, end)
        val lo = max(0, end - n + 1)
        out.add(u[i].t to Stats.median(DoubleArray(hi - lo + 1) { u[lo + it].hr }))
    }
    return out
}

fun recoveryFraction(peak: Double, hrLater: Double, base: Double, minRise: Double): Double {
    val rise = peak - base
    if (rise.isNaN() || rise < minRise || hrLater.isNaN()) return Double.NaN
    return (peak - hrLater) / rise
}

fun tanakaHrMax(age: Double): Double = 208.0 - 0.7 * age

fun loadHrrPct(peakHr: Double, baselineHr: Double, birthYear: Int?, year: Int): Double {
    if (birthYear == null || peakHr.isNaN() || baselineHr.isNaN()) return Double.NaN
    val hrmax = tanakaHrMax((year - birthYear).toDouble())
    if (hrmax <= baselineHr) return Double.NaN
    return 100 * (peakHr - baselineHr) / (hrmax - baselineHr)
}

// ---------------------------------------------------------------- IBI

class Beat(
    val t: Long,
    val chunkT: Long,
    val chunk: Int,
    val chunkSpanMs: Double,
    val ibi: Double,
    val status: Double,
    val label: String,
) {
    var seq = 0
    var okStatus = false
    var okRange = false
    var valid = false
    var seg = 0
}

internal fun parseList(s: String): DoubleArray =
    s.split(";").map { it.trim().toDoubleOrNull() ?: Double.NaN }.toDoubleArray()

/**
 * resilience.ibi.extract_beats: 줄 시각 = 묶음 시작으로 보고 앞에서부터 IBI 를 더해 박동 시각을 정한다
 * (박동 i = 줄 시각 + IBI 0~i 합, 삼성 SDK 는 HR 배치의 IBI 를 첫 데이터 포인트에 담음. 11-19 PR #121 에서 바뀜).
 * 값이 없는 IBI 는 시각을 셀 때만 그 묶음 나머지 IBI 의 중앙값으로 채운다(값은 NaN 그대로라 필터에서 무효).
 */
fun extractBeats(rows: List<RawRow>): List<Beat> {
    val out = ArrayList<Beat>()
    var chunkNo = 0
    for (r in rows) {
        if (r.ibiList == "") continue
        var vals = parseList(r.ibiList)
        var sts = parseList(r.ibiStatusList)
        val n = min(vals.size, sts.size)
        vals = vals.copyOf(n)
        sts = sts.copyOf(n)
        val pos = vals.copyOf()
        if (pos.any { it.isNaN() }) {
            val known = pos.filter { !it.isNaN() }
            val fill = if (known.isEmpty()) 0.0 else Stats.median(known)
            for (i in pos.indices) if (pos[i].isNaN()) pos[i] = fill
        }
        val span = pos.sum()
        var upto = 0.0
        for (i in 0 until n) {
            upto += pos[i]
            // 분석기 시각은 밀리초 Long 이라 박동 시각을 밀리초로 반올림한다. Python 은 소수 밀리초를 그대로 두므로 IBI 에 소수가
            // 있으면 창 경계 박동이 달라질 수 있다. 삼성 SDK IBI 는 정수 ms 라 지금은 같다 (PR #126 리뷰 4번, README "같지 않은 것")
            out.add(Beat(r.t + Math.round(upto), r.t, chunkNo, span, vals[i], sts[i], r.label))
        }
        chunkNo++
    }
    return out
}

/** resilience.ibi.apply_filters: status 0, 범위, 직전 status·범위 통과 박동 대비 ±maxChange. 연속 구간(seg)이 바뀌면 초기화. */
fun applyFilters(beats: List<Beat>, st: IbiSettings): List<Beat> {
    if (beats.isEmpty()) return beats
    var seg = 0
    var prevEnd: Double? = null   // 앞 묶음 끝 = 앞 줄 시각 + 앞 묶음 길이
    var prevLabel: String? = null
    var curChunk = -1
    for ((i, b) in beats.withIndex()) {
        b.seq = i
        b.okStatus = b.status == 0.0
        b.okRange = b.okStatus && b.ibi >= st.minMs && b.ibi <= st.maxMs
        if (b.chunk != curChunk) {
            curChunk = b.chunk
            // 묶음 시작(줄 시각)이 앞 묶음 끝보다 maxChunkGapS 넘게 늦거나 라벨이 바뀌면 끊김
            val gapS = if (prevEnd == null) Double.NaN else (b.chunkT - prevEnd) / 1000.0
            val newSeg = (!gapS.isNaN() && gapS > st.maxChunkGapS) || prevLabel == null || b.label != prevLabel
            if (newSeg) seg++
            prevEnd = b.chunkT + b.chunkSpanMs
            prevLabel = b.label
        }
        b.seg = seg
    }
    var prev: Double? = null
    var prevSeg: Int? = null
    for (b in beats) {
        if (b.seg != prevSeg) {
            prev = null
            prevSeg = b.seg
        }
        if (!b.okRange) continue
        b.valid = prev == null || kotlin.math.abs(b.ibi - prev) <= st.maxChange * prev
        prev = b.ibi
    }
    return beats
}

@JvmName("beatBetween")
internal fun List<Beat>.between(a: Long, b: Long) = filter { it.t >= a && it.t < b }

/** (RMSSD ms, 차이 개수). 원래 순서상 이웃(seq 차 1, 같은 seg)한 유효 박동 쌍만. 쌍이 minPairs 미만이면 NaN. */
fun rmssd(beats: List<Beat>, minPairs: Int = 10): Pair<Double, Int> {
    val v = beats.filter { it.valid }.sortedBy { it.seq }
    if (v.size < 2) return Double.NaN to 0
    var s = 0.0
    var n = 0
    for (i in 1 until v.size) {
        if (v[i].seq - v[i - 1].seq == 1 && v[i].seg == v[i - 1].seg) {
            val d = v[i].ibi - v[i - 1].ibi
            s += d * d
            n++
        }
    }
    if (n < minPairs) return Double.NaN to n
    return sqrt(s / n) to n
}

/** 1분 칸마다 RMSSD (쌍은 뒤 박동 시각의 칸). origin 이 없으면 시계 분. */
fun minuteRmssd(beats: List<Beat>, minPairs: Int, origin: Long?): Map<Long, Double> {
    val v = beats.filter { it.valid }.sortedBy { it.seq }
    val sum = HashMap<Long, Double>()
    val cnt = HashMap<Long, Int>()
    for (i in 1 until v.size) {
        if (v[i].seq - v[i - 1].seq == 1 && v[i].seg == v[i - 1].seg) {
            val d = v[i].ibi - v[i - 1].ibi
            val k = floorTo(v[i].t, origin, 60_000)
            sum[k] = (sum[k] ?: 0.0) + d * d
            cnt[k] = (cnt[k] ?: 0) + 1
        }
    }
    return sum.keys.filter { cnt[it]!! >= minPairs }.associateWith { sqrt(sum[it]!! / cnt[it]!!) }
}

class IbiRatios(val nBeats: Int, val ratioStatusRange: Double, val ratioValid: Double)

fun ratios(beats: List<Beat>): IbiRatios {
    val n = beats.size
    if (n == 0) return IbiRatios(0, Double.NaN, Double.NaN)
    return IbiRatios(n, beats.count { it.okRange }.toDouble() / n, beats.count { it.valid }.toDouble() / n)
}

/** 유효 박동 IBI 심박 (박동별 60000/IBI 의 중앙값). 3개 미만이면 NaN. */
fun ibiHrMedian(valid: List<Beat>): Double =
    if (valid.size < 3) Double.NaN else Stats.median(valid.map { 60000.0 / it.ibi })

/** 기준선 심박 (resilience.metrics.baseline_hr_or_ibi, how='median'). (심박, 출처 hr/ibi/'', 유효 워치 HR 비율) */
fun baselineHrOrIbi(hw: List<HrSample>, validBeats: List<Beat>, minRatio: Double): Triple<Double, String, Double> {
    val ratio = if (hw.isEmpty()) 0.0 else hw.count { it.usable }.toDouble() / hw.size
    val watch = Stats.median(hw.filter { it.usable }.map { it.hr })
    val ibi = ibiHrMedian(validBeats)
    if (ratio < minRatio && !ibi.isNaN()) return Triple(ibi, "ibi", ratio)
    return Triple(watch, if (!watch.isNaN()) "hr" else "", ratio)
}

// ---------------------------------------------------------------- 가속도

/** 시각을 칸 시작으로 내린다. origin 이 있으면 그 시각부터, 없으면 0시(= epoch) 기준. */
internal fun floorTo(t: Long, origin: Long?, stepMs: Long): Long {
    val o = origin ?: 0L
    return o + Math.floorDiv(t - o, stepMs) * stepMs
}

/** 칸 시작 시각과 값(시각 순). */
class Bins(val start: LongArray, val value: DoubleArray) {
    val size: Int get() = start.size
    fun isEmpty() = start.isEmpty()
    fun valuesIn(a: Long, b: Long): DoubleArray {
        val r = rangeOf(start, a, b)
        return DoubleArray(r.count()) { value[r.first + it] }
    }

    fun medianIn(a: Long, b: Long): Double = Stats.median(valuesIn(a, b))

    companion object {
        val EMPTY = Bins(LongArray(0), DoubleArray(0))
    }
}

/** binS 초 칸마다 가속도 크기 표준편차(ddof 1). 칸 안 표본이 minSamples 미만이면 뺀다 (resilience.metrics.acc_std_bins). */
fun accStdBins(rows: List<RawRow>, binS: Int, minSamples: Int, origin: Long? = null): Bins {
    val step = binS * 1000L
    // 칸별로 모은다 (pandas resample 과 같이 칸 시작 순, 표본이 1개뿐이면 SD 가 없어 뺀다)
    val byBin = java.util.TreeMap<Long, ArrayList<Double>>()
    for (r in rows) {
        if (!r.hasAcc3) continue
        byBin.getOrPut(floorTo(r.t, origin, step)) { ArrayList() }.add(sqrt(r.accX * r.accX + r.accY * r.accY + r.accZ * r.accZ))
    }
    val kept = byBin.filterValues { it.size >= minSamples && it.size >= 2 }
    return Bins(kept.keys.toLongArray(), kept.values.map { Stats.std(it.toDoubleArray(), 1) }.toDoubleArray())
}

enum class RecoveryStartHow { WINDOW, REFIND, NO_ACC, NONE }

/** 다시 찾기 전 [lo, hi) 를 덮어야 하는 2초 가속도 칸 비율 (Python metrics.REFIND_MIN_ACC_COVER, PR #138 리뷰). */
const val REFIND_MIN_ACC_COVER = 0.8

/**
 * 회복 시작 (Python resilience.metrics.recovery_start). [max(lo, refindLo), hi] 안 walkStop(stillS) → WINDOW
 * (부하 블록 시작보다 앞은 찾지 않음, PR #138 리뷰 3번).
 * 못 찾았고 refindLo < lo 이면: [lo, hi) 를 2초 가속도 칸이 80% 미만으로 덮으면 다시 찾지 않음(NO_ACC), 아니면
 * [refindLo, hi) 안 마지막 걷기 구간의 끝(stillS 없이) → REFIND. stillS 규칙으로 다시 찾으면 작업 중 가만히 선 손 작업이
 * 잡힌다 (PR #135 리뷰). 끝을 lo 가 아니라 hi 로 두어 lo 에 걸친 짧은 걷기를 통째로 본다 (PR #138 리뷰 2번)
 */
fun recoveryStart(rows: Rows, lo: Long, hi: Long, walkStd: Double, minBins: Int, stillS: Double?,
                  refindLo: Long?): Pair<Long?, RecoveryStartHow> {
    walkStop(rows, if (refindLo == null) lo else max(lo, refindLo), hi, walkStd, minBins, stillS)
        ?.let { return it to RecoveryStartHow.WINDOW }
    if (refindLo == null || refindLo >= lo) return null to RecoveryStartHow.NONE
    if (accCover(rows, lo, hi) < REFIND_MIN_ACC_COVER) return null to RecoveryStartHow.NO_ACC
    val stop = walkStop(rows, refindLo, hi, walkStd, minBins, null) ?: return null to RecoveryStartHow.NONE
    return stop to RecoveryStartHow.REFIND
}

/** [lo, hi) 를 덮은 2초 가속도 칸(walkStop 과 같은 칸: 표본 5개 이상) 비율 (Python metrics.acc_cover). 창이 비면 0. */
fun accCover(rows: Rows, lo: Long, hi: Long): Double {
    if (hi <= lo) return 0.0
    val bins = accStdBins(rows.between(lo, hi), 2, 5)
    return min(1.0, bins.size * 2000.0 / (hi - lo))
}

/** 다시 찾기로 회복 시작을 정했을 때의 notes (Python metrics.refind_note). */
fun refindNote(beforeS: Double): String = "휴식 버튼 ${PyFmt.f(beforeS, 0)}초 전 걷기 끝 → 부하 블록 마지막 걷기로 다시 찾음"

/**
 * [lo, hi) 안에서 걷기가 멈춘 시각 (resilience.metrics.walk_stop). 걷기 = 2초 가속도 SD 가 walkStd 를 넘은 칸이
 * minBins 개 이상 연달아 있는 구간. stillS 가 있으면 끝난 뒤 stillS 초 동안 다시 걷지 않은 첫 구간의 끝, 없으면 마지막 걷기 끝.
 */
fun walkStop(rows: Rows, lo: Long, hi: Long, walkStd: Double, minBins: Int = 2, stillS: Double? = null): Long? {
    val still = stillS != null && stillS != 0.0
    val lookHi = if (still) hi + secMs(stillS!!) else hi
    val win = rows.between(lo, lookHi)
    val all = accStdBins(win, 2, 5)
    if (all.isEmpty()) return null
    val idx = all.start.indices.filter { all.start[it] >= lo && all.start[it] < lookHi }
    if (idx.isEmpty()) return null
    val bStart = LongArray(idx.size) { all.start[idx[it]] }
    val over = BooleanArray(idx.size) { all.value[idx[it]] > walkStd }
    val keep = if (minBins <= 1) over else {
        // 2초 격자에서 빠진 칸은 연속을 끊는다
        val first = bStart[0]
        val nGrid = ((bStart.last() - first) / 2000L).toInt() + 1
        val grid = BooleanArray(nGrid)
        for (i in bStart.indices) {
            val g = ((bStart[i] - first) / 2000L).toInt()
            if ((bStart[i] - first) % 2000L == 0L) grid[g] = over[i]
        }
        val runOk = BooleanArray(nGrid)
        var i = 0
        while (i < nGrid) {
            var j = i
            while (j + 1 < nGrid && grid[j + 1] == grid[i]) j++
            if (grid[i] && j - i + 1 >= minBins) for (k in i..j) runOk[k] = true
            i = j + 1
        }
        BooleanArray(bStart.size) { k -> (bStart[k] - first) % 2000L == 0L && runOk[((bStart[k] - first) / 2000L).toInt()] }
    }
    val walking = bStart.indices.filter { keep[it] }.map { bStart[it] }
    val inWin = walking.filter { it < hi }
    if (inWin.isEmpty()) return null

    fun endOf(b0: Long): Long = win.filter { !it.accX.isNaN() && it.t >= b0 && it.t < b0 + 2000 }.maxOf { it.t }

    if (still) {
        val stillMs = secMs(stillS!!)
        for ((i, b) in walking.withIndex()) {
            if (b >= hi) break
            val nxt = walking.getOrNull(i + 1)
            if (nxt != null && nxt - b <= 2000) continue
            if (nxt == null || nxt - (b + 2000) >= stillMs) return endOf(b)
        }
    }
    return endOf(inWin.last())
}

// ---------------------------------------------------------------- 출발 심박·회복 소요

class DeparturePeak(
    val peak: Double,
    val time: Long?,
    val source: String,
    val why: String,
    val watchPeak: Double,
    val ibiPeak: Double,
)

/** 출발 심박 창 (la, lb, ibiLb) (resilience.metrics.departure_window). end 가 있으면 두 창 끝을 그 안으로 자른다. */
fun departureWindow(stopT: Long, w: WindowsSettings, end: Long? = null): Triple<Long, Long, Long> {
    val la = stopT - secMs(w.peakBeforeS)
    var lb = stopT + secMs(w.peakAfterS)
    var ibiLb = stopT + secMs(w.peakIbiAfterS)
    if (end != null) { lb = min(lb, end); ibiLb = min(ibiLb, end) }
    return Triple(la, lb, ibiLb)
}

/**
 * 출발 심박 (resilience.metrics.departure_peak): [la, lb) 유효 워치 HR 5개 이동 중앙값 최고, 늦게 잡히거나 크게 낮으면
 * [la, ibiLb) IBI 심박 최고. ibiLb 가 없으면 lb.
 */
fun departurePeak(hr: List<HrSample>, beats: List<Beat>, la: Long, lb: Long, stopT: Long, w: WindowsSettings, ibiLb: Long? = null): DeparturePeak {
    val sm = smooth(hr.between(la, lb), w.hrSmoothSamples)
    var watchPeak = Double.NaN
    var watchT: Long? = null
    for ((t, v) in sm) if (watchT == null || v > watchPeak) { watchPeak = v; watchT = t }
    var ibiPeak = Double.NaN
    var ibiT: Long? = null
    if (w.peakUseIbi) {
        val vb = beats.between(la, ibiLb ?: lb).filter { it.valid }
        if (vb.size >= 3) {
            val h = vb.map { 60000.0 / it.ibi }
            for (i in h.indices) {
                val lo = max(0, i - 2)
                val hi = min(h.size - 1, i + 2)
                if (hi - lo + 1 < 3) continue
                val m = Stats.median(DoubleArray(hi - lo + 1) { h[lo + it] })
                if (ibiT == null || m > ibiPeak) { ibiPeak = m; ibiT = vb[i].t }
            }
        }
    }
    val late = secMs(w.peakHrLateS)
    val watchLate = hr.none { it.usable && it.t >= stopT && it.t < stopT + late }
    val watchLow = !ibiPeak.isNaN() && !watchPeak.isNaN() && ibiPeak - watchPeak > w.peakWatchLowBpm
    return when {
        !ibiPeak.isNaN() && (watchPeak.isNaN() || watchLate) -> DeparturePeak(ibiPeak, ibiT, "ibi", "late", watchPeak, ibiPeak)
        watchLow -> DeparturePeak(ibiPeak, ibiT, "ibi", "low", watchPeak, ibiPeak)
        else -> DeparturePeak(watchPeak, watchT, if (watchT != null) "hr" else "", "", watchPeak, ibiPeak)
    }
}

/** 회복 소요(초): ra 부터 다듬은 워치 HR 이 target 이하가 된 첫 시점까지 (resilience.metrics.time_to_target). 못 내려오면 NaN. */
fun timeToTarget(hw: List<HrSample>, ra: Long, target: Double, peakT: Long?, source: String, w: WindowsSettings): Double {
    var sm = smooth(hw, w.hrSmoothSamples)
    if (peakT != null && peakT > ra) sm = sm.filter { it.first >= peakT }
    if (source == "ibi") {
        val early = sm.filter { it.first < ra + 90_000 }
        if (early.isNotEmpty()) {
            var best = early[0]
            for (p in early) if (p.second > best.second) best = p
            sm = sm.filter { it.first >= best.first }
        }
    }
    val hit = sm.firstOrNull { it.second <= target } ?: return Double.NaN
    return (hit.first - ra) / 1000.0
}
