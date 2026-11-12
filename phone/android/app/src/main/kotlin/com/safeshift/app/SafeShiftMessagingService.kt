package com.safeshift.app

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * FCM 수신 서비스(8단계). `firebase_messaging` 플러그인 없이 이 네이티브 서비스 하나로 받는다(2026-11-11 결정,
 * docs/step-plan.md 8단계 "주의"). 앱이 꺼져 있거나 화면이 꺼져 있어도 Flutter를 띄우지 않고 여기서 알림을 띄운다.
 * 10단계에서는 같은 곳에서 관리자 워치로 넘기고, 9단계 작업자 SOS 해제도 여기서 받는다.
 */
class SafeShiftMessagingService : FirebaseMessagingService() {

    /** 데이터 메시지를 받았다. FCM 작업 스레드에서 불리며, 고우선 메시지는 짧은 시간 안에 끝내야 한다. */
    override fun onMessageReceived(message: RemoteMessage) {
        val receivedAtMs = System.currentTimeMillis()
        val push = PushRules.parse(message.data)
        if (push == null) {
            Log.i(TAG, "push ignored: type=${message.data["type"]}")
            return
        }
        AlertNotifier.handle(applicationContext, push, receivedAtMs)
    }

    /** FCM이 이 폰의 토큰을 새로 줬다(처음 설치, 앱 데이터 삭제, 토큰 교체). 로그인해 있으면 서버에 등록한다. */
    override fun onNewToken(token: String) {
        FcmToken.register(applicationContext, token)
    }

    private companion object {
        const val TAG = "SafeShiftPush"
    }
}
