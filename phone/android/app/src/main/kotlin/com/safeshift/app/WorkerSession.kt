package com.safeshift.app

import android.content.Context

/**
 * 워치 데이터를 받아도 되는지 네이티브가 판단하는 작업자 세션 값(5단계).
 *
 * 수집 동의를 했고, 메시지를 보낸 워치가 계정에 등록된 워치일 때만 받는다. Flutter 엔진이 없어도(부팅 직후,
 * 앱을 밀어 닫은 뒤) 서비스가 같은 판단을 해야 하므로 Flutter가 아니라 SharedPreferences에 둔다.
 * 로그아웃하면 지워져서 그 뒤에 온 청크는 저장도 ACK도 하지 않는다. 워치가 ACK를 받을 때까지 보관하므로
 * 다시 로그인하면 그때 받는다.
 */
object WorkerSession {
    private const val PREFS = "worker_session"
    private const val KEY_CONSENT = "consent"
    private const val KEY_NODE_ID = "watch_node_id"

    /** 동의 여부와 등록 워치를 저장한다. 등록 전이면 [nodeId]가 null이다. */
    fun set(context: Context, consent: Boolean, nodeId: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CONSENT, consent)
            .putString(KEY_NODE_ID, nodeId)
            .apply()
    }

    /** 로그아웃할 때 지운다. */
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** [nodeId] 워치가 보낸 데이터를 받아도 되는지. */
    fun accepts(context: Context, nodeId: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_CONSENT, false) && prefs.getString(KEY_NODE_ID, null) == nodeId
    }
}
