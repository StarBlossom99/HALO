package com.safeshift.app

import android.content.Context

/**
 * 동의 철회(14단계)의 서버 경로·응답 해석과 '철회 진행 중' 표시. 흐름은 [StatusEngine.withdrawConsent]가 맡는다.
 *
 * 철회 순서: 서버 `POST /api/worker/consent/withdraw`가 성공하면 폰 동의를 거짓으로 두고 생체 데이터를 지운다. 폰에서만 동의를
 * 바꾸면 하트비트 응답(`consentAgreed`)이 1분 안에 되돌린다. 서버가 받은 뒤 지우기를 마치기 전에 앱이 죽으면 데이터가 남으므로,
 * 서버에 보내기 전에 [markPending]으로 표시해 두고 다 지운 뒤 [clearPending]한다. 상태 엔진이 다시 켜질 때 표시가 남아 있으면
 * 철회를 다시 한다(서버는 같은 철회를 다시 받아도 그대로 성공).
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
    const val TEXT_UNREACHABLE = "서버에 연결하지 못했어요. 인터넷 연결을 확인하고 다시 해 주세요."
    const val TEXT_NO_SESSION = "로그인이 끝났어요. 다시 로그인한 뒤 철회해 주세요."
    const val TEXT_NOT_WORKER = "작업자로 로그인되어 있지 않습니다"

    private const val PREFS = "consent_withdraw"
    private const val KEY_PENDING_USER = "pending_user_id"
    private const val KEY_WITHDRAWN_AT = "withdrawn_at"

    /**
     * 서버 응답 [reply]를 작업자에게 보일 실패 문구로 바꾼다. 서버가 철회를 받았으면 null이다. Android API를 쓰지 않아 JVM 테스트로 검사한다.
     * 근무 중 거절(409 ON_DUTY)은 폰이 근무 종료를 아직 서버에 보내지 못한 경우에도 나온다.
     */
    fun failureText(reply: SendReply): String? = when (reply.result) {
        SendResult.SENT -> null
        SendResult.DROPPED ->
            if (reply.status == 409 && reply.code() == ON_DUTY) TEXT_ON_DUTY else "철회하지 못했어요(서버 응답 ${reply.status})."
        SendResult.RETRY -> TEXT_UNREACHABLE
        SendResult.NO_SESSION -> TEXT_NO_SESSION
    }

    /** 서버에 철회를 보내기 전에 [userId] 계정의 철회가 진행 중이라고 디스크에 바로 남긴다. */
    fun markPending(context: Context, userId: Long) {
        prefs(context).edit().putLong(KEY_PENDING_USER, userId).commit()
    }

    /** 진행 중인 철회의 계정 번호. 없으면 null이다. */
    fun pendingUser(context: Context): Long? {
        val prefs = prefs(context)
        return if (prefs.contains(KEY_PENDING_USER)) prefs.getLong(KEY_PENDING_USER, 0) else null
    }

    /** 철회를 마쳤거나 서버가 받지 않아 그만둘 때 표시를 지운다. */
    fun clearPending(context: Context) {
        prefs(context).edit().remove(KEY_PENDING_USER).commit()
    }

    /**
     * 철회해 기록을 지운 시각 [at]을 디스크에 바로 남긴다. 다시 동의한 뒤에도 남겨 [keepAfter]가 쓴다. 원시 측정값에 계정 번호가 없어
     * 지울 때처럼 폰 전체에 하나만 둔다(1인 1폰).
     */
    fun markWithdrawn(context: Context, at: Long) {
        prefs(context).edit().putLong(KEY_WITHDRAWN_AT, at).commit()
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
