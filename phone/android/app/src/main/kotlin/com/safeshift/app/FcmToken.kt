package com.safeshift.app

import android.content.Context
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * 이 폰의 FCM 토큰을 서버(`users.fcm_token`)에 등록하고 지운다(8단계). 작업자·관리자 모두 등록한다
 * (관리자는 알림 푸시, 작업자는 9단계 SOS 해제를 받는다).
 *
 * 등록 시점: 로그인했을 때, 앱을 켰을 때(세션이 있으면), FCM이 새 토큰을 줬을 때. 로그아웃하면 폰의 토큰을 지운다
 * (서버 로그아웃도 서버 값을 지운다). 서버 로그아웃이 access 토큰 만료로 실패해도, 지운 토큰으로는 FCM이 등록 해제로 답해
 * 서버가 그 값을 지우므로 로그아웃한 폰에 알림이 계속 가지 않는다.
 */
object FcmToken {
    private const val TAG = "SafeShiftPush"

    // 서버 호출은 메인 스레드에서 하지 않는다. 등록 요청이 겹쳐도 차례로 처리한다.
    private val worker = Executors.newSingleThreadExecutor()

    /** 지금 토큰을 FCM에서 받아 등록한다. 세션이 없으면 아무것도 하지 않는다. */
    fun sync(context: Context) {
        val appContext = context.applicationContext
        if (AuthSession.get(appContext).current() == null) return
        try {
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token -> register(appContext, token) }
                .addOnFailureListener { e -> Log.w(TAG, "FCM token unavailable", e) }
        } catch (e: IllegalStateException) {
            // google-services 설정이 없는 빌드(Firebase 초기화 안 됨). 푸시만 쓰지 못한다.
            Log.w(TAG, "Firebase not initialized", e)
        }
    }

    /** [token]을 지금 로그인한 계정에 등록한다. 세션이 없으면 다음 로그인 때 [sync]가 등록한다. */
    fun register(context: Context, token: String) {
        val appContext = context.applicationContext
        worker.execute {
            val auth = AuthSession.get(appContext)
            val session = auth.current() ?: return@execute
            val body = JSONObject().put("token", token).toString()
            val reply = ApiSender(auth).call(session.userId, "PUT", "/api/me/fcm-token", body)
            Log.i(TAG, "fcm token register ${session.role} ${reply.result} ${reply.status}")
        }
    }

    /** 로그아웃할 때 이 폰의 FCM 토큰을 지운다. 다음 로그인 때 새 토큰을 받아 등록한다. */
    fun forget() {
        try {
            FirebaseMessaging.getInstance().deleteToken()
                .addOnFailureListener { e -> Log.w(TAG, "FCM token delete failed", e) }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Firebase not initialized", e)
        }
    }
}
