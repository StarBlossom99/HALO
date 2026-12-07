package com.safeshift.app

import android.content.Context
import com.safeshift.app.analysis.Baseline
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

    /**
     * 근무 한 번. [endAt]은 근무 종료 시각이고, 끝내지 않고 다음 근무를 시작했거나(앱이 죽었던 경우) 종료 없이 근무 중이 아니게
     * 됐으면(로그아웃, 12시간 지남) null이다.
     */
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
     * [com.safeshift.app.analysis.Verdict] 값(근무 시작 기준선이나 그 시간대 기준값이 없어 정상/후보를 정하지 않았으면 빈 글자.
     * 근무 중 미리보기에서도 같은 뜻이고 '아직 판정 전'이 아니다), [slowReason]은 '후보'가 된 까닭([slowReason] 함수, 아니면 null).
     * [alertKey]는 상태 엔진에 올린 알림 번호(`status.db` `local_alerts.alert_key`)이고, 알림의 지금 상태를 읽는 데 쓴다.
     */
    data class Rest(
        val restNo: Int,
        val restTime: Long?,
        val verdict: String,
        val holdReason: String?,
        val slowReason: String?,
        val alerted: String?,
        val alertResult: String?,
        val alertKey: String? = null,
    )

    /**
     * 근무 기록(id 순)을 근무 한 번씩으로 묶어 새것부터 돌려준다. 근무 시작 뒤 첫 근무 종료가 그 근무의 끝이고, 서버가
     * 거절한 근무 시작(바로 뒤 `WORK_START_REJECTED`)은 근무가 아니었으므로 뺀다. 끝 없이 다음 근무 시작이 오면 끝 시각을
     * 모르는 지난 근무로 본다. 마지막 근무 시작 뒤에 아무것도 없으면, 그 근무가 지금 진행 중인 근무([activeStart],
     * [ShiftSchedule.activeFor])이고 시작 + [AnalysisRules.MAX_SHIFT_MS] 전일 때만 근무 중이고, 아니면(종료 없이 로그아웃,
     * 12시간 지남) 끝 시각을 모르는 지난 근무다. 분석 실행기가 근무를 끝난 것으로 보는 규칙([AnalysisRules.ending])과 같다.
     */
    fun pairShifts(events: List<Event>, activeStart: Long?, now: Long): List<Shift> {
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
        open?.let { out.add(Shift(it.id, it.at, null, ongoing = it.at == activeStart && now < it.at + AnalysisRules.MAX_SHIFT_MS)) }
        return out.asReversed()
    }

    /**
     * '후보' 휴식이 왜 후보가 됐는지 화면 문구용 한 낱말로(2026-12-07, 휴식 줄 % 대신 평소와 비교한 말).
     * [triggers]는 `recovery_events.triggers`(회복 규칙·마할라노비스·추세를 ';'로), [notes]는 `notes`(항목을 "; "로)다.
     * 회복 규칙이면 notes의 "개인 기준 대비 …" 항목에서 어느 지표가 나빴는지 본다(추세 항목에도 지표 이름이 있어 그 항목만 본다).
     * 1분 회복 분율만 "hr", RMSSD 회복률만 "rmssd", 둘 다 "both", 지표를 못 찾으면 "rule". 회복 규칙이 아니면 추세 "trend",
     * 마할라노비스 "pattern". 아무것도 없으면 null.
     */
    fun slowReason(triggers: String?, notes: String?): String? {
        val hits = triggers.orEmpty().split(";").map { it.trim() }
        if (Baseline.RULE in hits) {
            val seg = notes.orEmpty().split("; ").firstOrNull { it.startsWith("개인 기준 대비") }.orEmpty()
            val hr = "frac_1min" in seg
            val rm = "rmssd_ratio" in seg
            return when {
                hr && rm -> "both"
                hr -> "hr"
                rm -> "rmssd"
                else -> "rule"
            }
        }
        if (Baseline.TREND in hits) return "trend"
        if (Baseline.MAHAL in hits) return "pattern"
        return null
    }

    /** 분석기 시각 [t]를 "HH:mm"으로. */
    fun clock(t: Long): String = WallClock.of(t).let { "%02d:%02d".format(it.hour, it.minute) }

    /**
     * 휴식 하나를 Flutter로 넘길 Map으로. [alertState]는 그 휴식 알림의 지금 상태([CancelRules.State] 이름, 알림이 없거나
     * 기록이 없으면 null)다. 휴식 요약의 `alerted`는 알림을 올린 순간 '알림'으로 적히고 1분 주기에야 '취소'로 바뀌며, 로그아웃으로
     * 만료된 알림(관리자에게 가지 않음)도 '알림'으로 남으므로 화면은 이 상태를 먼저 본다(PR #230 리뷰).
     */
    fun restMap(r: Rest, alertState: String? = null): Map<String, Any?> = mapOf(
        "restNo" to r.restNo,
        "clock" to r.restTime?.let(::clock),
        "verdict" to r.verdict,
        "holdReason" to r.holdReason,
        "slowReason" to r.slowReason,
        "alerted" to r.alerted,
        "alertResult" to r.alertResult,
        "alertState" to alertState,
    )

    /**
     * [userId] 작업자의 최근 근무 [limit]개(새것부터, 근무 중인 것 포함)와 최근 반응 검사 [limit]개. 근무마다 체크인과 휴식별
     * 판정을 붙인다. DB 스레드(화면 스레드가 아님)에서 부른다.
     */
    fun read(context: Context, userId: Long, limit: Int): Map<String, Any?> {
        val activeStart = ShiftSchedule.activeFor(context, userId)?.startMs
        val shifts = pairShifts(StatusStore.shiftEvents(context, userId), activeStart, System.currentTimeMillis()).take(limit)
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
                    "rests" to rests[s.startAt].orEmpty().map { r ->
                        restMap(r, r.alertKey?.let { StatusStore.alert(context, it)?.state?.name })
                    },
                )
            },
            "reactions" to StatusStore.recentPvt(context, userId, limit).map { (at, mean) -> mapOf("at" to at, "meanMs" to mean) },
        )
    }
}
