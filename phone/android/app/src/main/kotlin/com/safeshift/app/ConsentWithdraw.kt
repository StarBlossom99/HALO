package com.safeshift.app

import android.content.Context

/**
 * 동의 철회(14단계)의 서버 경로·응답 해석과 철회 진행 표시. 흐름은 [StatusEngine.withdrawConsent]가 맡는다.
 *
 * 철회 순서: 서버 `POST /api/worker/consent/withdraw`가 성공하면 폰 동의를 거짓으로 두고 생체 데이터를 지운다. 폰에서만 동의를
 * 바꾸면 하트비트 응답(`consentAgreed`)이 1분 안에 되돌린다.
 *
 * 응답을 잃거나 지우다 앱이 죽어도 데이터가 남지 않게 진행 표시를 두 단계로 남긴다(PR #145 리뷰).
 * - [Stage.REQUESTED]: 서버에 보내기 직전. 서버가 철회했는지 아직 모른다. 서버가 분명히 거절하면 지우고, 통신 실패면 남긴다. 그 뒤에
 *   서버에 물은 동의 값이 거짓이면 지우기로 잇고 참이면 표시를 지운다([onServerConsent]). **서버가 실제로 철회했을 때만 지운다.**
 * - [Stage.SERVER_DONE]: 서버가 철회했다. 서버를 다시 부르지 않고 인터넷 없이도 바로 지운다. 다 지운 뒤 [clearPending]한다.
 *
 * 철회를 서버에 자동으로 다시 보내지 않는다. 그사이 작업자가 다시 동의했으면 새 동의를 취소하기 때문이다.
 *
 * 표시는 로그아웃 때 지우는 작업자 세션(`worker_session`)과 따로 둔다. 철회 중에 로그아웃해도 같은 계정으로 다시 로그인하면 마저 지운다.
 */
object ConsentWithdraw {
    /** 서버 철회 경로. 서버 `WorkerAccountController`와 같아야 한다. */
    const val PATH = "/api/worker/consent/withdraw"

    /** 근무 중이라 서버가 거절했을 때 `data.code`. 서버 `WorkerAccountService.ON_DUTY`와 같아야 한다. */
    const val ON_DUTY = "ON_DUTY"

    // 작업자에게 보일 문구.
    const val TEXT_ON_DUTY = "근무 중에는 철회할 수 없어요. 근무를 종료한 뒤 철회해 주세요."
    const val TEXT_SOS_OPEN = "SOS가 진행 중이에요. SOS가 끝난 뒤 철회해 주세요."
    const val TEXT_OUTBOX = "아직 서버에 보내지 못한 기록이 있어요. 인터넷 연결을 확인하고 잠시 뒤 다시 해 주세요."

    // 응답을 받지 못했다. 서버가 철회했을 수도 있어 '안 됐다'고 하지 않는다.
    const val TEXT_CHECKING = "철회가 됐는지 아직 확인하지 못했어요. 인터넷이 연결되면 다시 확인해, 철회됐으면 이 폰의 기록을 지워요. " +
        "계속 '동의함'이면 다시 해 주세요."
    const val TEXT_WIPE_FAILED = "서버 철회는 됐지만 이 폰의 기록을 다 지우지 못했어요. 앱을 다시 열거나 다시 동의할 때 마저 지워요."
    const val TEXT_NO_SESSION = "로그인이 끝났어요. 다시 로그인한 뒤 철회해 주세요."
    const val TEXT_NOT_WORKER = "작업자로 로그인되어 있지 않습니다"

    /** 요청하고 이만큼 지난 뒤에 물은 '동의함'이어야 서버가 철회하지 않은 것으로 본다(ms). DB 잠금 대기(50초)보다 넉넉하게 둔다. */
    const val CLEAR_AFTER_MS = 120_000L

    private const val PREFS = "consent_withdraw"
    private const val KEY_PENDING_USER = "pending_user_id"
    private const val KEY_STAGE = "pending_stage"
    private const val KEY_REQUESTED_AT = "requested_at"
    private const val KEY_BLOCKED_USER = "blocked_user_id"
    private const val KEY_WITHDRAWN_AT = "withdrawn_at"

    /**
     * 서버 응답 [reply]를 작업자에게 보일 실패 문구로 바꾼다. 서버가 철회를 받았으면 null이다. Android API를 쓰지 않아 JVM 테스트로 검사한다.
     * 근무 중 거절(409 ON_DUTY)은 폰이 근무 종료를 아직 서버에 보내지 못한 경우에도 나온다.
     */
    fun failureText(reply: SendReply): String? = when (reply.result) {
        SendResult.SENT -> null
        SendResult.DROPPED ->
            if (reply.status == 409 && reply.code() == ON_DUTY) TEXT_ON_DUTY else "철회하지 못했어요(서버 응답 ${reply.status})."
        SendResult.RETRY -> TEXT_CHECKING
        SendResult.NO_SESSION -> TEXT_NO_SESSION
    }

    /** 철회 진행 단계. 클래스 설명을 본다. */
    enum class Stage { REQUESTED, SERVER_DONE }

    /** [userId] 계정의 진행 중인 철회. [requestedAt]은 [Stage.REQUESTED]를 남긴 시각이다. */
    data class Pending(val userId: Long, val stage: Stage, val requestedAt: Long)

    /** 진행 표시를 어떻게 할지. */
    enum class Step { KEEP, CLEAR, WIPE }

    /**
     * 철회 응답 [reply]를 받은 뒤 할 일. 서버가 받았으면 지우기([Step.WIPE]), 분명히 거절했으면 표시를 지운다. 통신 실패·세션 없음은
     * 서버가 받았는지 모르므로 [Stage.REQUESTED]를 남긴다.
     */
    fun afterReply(reply: SendReply): Step = when (reply.result) {
        SendResult.SENT -> Step.WIPE
        SendResult.DROPPED -> Step.CLEAR
        SendResult.RETRY, SendResult.NO_SESSION -> Step.KEEP
    }

    /**
     * 서버가 알려 준 동의 값 [agreed]로 남아 있는 철회 [pending]을 어떻게 할지 정한다. [askedAt]은 그 값을 서버에 물은 시각이고,
     * 서버에 묻지 않은 값(폰 복사본)이면 null이다.
     *
     * - [Stage.SERVER_DONE]은 값과 상관없이 지운다.
     * - [Stage.REQUESTED]는 그 뒤에 물은 값만 본다. 거짓이면 서버가 철회한 것이므로 지우고, 참이면 근무 중이 아니어도 표시를 지운다.
     *   오래 남겨 두면 나중에 동의서가 바뀌어 동의가 풀릴 때 철회하지 않은 작업자의 데이터를 지우게 된다(PR #145 리뷰). 다만 요청하고
     *   [CLEAR_AFTER_MS] 안에 물은 참은 서버가 아직 철회를 처리하는 중일 수 있어(폰은 10초 만에 기다리기를 그만둠) 남겨 둔다.
     */
    fun onServerConsent(pending: Pending?, agreed: Boolean, askedAt: Long?): Step = when {
        pending == null -> Step.KEEP
        pending.stage == Stage.SERVER_DONE -> Step.WIPE
        askedAt == null || askedAt <= pending.requestedAt -> Step.KEEP
        !agreed -> Step.WIPE
        askedAt > pending.requestedAt + CLEAR_AFTER_MS -> Step.CLEAR
        else -> Step.KEEP
    }

    /**
     * 폰에 둘 동의 값. 철회한 계정([blockedUser])은 철회([withdrawnAt]) 뒤에 서버에 물어 참을 받기 전까지([askedAt]) 참으로 두지 않는다.
     * 철회 도중 앱이 죽으면 Flutter가 들고 있던 옛 복사본(동의함)이 다시 들어와 철회한 뒤에도 값을 저장하게 되기 때문이다.
     */
    fun effectiveConsent(blockedUser: Long?, withdrawnAt: Long?, userId: Long, consent: Boolean, askedAt: Long?): Boolean =
        consent && (blockedUser != userId || withdrawnAt == null || (askedAt != null && askedAt > withdrawnAt))

    /** 저장된 값으로 위 규칙을 적용한다. 서버가 다시 동의했다고 한 것이면 막아 둔 것을 푼다. */
    fun effectiveConsent(context: Context, userId: Long, consent: Boolean, askedAt: Long?): Boolean {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_BLOCKED_USER)) return consent
        val blocked = prefs.getLong(KEY_BLOCKED_USER, 0)
        val effective = effectiveConsent(blocked, withdrawnAt(context, System.currentTimeMillis()), userId, consent, askedAt)
        if (effective && blocked == userId) prefs.edit().remove(KEY_BLOCKED_USER).commit()
        return effective
    }

    /** 서버에 철회를 보내기 직전에 [userId] 계정이 철회를 요청했다고 디스크에 바로 남긴다. */
    fun markRequested(context: Context, userId: Long, at: Long) {
        prefs(context).edit()
            .putLong(KEY_PENDING_USER, userId)
            .putString(KEY_STAGE, Stage.REQUESTED.name)
            .putLong(KEY_REQUESTED_AT, at)
            .commit()
    }

    /**
     * 서버가 [userId] 계정의 철회를 받았다고 남긴다. 철회 시각 [at]도 같은 저장에 남겨, 바로 앱이 죽어도 워치가 나중에 보낸 철회 전 값을
     * 거른다([keepAfter]). 원시 측정값에 계정 번호가 없어 철회 시각은 폰 전체에 하나만 둔다(1인 1폰). 다시 동의한 뒤에도 남긴다.
     */
    fun markServerDone(context: Context, userId: Long, at: Long) {
        prefs(context).edit()
            .putLong(KEY_PENDING_USER, userId)
            .putString(KEY_STAGE, Stage.SERVER_DONE.name)
            .putLong(KEY_WITHDRAWN_AT, at)
            .putLong(KEY_BLOCKED_USER, userId)
            .commit()
    }

    /** [userId] 계정의 진행 중인 철회. 없거나 다른 계정 것이면 null이다. */
    fun pendingOf(context: Context, userId: Long): Pending? {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_PENDING_USER) || prefs.getLong(KEY_PENDING_USER, 0) != userId) return null
        val stage = Stage.entries.firstOrNull { it.name == prefs.getString(KEY_STAGE, null) } ?: return null
        // 폰 시계를 뒤로 돌려 남긴 시각이 지금보다 뒤면, 앞으로 묻는 값까지 무시하지 않게 0으로 본다.
        val requestedAt = prefs.getLong(KEY_REQUESTED_AT, 0).takeIf { it <= System.currentTimeMillis() } ?: 0L
        return Pending(userId, stage, requestedAt)
    }

    /** 다 지웠거나 서버가 철회하지 않은 것을 알았을 때 진행 표시를 지운다. 철회 시각은 남긴다. */
    fun clearPending(context: Context) {
        prefs(context).edit().remove(KEY_PENDING_USER).remove(KEY_STAGE).remove(KEY_REQUESTED_AT).commit()
    }

    /**
     * 마지막으로 철회한 시각. 철회한 적이 없으면 null이다. 지금 시각 [now]보다 뒤면(폰 시계를 뒤로 돌림) 앞으로 재는 값까지 모두 버리게
     * 되므로 없는 것으로 본다.
     */
    fun withdrawnAt(context: Context, now: Long): Long? {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_WITHDRAWN_AT)) return null
        return prefs.getLong(KEY_WITHDRAWN_AT, 0).takeIf { it <= now }
    }

    /**
     * 철회한 시각 [withdrawnAt] 전에 잰 행을 버리고 남은 것만 돌려준다. 워치는 ACK받지 못한 청크를 최대 12시간 들고 있다가 다시
     * 동의하면 보내므로, 지운 기간의 값이 다시 저장되지 않게 한다(2026-11-24 실기기에서 1행이 들어온 것을 확인). 청크는 그래도 ACK되어
     * 워치가 지운다. 배터리·착용도 철회 때 함께 지우므로 종류를 가리지 않는다.
     *
     * 시계 차이와 철회 직후 워치가 마저 잰 값을 감안해 [DutyWindows.CLOCK_SLACK_MS]만큼 뒤까지 버린다. 철회하고 1분 안에 다시 동의해
     * 근무를 시작하면 그 1분의 값은 저장하지 않는다.
     */
    fun keepAfter(rows: List<VitalsStore.Row>, withdrawnAt: Long?): List<VitalsStore.Row> =
        if (withdrawnAt == null) rows else rows.filter { it.measuredAt >= withdrawnAt + DutyWindows.CLOCK_SLACK_MS }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
