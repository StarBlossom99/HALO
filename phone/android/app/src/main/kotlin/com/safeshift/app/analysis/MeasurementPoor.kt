package com.safeshift.app.analysis

/*
 * 연속 품질 보류 → 측정 불량(MEASUREMENT_POOR) (Python Analysis/anomaly/measurement_poor.py, step-plan 13단계 6-1번).
 * 2번째 연속 품질 보류 → 착용 안내(GUIDE), 3번째 → 열림(OPEN). 판정 휴식이 품질을 통과하거나 '다시 착용 1분'이면 닫힘(CLOSE).
 * 근무일마다 새로 센다(임시, 팀 확인 필요).
 */

data class PoorSettings(
    val guideAfter: Int = 2,
    val openAfter: Int = 3,
    val rewearWindowS: Double = 60.0,
    val rewearValidRatio: Double = 0.7,
    val rewearMinBeats: Int = 40,
)

data class PoorEvent(val at: Long, val action: String, val restNo: Int?, val streak: Int, val why: String)

object MeasurementPoor {
    const val GUIDE = "GUIDE"
    const val OPEN = "OPEN"
    const val CLOSE = "CLOSE"
    const val CLOSE_REST = "판정 휴식 품질 통과"
    const val CLOSE_REWEAR = "다시 착용 1분 유효 IBI"
    const val CLOSE_DAY_END = "근무 종료"

    /** 휴식의 판정 시각: 채점 구간 끝. 회복 시작을 못 찾았으면 휴식 시각 T. */
    fun decidedAt(r: RecoveryEvent): Long {
        val start = r.recoveryStart
        return if (start != null && !r.scoredS.isNaN()) start + Math.round(r.scoredS * 1000) else r.restTime
    }

    fun isQualityHold(r: RecoveryEvent) = r.verdict == Verdict.HOLD && r.holdReason in setOf(Verdict.HOLD_CONTACT, Verdict.HOLD_IRREGULAR)

    /** after 뒤 '다시 차고 1분 동안 유효 IBI 70%'를 처음 채운 시각 (before 전까지). 없으면 null. */
    fun rewearTime(beats: List<Beat>, after: Long, before: Long?, st: PoorSettings = PoorSettings()): Long? {
        val b = beats.filter { it.t > after && (before == null || it.t < before) }.sortedBy { it.t }
        if (b.isEmpty()) return null
        val win = secMs(st.rewearWindowS)
        var lo = 0
        var valid = 0
        for (i in b.indices) {
            if (b[i].valid) valid++
            while (b[lo].t <= b[i].t - win) { if (b[lo].valid) valid--; lo++ }
            val n = i - lo + 1
            if (n >= st.rewearMinBeats && valid.toDouble() / n >= st.rewearValidRatio && b[i].t >= after + win) return b[i].t
        }
        return null
    }

    /** 한 근무일 휴식 요약 → 착용 안내·측정 불량 열림·닫힘. dayEnd 는 근무 종료(마지막 기록) 시각. */
    fun events(events: List<RecoveryEvent>, beats: List<Beat>, dayEnd: Long?, st: PoorSettings = PoorSettings()): List<PoorEvent> {
        val out = ArrayList<PoorEvent>()
        if (events.isEmpty()) return out
        var streak = 0
        var opened: Long? = null
        for (r in events.sortedBy { it.restTime }) {
            val at = decidedAt(r)
            if (opened != null) {
                val t = rewearTime(beats, opened, at, st)
                if (t != null) {
                    streak = 0; opened = null
                    out.add(PoorEvent(t, CLOSE, null, streak, CLOSE_REWEAR))
                }
            }
            if (isQualityHold(r)) {
                streak++
                if (streak == st.guideAfter) out.add(PoorEvent(at, GUIDE, r.restNo, streak, r.holdReason))
                if (streak >= st.openAfter && opened == null) {
                    opened = at
                    out.add(PoorEvent(at, OPEN, r.restNo, streak, r.holdReason))
                }
            } else if (r.judgeable) {
                streak = 0
                if (opened != null) {
                    opened = null
                    out.add(PoorEvent(at, CLOSE, r.restNo, streak, CLOSE_REST))
                }
            }
        }
        if (opened != null) {
            val t = rewearTime(beats, opened, dayEnd, st)
            streak = 0
            if (t != null) out.add(PoorEvent(t, CLOSE, null, streak, CLOSE_REWEAR))
            else out.add(PoorEvent(dayEnd ?: opened, CLOSE, null, streak, CLOSE_DAY_END))
        }
        return out
    }
}
