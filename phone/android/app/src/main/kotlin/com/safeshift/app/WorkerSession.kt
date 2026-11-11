package com.safeshift.app

import android.content.Context

/**
 * 워치 데이터를 받아도 되는지 네이티브가 판단하는 작업자 세션 값(5단계).
 *
 * 수집 동의를 했고, 메시지를 보낸 워치가 계정에 등록된 워치일 때만 받는다. Flutter 엔진이 없어도(부팅 직후,
 * 앱을 밀어 닫은 뒤) 서비스가 같은 판단을 해야 하므로 Flutter가 아니라 SharedPreferences에 둔다.
 * 받지 않은 청크는 ACK하지 않으므로 워치가 보관했다가 다시 보내고, 다시 로그인하면 그때 받는다.
 *
 * 동의와 등록 워치는 그 값을 알려 준 계정 번호와 함께 남기고, 지금 네이티브 로그인 세션([AuthSession])이 같은
 * 작업자 계정일 때만 쓴다(2026-11-09). 이 값은 Flutter가 로그인 화면에 와야 지워지는데, 화면 없이 도는
 * 서비스에서 refresh 토큰이 거절되어 세션이 끝나거나(6단계) 다른 계정으로 로그인한 직후에는 아직 남아 있기
 * 때문이다.
 */
object WorkerSession {
    private const val PREFS = "worker_session"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_CONSENT = "consent"
    private const val KEY_NODE_ID = "watch_node_id"

    /** [userId] 계정의 동의 여부와 등록 워치를 저장한다. 등록 전이면 [nodeId]가 null이다. */
    fun set(context: Context, userId: Long, consent: Boolean, nodeId: String?) {
        // 로그아웃 직후 프로세스가 죽어도 남지 않도록 디스크에 바로 쓴다(AuthStore와 같은 이유).
        prefs(context).edit()
            .putLong(KEY_USER_ID, userId)
            .putBoolean(KEY_CONSENT, consent)
            .putString(KEY_NODE_ID, nodeId)
            .commit()
    }

    /** 로그아웃할 때 지운다. */
    fun clear(context: Context) {
        prefs(context).edit().clear().commit()
    }

    /** [nodeId] 워치가 보낸 데이터를 받아도 되는지. 워치 메시지마다 부르므로 메인 스레드에서 부르지 않는다. */
    fun accepts(context: Context, nodeId: String): Boolean {
        val prefs = prefs(context)
        val stored = Stored(
            userId = if (prefs.contains(KEY_USER_ID)) prefs.getLong(KEY_USER_ID, 0) else null,
            consent = prefs.getBoolean(KEY_CONSENT, false),
            nodeId = prefs.getString(KEY_NODE_ID, null),
        )
        return accepts(AuthSession.get(context).current(), stored, nodeId)
    }

    /** [userId] 계정이 수집에 동의했는지. 근무 시작 버튼을 막는 데 쓴다(6단계, 서버도 다시 검사한다). */
    fun consentOf(context: Context, userId: Long): Boolean {
        val prefs = prefs(context)
        return prefs.contains(KEY_USER_ID) && prefs.getLong(KEY_USER_ID, 0) == userId && prefs.getBoolean(KEY_CONSENT, false)
    }

    /**
     * 서버가 알려 준 [userId] 계정의 동의 여부로 바꾼다(7단계, 하트비트 응답·근무 시작 403). 저장된 값이 다른 계정의
     * 것이면 건드리지 않는다. 값이 실제로 바뀌었으면 true를 돌려준다. 거짓이 되면 [accepts]가 바로 워치 데이터를 받지 않는다.
     */
    fun updateConsent(context: Context, userId: Long, consent: Boolean): Boolean {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_USER_ID) || prefs.getLong(KEY_USER_ID, 0) != userId) return false
        if (prefs.getBoolean(KEY_CONSENT, false) == consent) return false
        prefs.edit().putBoolean(KEY_CONSENT, consent).commit()
        return true
    }

    /** 저장된 값. 테스트용으로 따로 둔다. */
    data class Stored(val userId: Long?, val consent: Boolean, val nodeId: String?)

    /**
     * 판단 규칙. 로그인 세션이 작업자이고, 저장된 값이 그 계정의 것이고, 동의했고, 보낸 워치가 등록 워치여야 한다.
     * 세션을 지금 읽을 수 없으면(Keystore 일시 오류) [session]이 null이라 받지 않는다. ACK하지 않으므로 워치가
     * 다시 보낸다.
     */
    fun accepts(session: Session?, stored: Stored, nodeId: String): Boolean =
        session != null &&
            session.role == WatchService.WORKER_ROLE &&
            stored.userId == session.userId &&
            stored.consent &&
            stored.nodeId == nodeId

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
