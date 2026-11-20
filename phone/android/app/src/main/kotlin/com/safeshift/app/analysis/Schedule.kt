package com.safeshift.app.analysis

import kotlin.math.max
import kotlin.math.min

/*
 * 측정 모드(segment)·시간대 칸(slot) 구간 (Python Analysis/anomaly/schedule.py day_schedule).
 * 구간 경계는 폰 DayPlan.kt 와 같다. 폰은 마지막에 센서 없는 'end' 구간을 붙이지만 여기서는 넣지 않는다.
 */

object Segment {
    const val BASELINE = "BASELINE"
    const val WORK = "WORK"
    const val REST_WINDOW = "REST_WINDOW"
    const val SPO2 = "SPO2"
    const val REST_LATE = "REST_LATE"
    const val LUNCH = "LUNCH"
}

object Slot {
    const val AM = "AM"
    const val POST_LUNCH = "POST_LUNCH"
    const val PM = "PM"
    val ALL = listOf(AM, POST_LUNCH, PM)
}

/** [start, end) 구간. restAt 은 휴식 창의 휴식 시각 T (그 밖은 null). */
data class Interval(val start: Long, val end: Long, val segment: String, val slot: String = "", val restAt: Long? = null)

data class ScheduleSettings(
    val baselineS: Int = 120,
    val lunchAfterMin: Int = 240,
    val lunchMin: Int = 60,
    val windowBeforeS: Int = 120,
    val windowAfterS: Int = 420,
    val spo2S: Int = 45,
    val horizonMin: Int = 12 * 60,
)

object Schedule {
    private const val MIN = 60_000L

    /** 근무 시작 시각과 작업 n·휴식 m(분)으로 하루 구간 목록. 시간 순서이고 겹치지 않는다. */
    fun day(shiftStart: Long, workMin: Int = 50, restMin: Int = 10, shiftEnd: Long? = null,
            st: ScheduleSettings = ScheduleSettings()): List<Interval> {
        val s = shiftStart
        val n = workMin * MIN
        val m = restMin * MIN
        val wb = st.windowBeforeS * 1000L
        val wa = st.windowAfterS * 1000L
        val base = st.baselineS * 1000L
        val spo2 = st.spo2S * 1000L
        require(m >= wa + spo2) { "휴식 ${restMin}분이 휴식 창 뒤쪽 + SpO2 보다 짧음 (m 은 10~30분)" }
        require(n >= wb + base) { "작업 ${workMin}분이 시작 기준선 + 휴식 창 앞쪽보다 짧음 (n 은 30~110분)" }
        var end = s + st.horizonMin * MIN
        if (shiftEnd != null) {
            require(shiftEnd > s) { "근무 종료가 근무 시작보다 늦어야 함 (야간 근무는 다루지 않음)" }
            require(shiftEnd <= end) { "근무가 ${st.horizonMin / 60}시간을 넘음 (폰 DayPlan 은 근무 시작 + ${st.horizonMin / 60}시간까지만 측정)" }
            end = shiftEnd
        }
        val lunchStart = s + st.lunchAfterMin * MIN
        val lunchEnd = lunchStart + st.lunchMin * MIN
        val out = ArrayList<Interval>()

        fun add(a0: Long, b0: Long, seg: String, slot: String, restAt: Long? = null) {
            val a = max(a0, s)
            val b = min(b0, end)
            if (b > a) out.add(Interval(a, b, seg, slot, restAt))
        }

        fun rest(t: Long, lateEnd: Long, slot: String) {
            add(t - wb, t + wa, Segment.REST_WINDOW, slot, t)
            add(t + wa, min(t + wa + spo2, lateEnd), Segment.SPO2, slot)
            add(t + wa + spo2, lateEnd, Segment.REST_LATE, slot)
        }

        add(s, s + base, Segment.BASELINE, Slot.AM)
        var cur = s + base
        var t = s + n
        while (t + wa <= lunchStart) {
            val lateEnd = min(t + m, lunchStart)
            add(cur, t - wb, Segment.WORK, Slot.AM)
            rest(t, lateEnd, Slot.AM)
            cur = lateEnd
            t = lateEnd + n
        }
        add(cur, lunchStart, Segment.WORK, Slot.AM)
        add(lunchStart, lunchEnd, Segment.LUNCH, "")

        cur = lunchEnd
        t = lunchEnd + n
        var slot = Slot.POST_LUNCH
        while (t - wb < end) {
            add(cur, t - wb, Segment.WORK, slot)
            rest(t, t + m, slot)
            cur = t + m
            t = t + m + n
            slot = Slot.PM
        }
        add(cur, end, Segment.WORK, slot)
        return out
    }

    fun restTimes(intervals: List<Interval>): List<Long> =
        intervals.filter { it.segment == Segment.REST_WINDOW && it.restAt != null }.map { it.restAt!! }
}
