package com.safeshift.app

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * 관리자 워치 중계와 워치 역할 알림(10단계 10-3).
 *
 * - 관리자 폰이 알림 푸시를 받으면 [forward]가 관리자 워치에 `/psafety/alert/show`를 보낸다(마감 없음 → 워치에 '확인' 버튼).
 * - 관리자가 워치에서 '확인'을 누르면 워치가 `/psafety/alert/cancel`을 보낸다. 관리자 폰은 상시 서비스가 없으므로
 *   매니페스트 등록 [AlertReplyListenerService]가 받아 [confirm]으로 서버에 확인(ACKNOWLEDGED)을 반영하고,
 *   성공하면 워치에 `/psafety/alert/dismiss`를 보낸다. 닫기가 오지 않으면 워치가 다시 보내고, 끝내 안 되면
 *   "폰에서 확인해 주세요"를 띄운다.
 * - [syncRole]은 로그인·앱 시작·로그아웃 때 워치에 `/psafety/role`을 보낸다. 관리자 워치는 센서를 켜지 않는다.
 */
object ManagerWatchRelay {
    private const val TAG = "ManagerWatchRelay"
    const val PATH_ROLE = "/psafety/role"

    /** 관리자 폰이 받은 알림 [push]를 관리자 워치에 띄운다. 워치가 연결돼 있지 않으면 아무 일도 없다. */
    fun forward(context: Context, push: AlertPush) {
        // 워치 화면은 작아 작업자 이름과 사유 문구만 두 줄로 보인다.
        val body = JSONObject()
            .put("alertId", push.alertId.toString())
            .put("reason", push.reasonCode)
            .put("text", "${push.workerName}\n${push.message}")
        WatchLink.sendToNearbyWatch(context, WatchAlerts.PATH_SHOW, body.toString()) { ok ->
            Log.i(TAG, "alert ${push.alertId} forwarded to manager watch ok=$ok wall=${System.currentTimeMillis()}")
        }
    }

    /** 작업자가 취소한 SOS처럼 더 볼 필요가 없어진 알림이 관리자 워치에 떠 있으면 닫는다. */
    fun dismiss(context: Context, alertId: Long) {
        WatchAlerts.sendDismiss(context, alertId.toString())
    }

    /**
     * 관리자 워치에서 '확인'을 눌렀다. 서버에 확인을 반영하고, 반영됐거나 더 할 일이 없으면(409: 작업자가 취소했거나 이미 대응 완료)
     * 워치를 닫는다. 서버 호출을 기다리므로 메인 스레드에서 부르지 않는다. 관리자로 로그인해 있지 않으면 무시한다.
     */
    fun confirm(context: Context, alertIdText: String) {
        val app = context.applicationContext
        val auth = AuthSession.get(app)
        val session = auth.current()
        if (session == null || session.role != "MANAGER") {
            Log.i(TAG, "watch confirm $alertIdText ignored: not a manager session")
            return
        }
        // 시험 알림(test-…)처럼 숫자가 아닌 번호는 서버 알림이 아니다.
        val alertId = alertIdText.toLongOrNull() ?: return
        val body = JSONObject().put("alertStatus", "ACKNOWLEDGED").toString()
        val reply = ApiSender(auth).call(session.userId, "PATCH", "/api/manager/alerts/$alertId", body)
        Log.i(TAG, "watch confirm $alertId -> ${reply.result} ${reply.status}")
        val done = reply.result == SendResult.SENT || reply.status == 409
        if (done) {
            WatchAlerts.sendDismiss(app, alertIdText)
            // SOS 2차: 폰에서 울리던 SOS 알람도 멈춘다(워치는 위 닫기로 멈춤).
            AlertNotifier.stopAlarm(app, alertId, dismissWatch = false)
            // 앱이 열려 있으면 관리자 화면을 새로 읽게 한다.
            AlertNotifier.refreshFlutter(alertId)
        }
    }

    /** 지금 로그인한 역할을 워치에 알린다. 세션이 없으면 NONE이다. */
    fun syncRole(context: Context) {
        val role = AuthSession.get(context.applicationContext).current()?.role ?: "NONE"
        sendRole(context, role)
    }

    /** 워치에 역할 [role](WORKER·MANAGER·NONE)을 보낸다. 워치가 연결돼 있지 않으면 다음 기회(앱 시작·로그인)에 다시 보낸다. */
    fun sendRole(context: Context, role: String) {
        val body = JSONObject().put("role", role).toString()
        WatchLink.sendToNearbyWatch(context, PATH_ROLE, body) { ok -> Log.i(TAG, "role $role sent ok=$ok") }
    }
}
