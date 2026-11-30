package com.lifecare.p_safety_solution

import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService

/**
 * 매니페스트에 등록한 폰 메시지 리스너(10단계).
 *
 * 측정 서비스([SamsungTrackingService])의 리스너는 서비스가 살아 있을 때만 등록돼, 프로세스가 죽으면
 * 폰 메시지를 받을 곳이 없다. 이 서비스는 앱 프로세스가 없어도 메시지가 오면 시스템이 띄워 준다
 * (1단계에서 실기기로 확인).
 *
 * 10-3: 로그인 역할(`/psafety/role`)을 받아 [WatchRole]에 넘긴다.
 *
 * 10-1: 알림 표시(`/psafety/alert/show`)와 닫기(`/psafety/alert/dismiss`)를 받아 [AlertPresenter]로 넘긴다.
 *
 * SOS 2차(2026-11-23): 폰의 SOS 진행 상태(`/psafety/sos/state`)를 [WatchSos]로 넘긴다.
 *
 * 10-4: 폰은 연결돼 있는 동안 1분마다 `set_interval`을, 연결을 확인할 때 `ping`을 보낸다. 이 메시지를
 * 받았는데 사용자가 측정을 켜 둔 상태([TrackingPrefs])이고 서비스가 꺼져 있으면 다시 켠다. 서비스가
 * 살아 있으면 같은 메시지를 서비스 리스너도 받아 처리하므로, 여기서는 되살리기만 하고 회신하지 않는다
 * (회신하면 PONG이 두 번 간다).
 */
class PhoneMessageListenerService : WearableListenerService() {
    /** 알림 메시지는 [AlertPresenter]로 넘기고, ping·set_interval이면 측정 서비스가 꺼져 있는지 보고 다시 켠다. */
    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            // 10-1: 알림은 측정 서비스가 아니라 여기서만 받는다(관리자 워치는 측정 서비스가 없다).
            WatchDataRelay.PATH_ALERT_SHOW -> AlertPresenter.show(this, event.sourceNodeId, event.data)
            WatchDataRelay.PATH_ALERT_DISMISS -> AlertPresenter.dismiss(this, event.data)
            // 10-3: 관리자 워치면 측정을 멈추고 알림만 받는다.
            WatchDataRelay.PATH_ROLE -> WatchRole.apply(this, event.data)
            // SOS 2차: 폰이 보낸 SOS 진행 상태(워치·폰 어느 쪽에서 누른 SOS든).
            WatchDataRelay.PATH_SOS_STATE -> WatchSos.onState(this, event.data)
            // C-15: 관리자에게 보낸 생체 이상을 아직 아무도 확인하지 않았는지(SOS 원 안 '관리자 확인 대기').
            WatchDataRelay.PATH_ALERT_CHECK -> WatchCheckState.apply(this, event.data)
            WatchDataRelay.PATH_PING, WatchDataRelay.PATH_SET_INTERVAL ->
                // 이미 돌고 있거나 사용자가 '연동 해제'했으면 startIfEnabled가 아무것도 하지 않는다.
                SamsungTrackingService.startIfEnabled(this, "phone ${event.path.substringAfterLast('/')}")
        }
    }
}
