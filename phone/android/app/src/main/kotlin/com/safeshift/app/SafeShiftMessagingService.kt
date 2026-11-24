package com.safeshift.app

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * FCM 수신 서비스(8단계). `firebase_messaging` 플러그인 없이 이 네이티브 서비스 하나로 받는다(2026-11-11 결정,
 * docs/step-plan.md 8단계 "주의"). 앱이 꺼져 있거나 화면이 꺼져 있어도 Flutter를 띄우지 않고 여기서 알림을 띄운다.
 * 10단계에서는 같은 곳에서 관리자 워치로 넘긴다.
 *
 * 9단계부터 SOS 처리 푸시도 받는다. 작업자 폰은 관리자 확인·해제(`SOS_ACKNOWLEDGED`·`SOS_RESOLVED`)를 [StatusEngine]에 넘기고,
 * 관리자 폰은 '작업자가 SOS를 취소함'(`SOS_CANCELLED`)을 [AlertNotifier]가 띄운다.
 * 11단계부터 작업자 폰은 생체 이상 대응 완료(`VITAL_RESOLVED`)도 받아 [StatusEngine]에 넘긴다.
 * SOS 2차부터 관리자 폰은 'SOS를 누가 확인·대응 완료함'(`SOS_HANDLED`)을 받아 [AlertNotifier]가 알람을 멈춘다.
 */
class SafeShiftMessagingService : FirebaseMessagingService() {

    /** 데이터 메시지를 받았다. FCM 작업 스레드에서 불리며, 고우선 메시지는 짧은 시간 안에 끝내야 한다. */
    override fun onMessageReceived(message: RemoteMessage) {
        val receivedAtMs = System.currentTimeMillis()
        val data = message.data
        PushRules.parse(data)?.let {
            AlertNotifier.handle(applicationContext, it, receivedAtMs)
            return
        }
        PushRules.parseCancelled(data)?.let {
            AlertNotifier.handleCancelled(applicationContext, it)
            return
        }
        // SOS 2차: 이 관리자나 다른 관리자가 SOS를 확인·대응 완료했다. 이 폰의 SOS 알람과 관리자 워치를 멈춘다.
        PushRules.parseHandled(data)?.let {
            AlertNotifier.handleHandled(applicationContext, it)
            return
        }
        PushRules.parseSos(data)?.let {
            Log.i(TAG, "sos ${it.alertId} resolved=${it.resolved} received")
            StatusEngine.onSosPush(applicationContext, it)
            return
        }
        // 11단계: 관리자가 생체 이상을 대응 완료했다. 작업자 폰이 VITAL_ANOMALY 사유를 닫는다.
        PushRules.parseVitalResolved(data)?.let {
            Log.i(TAG, "vital resolved $it received")
            StatusEngine.onVitalResolvedPush(applicationContext, it)
            return
        }
        Log.i(TAG, "push ignored: type=${data["type"]}")
    }

    /** FCM이 이 폰의 토큰을 새로 줬다(처음 설치, 앱 데이터 삭제, 토큰 교체). 로그인해 있으면 서버에 등록한다. */
    override fun onNewToken(token: String) {
        FcmToken.register(applicationContext, token)
    }

    private companion object {
        const val TAG = "SafeShiftPush"
    }
}
