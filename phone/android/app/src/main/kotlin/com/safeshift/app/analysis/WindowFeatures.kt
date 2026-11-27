package com.safeshift.app.analysis

import kotlin.math.ln1p

/*
 * 1분 구간 요약 (Python Analysis/anomaly/features.py window_features). 열 정의는 Python 쪽 맨 위 설명과 같다.
 */

data class WindowSettings(
    val hrMinSamples: Int = 20,
    val accMinBins: Int = 2,
    val ibiMinValidRatio: Double = 0.7,
    val restTailS: Int = 90,
    val offWristRatio: Double = 0.5,
    val tempOkStatus: Double = 0.0,
)

/** 1분 한 줄. date·dayBaselineHr·dayBaselineFallback·testSetMinute 는 개인 기준선 IF 학습용으로 부르는 쪽이 채운다. */
class MinuteRow(
    val minute: Long,
    var segment: String = "",
    var slot: String = "",
    var hrMean: Double = Double.NaN,
    var hrN: Int = 0,
    var hrRest: Double = Double.NaN,
    var hrMax: Double = Double.NaN,
    var hrrPct: Double = Double.NaN,
    var rmssd: Double = Double.NaN,
    var ibiN: Int = 0,
    var ibiValidRatio: Double = Double.NaN,
    var accSd: Double = Double.NaN,
    var accBins: Int = 0,
    var accLog: Double = Double.NaN,
    var grade: Int = -1,
    var featureSet: String = "",
    var tempMean: Double = Double.NaN,
    var tempN: Int = 0,
    var measuredS: Int = 0,
    var label: String = "",
    var reason: String = "",
) {
    val usable: Boolean get() = reason == ""
    var date: String = ""
    var dayBaselineHr: Double = Double.NaN
    var dayBaselineFallback: Boolean = false
    var testSetMinute: Boolean = false
    /** 근무 표시: WorkerAnalyzer 가 붙인다(저장하지 않음). 알림이 난 근무의 분을 IF 학습에서 뺄 때 쓴다 (2026-11-27). */
    var shift: String = ""
}

object WindowFeatures {
    private const val MIN = 60_000L

    fun grade(accSd: Double, accBins: Int, edges: Pair<Double, Double>, minBins: Int): Int = when {
        accSd.isNaN() || accBins < minBins -> -1
        accSd < edges.first -> 0
        accSd < edges.second -> 1
        else -> 2
    }

    private class Agg { var sum = 0.0; var n = 0; val values = ArrayList<Double>() }

    /** 1분 칸별 10초 가속도 SD 중앙값과 칸 수. */
    private fun accMinutes(rows: List<RawRow>, accel: AccelSettings, origin: Long?): Map<Long, Pair<Double, Int>> {
        val acc = accStdBins(rows, accel.binS, accel.minSamples, origin)
        val g = java.util.TreeMap<Long, ArrayList<Double>>()
        for (i in 0 until acc.size) g.getOrPut(floorTo(acc.start[i], origin, MIN)) { ArrayList() }.add(acc.value[i])
        return g.mapValues { Stats.median(it.value) to it.value.size }
    }

    /** 1분 요약의 활동 등급만 (features.activity_grades). 상시 감시가 등급만 필요할 때. */
    fun activityGrades(rowsIn: List<RawRow>, accel: AccelSettings, st: WindowSettings = WindowSettings(), origin: Long? = null): Map<Long, Int> {
        val rows = if (origin != null) rowsIn.filter { it.t >= origin } else rowsIn
        if (rows.isEmpty()) return emptyMap()
        return accMinutes(rows, accel, origin).mapValues { grade(it.value.first, it.value.second, accel.gradeEdges, st.accMinBins) }
    }

    /** 각 1분 칸과 가장 많이 겹치는 구간의 (segment, slot). 겹침이 같으면 앞 구간. */
    fun assignIntervals(minute: Long, intervals: List<Interval>): Pair<String, String> {
        var best = 0L
        var seg = ""
        var slot = ""
        for (iv in intervals) {
            val ov = minOf(minute + MIN, iv.end) - maxOf(minute, iv.start)
            if (ov > best) { best = ov; seg = iv.segment; slot = iv.slot }
        }
        return seg to slot
    }

    fun compute(
        rowsIn: List<RawRow>,
        ibi: IbiSettings = IbiSettings(),
        accel: AccelSettings = AccelSettings(),
        st: WindowSettings = WindowSettings(),
        intervals: List<Interval> = emptyList(),
        birthYear: Int? = null,
        origin: Long? = null,
    ): List<MinuteRow> {
        val rows = if (origin != null) rowsIn.filter { it.t >= origin } else rowsIn
        if (rows.isEmpty()) return emptyList()
        fun fm(t: Long) = floorTo(t, origin, MIN)

        val hrAll = hrSeries(rows)
        val hrOk = hrAll.filter { it.usable }
        val hrG = HashMap<Long, Agg>()
        for (h in hrOk) hrG.getOrPut(fm(h.t)) { Agg() }.let { it.sum += h.hr; it.n++ }
        val offN = HashMap<Long, IntArray>()
        for (h in hrAll) offN.getOrPut(fm(h.t)) { IntArray(2) }.let { if (h.status == OFF_BODY_STATUS) it[0]++; it[1]++ }

        val accG = accMinutes(rows, accel, origin)

        val beats = applyFilters(extractBeats(rows), ibi)
        val ibiG = HashMap<Long, IntArray>()
        for (b in beats) ibiG.getOrPut(fm(b.t)) { IntArray(2) }.let { it[0]++; if (b.valid) it[1]++ }
        val rm = minuteRmssd(beats, ibi.minPairs, origin)

        val tempG = HashMap<Long, Agg>()
        for (r in rows) if (!r.tempObject.isNaN() && r.tempStatus == st.tempOkStatus) tempG.getOrPut(fm(r.t)) { Agg() }.let { it.sum += r.tempObject; it.n++ }

        // 잰 초 = 가속도 줄이 들어온 1초 칸 수
        val accSec = HashSet<Long>()
        for (r in rows) if (r.hasAnyAcc) accSec.add(floorTo(r.t, origin, 1000))
        val measured = HashMap<Long, Int>()
        for (s in accSec) measured[fm(s)] = (measured[fm(s)] ?: 0) + 1

        val sensorMin = HashSet<Long>()
        val labelCount = HashMap<Long, HashMap<String, Int>>()
        for (r in rows) {
            val k = fm(r.t)
            if (!r.accX.isNaN() || !r.ppgGreen.isNaN() || !r.ppgGreenStatus.isNaN() || !r.hr.isNaN() || !r.hrStatus.isNaN() || !r.tempObject.isNaN()) sensorMin.add(k)
            if (r.label != "") labelCount.getOrPut(k) { HashMap() }.merge(r.label, 1, Int::plus)
        }
        if (sensorMin.isEmpty()) return emptyList()
        val first = sensorMin.min()
        val last = sensorMin.max()

        // 안정 심박: 가장 최근 BASELINE 구간 마지막 restTailS 초 유효 HR 중앙값
        val restHr = ArrayList<Pair<Long, Double>>()   // (기준선 끝, 값) 끝 순서
        for (iv in intervals.filter { it.segment == Segment.BASELINE }.sortedBy { it.end }) {
            val a = maxOf(iv.start, iv.end - st.restTailS * 1000L)
            val v = hrOk.filter { it.t >= a && it.t < iv.end }.map { it.hr }
            if (v.isEmpty()) continue
            restHr.add(iv.end to Stats.median(v))
        }

        val out = ArrayList<MinuteRow>()
        var m = first
        while (m <= last) {
            val w = MinuteRow(m)
            hrG[m]?.let { w.hrMean = it.sum / it.n; w.hrN = it.n }
            accG[m]?.let { w.accSd = it.first; w.accBins = it.second }
            ibiG[m]?.let { w.ibiN = it[0]; w.ibiValidRatio = it[1].toDouble() / it[0] }
            rm[m]?.let { w.rmssd = it }
            tempG[m]?.let { w.tempMean = it.sum / it.n; w.tempN = it.n }
            w.measuredS = measured[m] ?: 0
            w.label = labelCount[m]?.let { c -> val top = c.values.max(); c.filterValues { it == top }.keys.min() } ?: ""
            w.accLog = ln1p(w.accSd)
            w.grade = grade(w.accSd, w.accBins, accel.gradeEdges, st.accMinBins)
            w.featureSet = when { w.grade == 0 -> "STATIC"; w.grade > 0 -> "MOVING"; else -> "" }
            val (seg, slot) = assignIntervals(m, intervals)
            w.segment = seg
            w.slot = slot
            for ((end, v) in restHr) if (m + MIN > end) w.hrRest = v
            if (birthYear != null && birthYear != 0) w.hrMax = tanakaHrMax((WallClock.year(m) - birthYear).toDouble())
            w.hrrPct = (w.hrMean - w.hrRest) / (w.hrMax - w.hrRest) * 100

            if (m !in sensorMin) {
                w.reason = "no_data"
            } else {
                val why = ArrayList<String>()
                val off = offN[m]
                if (off != null && off[0].toDouble() / off[1] >= st.offWristRatio) why.add("off_wrist")
                if (w.grade < 0) why.add("acc_few")
                if (w.hrN < st.hrMinSamples) why.add("hr_few")
                if (w.grade == 0) {
                    if (w.rmssd.isNaN()) why.add("rmssd_na")
                    if (!(w.ibiValidRatio >= st.ibiMinValidRatio)) why.add("ibi_low")
                }
                w.reason = why.joinToString(";")
            }
            out.add(w)
            m += MIN
        }
        return out
    }
}
