package com.safeshift.app.analysis

/*
 * 상시 감시: 최소 안전선(180 − 나이)·맥박 신호 소실 (Python Analysis/anomaly/monitor.py).
 * 개인 기준선·학습 기간과 상관없이 근무 중 모든 모드에서 돈다. 후보는 VITAL_ANOMALY(워치 10초 취소)로 보내고
 * 판정 근거(rule)로 회복 판정과 구분한다. 규칙과 임시값의 근거는 Python 쪽 맨 위 설명.
 */

data class MonitorSettings(
    val hrCeilingBase: Int = 180,
    val longS: Double = 600.0,
    val stillS: Double = 60.0,
    val stillGrades: Set<Int> = setOf(0, 1),
    val maxGapS: Double = 60.0,
    val pulseMeasuredS: Double = 60.0,
    val pulseWallS: Double = 90.0,
    val stillSd: Double = 60.0,
    val maxSilenceS: Double = 30.0,
) {
    companion object {
        /** stillSd 를 1분 요약 활동 등급의 정지 경계와 같게. */
        fun from(accel: AccelSettings) = MonitorSettings(stillSd = accel.gradeEdges.first)
    }
}

/** 후보 1건. kind MIN_SAFETY / PULSE_LOSS, rule LONG / STILL / MEASURED / WALL. */
data class MonitorEvent(
    val kind: String,
    val rule: String,
    val start: Long,
    val firedAt: Long,
    val end: Long?,
    val segment: String,
    val threshold: Double,
    val hrPeak: Double,
    val measuredS: Double,
    val wallS: Double,
    val accSd: Double,
)

object Monitor {
    const val MIN_SAFETY = "MIN_SAFETY"
    const val PULSE_LOSS = "PULSE_LOSS"
    const val LONG = "LONG"
    const val STILL = "STILL"
    const val MEASURED = "MEASURED"
    const val WALL = "WALL"

    private fun segmentAt(t: Long, intervals: List<Interval>): String =
        intervals.firstOrNull { it.start <= t && t < it.end }?.segment ?: ""

    /** 정렬한 미착용 시각 중 a < t < b 인 것이 있나. */
    private fun offBetween(off: LongArray, a: Long, b: Long): Boolean = lowerBound(off, b) > upperBound(off, a)

    private fun gradeOf(t: Long, grades: Map<Long, Int>, keys: LongArray): Int {
        val i = upperBound(keys, t) - 1
        if (i < 0 || t - keys[i] >= 60_000) return -1
        return grades[keys[i]]!!
    }

    /** 최소 안전선 후보. 생년이 없거나 유효 HR 이 없으면 빈 목록. minuteGrades: 1분 칸 시작 → 활동 등급. */
    fun minSafetyLine(hrIn: List<HrSample>, birthYear: Int?, minuteGrades: Map<Long, Int>, intervals: List<Interval>,
                      sd10: Bins, st: MonitorSettings = MonitorSettings()): List<MonitorEvent> {
        if (birthYear == null || birthYear == 0 || hrIn.isEmpty()) return emptyList()
        val hr = hrIn.sortedBy { it.t }
        val thr = (st.hrCeilingBase - (WallClock.year(hr[0].t) - birthYear)).toDouble()
        val off = hr.filter { it.status == OFF_BODY_STATUS }.map { it.t }.sorted().toLongArray()
        val ok = hr.filter { it.usable }
        if (ok.isEmpty()) return emptyList()
        val keys = minuteGrades.keys.sorted().toLongArray()
        val maxGap = secMs(st.maxGapS)
        val out = ArrayList<MonitorEvent>()

        class Run(val start: Long, var last: Long, var peak: Double) {
            var fired: Pair<Long, String>? = null
            var stillStart: Long? = null
        }

        fun close(r: Run?, end: Long?) {
            val f = r?.fired ?: return
            out.add(MonitorEvent(MIN_SAFETY, f.second, r.start, f.first, end, segmentAt(f.first, intervals), thr, r.peak,
                Double.NaN, (f.first - r.start) / 1000.0, sd10.medianIn(r.start, f.first)))
        }

        var run: Run? = null
        for (h in ok) {
            val ti = h.t
            if (run != null && (ti - run.last > maxGap || (off.isNotEmpty() && offBetween(off, run.last, ti)))) {
                close(run, run.last)
                run = null
            }
            if (h.hr <= thr) {
                if (run != null) { close(run, ti); run = null }
                continue
            }
            if (run == null) run = Run(ti, ti, h.hr)
            run.last = ti
            run.peak = maxOf(run.peak, h.hr)
            if (gradeOf(ti, minuteGrades, keys) in st.stillGrades) {
                if (run.stillStart == null) run.stillStart = ti
            } else {
                run.stillStart = null
            }
            if (run.fired == null) {
                if ((ti - run.start) / 1000.0 >= st.longS) run.fired = ti to LONG
                else if (run.stillStart != null && (ti - run.stillStart!!) / 1000.0 >= st.stillS) run.fired = ti to STILL
            }
        }
        close(run, run?.last)
        return out
    }

    /** 맥박 신호 소실 후보. */
    fun pulseLoss(rows: List<RawRow>, sig: DaySignals, intervals: List<Interval>, sd10: Bins,
                  st: MonitorSettings = MonitorSettings()): List<MonitorEvent> {
        if (rows.isEmpty()) return emptyList()
        val ev = (sig.hr.filter { it.usable }.map { it.t } + sig.beats.filter { it.valid }.map { it.t }).toSortedSet().toLongArray()
        if (ev.isEmpty()) return emptyList()
        val off = sig.hr.filter { it.status == OFF_BODY_STATUS }.map { it.t }.sorted().toLongArray()
        val accSec = rows.filter { it.hasAnyAcc }.map { Math.floorDiv(it.t, 1000L) * 1000L }.toHashSet()
        val sensorT = rows.filter { !it.accX.isNaN() || !it.ppgGreen.isNaN() || !it.hr.isNaN() || !it.hrStatus.isNaN() }
            .map { it.t }.sorted()
        val dataEnd = sensorT.lastOrNull()
        val silences = ArrayList<Pair<Long, Long>>()
        for (i in 1 until sensorT.size) if ((sensorT[i] - sensorT[i - 1]) / 1000.0 > st.maxSilenceS) silences.add(sensorT[i - 1] to sensorT[i])
        val spo2 = intervals.filter { it.segment == Segment.SPO2 }.map { it.start to it.end }
        val need = minOf(st.pulseMeasuredS, st.pulseWallS)

        val gaps = ArrayList<Triple<Long, Long, Boolean>>()
        for (i in 1 until ev.size) gaps.add(Triple(ev[i - 1], ev[i], true))
        if (dataEnd != null && dataEnd > ev.last()) gaps.add(Triple(ev.last(), dataEnd, false))
        val out = ArrayList<MonitorEvent>()
        for ((a, b, closed) in gaps) {
            if ((b - a) / 1000.0 < need) continue
            if (off.isNotEmpty() && offBetween(off, a, b)) continue
            for ((pa, pb, pc) in splitAtSilences(a, b, closed, silences)) {
                piece(pa, pb, pc, accSec, spo2, sd10, intervals, st)?.let { out.add(it) }
            }
        }
        return out
    }

    private fun splitAtSilences(a: Long, b: Long, closed: Boolean, silences: List<Pair<Long, Long>>): List<Triple<Long, Long, Boolean>> {
        val pieces = ArrayList<Triple<Long, Long, Boolean>>()
        var cur = a
        for ((s0, s1) in silences) {
            if (s1 <= a || s0 >= b) continue
            if (s0 > cur) pieces.add(Triple(cur, s0, true))
            cur = maxOf(cur, s1)
        }
        if (cur < b) pieces.add(Triple(cur, b, closed))
        return pieces
    }

    private fun piece(a: Long, b: Long, closed: Boolean, accSec: Set<Long>, spo2: List<Pair<Long, Long>>, sd10: Bins,
                      intervals: List<Interval>, st: MonitorSettings): MonitorEvent? {
        if ((b - a) / 1000.0 < minOf(st.pulseMeasuredS, st.pulseWallS)) return null
        val first = Math.floorDiv(a, 1000L) * 1000L + 1000L
        val lastSec = Math.floorDiv(b, 1000L) * 1000L
        if (lastSec < first) return null
        var measured = 0
        var wall = 0
        var s = first
        while (s <= lastSec) {
            val inSpo2 = spo2.any { (s0, s1) -> s > s0 && s <= s1 }
            if (!inSpo2) {
                wall++
                if (s in accSec) measured++
            }
            if (measured >= st.pulseMeasuredS || wall >= st.pulseWallS) {
                if (s >= b && closed) return null
                val acc = sd10.medianIn(a, s)
                if (!(acc < st.stillSd)) return null
                val rule = if (measured >= st.pulseMeasuredS) MEASURED else WALL
                return MonitorEvent(PULSE_LOSS, rule, a, s, if (closed) b else null, segmentAt(s, intervals), Double.NaN,
                    Double.NaN, measured.toDouble(), wall.toDouble(), acc)
            }
            s += 1000L
        }
        return null
    }

    /**
     * 하루 상시 감시 후보 (최소 안전선 + 맥박 신호 소실), 후보 시각 순. minuteGrades: 1분 요약의 활동 등급.
     * acc10: 이미 구한 10초 가속도 SD (Python monitor_events 의 sd10). 주지 않으면 여기서 구한다.
     */
    fun events(rows: List<RawRow>, sig: DaySignals, birthYear: Int?, minuteGrades: Map<Long, Int>, intervals: List<Interval>,
               accel: AccelSettings = AccelSettings(), st: MonitorSettings = MonitorSettings.from(accel),
               acc10: Bins? = null): List<MonitorEvent> {
        if (rows.isEmpty()) return emptyList()
        val sd10 = acc10 ?: accStdBins(rows, accel.binS, accel.minSamples)
        return (minSafetyLine(sig.hr, birthYear, minuteGrades, intervals, sd10, st) + pulseLoss(rows, sig, intervals, sd10, st))
            .sortedBy { it.firedAt }
    }
}
