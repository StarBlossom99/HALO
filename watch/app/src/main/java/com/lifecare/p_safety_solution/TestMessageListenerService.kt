package com.lifecare.p_safety_solution

import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService

/**
 * 1단계 확인용 서비스. 매니페스트에 등록한 리스너가 워치에서 메시지를 받는지 확인한다.
 *
 * 측정 서비스가 돌지 않는 관리자 워치가 알림을 받으려면 이 방식이 필요하다. 폰에서 실패했던
 * 기존 앱의 결과는 워치에 그대로 적용할 수 없어 따로 시험한다. 앱 프로세스가 없어도 메시지가
 * 오면 시스템이 앱을 띄워 이 서비스를 실행한다.
 *
 * 측정이 켜져 있으면 이 서비스와 [SamsungTrackingService]가 모두 회신하므로, 회신에 받은 쪽을
 * 담아 구분한다.
 */
class TestMessageListenerService : WearableListenerService() {
    /** 시스템이 전달한 메시지 중 테스트 메시지에만 폰으로 회신한다. */
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == WatchDataRelay.PATH_TEST) {
            WatchDataRelay.sendTestReply(this, event.sourceNodeId, event.data, WatchDataRelay.RECEIVER_LISTENER)
        }
    }
}
