package com.safeshift.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

/** 앱의 시작 화면. Flutter를 띄우고, Flutter가 네이티브 워치 기능을 부를 채널을 연결한다. */
class MainActivity : FlutterActivity() {
    // 권한 창의 결과를 기다리는 Flutter 호출. 없으면 null이다.
    private var pendingPermissionResult: MethodChannel.Result? = null

    // 알림 권한 창(관리자, 8단계)의 결과를 기다리는 Flutter 호출.
    private var pendingNotificationResult: MethodChannel.Result? = null

    // 위치 권한 창(9단계 SOS)의 결과를 기다리는 Flutter 호출.
    private var pendingLocationResult: MethodChannel.Result? = null

    // 푸시 알림을 눌러 앱을 열었을 때의 알림 번호. Flutter가 시작하며 한 번 가져간다(8단계).
    private var launchAlertId: Long? = null

    // Flutter로 푸시 이벤트를 보내는 채널(8단계). 엔진이 붙어 있을 때만 있다.
    private var pushChannel: MethodChannel? = null

    /** 알림을 눌러 앱이 처음 열렸으면 그 알림 번호를 기억한다(Flutter가 준비되면 가져간다). */
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        launchAlertId = alertIdOf(intent)
        launchAlertId?.let { restoreVolumeAfterTap(it) }
    }

    /**
     * 알림 [alertId]를 눌러 앱을 열었다(반복 소리는 멈춤). 눌린 알림은 자동으로 지워지지만 비동기라 목록에 잠깐 남으므로
     * 빼고 세어, 다른 SOS 알람이 없으면 알람 음량을 되돌린다(PR #139 리뷰).
     */
    private fun restoreVolumeAfterTap(alertId: Long) {
        AlarmVolume.restoreIfQuiet(applicationContext, ignoreId = PushRules.notificationId(alertId))
    }

    /**
     * 앱이 이미 열려 있을 때 알림을 누르면 알림 번호를 보관하고 Flutter에 알린다. 관리자 화면이 떠 있으면 `takeLaunchAlert`로
     * 가져가 바로 열고, 아니면(로그인 화면 등) 보관된 번호를 관리자 화면이 뜰 때 연다(PR #61 리뷰 4).
     */
    // 11단계: 앱 화면이 앞에 있는지 알린다. 앞에 있으면 생체 이상 취소 화면을 알림 없이 바로 띄울 수 있다(CancelNotice).
    override fun onResume() {
        super.onResume()
        visible = true
        // SOS 2차: 알림을 눌러 열었거나 알림 창을 열어 반복 소리가 멈췄으면 올려 둔 알람 음량을 되돌린다.
        AlarmVolume.restoreIfQuiet(applicationContext)
    }

    override fun onPause() {
        visible = false
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val alertId = alertIdOf(intent) ?: return
        launchAlertId = alertId
        restoreVolumeAfterTap(alertId)
        pushChannel?.invokeMethod("alertOpened", mapOf("alertId" to alertId))
    }

    /** 알림이 넘긴 알림 번호. 없으면 null이다. */
    private fun alertIdOf(intent: Intent?): Long? =
        intent?.getLongExtra(AlertNotifier.EXTRA_ALERT_ID, -1L)?.takeIf { it > 0 }

    /** Flutter 엔진이 준비되면 워치 메시지 리스너를 등록하고 채널을 연결한다. */
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        WatchLink.ensureListening(applicationContext)
        // 14단계: 마치지 못한 동의 철회의 지우기를 마저 한다. 동의 화면이면 수신 서비스가 꺼져 있어 여기서 해야 한다.
        StatusEngine.finishPendingWithdraw(applicationContext) { }
        // 로그인 세션 채널. 토큰은 네이티브가 저장하고 갱신한다(AuthChannel.kt).
        AuthChannel.register(applicationContext, flutterEngine.dartExecutor.binaryMessenger)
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
                    // 10단계 워치 알림 시험. remainMs가 있으면 작업자 알림, 없으면 관리자 알림처럼 뜬다.
                    // 워치 ack까지 걸린 시간을 Map으로 돌려준다.
                    "watchAlertTest" -> {
                        WatchLink.ensureListening(applicationContext)
                        val remainMs = call.argument<Number>("remainMs")?.toLong()
                        WatchAlerts.sendTest(applicationContext, remainMs) { runOnUiThread { result.success(it) } }
                    }
                    // 워치 알림 시험 기록(최근 20줄).
                    "watchAlertEvents" -> result.success(WatchAlerts.recentEvents())
                    // 워치에 측정·휴식 일정 전송. 성공 여부를 돌려준다.
                    "sendRestSchedule" -> WatchLink.sendRestSchedule(applicationContext) { result.success(it) }
                    // 수신에 필요한 권한 요청. 서비스를 켤 수 있으면 true를 돌려준다.
                    "requestPermissions" -> requestWatchPermissions(result)
                    // 작업자 수신 서비스 켜기. 켜졌으면 true를 돌려준다.
                    "startVitalsService" -> result.success(WatchService.enable(applicationContext))
                    // 작업자 수신 서비스 끄기. 로그인 화면에 오면 부르므로 작업자 세션과 화면 값도 지운다.
                    "stopVitalsService" -> {
                        WatchService.disable(applicationContext)
                        WatchVitals.clear()
                        // 다시 동의 알림(7단계)은 그 계정의 것이라 로그아웃하면 지운다.
                        ConsentNotice.cancel(applicationContext)
                        background.execute {
                            WorkerSession.clear(applicationContext)
                            runOnUiThread { result.success(null) }
                        }
                    }
                    // 수집 동의 여부와 등록 워치를 계정 번호와 함께 네이티브에 알린다. 지금 로그인한 작업자 계정의 값이고
                    // 둘 다 맞아야 워치 데이터를 받는다. 디스크에 바로 쓰므로 작업 스레드에서 처리한다.
                    "setWorkerSession" -> {
                        val userId = call.argument<Number>("userId")?.toLong()
                        val consent = call.argument<Boolean>("consent") == true
                        val nodeId = call.argument<String>("watchNodeId")
                        // 동의 값을 서버에 물은 시각. 폰 복사본이면 null이다(14단계 동의 철회가 이 둘을 가린다).
                        val askedAt = call.argument<Number>("consentAskedAt")?.toLong()
                        StatusEngine.setWorkerSession(applicationContext, userId, consent, nodeId, askedAt) {
                            runOnUiThread { result.success(null) }
                        }
                    }
                    // 13단계: 작업자 계정의 출생연도를 분석기용으로 네이티브에 남긴다(/api/me를 받았을 때). 없으면 birthYear가 null.
                    "setBirthYear" -> {
                        val userId = call.argument<Number>("userId")?.toLong()
                        val birthYear = call.argument<Number>("birthYear")?.toInt()
                        background.execute {
                            if (userId != null) WorkerSession.setBirthYear(applicationContext, userId, birthYear)
                            runOnUiThread { result.success(null) }
                        }
                    }
                    // 직접 연결된 워치. {nodeId, name} 또는 null을 돌려준다.
                    "connectedWatch" -> WatchLink.connectedWatch(applicationContext) { result.success(it) }
                    // 배터리 최적화 제외 요청.
                    "requestBatteryExemption" -> {
                        requestBatteryExemption()
                        result.success(null)
                    }
                    // 11단계: 생체 이상 취소 화면을 전체 화면으로 띄울 수 있는지. Android 14부터 사용자가 켜야 한다.
                    "fullScreenAlertAllowed" -> result.success(fullScreenAlertAllowed())
                    // 11단계: 전체 화면 알림 허용 설정 화면을 연다.
                    "openFullScreenAlertSettings" -> {
                        openFullScreenAlertSettings()
                        result.success(null)
                    }
                    // 하루치 CSV를 Download 폴더에 저장. {path, lines}를 돌려주고, 데이터가 없으면 path가 null이다.
                    "exportCsv" -> exportCsv(call.argument<String>("day"), call.argument<String>("participant"), result)
                    // 관리자 근무 기록·알림 처리 기록 CSV(7단계). Flutter가 만든 글을 Download 폴더에 저장하고 경로를 돌려준다.
                    "saveDownloadText" -> {
                        val fileName = call.argument<String>("fileName")
                        val text = call.argument<String>("text")
                        if (fileName.isNullOrBlank() || text == null) {
                            result.error("bad_args", "fileName, text가 없습니다", null)
                        } else {
                            Thread {
                                try {
                                    val path = DownloadFile.saveText(applicationContext, fileName, "text/csv", text)
                                    runOnUiThread { result.success(path) }
                                } catch (e: Exception) {
                                    runOnUiThread { result.error("save_failed", e.message ?: e.javaClass.simpleName, null) }
                                }
                            }.start()
                        }
                    }
                    // '내 기록' 그래프. [start, end) 구간의 HR·피부 온도 1분 평균을 {hr, temperature}로 돌려준다.
                    "vitalsTrend" -> {
                        val start = call.argument<Number>("start")?.toLong()
                        val end = call.argument<Number>("end")?.toLong()
                        if (start == null || end == null) {
                            result.error("bad_args", "start, end가 없습니다", null)
                        } else {
                            onDatabase(result) {
                                mapOf(
                                    "hr" to VitalsStore.bucketAverages(
                                        applicationContext, "hr_device", WatchVitals.HR_STATUS_VALID, start, end, TREND_BUCKET_MS,
                                    ),
                                    "temperature" to VitalsStore.bucketAverages(
                                        applicationContext, "temperature", WatchVitals.TEMP_STATUS_VALID, start, end, TREND_BUCKET_MS,
                                        // 미착용 중 온도는 주변 온도라 뺀다. HR은 미착용이면 상태 코드가 -3이라 따로 거르지 않는다.
                                        wornOnly = true,
                                    ),
                                )
                            }
                        }
                    }
                    // '내 기록' 지난 근무와 반응 속도 검사(WorkHistory). 작업자로 로그인하지 않았으면 빈 목록이다.
                    "workHistory" -> {
                        val limit = call.argument<Number>("limit")?.toInt() ?: WORK_HISTORY_LIMIT
                        onDatabase(result) {
                            val userId = AuthSession.get(applicationContext).current()
                                ?.takeIf { it.role == WatchService.WORKER_ROLE }?.userId
                            if (userId == null) {
                                mapOf("shifts" to emptyList<Any>(), "reactions" to emptyList<Any>())
                            } else {
                                WorkHistory.read(applicationContext, userId, limit)
                            }
                        }
                    }
                    // 아래는 디버그 메뉴 '수집 기록' 화면의 라벨(CollectLabelStore).
                    // 블록 시작. at(ms)이 없으면 지금 시각이다. 진행 중이던 블록은 같은 시각에 끝난다. 시작 시각(ms)을 돌려준다.
                    "labelStartBlock" -> {
                        val kind = call.argument<String>("kind")
                        val at = call.argument<Number>("at")?.toLong() ?: System.currentTimeMillis()
                        if (kind == null) {
                            result.error("bad_args", "kind가 없습니다", null)
                        } else {
                            onDatabase(result) { CollectLabelStore.startBlock(applicationContext, kind, call.argument<String>("posture"), at) }
                        }
                    }
                    // 진행 중인 블록 끝내기. 끝낸 시각(ms)을, 진행 중인 블록이 없으면 null을 돌려준다.
                    "labelEndBlock" -> onDatabase(result) { CollectLabelStore.endBlock(applicationContext) }
                    // 메모 남기기. at(ms)이 없으면 지금 시각이다.
                    "labelAddMemo" -> {
                        val note = call.argument<String>("note")
                        val at = call.argument<Number>("at")?.toLong() ?: System.currentTimeMillis()
                        if (note.isNullOrBlank()) {
                            result.error("bad_args", "note가 없습니다", null)
                        } else {
                            onDatabase(result) { CollectLabelStore.addMemo(applicationContext, note, at) }
                        }
                    }
                    // 착용 손목 바꾸기("왼쪽"/"오른쪽").
                    "labelSetWrist" -> {
                        val wrist = call.argument<String>("wrist")
                        if (wrist == null) {
                            result.error("bad_args", "wrist가 없습니다", null)
                        } else {
                            onDatabase(result) { CollectLabelStore.setWrist(applicationContext, wrist) }
                        }
                    }
                    // 마지막으로 고른 착용 손목. 없으면 null이다.
                    "labelWrist" -> onDatabase(result) { CollectLabelStore.wrist(applicationContext) }
                    // 블록이나 메모 하나 지우기.
                    "labelDelete" -> {
                        val id = call.argument<Number>("id")?.toLong()
                        if (id == null) {
                            result.error("bad_args", "id가 없습니다", null)
                        } else {
                            onDatabase(result) { CollectLabelStore.delete(applicationContext, id) }
                        }
                    }
                    // since(ms) 이후의 블록과 메모, 그 전에 시작해 아직 진행 중인 블록. 최근 것부터 Map 목록으로 돌려준다.
                    "labelList" -> {
                        val since = call.argument<Number>("since")?.toLong() ?: 0L
                        onDatabase(result) { CollectLabelStore.list(applicationContext, since) }
                    }
                    // 아래는 6단계 상태 엔진(StatusEngine). 결과는 엔진 스레드에서 오므로 메인 스레드로 넘겨 돌려준다.
                    // 근무 단계, 열린 사유, 남은 outbox 수 등 화면에 보여 줄 지금 상태를 Map으로 돌려준다.
                    "workState" -> StatusEngine.state(applicationContext) { runOnUiThread { result.success(it) } }
                    // 근무 버튼(START_WORK, START_BREAK, END_BREAK, END_WORK). 할 수 없으면 오류 문구를, 되면 null을 돌려준다.
                    // 7단계: 근무 시작에는 근무 시작 설문(survey)과, 했으면 반응 검사 결과(pvt)가 함께 온다.
                    "workAction" -> {
                        val action = call.argument<String>("action")?.let { name -> WorkAction.entries.firstOrNull { it.name == name } }
                        if (action == null) {
                            result.error("bad_args", "action이 없거나 알 수 없습니다", null)
                        } else {
                            val survey = call.argument<Map<String, Any?>>("survey")?.let(::parseSurvey)
                            val pvt = call.argument<Map<String, Any?>>("pvt")?.let(::parsePvt)
                            StatusEngine.workAction(applicationContext, action, survey, pvt) { runOnUiThread { result.success(it) } }
                        }
                    }
                    // 근무 시작 전 워치 연결·착용 확인(시안 v6). 막히면 문구를, 시작할 수 있으면 null을 돌려준다.
                    // 값이 오래됐으면 워치에 상태를 물어 최대 5초 기다리므로 바로 답하지 않을 수 있다.
                    "checkWatchForWorkStart" -> StatusEngine.checkWatchForWorkStart(applicationContext) {
                        runOnUiThread { result.success(it) }
                    }
                    // 근무 시작 설문의 구역 목록 캐시(7단계). 서버에 닿지 못해도 설문 블록을 보여 주려고 마지막으로 받은 목록(JSON)을 둔다.
                    // 화면에 보일 시간표(시안 v8 홈의 회복 리듬 바, 2026-11-17). 저장된 값만 읽는다.
                    "shiftPlan" -> result.success(ShiftSchedule.viewMap(applicationContext))
                    "zoneCache" -> result.success(
                        getSharedPreferences(ZONE_CACHE_PREFS, MODE_PRIVATE).getString(ZONE_CACHE_KEY, null),
                    )
                    "setZoneCache" -> {
                        getSharedPreferences(ZONE_CACHE_PREFS, MODE_PRIVATE).edit()
                            .putString(ZONE_CACHE_KEY, call.argument<String>("json")).apply()
                        result.success(null)
                    }
                    // 디버그 메뉴: 사유 강제 열기·닫기. 실패하면 오류 문구를, 되면 null을 돌려준다.
                    "forceReason" -> {
                        val reason = call.argument<String>("reason")
                        val open = call.argument<Boolean>("open")
                        if (reason == null || reason !in Reasons.DEBUG || open == null) {
                            result.error("bad_args", "reason이나 open이 올바르지 않습니다", null)
                        } else {
                            StatusEngine.forceReason(applicationContext, reason, open) { runOnUiThread { result.success(it) } }
                        }
                    }
                    // 11단계 디버그: 생체 이상 후보를 만들어 10초 취소 흐름을 시작한다. 되면 null, 알릴 수 없으면 이유를 돌려준다.
                    "anomalyCandidate" -> {
                        val skipCooldown = call.argument<Boolean>("skipCooldown") ?: false
                        StatusEngine.raiseAnomalyCandidate(
                            applicationContext, StatusEngine.SOURCE_DEBUG, null, null, skipCooldown,
                            callback = { runOnUiThread { result.success(it) } },
                        )
                    }
                    // 11단계 디버그: 최근 생체 이상 알림(local_alerts) 10개, 새것부터.
                    "recentAnomalyAlerts" -> StatusEngine.recentAnomalyAlerts(applicationContext, 10) { runOnUiThread { result.success(it) } }
                    // 9단계 SOS. open이 참이면 SOS를 열고, 거짓이면 작업자 취소로 닫는다. 되면 null, 안 되면 문구를 돌려준다.
                    "sosAction" -> {
                        val open = call.argument<Boolean>("open")
                        if (open == null) {
                            result.error("bad_args", "open이 없습니다", null)
                        } else {
                            StatusEngine.sosAction(applicationContext, open) { runOnUiThread { result.success(it?.text) } }
                        }
                    }
                    // 다시 동의하기 전에 마치지 못한 철회의 지우기를 끝낸다(14단계). 되면 null, 안 되면 문구.
                    "finishPendingWithdraw" -> StatusEngine.finishPendingWithdraw(applicationContext) { runOnUiThread { result.success(it) } }
                    // 동의 철회(14단계): 서버에 철회를 보내고 이 폰의 생체 데이터를 지운다. 되면 null, 안 되면 작업자에게 보일 문구.
                    // 서버 호출과 지우기를 기다리므로 바로 답하지 않는다.
                    "withdrawConsent" -> StatusEngine.withdrawConsent(applicationContext) { runOnUiThread { result.success(it) } }
                    // 위치를 보내지 못한 마지막 SOS의 위치를 다시 찾는다(9단계, 권한을 나중에 허용한 경우).
                    "retrySosLocation" -> StatusEngine.retrySosLocation(applicationContext) { runOnUiThread { result.success(it) } }
                    // SOS 위치 권한(9단계). SOS 화면을 열 때 미리 요청한다. 정밀·대략 중 하나라도 있으면 true다.
                    "requestLocationPermission" -> requestLocationPermission(result)
                    // 짧은 진동(9단계 SOS 버튼). Flutter HapticFeedback은 기기의 '터치 진동' 설정이 꺼져 있으면 울리지 않아
                    // (예전 앱 utils/haptics.dart 기록) 진동 서비스를 직접 부른다.
                    "vibrate" -> {
                        vibrate(call.argument<Int>("ms") ?: 20, call.argument<Int>("amplitude") ?: VibrationEffect.DEFAULT_AMPLITUDE)
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            }
        // 관리자 푸시(8단계). 알림 권한 요청, 알림을 눌러 연 알림 번호 넘기기, 받은 푸시로 화면 새로고침 알리기.
        val push = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, PUSH_CHANNEL)
        push.setMethodCallHandler { call, result ->
            when (call.method) {
                "requestNotificationPermission" -> requestNotificationPermission(result)
                "takeLaunchAlert" -> {
                    result.success(launchAlertId)
                    launchAlertId = null
                }
                // SOS 2차: 관리자가 앱에서 알림을 확인·대응 완료했다. 울리던 알람과 관리자 워치 화면을 닫는다.
                "alertHandled" -> {
                    val alertId = call.argument<Number>("alertId")?.toLong()
                    if (alertId != null) AlertNotifier.stopAlarm(applicationContext, alertId, dismissWatch = true)
                    result.success(null)
                }
                // PR #139 리뷰: 울린 SOS를 서버에 물어, 다른 관리자가 처리하는 등 더는 '확인 필요'가 아니면 알람을 멈춘다.
                "checkRingingAlerts" -> {
                    AlertNotifier.checkRingingAlerts(applicationContext)
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }
        pushChannel = push
        AlertNotifier.flutterListener = { method, args -> pushChannel?.invokeMethod(method, args) }
        AlertNotifier.ensureChannels(applicationContext)
        // 신호별 최신값을 Flutter로 흘려보낸다.
        EventChannel(flutterEngine.dartExecutor.binaryMessenger, VITALS_CHANNEL)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink) = WatchVitals.attachSink(events)

                override fun onCancel(arguments: Any?) = WatchVitals.detachSink()
            })
    }

    /** 엔진을 떼면 푸시 이벤트를 보낼 곳이 없으므로 비운다. 알림은 계속 네이티브가 띄운다. */
    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        AlertNotifier.flutterListener = null
        pushChannel = null
        super.cleanUpFlutterEngine(flutterEngine)
    }

    /** 관리자 알림 권한(Android 13+)을 요청한다(8단계). 있거나 필요 없으면 바로 true다. */
    private fun requestNotificationPermission(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            result.success(true)
            return
        }
        pendingNotificationResult?.success(false)
        pendingNotificationResult = result
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_REQUEST_CODE)
    }

    /** SOS 위치 권한을 요청한다(9단계). 이미 있으면 창을 띄우지 않고 true다. 거부하면 SOS는 위치 없이 간다. */
    private fun requestLocationPermission(result: MethodChannel.Result) {
        if (SosLocator.hasPermission(this)) {
            result.success(true)
            return
        }
        pendingLocationResult?.success(false)
        pendingLocationResult = result
        requestPermissions(
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            LOCATION_REQUEST_CODE,
        )
    }

    /** [ms]만큼 [amplitude](1~255) 세기로 진동한다. 진동기가 없으면 아무것도 하지 않는다. */
    private fun vibrate(ms: Int, amplitude: Int) {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Vibrator::class.java)
        } ?: return
        if (!vibrator.hasVibrator()) return
        val strength = if (amplitude == VibrationEffect.DEFAULT_AMPLITUDE) amplitude else amplitude.coerceIn(1, 255)
        vibrator.vibrate(VibrationEffect.createOneShot(ms.toLong().coerceIn(1, 1_000), strength))
    }

    /** 블루투스 연결과 알림 권한을 요청한다. 이미 있으면 창을 띄우지 않는다. */
    private fun requestWatchPermissions(result: MethodChannel.Result) {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) {
            result.success(true)
            return
        }
        // 이전 요청이 끝나지 않았다면 그 호출이 영원히 기다리지 않게 먼저 끝낸다.
        pendingPermissionResult?.success(WatchService.hasConnectPermission(this))
        pendingPermissionResult = result
        requestPermissions(needed.toTypedArray(), PERMISSION_REQUEST_CODE)
    }

    /** 권한 창의 결과를 기다리던 Flutter 호출에 돌려준다. */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == LOCATION_REQUEST_CODE) {
            pendingLocationResult?.success(SosLocator.hasPermission(this))
            pendingLocationResult = null
            return
        }
        if (requestCode == NOTIFICATION_REQUEST_CODE) {
            pendingNotificationResult?.success(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            pendingNotificationResult = null
            return
        }
        if (requestCode != PERMISSION_REQUEST_CODE) return
        pendingPermissionResult?.success(WatchService.hasConnectPermission(this))
        pendingPermissionResult = null
    }

    /** 하루치가 수십만 줄이라 별도 스레드에서 CSV를 만들고, 결과는 메인 스레드에서 Flutter로 돌려준다. */
    /**
     * Flutter가 보낸 근무 시작 설문 값을 읽는다(7단계). 필수 값(수면·피로·스트레스·증상)이 없거나 범위를 벗어나면 null이라
     * 설문 없이 근무를 시작하지 않도록 [StatusEngine]이 아니라 여기서 걸러 오류로 돌려준다.
     */
    private fun parseSurvey(map: Map<String, Any?>): StatusStore.StartSurvey? {
        val sleep = (map["sleepMinutes"] as? Number)?.toInt() ?: return null
        val fatigue = (map["fatigue"] as? Number)?.toInt()?.takeIf { it in 1..3 } ?: return null
        val stress = (map["stress"] as? Number)?.toInt()?.takeIf { it in 1..3 } ?: return null
        val symptoms = (map["symptoms"] as? List<*>)?.filterIsInstance<String>() ?: return null
        return StatusStore.StartSurvey(
            zoneId = (map["zoneId"] as? Number)?.toLong(),
            zoneName = map["zoneName"] as? String,
            sleepMinutes = sleep,
            fatigue = fatigue,
            stress = stress,
            symptomsJson = org.json.JSONArray(symptoms).toString(),
            symptomNote = (map["symptomNote"] as? String)?.takeIf { it.isNotBlank() },
        )
    }

    /** Flutter가 보낸 반응 검사 결과를 읽는다(7단계, 근무 시작과 함께 옴). 회차 기록이 없으면 null이다. */
    private fun parsePvt(map: Map<String, Any?>): StatusEngine.PvtResult? {
        val times = (map["reactionMs"] as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }?.takeIf { it.isNotEmpty() } ?: return null
        return StatusEngine.PvtResult(
            takenAt = (map["takenAt"] as? Number)?.toLong() ?: System.currentTimeMillis(),
            reactionMsJson = org.json.JSONArray(times).toString(),
            // 평균은 화면과 같은 값이 되도록 Dart가 계산해 보낸 것을 쓴다(PR #51 리뷰 10). 없으면 반올림으로 구한다.
            meanMs = (map["meanMs"] as? Number)?.toInt() ?: Math.round(times.average()).toInt(),
        )
    }

    private fun exportCsv(day: String?, participant: String?, result: MethodChannel.Result) {
        if (day == null) {
            result.error("bad_args", "day가 없습니다", null)
            return
        }
        Thread {
            try {
                val export = CsvExport.exportDay(applicationContext, day, participant ?: "unknown")
                runOnUiThread { result.success(mapOf("path" to export.path, "lines" to export.lines)) }
            } catch (e: Exception) {
                runOnUiThread { result.error("export_failed", e.message ?: e.javaClass.simpleName, null) }
            }
        }.start()
    }

    /**
     * DB 작업 [work]를 메인 스레드 밖에서 하고 결과를 Flutter로 돌려준다. 실패하면 오류로 돌려준다.
     * 라벨 쓰기가 부른 순서대로 끝나도록 작업자 세션과 같은 단일 스레드를 쓴다.
     */
    private fun onDatabase(result: MethodChannel.Result, work: () -> Any?) {
        background.execute {
            try {
                val value = work()
                runOnUiThread { result.success(if (value == Unit) null else value) }
            } catch (e: Exception) {
                runOnUiThread { result.error("db_failed", e.message ?: e.javaClass.simpleName, null) }
            }
        }
    }

    /** 배터리 최적화에서 제외되지 않았으면 시스템 요청 창을 띄운다. */
    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        val power = getSystemService(PowerManager::class.java) ?: return
        if (power.isIgnoringBatteryOptimizations(packageName)) return
        startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    /**
     * 전체 화면 알림을 쓸 수 있는지(11단계). Android 14(API 34)부터 알람·전화 앱이 아니면 기본으로 꺼져 있어
     * 워치가 알림을 못 띄울 때 폰 취소 화면이 헤드업 알림으로만 뜬다(2026-11-17 SM-S926N에서 확인). 13 이하는 늘 참이다.
     */
    private fun fullScreenAlertAllowed(): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        return getSystemService(android.app.NotificationManager::class.java)?.canUseFullScreenIntent() ?: false
    }

    /** 이 앱의 전체 화면 알림 허용 설정을 연다. 그 화면이 없는 기기면 앱 알림 설정을 연다. */
    private fun openFullScreenAlertSettings() {
        val direct = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))
        val fallback = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        try {
            if (Build.VERSION.SDK_INT >= 34) startActivity(direct) else startActivity(fallback)
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "full screen settings unavailable", e)
            runCatching { startActivity(fallback) }
        }
    }

    companion object {
        /**
         * 앱 화면(MainActivity)이 앞에 떠 있는지(11단계). 떠 있으면 앱이 보이는 상태라 뒤에서 화면을 여는 제한에 걸리지 않으므로
         * [CancelNotice]가 취소 화면을 바로 연다. 화면이 켜져 있고 다른 앱을 쓰는 중이면 거짓이라 위쪽 알림으로만 뜬다.
         */
        @Volatile
        var visible = false
            private set

        // 워치 기능 채널 이름. lib/common/watch/watch_link.dart와 같아야 하므로 함께 바꾼다.
        const val WATCH_CHANNEL = "com.safeshift.app/watch"

        // 근무 시작 설문 구역 목록 캐시(7단계). 계정과 상관없는 구역 목록이라 로그아웃해도 지우지 않는다.
        private const val ZONE_CACHE_PREFS = "zone_cache"
        private const val ZONE_CACHE_KEY = "zones_json"

        // 생체 신호 채널 이름. lib/worker/worker_vitals_controller.dart와 같아야 하므로 함께 바꾼다.
        const val VITALS_CHANNEL = "com.safeshift.app/watch/vitals"

        // 작업자 세션 값을 디스크에 쓰는 스레드. 하나로 두어 지우기·저장이 부른 순서대로 끝나게 한다. 화면이
        // 다시 만들어져도 순서가 섞이지 않도록 액티비티가 아니라 여기에 둔다.
        val background = Executors.newSingleThreadExecutor()

        const val PERMISSION_REQUEST_CODE = 3103

        // 관리자 알림 권한 요청 번호(8단계).
        const val NOTIFICATION_REQUEST_CODE = 3104

        // SOS 위치 권한 요청 번호(9단계).
        const val LOCATION_REQUEST_CODE = 3105

        // 관리자 푸시 채널 이름(8단계). lib/manager/manager_push.dart와 같아야 한다.
        const val PUSH_CHANNEL = "com.safeshift.app/push"

        // '내 기록' 그래프의 평균 간격. 8시간이면 신호마다 약 480점이라 화면에 그리기에 충분하다.
        const val TREND_BUCKET_MS = 60_000L

        /** '내 기록' 지난 근무·반응 검사를 몇 개까지 보일지(새것부터). */
        const val WORK_HISTORY_LIMIT = 14
    }
}
