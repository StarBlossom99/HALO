package com.safeshift.app

import com.safeshift.app.analysis.Monitor
import com.safeshift.app.analysis.MonitorEvent
import com.safeshift.app.analysis.RecoveryEvent
import com.safeshift.app.analysis.Schedule
import com.safeshift.app.analysis.Segment
import com.safeshift.app.analysis.Verdict
import com.safeshift.app.analysis.WallClock
import org.json.JSONObject

/**
 * 분석 실행기([AnalysisRunner])가 언제 무엇을 할지 정하는 규칙(13단계 연결 3단계). Android API 를 쓰지 않아 JVM 단위 테스트로 검사한다.
 *
 * - 근무 중: 휴식 창(T − 2분 ~ T + 7분)이 끝나고 [DATA_DELAY_MS]가 지날 때마다 그날을 처음부터 다시 분석한다([dueRests]).
 * - 근무 종료 뒤: `work_events`의 다음 기록으로 끝을 정하고([ending]), 끝나고 [DATA_DELAY_MS]가 지나면 확정한다.
 *   서버가 근무 시작을 거절했으면(`WORK_START_REJECTED`) 근무가 아니므로 버린다.
 * - 알림(5단계): 아직 알리지 않은 회복 판정 후보·상시 감시 사건을 생긴 순서대로 하나씩 상태 엔진의 10초 취소 흐름에 올린다
 *   ([planAlerts]). 사건마다 한 번만 올리고 결과(`RAISED`·`BLOCKED: 이유`·`STALE`)를 남긴다.
 */
object AnalysisRules {
    /**
     * 워치 값이 폰에 늦게 오는 만큼 기다리는 여유. 화면이 꺼진 워치는 값을 묶어 보내고(CLAUDE.md "Sensor SDK 참고 사항"),
     * 폰은 저장한 묶음만 ACK한다. 끊겼다 이어지면 더 늦게 오는데, 그 값은 다음 분석이나 근무 종료 확정 때 들어간다.
     */
    const val DATA_DELAY_MS = 2 * 60_000L

    /** 근무 최대 길이. 폰 하루 시간표·분석기 시간표가 근무 시작 + 12시간까지만 다룬다([DayPlan.HORIZON_MIN]). */
    const val MAX_SHIFT_MS = DayPlan.HORIZON_MIN * 60_000L

    /**
     * 분석기 시각 [startWall]에 시작한 근무(작업 [workMin]·휴식 [restMin]분)에서 [nowWall]까지 휴식 창이 끝나고 [delayMs]가 지난
     * 휴식 수. 이 수가 늘면 다시 분석한다. 시간표 값이 분석기 범위 밖이면(작업 30분 미만 등) 예외다.
     */
    fun dueRests(startWall: Long, workMin: Int, restMin: Int, nowWall: Long, delayMs: Long = DATA_DELAY_MS): Int =
        Schedule.day(startWall, workMin, restMin).count { it.segment == Segment.REST_WINDOW && it.end + delayMs <= nowWall }

    /** 근무가 끝났는지. */
    sealed interface Ending {
        /** 아직 근무 중. */
        data object Ongoing : Ending

        /** 서버가 근무 시작을 거절했다. 근무가 아니므로 분석 기록을 버린다. */
        data object Rejected : Ending

        /** [endEpoch](폰 epoch ms)에 끝났다. 근무 시작 + [MAX_SHIFT_MS]를 넘지 않는다. */
        data class Ended(val endEpoch: Long) : Ending
    }

    /**
     * [startEpoch]에 시작한 근무가 끝났는지 `work_events`([events], 오래된 것부터 (종류, 시각))로 정한다. 그 근무 시작 뒤의 첫
     * 근무 종료·거절·다음 근무 시작이 끝이다. 끝 기록이 없으면 지금 진행 중인 근무([active])이고 12시간 안이면 근무 중이고,
     * 아니면(시간표가 지워졌거나 12시간이 지남) 지금 또는 12시간 중 이른 때 끝난 것으로 본다.
     */
    fun ending(startEpoch: Long, events: List<Pair<WorkEventType, Long>>, active: Boolean, now: Long): Ending {
        val cap = startEpoch + MAX_SHIFT_MS
        val i = events.indexOfFirst { it.first == WorkEventType.WORK_START && it.second == startEpoch }
        val next = if (i < 0) null else events.subList(i + 1, events.size).firstOrNull {
            it.first == WorkEventType.WORK_END || it.first == WorkEventType.WORK_START_REJECTED || it.first == WorkEventType.WORK_START
        }
        return when {
            next?.first == WorkEventType.WORK_START_REJECTED -> Ending.Rejected
            next != null -> Ending.Ended(minOf(next.second, cap))
            active && now < cap -> Ending.Ongoing
            else -> Ending.Ended(minOf(now, cap))
        }
    }

    // ------------------------------------------------------------ 알림(5단계)

    /** 알림 처리 결과(`analysis.db`의 `alert_result`). 상태 엔진에 올렸다. */
    const val RESULT_RAISED = "RAISED"

    /** 생긴 지 [STALE_MS]가 지나서야 찾았거나(앱이 꺼져 있었음) 근무가 끝나 알리지 않았다. */
    const val RESULT_STALE = "STALE"

    /** 상태 엔진이 막았다([CancelRules.raiseBlock]의 이유: 사유가 이미 열림·취소 직후 3분·근무 밖 등). 다시 올리지 않는다. */
    fun blocked(reason: String): String = "BLOCKED: $reason"

    /**
     * 이보다 오래된 후보는 알리지 않는다. 회복 판정은 휴식 창이 끝나고 2분 뒤, 상시 감시는 발생 뒤 1분 안에 찾으므로 보통은 바로
     * 올린다. 앱이 꺼져 있다가 나중에 찾은 후보를 한참 늦게 울리지 않으려는 것이다(그 사이 일은 관리자가 따로 알 수 없음).
     */
    const val STALE_MS = 10 * 60_000L

    /** 회복 판정 후보를 상태 엔진에 올릴 때의 출처(`local_alerts.source`). 상시 감시는 사건 종류(MIN_SAFETY·PULSE_LOSS)를 쓴다. */
    const val SOURCE_RECOVERY = "RECOVERY"

    /** 알릴 것 하나. [at]은 생긴 시각(분석기 시각): 회복 판정은 휴식 창 끝(T + 7분), 상시 감시는 발생 시각. */
    sealed interface AlertItem {
        val at: Long
        val source: String

        data class Recovery(val event: RecoveryEvent) : AlertItem {
            override val at: Long get() = event.restTime + DayPlan.WINDOW_AFTER_MIN * 60_000L
            override val source: String get() = SOURCE_RECOVERY
        }

        data class Watch(val event: MonitorEvent) : AlertItem {
            override val at: Long get() = event.firedAt
            override val source: String get() = event.kind
        }
    }

    /** 지금 할 일: 알리지 않고 '지남'으로 남길 것들과, 다음에 올릴 것 하나. */
    class AlertPlan(val stale: List<AlertItem>, val next: AlertItem?)

    /**
     * 아직 알리지 않은 회복 판정 후보 [candidates](판정 '후보')와 상시 감시 사건 [monitor]를 생긴 순서로 늘어놓고, 분석기 시각 [nowWall]
     * 기준 [STALE_MS]보다 오래된 것은 '지남'으로, 나머지 중 가장 이른 것을 다음에 올릴 것으로 정한다. 한 번에 하나만 올리는 것은
     * 상태 엔진이 취소를 기다리는 알림을 하나만 두기 때문이다(그동안 온 것은 그 결과에 따라 막히거나 다음에 올라감).
     */
    fun planAlerts(candidates: List<RecoveryEvent>, monitor: List<MonitorEvent>, nowWall: Long): AlertPlan {
        val items = (candidates.filter { it.verdict == Verdict.CANDIDATE }.map { AlertItem.Recovery(it) } + monitor.map { AlertItem.Watch(it) })
            .sortedBy { it.at }
        val (stale, fresh) = items.partition { nowWall - it.at > STALE_MS }
        return AlertPlan(stale, fresh.firstOrNull())
    }

    /**
     * 상태 엔진이 [item]을 [reason]으로 막았을 때 버리지 않고 다음 주기에 다시 올릴지(PR #132 리뷰 3). 상시 감시 사건(최소 안전선·맥박
     * 신호 소실)은 잠깐 막힌 경우(다른 알림이 취소를 기다림, 취소 직후 3분)에 다시 올린다. 작업자가 오알림을 취소한 직후 생긴 실제 사건이
     * 관리자에게 끝내 가지 않는 일을 막으려는 것이다. 생긴 지 [STALE_MS]가 지나면 '지남'이 된다. 회복 판정 후보는 휴식마다 다시 나오므로 버린다.
     */
    fun retriesAfterBlock(item: AlertItem, reason: String): Boolean = item is AlertItem.Watch && CancelRules.isTemporaryBlock(reason)

    /**
     * 착용 안내(측정 불량 2번째 보류)가 생긴 시각: 그 휴식의 휴식 창 끝(T + 7분, [restTimes]: 휴식 번호 → T)과 판정 시각 중 늦은 쪽.
     * 회복 판정 후보와 같은 기준이다. 휴식을 모르면 판정 시각(PR #132 리뷰 2).
     */
    fun poorGuideAt(e: com.safeshift.app.analysis.PoorEvent, restTimes: Map<Int, Long>): Long {
        val t = e.restNo?.let { restTimes[it] } ?: return e.at
        return maxOf(e.at, t + DayPlan.WINDOW_AFTER_MIN * 60_000L)
    }

    /** 휴식 요약 `alerted`: 올린 알림을 작업자가 취소했으면 '취소', 아니면 '알림'. 올리지 못했으면(막힘·지남) '없음'. */
    fun alertedOf(result: String?, state: CancelRules.State?): String = when {
        result != RESULT_RAISED -> Verdict.ALERT_NONE
        state == CancelRules.State.CANCELLED_BY_WORKER -> Verdict.ALERT_CANCELLED
        else -> Verdict.ALERT_SENT
    }

    /**
     * 상시 감시 사건 [kind]의 알림을 작업자가 '괜찮아요'로 취소해, 그 근무를 학습에서 빼는 이유로 치지 않는지(2026-12-01).
     * 맥박 신호 소실만 해당한다: 심정지를 잡으려는 안전선이라 60초 그대로 울리되, 작업자가 취소했으면 맥박이 있었던 것(신호만
     * 끊김)이므로 그날 휴식을 버리지 않는다. 최소 안전선은 심박이 실제로 높았던 것이라 취소해도 뺀다. 관리자에게 간 알림
     * (마감 뒤 취소 포함)·올리지 못한 사건도 뺀다.
     */
    fun cancelKeepsLearning(kind: String, result: String?, state: CancelRules.State?): Boolean =
        kind == Monitor.PULSE_LOSS && alertedOf(result, state) == Verdict.ALERT_CANCELLED

    /** 맥박 신호 소실 알림이 아직 10초 취소 창 안이면 근무 확정을 근무 끝에서 이만큼까지 미룬다([waitForPendingCancel]). */
    const val PENDING_CANCEL_WAIT_MS = 10 * 60_000L

    /**
     * 근무 확정을 미룰지(PR #237 리뷰 1). 확정한 근무는 다시 계산하지 않으므로, 이 근무의 맥박 신호 소실 알림 중 아직 취소 창
     * 안([CancelRules.State.PENDING])인 것이 있으면 작업자가 취소할 수 있게 기다린다. [pendingStates]는 그 근무에서 올린
     * 맥박 신호 소실 알림들의 지금 상태. 앱이 죽어 PENDING 으로 남는 경우를 막으려고 근무 끝 + [PENDING_CANCEL_WAIT_MS] 뒤에는
     * 기다리지 않는다.
     */
    fun waitForPendingCancel(pendingStates: List<CancelRules.State?>, now: Long, endEpoch: Long): Boolean =
        pendingStates.any { it == CancelRules.State.PENDING } && now < endEpoch + PENDING_CANCEL_WAIT_MS

    /**
     * 다시 분석해 찾은 상시 감시 사건 [e]가 작업자가 취소한 사건([cancelled], [cancelKeepsLearning]을 통과한 기록) 중 하나와
     * 같은 사건인지([LiveMonitor.sameIncident]). 같으면 그 근무를 '알림 난 근무'로 세지 않는다.
     */
    fun cancelledIncident(e: MonitorEvent, cancelled: List<MonitorEvent>): Boolean =
        e.kind == Monitor.PULSE_LOSS && cancelled.any { com.safeshift.app.analysis.LiveMonitor.sameIncident(it, e) }

    /** SOS를 [startEpoch]~[endEpoch] 근무 중에 눌렀는지(그날 휴식은 개인 기준선 학습에서 뺀다, step-plan 13단계 6번). */
    fun sosInShift(sosOpenedAt: Long?, startEpoch: Long, endEpoch: Long): Boolean =
        sosOpenedAt != null && sosOpenedAt in startEpoch..endEpoch

    /**
     * 판정 근거 JSON(`local_alerts.evidence`). 폰에만 남고 서버로 보내지 않는다. 시각은 분석기 시각 글자, 값이 없으면 null.
     * 회복 판정은 걸린 규칙과 지표, 상시 감시는 규칙·시각·기준·최고 심박이다.
     */
    fun evidence(item: AlertItem): String {
        fun num(x: Double): Any = if (x.isNaN() || x.isInfinite()) JSONObject.NULL else x
        val o = JSONObject().put("type", item.source)
        when (item) {
            is AlertItem.Recovery -> {
                val e = item.event
                o.put("restNo", e.restNo).put("restTime", WallClock.iso(e.restTime)).put("slot", e.slot)
                    .put("triggers", e.triggers).put("ifCaution", e.ifCaution).put("notes", e.notes)
                    .put("frac1min", num(e.frac1min)).put("frac3min", num(e.frac3min)).put("rmssdRatio", num(e.rmssdRatio))
                    .put("mahalD2", num(e.mahalD2)).put("departureHrrPct", num(e.departureHrrPct))
            }
            is AlertItem.Watch -> {
                val e = item.event
                o.put("rule", e.rule).put("start", WallClock.iso(e.start)).put("firedAt", WallClock.iso(e.firedAt))
                    .put("segment", e.segment)
                if (e.kind == Monitor.MIN_SAFETY) o.put("threshold", num(e.threshold)).put("hrPeak", num(e.hrPeak))
                else o.put("measuredS", num(e.measuredS)).put("wallS", num(e.wallS))
            }
        }
        return o.toString()
    }
}
