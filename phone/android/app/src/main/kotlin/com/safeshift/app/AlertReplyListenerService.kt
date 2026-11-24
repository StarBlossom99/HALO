package com.safeshift.app

import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService

/**
 * 워치의 알림 회신 중 관리자 '확인'을 받는 매니페스트 등록 리스너(10단계 10-3).
 *
 * 폰의 워치 메시지는 원래 실행 중에 붙이는 리스너([WatchLink])로 받는다. 예전 앱에서 매니페스트 방식이
 * 센서 데이터를 안정적으로 받지 못했기 때문이다. 하지만 관리자 폰에는 그 리스너를 붙여 둘 상시 서비스가 없어,
 * 가끔 오는 '확인' 하나만 이 서비스로 받는다(2026-11-16 결정, 실기기로 깨어나는지 확인한다).
 *
 * 작업자 폰도 같은 메시지를 받지만 작업자의 취소는 [WatchLink]의 리스너가 처리하므로 여기서는 관리자 세션일 때만
 * [ManagerWatchRelay.confirm]을 부른다. 이 콜백은 작업 스레드에서 불려 서버 호출을 기다려도 된다.
 *
 * SOS 2차(2026-11-23): 작업자 워치의 SOS 요청(`/psafety/sos/request`)도 받는다. SOS는 폰 앱이 죽어 있어도 받아야 하기 때문이다.
 */
class AlertReplyListenerService : WearableListenerService() {
    /** 관리자 워치의 '확인'이면 서버에 반영하고, 작업자 워치의 SOS 요청이면(SOS 2차) SOS를 연다. */
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == WatchSos.PATH_REQUEST) {
            // 작업자 폰 앱이 죽어 있거나 런타임 리스너가 아직 없을 때도 받는다. 두 리스너가 다 받으면 WatchSos가 한 번만 연다.
            WatchSos.onRequest(this, event.data)
            return
        }
        if (event.path != WatchAlerts.PATH_CANCEL) return
        val alertId = try {
            org.json.JSONObject(String(event.data, Charsets.UTF_8)).optString("alertId")
        } catch (e: Exception) {
            return
        }
        android.util.Log.i("AlertReplyListener", "watch reply $alertId wall=${System.currentTimeMillis()}")
        ManagerWatchRelay.confirm(this, alertId)
    }
}
