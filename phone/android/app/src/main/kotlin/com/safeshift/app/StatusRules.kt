package com.safeshift.app

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/**
 * 근무 단계. 서버 `WorkPhase`와 이름이 같아야 한다(`PUT /api/worker/phase`).
 *
 * 근무 시작부터 근무 종료까지는 휴게를 포함해 모두 근무 중([onDuty])이다(2026-11-05 결정).
 */
enum class WorkPhase {
    BEFORE_WORK,
    WORKING,
    BREAK,
    OFF_WORK;

    /** 사유를 여는 때(근무 중·휴게)인지. */
    val onDuty: Boolean get() = this == WORKING || this == BREAK

    /**
     * 워치가 센서를 켜고 착용·배터리·앱 정보를 보내야 하는지. 근무 중(휴게 포함)에만 참이다(2026-11-25, 그 전에는 근무를 한 번도
     * 시작하지 않은 BEFORE_WORK에도 수집했다). 바뀔 때 [StatusEngine]이 워치 일정을 다시 보내므로, 첫 근무 시작에서도 값이
     * 바뀌어야 하루 시간표가 간다.
     */
    val collecting: Boolean get() = onDuty
}

/**
 * 폰 내부 DB `work_events`에 남기는 근무 기록. 근무 시작·종료는 작업자가 누른 시각이고, 휴게 시작·끝은 폰이 시간표대로 자동으로
 * 남긴 시각이거나([StatusRules.plannedEvents], 2026-11-13 결정) 휴게 버튼을 누른 시각이다. 분석기는 휴게 기록 대신 시간표의
 * 휴식 예정 시각을 쓴다.
 */
enum class WorkEventType(val phaseAfter: WorkPhase) {
    WORK_START(WorkPhase.WORKING),
    BREAK_START(WorkPhase.BREAK),
    BREAK_END(WorkPhase.WORKING),
    WORK_END(WorkPhase.OFF_WORK),

    /**
     * 서버가 근무 시작을 동의 없음(403 CONSENT_REQUIRED)으로 거절해 폰 근무 단계를 근무 전으로 되돌린 기록(7단계).
     * 버튼 기록이 아니므로 서버로 보내지 않는다. 분석기는 바로 앞 WORK_START부터 이 시각까지를 근무로 보지 않는다.
     */
    WORK_START_REJECTED(WorkPhase.BEFORE_WORK),
}

/** 근무 버튼 동작. Flutter가 보내는 이름과 같다. */
enum class WorkAction { START_WORK, START_BREAK, END_BREAK, END_WORK }

/** 상태 사유 코드. 서버 `ReasonCode`와 docs/guide.md "상태 사유" 표와 이름이 같아야 한다. */
object Reasons {
    const val LOW_BATTERY = "LOW_BATTERY"
    const val OFF_WRIST = "OFF_WRIST"
    const val WATCH_DISCONNECTED = "WATCH_DISCONNECTED"
    const val VITAL_ANOMALY = "VITAL_ANOMALY"

    /**
     * 측정 불량(13단계): 판정 휴식 3번 연속 품질 보류. 규칙이 아니라 분석기([AnalysisRunner])가 열고, 다음 판정 휴식이 품질을 통과하거나
     * 다시 차고 1분 동안 유효 IBI 70%를 넘으면 닫는다. 근무일마다 새로 세므로(임시, 팀 확인 대기) 근무 종료로도 닫는다.
     */
    const val MEASUREMENT_POOR = "MEASUREMENT_POOR"

    /**
     * 작업자가 누른 SOS(9단계). 규칙이 닫지 않고 근무 종료로도 닫히지 않는다. 작업자 취소나 관리자 대응 완료로만 닫는다
     * (2026-11-12 팀 결정). 디버그 메뉴에도 넣지 않는다(취소 표시 없이 닫혀 관리자 알림이 열린 채 남기 때문).
     */
    const val SOS = "SOS"

    /** 이 단계의 규칙이 열고 닫는 사유. */
    val RULED = setOf(LOW_BATTERY, OFF_WRIST, WATCH_DISCONNECTED)

    /** 디버그 메뉴에서 강제로 열고 닫을 수 있는 사유. VITAL_ANOMALY는 13단계 분석기 전까지 디버그로만 연다. */
    val DEBUG = listOf(LOW_BATTERY, OFF_WRIST, WATCH_DISCONNECTED, VITAL_ANOMALY, MEASUREMENT_POOR)

    /**
     * 근무 종료를 누르면 닫는 사유. 디버그로 강제로 연 것도 닫는다. 배터리도 넣었다(PR #37 리뷰): 낮은 배터리로 퇴근하면
     * 퇴근한 작업자가 관리자 화면에 계속 경고로 남기 때문이다. 생체 이상(11단계)도 넣었다(PR #83 리뷰 1): 규칙으로 닫는 기준(정상 복귀
     * 조건)이 13단계 전에는 없어, 관리자가 대응 완료하지 않으면 다음 근무까지 경고로 남고 새 후보도 막히기 때문이다.
     */
    val CLOSED_AT_WORK_END = setOf(LOW_BATTERY, OFF_WRIST, WATCH_DISCONNECTED, VITAL_ANOMALY, MEASUREMENT_POOR)
}

/** 규칙 판단에 쓰는 지금 값. 워치에서 아직 받지 못한 값은 null이다. */
data class StatusInputs(
    val phase: WorkPhase,
    val batteryPercent: Int?,
    val charging: Boolean?,
    val worn: Boolean?,
    // 워치 데이터를 마지막으로 받은 폰 시각(ms).
    val lastReceivedAt: Long?,
    // 끊김을 재기 시작한 시각(ms). 근무 시작이나 엔진 시작 중 늦은 쪽이다. 그 전의 끊김은 세지 않는다.
    val watchSince: Long,
    val now: Long,
    // 점심이거나 점심 끝 5분 유예 안인지([DayPlan.inLunchGrace]). 시간표를 모르면 거짓이다.
    val lunchGrace: Boolean = false,
)

/**
 * 규칙만으로 정하는 사유 3개(배터리, 미착용, 연결 끊김)의 판단. Android API를 쓰지 않아 JVM 단위 테스트로 검사한다.
 */
object StatusRules {
    // 배터리 사유를 여는 값과 닫는 값. 사이 값에서는 지금 상태를 유지해 10~15%에서 열고 닫기를 반복하지 않는다.
    const val BATTERY_OPEN_AT_OR_BELOW = 10
    const val BATTERY_CLOSE_AT_OR_ABOVE = 15

    // 워치 데이터가 이 시간 이상 없으면 연결 끊김 사유를 연다. 화면 표시(20초)와 따로 둔다(guide.md, 측정 휴식 15초).
    const val DISCONNECTED_AFTER_MS = 60_000L

    // 근무 시작 때 워치가 '연결됨'으로 보는 기준. 작업자 화면의 연결 표시(lib/worker/worker_status_tab.dart
    // `disconnectedAfter`, 20초)와 같게 두어, 화면이 '연결됨'인데 근무 시작이 막히는 일이 없게 한다.
    const val WATCH_READY_WITHIN_MS = 20_000L

    /**
     * 근무를 시작할 수 없는 워치 상태면 작업자에게 보일 문구를, 시작할 수 있으면 null을 준다(시안 v6, 2026-11-11 팀 결정).
     * 워치에서 [WATCH_READY_WITHIN_MS] 안에 데이터를 받았고([lastReceivedAt]) 착용([worn])이 참이어야 한다.
     * 착용 값을 아직 받지 못했으면(null) 시작하지 않는다.
     * 값이 오래됐을 때 워치에 상태를 다시 물어보고 기다리는 일은 `StatusEngine.awaitWatchReady`가 한다(PR #56 리뷰 1).
     */
    fun watchStartProblem(worn: Boolean?, lastReceivedAt: Long?, now: Long): String? = when {
        lastReceivedAt == null || now - lastReceivedAt > WATCH_READY_WITHIN_MS ->
            "워치가 연결되어 있지 않습니다. 워치 연결·착용 상태를 먼저 확인해 주세요."
        worn == null -> "워치 착용 상태를 아직 받지 못했습니다. 잠시 뒤 다시 눌러 주세요."
        !worn -> "워치를 착용해야 근무를 시작할 수 있습니다. 워치 착용을 확인해 주세요."
        else -> null
    }

    /**
     * 지금 열린 규칙 사유 [open]과 [inputs]로 다음에 열려 있어야 할 규칙 사유를 정한다.
     *
     * - LOW_BATTERY: 근무 중에 10% 이하이고 충전 중이 아니면 연다. 충전을 시작하거나 15% 이상이거나 근무 밖이면 닫는다.
     *   근무 밖에서 열지 않는 것은 근무 전 충전 중인 워치로 관리자에게 알림이 가지 않게, 닫는 것은 퇴근한 작업자가
     *   경고로 남지 않게 하기 위해서다(PR #37 리뷰). 다음 근무 시작 때도 낮으면 다시 연다.
     * - OFF_WRIST: 근무 중에 미착용이면 연다(워치가 벗음 15초를 확정한 뒤 보낸다). 다시 차거나 근무 밖이면 닫는다.
     * - WATCH_DISCONNECTED: 근무 중에 워치 데이터가 60초 이상 없으면 연다. 데이터가 다시 들어오거나 근무 밖이면 닫는다.
     *
     * 아직 모르는 값(null)이면 그 사유는 지금 상태를 유지한다.
     *
     * 점심과 점심 끝 5분 유예([StatusInputs.lunchGrace])에는 세 사유를 새로 열지 않는다(2026-11-13: 점심에는 벗거나 충전해도 됨).
     * 점심 전에 열린 사유는 그대로 두고 위 조건대로 풀릴 때만 닫는다(점심 시작 때 닫을지는 팀 결정 대기, 체크리스트 C-3). 유예가
     * 끝났을 때도 그 상태면 다음 판정에서 연다.
     */
    fun evaluate(open: Set<String>, inputs: StatusInputs): Set<String> {
        val next = mutableSetOf<String>()
        val duty = inputs.phase.onDuty

        val battery = inputs.batteryPercent
        val batteryOpen = when {
            !duty -> false
            battery == null || inputs.charging == null -> Reasons.LOW_BATTERY in open
            inputs.charging || battery >= BATTERY_CLOSE_AT_OR_ABOVE -> false
            battery <= BATTERY_OPEN_AT_OR_BELOW -> true
            else -> Reasons.LOW_BATTERY in open
        }
        if (batteryOpen) next += Reasons.LOW_BATTERY

        val offWrist = when {
            !duty -> false
            inputs.worn == null -> Reasons.OFF_WRIST in open
            else -> !inputs.worn
        }
        if (offWrist) next += Reasons.OFF_WRIST

        if (duty) {
            val lastData = maxOf(inputs.lastReceivedAt ?: Long.MIN_VALUE, inputs.watchSince)
            if (inputs.now - lastData >= DISCONNECTED_AFTER_MS) next += Reasons.WATCH_DISCONNECTED
        }
        return if (inputs.lunchGrace) next intersect open else next
    }

    /**
     * 시간표의 휴식·점심 [breaks] 중 마지막 근무 기록 [since] 뒤부터 지금 [now]까지 지난 시작·끝을 자동으로 남길 기록으로 준다
     * (종류, 시간표의 시각). 앱이 죽었다 켜졌으면 놓친 것을 한꺼번에 순서대로 준다.
     *
     * - 근무 밖이면 없다.
     * - 지금 단계 [phase]에 맞는 것만 준다. 이미 휴게 중이면 시작을, 이미 작업 중이면 끝을 건너뛴다(휴게 버튼을 먼저 누른 경우).
     * - 휴식 바로 뒤가 점심이면 그 사이의 끝·시작을 남기지 않고 한 휴게로 잇는다. 휴식 중에 휴게 끝을 누른 작업자는 점심 시작에서
     *   다시 휴게가 된다.
     */
    fun plannedEvents(phase: WorkPhase, since: Long, now: Long, breaks: List<DayPlan.Break>): List<Pair<WorkEventType, Long>> {
        if (!phase.onDuty) return emptyList()
        val starts = breaks.map { it.startMs }.toSet()
        val due = breaks
            .flatMap { listOf(WorkEventType.BREAK_START to it.startMs, WorkEventType.BREAK_END to it.endMs) }
            .filter { (type, at) -> at > since && at <= now && !(type == WorkEventType.BREAK_END && at in starts) }
            .sortedBy { it.second }
        var current = phase
        return due.filter { (type, _) ->
            val fits = if (type == WorkEventType.BREAK_START) current == WorkPhase.WORKING else current == WorkPhase.BREAK
            if (fits) current = type.phaseAfter
            fits
        }
    }

    /**
     * 지금 단계 [phase]에서 [action]을 했을 때 남길 기록. 할 수 없는 동작이면 null이다.
     * 휴게 중에 근무를 끝내면 휴게 끝을 같은 시각에 먼저 남긴다(분석기가 휴게 구간의 끝을 알 수 있게).
     */
    fun eventsFor(phase: WorkPhase, action: WorkAction): List<WorkEventType>? = when (action) {
        WorkAction.START_WORK -> if (phase.onDuty) null else listOf(WorkEventType.WORK_START)
        WorkAction.START_BREAK -> if (phase == WorkPhase.WORKING) listOf(WorkEventType.BREAK_START) else null
        WorkAction.END_BREAK -> if (phase == WorkPhase.BREAK) listOf(WorkEventType.BREAK_END) else null
        WorkAction.END_WORK -> when (phase) {
            WorkPhase.WORKING -> listOf(WorkEventType.WORK_END)
            WorkPhase.BREAK -> listOf(WorkEventType.BREAK_END, WorkEventType.WORK_END)
            else -> null
        }
    }

    // 자동 기록 바로 뒤 휴게 버튼을 막는 시간. 화면 버튼 이름이 '휴게 시작 기록' ↔ '휴게 끝 기록'으로 바뀐 줄 모르고 누르는 것을 막는다.
    const val BREAK_BUTTON_GUARD_MS = 60_000L

    /** 휴게 버튼을 눌렀을 때 할 일([breakButton]). */
    enum class BreakButton { PROCEED, ALREADY, TOO_SOON }

    /**
     * 휴게 버튼 [action]을 눌렀을 때 시간표 자동 기록과 겹치는지 본다(PR #171 리뷰). [phase]는 지난 자동 기록을 모두 남긴 뒤의 단계,
     * [sinceAutoMs]는 마지막 자동 기록을 남긴 뒤 지난 시간이다(이 앱 실행에서 남긴 적이 없으면 null).
     *
     * - ALREADY: 누르려던 일을 자동 기록이 방금 해 두었다. 오류 대신 성공으로 알린다(화면 갱신 전에 누른 경우).
     * - TOO_SOON: 자동 기록 [BREAK_BUTTON_GUARD_MS] 안에 반대로 눌렀다. 그대로 두면 휴식 끝 직후 '휴게 시작'이 되어 몇 시간짜리 휴게가
     *   남거나, 휴식 시작 직후 '휴게 끝'이 되어 그 휴식이 사라진다.
     * - PROCEED: 겹치지 않는다. 휴게 버튼이 아닌 동작(근무 시작·종료)은 늘 이 값이다.
     */
    fun breakButton(action: WorkAction, phase: WorkPhase, sinceAutoMs: Long?): BreakButton {
        val target = when (action) {
            WorkAction.START_BREAK -> WorkPhase.BREAK
            WorkAction.END_BREAK -> WorkPhase.WORKING
            else -> return BreakButton.PROCEED
        }
        if (!phase.onDuty || sinceAutoMs == null || sinceAutoMs >= BREAK_BUTTON_GUARD_MS) return BreakButton.PROCEED
        return if (phase == target) BreakButton.ALREADY else BreakButton.TOO_SOON
    }

    /**
     * 작업자 화면에 보일 근무 단계. 근무 종료([WorkPhase.OFF_WORK])를 [zone] 날짜로 오늘보다 앞선 날에 했으면 근무 전으로 보인다
     * (2026-11-30, 서버 관리자 화면 `ManagerService.endedBeforeToday`와 같은 기준). 기준은 종료 시각 [sinceMs]다.
     * 화면 값만 바꾸고 상태 엔진의 단계·기록은 그대로 둔다(근무 전과 종료는 둘 다 근무 밖이라 수집·사유·SOS 동작이 같다).
     */
    fun shownPhase(phase: WorkPhase, sinceMs: Long?, nowMs: Long, zone: ZoneId): WorkPhase {
        if (phase != WorkPhase.OFF_WORK || sinceMs == null) return phase
        val ended = Instant.ofEpochMilli(sinceMs).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return if (ended.isBefore(today)) WorkPhase.BEFORE_WORK else phase
    }

    /** 마지막 기록 [last]로 지금 근무 단계를 정한다. 기록이 없으면 근무 전이다. */
    fun phaseOf(last: WorkEventType?): WorkPhase = last?.phaseAfter ?: WorkPhase.BEFORE_WORK

    /**
     * 근무 단계 보고 본문(`PUT /api/worker/phase`)이 근무 시작이면 그 시작 시각(ms, 보고의 changedAt)을, 아니면 null을 준다.
     * 403 CONSENT_REQUIRED를 받은 보고가 근무 시작일 때만 폰 근무를 되돌리기 위해 쓴다(PR #51 리뷰 1). `workEvent`가 없는
     * 7단계 이전 보고는 근무 시작으로 보지 않는다.
     */
    fun workStartAtOf(body: String): Long? = try {
        val json = JSONObject(body)
        if (json.optString("workEvent") == WorkEventType.WORK_START.name) Instant.parse(json.getString("changedAt")).toEpochMilli() else null
    } catch (e: Exception) {
        null
    }

    /** 근무 단계 보고 본문의 `workEvent`. 없거나 읽을 수 없으면 null이다. */
    fun workEventOf(body: String): String? = try {
        JSONObject(body).optString("workEvent").ifEmpty { null }
    } catch (e: Exception) {
        null
    }

    /**
     * 거절된 근무 시작 바로 뒤에 쌓인 근무 단계 보고 [later](id 순서, `id to workEvent`) 중 그 근무에 속한 것(다음 근무 시작 전까지)의
     * id를 준다(PR #51 리뷰 2). 다음 근무 시작과 그 뒤 보고는 다른 근무라 지우지 않는다.
     */
    fun reportsOfRejectedShift(later: List<Pair<Long, String?>>): List<Long> =
        later.takeWhile { it.second != WorkEventType.WORK_START.name }.map { it.first }

    /**
     * outbox를 보낸 뒤 하트비트를 기다리지 않고 바로 보낼지(이슈 #173). 재시도 끝에 보낸 행이 있거나([retriedSent]) 마지막
     * 하트비트가 통신 실패나 서버 일시 오류(RETRY: 연결 실패, 5xx·429·408, 토큰 갱신 서버에 닿지 못함)였으면([heartbeatFailed])
     * 끊겼다 다시 연결된 것으로 본다. 서버 일시 오류 뒤에도 한 번 더 보내게 되지만 해롭지 않다(PR #184 리뷰). 서버는 하트비트로만
     * 폰이 살아 있었는지 알므로, 다음 하트비트(최대 60초) 전에 또 끊기면 새 끊김을 앞 끊김과 구분하지 못해 '폰 연결 끊김' 푸시를
     * 다시 보내지 않는다. 다시 연결되자마자 하트비트를 보내 그 틈을 몇 초로 줄인다.
     */
    fun heartbeatAfterOutbox(retriedSent: Boolean, heartbeatFailed: Boolean): Boolean = retriedSent || heartbeatFailed

    /** outbox 재시도 간격. 5초에서 두 배씩 늘려 5분에서 멈춘다. [attempts]는 지금까지 실패한 횟수다. */
    fun retryDelayMs(attempts: Int): Long {
        val shift = (attempts - 1).coerceIn(0, 6)
        return minOf(5_000L shl shift, 300_000L)
    }
}
