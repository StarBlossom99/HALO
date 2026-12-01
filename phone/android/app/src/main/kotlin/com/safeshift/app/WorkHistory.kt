package com.safeshift.app

import android.content.Context
import com.safeshift.app.analysis.WallClock

/**
 * 작업자 '내 기록'의 지난 근무와 반응 속도 검사(2026-12-01). 근무 시작 체크인(`status.db` `daily_surveys`·`pvt_results`)과
 * 휴식별 회복 판정(`analysis.db` `recovery_events`)을 근무 시작 시각으로 묶어 Flutter 화면에 넘긴다.
 *
 * 폰 DB를 읽기만 하고 서버로 보내지 않는다(설문·생체 값은 폰에만 둔다, CLAUDE.md). 새 테이블이 없으므로 동의 철회 때 지우는
 * 목록은 그대로다(읽는 테이블은 모두 이미 지움).
 */
object WorkHistory {
    /** 근무 기록 한 줄(`work_events`의 근무 시작·종료·거절). */
    data class Event(val id: Long, val type: WorkEventType, val at: Long)

    /** 근무 한 번. [endAt]은 근무 종료 시각이고, 끝내지 않고 다음 근무를 시작했으면(앱이 죽었던 경우) null이다. */
    data class Shift(val eventId: Long, val startAt: Long, val endAt: Long?, val ongoing: Boolean)

    /** 근무 시작 체크인. [sleepMinutes]는 고른 블록의 대표값(분), [fatigue]·[stress]는 1 낮음, 2 보통, 3 높음. */
    data class Checkin(
        val zoneName: String?,
        val sleepMinutes: Int,
        val fatigue: Int,
        val stress: Int,
        val symptomsJson: String,
        val symptomNote: String?,
        val pvtMeanMs: Int?,
    )

    /**
     * 휴식 하나의 회복 판정. [restTime]은 분석기 시각(현지 벽시계를 UTC로 본 ms)의 휴식 예정 시각 T, [verdict]는
     * [com.safeshift.app.analysis.Verdict] 값(아직 판정 전이면 빈 글자), [frac3min]은 3분 회복 분율(0~1, 못 구했으면 null).
     */
    data class Rest(
        val restNo: Int,
        val restTime: Long?,
        val verdict: String,
        val holdReason: String?,
        val frac3min: Double?,
        val alerted: String?,
        val alertResult: String?,
    )

    /**
     * 근무 기록(id 순)을 근무 한 번씩으로 묶어 새것부터 돌려준다. 근무 시작 뒤 첫 근무 종료가 그 근무의 끝이고, 서버가
     * 거절한 근무 시작(바로 뒤 `WORK_START_REJECTED`)은 근무가 아니었으므로 뺀다. 끝 없이 다음 근무 시작이 오면 끝 시각을
     * 모르는 지난 근무로, 마지막 근무 시작 뒤에 아무것도 없으면 지금 근무 중으로 본다.
     */
    fun pairShifts(events: List<Event>): List<Shift> {
        val out = mutableListOf<Shift>()
        var open: Event? = null
        for (e in events) {
            when (e.type) {
                WorkEventType.WORK_START -> {
                    open?.let { out.add(Shift(it.id, it.at, null, ongoing = false)) }
                    open = e
                }
                WorkEventType.WORK_END -> {
                    open?.let { out.add(Shift(it.id, it.at, e.at, ongoing = false)) }
                    open = null
                }
                WorkEventType.WORK_START_REJECTED -> open = null
                else -> Unit
            }
        }
        open?.let { out.add(Shift(it.id, it.at, null, ongoing = true)) }
        return out.asReversed()
    }

    /** 분석기 시각 [t]를 "HH:mm"으로. */
    fun clock(t: Long): String = WallClock.of(t).let { "%02d:%02d".format(it.hour, it.minute) }

    /** 휴식 하나를 Flutter로 넘길 Map으로. */
    fun restMap(r: Rest): Map<String, Any?> = mapOf(
        "restNo" to r.restNo,
        "clock" to r.restTime?.let(::clock),
        "verdict" to r.verdict,
        "holdReason" to r.holdReason,
        "frac3min" to r.frac3min,
        "alerted" to r.alerted,
        "alertResult" to r.alertResult,
    )

    /**
     * [userId] 작업자의 최근 근무 [limit]개(새것부터, 근무 중인 것 포함)와 최근 반응 검사 [limit]개. 근무마다 체크인과 휴식별
     * 판정을 붙인다. DB 스레드(화면 스레드가 아님)에서 부른다.
     */
    fun read(context: Context, userId: Long, limit: Int): Map<String, Any?> {
        val shifts = pairShifts(StatusStore.shiftEvents(context, userId)).take(limit)
        val checkins = StatusStore.checkins(context, userId, shifts.map { it.eventId })
        val rests = AnalysisStore.restViews(context, userId, shifts.map { it.startAt })
        return mapOf(
            "shifts" to shifts.map { s ->
                val c = checkins[s.eventId]
                mapOf(
                    "startAt" to s.startAt,
                    "endAt" to s.endAt,
                    "ongoing" to s.ongoing,
                    "checkin" to c?.let {
                        mapOf(
                            "zoneName" to it.zoneName,
                            "sleepMinutes" to it.sleepMinutes,
                            "fatigue" to it.fatigue,
                            "stress" to it.stress,
                            "symptoms" to it.symptomsJson,
                            "symptomNote" to it.symptomNote,
                            "pvtMeanMs" to it.pvtMeanMs,
                        )
                    },
                    "rests" to rests[s.startAt].orEmpty().map(::restMap),
                )
            },
            "reactions" to StatusStore.recentPvt(context, userId, limit).map { (at, mean) -> mapOf("at" to at, "meanMs" to mean) },
        )
    }
}
