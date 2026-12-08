package com.safeshift.app.analysis

/*
 * 상시 감시: 최소 안전선(180 − 나이)·맥박 신호 소실 (Python Analysis/anomaly/monitor.py).
 * 개인 기준선·학습 기간과 상관없이 근무 중 모든 모드에서 돈다. 후보는 VITAL_ANOMALY(워치 10초 취소)로 보내고
 * 판정 근거(rule)로 회복 판정과 구분한다. 규칙과 임시값의 근거는 Python 쪽 맨 위 설명.
 */

data class MonitorSettings(
    val hrCeilingBase: Int = 180,
    val longS: Double = 300.0,
    val stillS: Double = 60.0,
    val stillGrades: Set<Int> = setOf(0, 1),
    val maxGapS: Double = 60.0,
    val pulseMeasuredS: Double = 60.0,
    val pulseWallS: Double = 90.0,
    val stillSd: Double = 60.0,
    val maxSilenceS: Double = 30.0,
    /** 맥박 소실 다시 보기: 마지막 움직임 뒤 실제로 있어야 하는 10초 가속도 칸 (2026-12-08, 6칸 중 5칸). */
    val pulseRecheckBins: Int = 5,
    val binS: Int = 10,
) {
    companion object {
        /** stillSd 를 1분 요약 활동 등급의 정지 경계와, binS 를 가속도 칸 길이와 같게. */
        fun from(accel: AccelSettings) = MonitorSettings(stillSd = accel.gradeEdges.first, binS = accel.binS)
    }
}

/** 후보 1건. kind MIN_SAFETY / PULSE_LOSS, rule LONG / STILL / MEASURED / WALL / RECHECK. */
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
    const val RECHECK = "RECHECK"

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

    /** 맥박 소실을 볼 하루(또는 구간) 재료: 유효 HR·박동 시각, 미착용 시각, 가속도가 든 초, 센서 줄이 오래 없는 곳, 마지막 센서 줄. */
    private class PulseGaps(val ev: LongArray, val off: LongArray, val accSec: Set<Long>,
                            val silences: List<Pair<Long, Long>>, val dataEnd: Long?)

    /**
     * [anchor]: 근무 중 감시(LiveMonitor)가 앞 분에서 넘겨 받은 셈 시작([pulseCarry]). 구간 첫 유효 값보다 앞이면 유효 값처럼
     * 맨 앞에 넣어, 구간(최근 15분) 앞에서 시작한 간격도 하루 분석과 같은 시작 시각으로 본다. 유효 값이 없으면 null.
     */
    private fun pulseGaps(rows: List<RawRow>, sig: DaySignals, st: MonitorSettings, anchor: Long?): PulseGaps? {
        val valid = (sig.hr.filter { it.usable }.map { it.t } + sig.beats.filter { it.valid }.map { it.t }).toSortedSet()
        if (anchor != null && (valid.isEmpty() || anchor < valid.first())) valid.add(anchor)
        if (valid.isEmpty()) return null
        val off = sig.hr.filter { it.status == OFF_BODY_STATUS }.map { it.t }.sorted().toLongArray()
        val accSec = rows.filter { it.hasAnyAcc }.map { Math.floorDiv(it.t, 1000L) * 1000L }.toHashSet()
        val sensorT = rows.filter { !it.accX.isNaN() || !it.ppgGreen.isNaN() || !it.hr.isNaN() || !it.hrStatus.isNaN() }
            .map { it.t }.sorted()
        val silences = ArrayList<Pair<Long, Long>>()
        for (i in 1 until sensorT.size) if ((sensorT[i] - sensorT[i - 1]) / 1000.0 > st.maxSilenceS) silences.add(sensorT[i - 1] to sensorT[i])
        return PulseGaps(valid.toLongArray(), off, accSec, silences, sensorT.lastOrNull())
    }

    /** 맥박 신호 소실 후보. [anchor]는 [pulseGaps] 설명. */
    fun pulseLoss(rows: List<RawRow>, sig: DaySignals, intervals: List<Interval>, sd10: Bins,
                  st: MonitorSettings = MonitorSettings(), anchor: Long? = null): List<MonitorEvent> {
        if (rows.isEmpty()) return emptyList()
        val g = pulseGaps(rows, sig, st, anchor) ?: return emptyList()
        val ev = g.ev
        val spo2 = intervals.filter { it.segment == Segment.SPO2 }.map { it.start to it.end }
        val need = minOf(st.pulseMeasuredS, st.pulseWallS)

        val gaps = ArrayList<Triple<Long, Long, Boolean>>()
        for (i in 1 until ev.size) gaps.add(Triple(ev[i - 1], ev[i], true))
        if (g.dataEnd != null && g.dataEnd > ev.last()) gaps.add(Triple(ev.last(), g.dataEnd, false))
        val out = ArrayList<MonitorEvent>()
        for ((a, b, closed) in gaps) {
            if ((b - a) / 1000.0 < need) continue
            if (g.off.isNotEmpty() && offBetween(g.off, a, b)) continue
            for ((pa, pb, pc) in splitAtSilences(a, b, closed, g.silences)) {
                piece(pa, pb, pc, g.accSec, spo2, sd10, intervals, st)?.let { out.add(it) }
            }
        }
        return out
    }

    /**
     * 근무 중 감시가 다음 분에 [pulseLoss]의 anchor 로 넘길 셈 시작. 끝이 열린 마지막 간격(마지막 유효 값 ~ 마지막 센서 줄)을
     * 하루 분석처럼 센서 줄이 오래 없는 곳에서 끊었을 때 마지막 조각의 시작이다. 기록이 유효 값으로 끝나면 그 시각.
     * 열린 간격에 미착용이 있으면 null (하루 분석도 그 간격은 맥박 소실로 보지 않는다). 유효 값이 없으면 [anchor] 그대로.
     */
    fun pulseCarry(rows: List<RawRow>, sig: DaySignals, st: MonitorSettings = MonitorSettings(), anchor: Long? = null): Long? {
        val g = pulseGaps(rows, sig, st, anchor) ?: return anchor
        val last = g.ev.last()
        val end = g.dataEnd ?: return last
        if (end <= last) return last
        if (g.off.isNotEmpty() && offBetween(g.off, last, end)) return null
        return splitAtSilences(last, end, false, g.silences).lastOrNull()?.first ?: last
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
        // 초마다 SpO2 여부와 누적 잰 초·벽시계 초 (SpO2 동안은 PPG 를 꺼 HR 이 없는 게 정상이라 둘 다에서 뺀다)
        val n = ((lastSec - first) / 1000L + 1).toInt()
        val inSpo2 = BooleanArray(n)
        val measured = IntArray(n)
        val wall = IntArray(n)
        var m = 0
        var w = 0
        var k0 = -1
        for (k in 0 until n) {
            val s = first + k * 1000L
            inSpo2[k] = spo2.any { (s0, s1) -> s > s0 && s <= s1 }
            if (!inSpo2[k]) {
                w++
                if (s in accSec) m++
            }
            measured[k] = m
            wall[k] = w
            if (k0 < 0 && (m >= st.pulseMeasuredS || w >= st.pulseWallS)) k0 = k
        }
        if (k0 < 0) return null
        val fired = first + k0 * 1000L
        if (fired >= b && closed) return null
        val acc = sd10.medianIn(a, fired)
        if (acc < st.stillSd) {
            val rule = if (measured[k0] >= st.pulseMeasuredS) MEASURED else WALL
            return MonitorEvent(PULSE_LOSS, rule, a, fired, if (closed) b else null, segmentAt(fired, intervals), Double.NaN,
                Double.NaN, measured[k0].toDouble(), wall[k0].toDouble(), acc)
        }
        // 움직이고 있거나 가속도가 없어 가릴 수 없음 → 유효 값이 돌아올 때까지 다시 본다 (2026-12-08, Python _pulse_recheck)
        return recheck(a, b, closed, first, inSpo2, measured, wall, k0, sd10, intervals, st)
    }

    /**
     * 첫 검사(k0)에서 거른 조각을 그 뒤 매초 다시 본다. 시각 t 의 셈 시작 = [a, t) 안 마지막으로 움직인 10초 칸의 끝(없으면 a).
     * 그 뒤 잰 초·벽시계 초가 기준에 닿고 셈 시작 ~ t 사이 가속도 칸이 pulseRecheckBins 개 이상이면 t 에 후보.
     */
    private fun recheck(a: Long, b: Long, closed: Boolean, first: Long, inSpo2: BooleanArray, measured: IntArray, wall: IntArray,
                        k0: Int, sd10: Bins, intervals: List<Interval>, st: MonitorSettings): MonitorEvent? {
        val r = rangeOf(sd10.start, a, b)
        if (r.count() < st.pulseRecheckBins) return null
        val bt = LongArray(r.count()) { sd10.start[r.first + it] }
        val bv = DoubleArray(r.count()) { sd10.value[r.first + it] }
        val binMs = st.binS * 1000L
        var nb = 0              // 칸 시작 < t 인 칸 수
        var stillFrom = a
        for (k in k0 + 1 until inSpo2.size) {
            val t = first + k * 1000L
            if (closed && t >= b) break
            while (nb < bt.size && bt[nb] < t) {
                if (bv[nb] >= st.stillSd) stillFrom = bt[nb] + binMs
                nb++
            }
            if (inSpo2[k]) continue
            // 셈 시작까지 든 마지막 초. 움직인 칸이 막 시작됐으면 셈 시작(칸 끝)이 t 뒤라 셈이 음수가 되어 울리지 않는다
            val p = if (stillFrom < first) -1 else minOf(Math.floorDiv(stillFrom - first, 1000L), (inSpo2.size - 1).toLong()).toInt()
            val ms = measured[k] - (if (p >= 0) measured[p] else 0)
            val ws = wall[k] - (if (p >= 0) wall[p] else 0)
            val bins = nb - lowerBound(bt, stillFrom)
            if ((ms >= st.pulseMeasuredS || ws >= st.pulseWallS) && bins >= st.pulseRecheckBins) {
                return MonitorEvent(PULSE_LOSS, RECHECK, a, t, if (closed) b else null, segmentAt(t, intervals), Double.NaN,
                    Double.NaN, ms.toDouble(), ws.toDouble(), sd10.medianIn(stillFrom, t))
            }
        }
        return null
    }

    /**
     * 하루 상시 감시 후보 (최소 안전선 + 맥박 신호 소실), 후보 시각 순. minuteGrades: 1분 요약의 활동 등급.
     * acc10: 이미 구한 10초 가속도 SD (Python monitor_events 의 sd10). 주지 않으면 여기서 구한다.
     */
    fun events(rows: List<RawRow>, sig: DaySignals, birthYear: Int?, minuteGrades: Map<Long, Int>, intervals: List<Interval>,
               accel: AccelSettings = AccelSettings(), st: MonitorSettings = MonitorSettings.from(accel),
               acc10: Bins? = null, pulseAnchor: Long? = null): List<MonitorEvent> {
        if (rows.isEmpty()) return emptyList()
        val sd10 = acc10 ?: accStdBins(rows, accel.binS, accel.minSamples)
        return (minSafetyLine(sig.hr, birthYear, minuteGrades, intervals, sd10, st) + pulseLoss(rows, sig, intervals, sd10, st, pulseAnchor))
            .sortedBy { it.firedAt }
    }
}
