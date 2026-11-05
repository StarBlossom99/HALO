package com.safeshift.app

import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/** 앱의 시작 화면. Flutter를 띄우고, Flutter가 네이티브 워치 기능을 부를 채널을 연결한다. */
class MainActivity : FlutterActivity() {
    /** Flutter 엔진이 준비되면 워치 메시지 리스너를 등록하고 MethodChannel을 연결한다. */
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        WatchLink.ensureListening(applicationContext)
        // Dart의 호출 이름을 WatchLink의 기능으로 연결한다.
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, WATCH_CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    // 워치 연결 상태 확인. 결과는 REACHABLE 같은 문자열로 돌려준다.
                    "checkConnection" -> WatchLink.checkReachability(applicationContext) {
                        result.success(it.name)
                    }
                    // 테스트 메시지 1회 왕복. 받은 쪽별 시간을 Map으로 돌려준다.
                    "sendTest" -> WatchLink.sendTest(applicationContext) { result.success(it) }
                    // 워치에 측정·휴식 일정 전송. 성공 여부를 돌려준다.
                    "sendRestSchedule" -> WatchLink.sendRestSchedule(applicationContext) { result.success(it) }
                    else -> result.notImplemented()
                }
            }
    }

    private companion object {
        // 워치 기능 채널 이름. lib/common/watch/watch_link.dart와 같아야 하므로 함께 바꾼다.
        const val WATCH_CHANNEL = "com.safeshift.app/watch"
    }
}
