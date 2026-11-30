package com.lifecare.p_safety_solution

import android.content.Context
import org.json.JSONObject

/**
 * 작업자 워치 SOS 원 안의 주황 '관리자 확인 대기'(C-15, 2026-11-26 팀 결정, 2026-11-30 홈의 '확인 필요'에서 옮기고 문구를 바꿈).
 * 10초 확인 뒤 관리자에게 알린 생체 이상을 아직 아무도 확인하지 않은 동안 켠다. 보이는 곳은 [SosHoldView]뿐이다.
 *
 * 폰 → 워치 `/psafety/alert/check` `{"pending":true|false}`. 폰 `WatchAlerts.kt`와 경로가 같아야 한다. 폰은 값이 바뀔 때와,
 * 켜져 있는 동안 1분마다(서버 통신과 상관없이) 다시 보낸다. 워치는 폰이 보낸 값만 따르고 스스로 켜지 않는다(PR #191 리뷰). 워치는 [STALE_MS] 넘게 다시 받지 못하면 스스로 끈다(폰이 꺼졌거나 메시지가
 * 사라져 알약이 계속 남지 않게). 워치 앱 프로세스가 다시 떠도 이어지게 값을 파일(SharedPreferences)에 둔다.
 */
object WatchCheckState {
    private const val PREFS = "watch_check"
    private const val KEY_UNTIL = "pending_until"

    // 폰이 켜져 있는 동안 1분마다 다시 보내므로, 3분 동안 소식이 없으면 끈다.
    private const val STALE_MS = 3 * 60_000L

    /** 지금 '확인 필요'를 보여야 하는지. 벽시계 기준이다(워치가 꺼져 있던 시간도 지난 것으로 본다). */
    fun isPending(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_UNTIL, 0L) > System.currentTimeMillis()

    /** 폰이 보낸 값을 반영한다. 참이면 [STALE_MS] 뒤까지 켜 두고, 거짓이면 바로 끈다. */
    fun apply(context: Context, payload: ByteArray) {
        val app = context.applicationContext
        val pending = try {
            JSONObject(String(payload, Charsets.UTF_8)).optBoolean("pending")
        } catch (e: Exception) {
            return
        }
        val before = isPending(app)
        set(app, pending)
        if (before != pending) WatchLifecycleLog.log(app, "CHECK_PENDING $before -> $pending")
    }

    /** 값을 바꾼다. 폰이 보낸 값([apply])으로만 부른다. */
    private fun set(context: Context, pending: Boolean) {
        val until = if (pending) System.currentTimeMillis() + STALE_MS else 0L
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_UNTIL, until).apply()
    }
}
