package com.safeshift.app

import com.safeshift.app.analysis.Schedule
import com.safeshift.app.analysis.Segment

/**
 * 분석 실행기([AnalysisRunner])가 언제 무엇을 할지 정하는 규칙(13단계 연결 3단계). Android API 를 쓰지 않아 JVM 단위 테스트로 검사한다.
 *
 * - 근무 중: 휴식 창(T − 2분 ~ T + 7분)이 끝나고 [DATA_DELAY_MS]가 지날 때마다 그날을 처음부터 다시 분석한다([dueRests]).
 * - 근무 종료 뒤: `work_events`의 다음 기록으로 끝을 정하고([ending]), 끝나고 [DATA_DELAY_MS]가 지나면 확정한다.
 *   서버가 근무 시작을 거절했으면(`WORK_START_REJECTED`) 근무가 아니므로 버린다.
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
}
