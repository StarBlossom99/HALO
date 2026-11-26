package com.safeshift.app

/**
 * 생체 이상 알림의 10초 취소 흐름 규칙(11단계, docs/step-plan.md 11단계, docs/guide.md "10초 취소 타이머의 기준을 한 곳에 둔다").
 *
 * Android API를 쓰지 않아 JVM 단위 테스트로 검사한다. 실제 상태 변경은 [StatusEngine]의 스레드 한 곳에서만 하고,
 * 그때 무엇을 할지는 여기서 정한다. 취소와 마감이 거의 동시에 오더라도 "지금 시각이 마감 전인가" 하나로 정하므로
 * 둘 중 하나만 남는다.
 */
object CancelRules {
    // 작업자가 취소할 수 있는 시간. 이 시간이 지나면 관리자에게 보낸다.
    const val DEADLINE_MS = 10_000L

    // 워치가 알림을 띄웠다는 응답(ack)을 기다리는 시간. 넘기면 폰 화면에도 취소 화면을 띄운다.
    const val ACK_WAIT_MS = 2_000L

    // 오알림을 취소한 뒤 같은 사유의 후보를 다시 알리지 않는 시간(2026-11-17 팀 결정, 제안 5분에서 3분으로).
    const val COOLDOWN_MS = 180_000L

    /**
     * 폰 내부 DB `local_alerts`의 상태. guide.md의 이름(`CANCELLED_BY_WORKER`)을 따른다.
     * EXPIRED(PR #83 리뷰 2)는 대기 중에 로그아웃했거나, 앱이 다시 떴을 때 다른 계정이거나 근무 밖이라 보내지 않고 끝낸 알림이다.
     */
    enum class State { PENDING, CANCELLED_BY_WORKER, SENT, EXPIRED }

    /**
     * 앱이 다시 떴을 때 남아 있던 대기 알림을 어떻게 할지(PR #83 리뷰 2). 알림 계정이 지금 로그인한 계정이고([sameUser])
     * 근무 중([onDuty])일 때만 이어 처리한다(마감이 지났으면 바로 보냄, 놓친 통보를 버리지 않음). 아니면 만료한다.
     */
    fun recoverKeeps(sameUser: Boolean, onDuty: Boolean): Boolean = sameUser && onDuty

    /** 워치 닫기(`/psafety/alert/dismiss`)의 `result` 값. 워치가 짧게 보여 줄 문구를 고른다. */
    object DismissResult {
        const val CANCELLED = "CANCELLED"
        const val SENT = "SENT"
    }

    /** 취소가 들어왔을 때 할 일. */
    enum class CancelOutcome {
        // 마감 전 대기 중: 취소로 바꾸고 사유를 열지 않는다.
        CANCEL,

        // 대기 중인데 마감이 이미 지났다(마감 처리가 아직 돌지 않음): 먼저 관리자에게 보내고 '이미 전송됨'으로 답한다.
        SEND_THEN_LATE,

        // 이미 보냈다: '이미 전송됨'으로 답한다.
        LATE,

        // 이미 취소했다(같은 취소가 다시 옴): 다시 닫기만 보낸다.
        ALREADY_CANCELLED,
    }

    /**
     * 새 후보를 알릴 수 없으면 그 이유를, 알릴 수 있으면 null을 준다.
     *
     * - 근무 중([onDuty])이 아니면 알리지 않는다. 분석기는 근무 중에만 판정한다.
     * - 이미 대기 중인 알림이 있으면([pending]) 새로 만들지 않는다. 한 번에 하나만 기다린다.
     * - 같은 사유가 이미 열려 있으면([reasonOpen]) 다시 보내지 않는다(guide.md "중복 억제").
     * - 마지막 취소 시각 [lastCancelledAt]에서 [COOLDOWN_MS]가 지나지 않았으면 알리지 않는다. 디버그 반복 시험은
     *   [skipCooldown]으로 넘긴다.
     */
    fun raiseBlock(
        onDuty: Boolean,
        pending: Boolean,
        reasonOpen: Boolean,
        lastCancelledAt: Long?,
        now: Long,
        skipCooldown: Boolean = false,
    ): String? = when {
        !onDuty -> "근무 중이 아닙니다"
        pending -> BLOCK_PENDING
        reasonOpen -> "생체 이상 사유가 이미 열려 있습니다"
        !skipCooldown && lastCancelledAt != null && now - lastCancelledAt in 0 until COOLDOWN_MS ->
            "$BLOCK_COOLDOWN_PREFIX ${(now - lastCancelledAt) / 1000}초라 다시 알리지 않습니다(쿨다운 ${COOLDOWN_MS / 1000}초)"
        else -> null
    }

    private const val BLOCK_PENDING = "취소를 기다리는 알림이 이미 있습니다"
    private const val BLOCK_COOLDOWN_PREFIX = "취소한 지"

    /**
     * [raiseBlock]의 이유가 잠깐 막는 것인지(다른 알림이 취소를 기다리는 중, 취소 직후 3분 쿨다운). 13단계 분석기는 상시 감시 사건이
     * 이렇게 막히면 버리지 않고 조금 뒤 다시 올린다(PR #132 리뷰 3). 사유가 이미 열렸거나 근무 밖이면 잠깐이 아니다.
     */
    fun isTemporaryBlock(reason: String): Boolean = reason == BLOCK_PENDING || reason.startsWith(BLOCK_COOLDOWN_PREFIX)

    /** 상태 [state], 마감 [deadlineAt]인 알림에 [now]에 취소가 왔을 때 할 일. */
    fun onCancel(state: State, deadlineAt: Long, now: Long): CancelOutcome = when (state) {
        State.PENDING -> if (now < deadlineAt) CancelOutcome.CANCEL else CancelOutcome.SEND_THEN_LATE
        State.SENT -> CancelOutcome.LATE
        // 만료한 알림은 보내지 않았으므로 취소로 답해 화면만 닫는다.
        State.CANCELLED_BY_WORKER, State.EXPIRED -> CancelOutcome.ALREADY_CANCELLED
    }

    /** '도움이 필요해요'(C-11, 2026-11-26 팀 결정)가 왔을 때 할 일. */
    enum class HelpOutcome {
        // 대기 중: 마감을 기다리지 않고 바로 관리자에게 보낸다.
        SEND_NOW,

        // 이미 보냈다(마감이 먼저 왔거나 같은 요청이 다시 옴): '전송됨'으로 다시 닫기만 보낸다.
        ALREADY_SENT,

        // 작업자가 이미 취소했다: '취소함'으로 다시 닫기만 보낸다. 화면은 취소 뒤 버튼을 보이지 않으므로 메시지가 엇갈린 경우뿐이다.
        ALREADY_CANCELLED,

        // 로그아웃·근무 밖 복구로 만료됐다(보내지도 취소하지도 않음). 취소와 섞으면 도움을 청했는데 '취소했어요'가 뜨므로
        // 따로 둔다(PR #191 리뷰). 결과 없이 닫고, 보내지 못했다고 알린다.
        EXPIRED,
    }

    /**
     * 상태 [state]인 알림에 '도움이 필요해요'가 왔을 때 할 일. 마감 전이든 후든 대기 중이면 바로 보낸다(취소와 달리 시각을 보지 않음).
     * 같은 요청이 워치에서 다시 와도(메시지 유실 대비 재전송) 한 번만 보낸다.
     */
    fun onHelp(state: State): HelpOutcome = when (state) {
        State.PENDING -> HelpOutcome.SEND_NOW
        State.SENT -> HelpOutcome.ALREADY_SENT
        State.CANCELLED_BY_WORKER -> HelpOutcome.ALREADY_CANCELLED
        State.EXPIRED -> HelpOutcome.EXPIRED
    }

    /** 마감 처리가 돌 때 보낼지. 대기 중일 때만 보낸다(이미 취소했거나 보냈으면 아무 일도 없다). */
    fun sendsAtDeadline(state: State): Boolean = state == State.PENDING

    /**
     * 앱이 다시 떴을 때 남아 있던 대기 알림을 어떻게 할지. 마감이 지났으면 바로 보낸다(놓친 통보를 버리지 않는다).
     * 아니면 남은 시간 [remainingMs]만큼 다시 기다린다.
     */
    fun remainingMs(deadlineAt: Long, now: Long): Long = (deadlineAt - now).coerceAtLeast(0L)

    /**
     * 서버가 알려 준 생체 이상 알림 상태로 VITAL_ANOMALY 사유를 닫을지(11단계, PR #83 리뷰 1). 관리자가 대응 완료(RESOLVED)했고,
     * 사유가 규칙으로 열려 있고(디버그로 강제로 연 것은 두지 않음), 그 알림이 이 폰이 마지막으로 보낸 알림([latestSentKey])일 때만
     * 닫는다. 앞 알림의 대응 완료가 뒤에 새로 연 경고를 닫지 않게 하기 위해서다(SOS의 clientEventId 비교와 같음).
     */
    fun closesVital(status: String?, eventId: String?, open: Boolean, forced: Boolean, latestSentKey: String?): Boolean =
        status == "RESOLVED" && open && !forced && eventId != null && eventId == latestSentKey

    /**
     * 작업자 워치 홈의 주황 '확인 필요'를 켤지(C-15, 2026-11-26 팀 결정). 생체 이상을 관리자에게 보내 사유가 열려 있고
     * (디버그로 강제로 연 것은 빼고), 서버의 그 알림이 아직 아무도 확인하지 않은 상태(OPEN)이거나 아직 모를 때([serverStatus]
     * null, 보낸 직후 하트비트 전)다. 관리자가 확인(ACKNOWLEDGED)·대응 완료하거나 사유가 닫히면 끈다.
     */
    fun watchCheckPending(vitalOpen: Boolean, forced: Boolean, serverStatus: String?): Boolean =
        vitalOpen && !forced && (serverStatus == null || serverStatus == "OPEN")

    /** 워치 ack를 아직 기다려야 하는지. ack가 없고 [ACK_WAIT_MS]가 지났으면 폰 화면을 띄운다. */
    fun needsPhonePrompt(state: State, acked: Boolean, prompted: Boolean): Boolean =
        state == State.PENDING && !acked && !prompted
}
