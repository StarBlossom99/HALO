package com.safeshift.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

/**
 * 앱 전체에서 하나뿐인 로그인 세션([AuthCore]).
 *
 * 화면 없이 도는 네이티브 서비스(6단계 상태 전송·하트비트)도 여기서 토큰을 읽고 갱신한다. 401을 받으면
 * `refresh(받은 토큰)` 뒤 `current()`를 다시 읽는다. 메인 스레드에서 부르지 않는다.
 */
object AuthSession {
    @Volatile
    private var core: AuthCore? = null

    fun get(context: Context): AuthCore =
        core ?: synchronized(this) {
            core ?: context.applicationContext.let { app ->
                // 서버가 갱신을 거절해 세션이 끝나면 다시 로그인 알림을 띄운다(C-4).
                AuthCore(AuthStore(app), HttpAuthServer()) { revoked -> SessionNotice.show(app, revoked.role) }
            }.also { core = it }
        }
}

/**
 * Flutter의 `AuthService`가 부르는 채널. 결과는 메인 스레드에서 돌려준다. 채널 이름은
 * lib/common/auth/auth_service.dart와 같아야 한다.
 *
 * 서버를 부르는 호출(로그인·갱신·로그아웃)은 작업 스레드 하나에서 차례로 처리한다. 앱 시작의 `restore`는
 * 저장값만 읽으므로 따로 처리한다. 네이티브 서비스가 갱신으로 서버를 기다리는 중(최대 10초)에 앱을 켜도
 * 시작이 그 뒤에서 기다려 5초 제한에 걸리지 않게 하기 위해서다(PR #23 리뷰).
 */
object AuthChannel {
    const val NAME = "com.safeshift.app/auth"

    private val worker = Executors.newSingleThreadExecutor()
    private val reader = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun register(context: Context, messenger: BinaryMessenger) {
        val appContext = context.applicationContext
        MethodChannel(messenger, NAME).setMethodCallHandler { call, result ->
            val executor = if (call.method == "restore") reader else worker
            executor.execute {
                val reply = try {
                    Result.success(handle(appContext, AuthSession.get(appContext), call))
                } catch (e: Exception) {
                    Result.failure(e)
                }
                main.post {
                    reply.fold(
                        onSuccess = { if (it === NOT_IMPLEMENTED) result.notImplemented() else result.success(it) },
                        onFailure = { result.error("auth_failed", it.message ?: it.javaClass.simpleName, null) },
                    )
                }
            }
        }
    }

    // 모르는 메서드 표시.
    private val NOT_IMPLEMENTED = Any()

    private fun handle(context: Context, auth: AuthCore, call: MethodCall): Any? = when (call.method) {
        // 앱을 켤 때. 서버 주소를 기억하고 저장된 세션과 마지막 아이디를 돌려준다.
        // 세션이 있으면 FCM 토큰을 다시 등록한다(8단계). 토큰이 바뀌었거나, 8단계 앱을 처음 깐 뒤 로그인한 채로 켠 경우다.
        "restore" -> {
            call.argument<String>("baseUrl")?.let(auth::configure)
            FcmToken.sync(context)
            // 10단계: 워치에 지금 역할을 알린다(관리자 워치는 센서를 끔).
            ManagerWatchRelay.syncRole(context)
            snapshot(auth)
        }
        // 예전 버전이 Flutter에 저장한 세션을 옮긴다.
        "importLegacy" -> {
            val session = call.argument<Map<*, *>>("session")?.let(Session::fromMap)
            auth.importLegacy(session, call.argument<String>("loginId"))
            snapshot(auth)
        }
        "login" -> {
            val login = auth.login(
                call.argument<String>("baseUrl") ?: error("baseUrl이 없습니다"),
                call.argument<String>("loginId") ?: "",
                call.argument<String>("password") ?: "",
            )
            // 로그인했으면 이 폰의 FCM 토큰을 그 계정에 등록한다(8단계). 서버가 같은 토큰을 가진 앞 계정 값은 지운다.
            if (login.session != null) FcmToken.sync(context)
            // 다시 로그인했으면 '로그인이 끝났습니다' 알림을 지운다(C-4).
            if (login.session != null) SessionNotice.cancel(context)
            // 10단계: 로그인한 역할을 워치에 알린다.
            if (login.session != null) ManagerWatchRelay.syncRole(context)
            mapOf("session" to login.session?.toMap(), "message" to login.message)
        }
        "refresh" -> {
            val outcome = auth.refresh(call.argument<String>("staleAccessToken"))
            mapOf("outcome" to outcome.name, "session" to auth.current()?.toMap())
        }
        "logout" -> {
            // 서버 로그아웃이 서버의 FCM 토큰도 지운다. 폰의 토큰도 지워, 서버 호출이 실패했어도 이 폰에 알림이 계속 가지 않게 한다.
            auth.logout()
            FcmToken.forget()
            // 직접 로그아웃했으면 남아 있던 '로그인이 끝났습니다' 알림도 지운다(C-4).
            SessionNotice.cancel(context)
            // 10단계: 로그아웃하면 워치 역할도 비운다.
            ManagerWatchRelay.sendRole(context, "NONE")
            null
        }
        else -> NOT_IMPLEMENTED
    }

    private fun snapshot(auth: AuthCore): Map<String, Any?> =
        mapOf("session" to auth.current()?.toMap(), "loginId" to auth.lastLoginId())
}
