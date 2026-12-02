package com.lifecare.p_safety_solution

import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * 폰이 알려 준 로그인 역할(10단계 10-3). 폰 → 워치 `/psafety/role` `{"role":"WORKER"|"MANAGER"|"NONE"}`.
 *
 * 관리자 워치는 생체 신호를 재지 않고 알림만 받는다. 그래서 MANAGER면 측정 서비스를 멈추고, 재부팅·폰 메시지로도
 * 다시 켜지 않는다([SamsungTrackingService.startIfEnabled]가 이 값을 본다). 사용자가 켜 둔 측정 의사([TrackingPrefs])는
 * 지우지 않으므로, 같은 워치가 작업자 폰에 다시 붙어 WORKER를 받으면 측정이 되살아난다. NONE(로그아웃)은 측정을 건드리지 않는다.
 */
object WatchRole {
    private const val PREFS = "watch_role"
    private const val KEY_ROLE = "role"
    const val MANAGER = "MANAGER"
    const val WORKER = "WORKER"

    /** 마지막으로 받은 역할. 받은 적이 없으면 null(예전처럼 측정 워치로 동작). */
    fun current(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ROLE, null)

    /** 관리자 워치인지. */
    fun isManager(context: Context): Boolean = current(context) == MANAGER

    /** 폰이 보낸 역할을 저장하고 측정 서비스를 역할에 맞춘다. */
    fun apply(context: Context, payload: ByteArray) {
        val app = context.applicationContext
        val role = try {
            JSONObject(String(payload, Charsets.UTF_8)).optString("role")
        } catch (e: Exception) {
            return
        }
        if (role.isEmpty()) return
        val before = current(app)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ROLE, role).apply()
        if (before != role) WatchLifecycleLog.log(app, "ROLE $before -> $role")
        // 관리자가 아니게 되면(로그아웃 NONE·작업자) 대기 중인 관리자 알림이 뒤늦게 차례로 뜨지 않게 버린다(2026-12-02).
        if (role != MANAGER) AlertPresenter.clearQueue(app, "role $role")
        when (role) {
            // 관리자 워치는 측정하지 않는다. 돌고 있으면 멈춘다.
            MANAGER -> if (SamsungTrackingService.isRunning) {
                app.stopService(Intent(app, SamsungTrackingService::class.java))
                WatchLifecycleLog.log(app, "SERVICE_STOPPED reason=manager role")
            }
            // 작업자 워치로 돌아오면 사용자가 켜 둔 측정을 되살린다.
            WORKER -> SamsungTrackingService.startIfEnabled(app, "worker role")
        }
    }
}
