package com.safeshift.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject

/**
 * 폰 → 워치 알림 메시지(10단계 10-1).
 *
 * 경로 문자열은 워치 `WatchDataRelay.kt`와 같아야 하므로 함께 바꾼다. 형식은 [docs/guide.md] "워치·폰 메시지".
 * - `/psafety/alert/show` 폰 → 워치 `{"alertId","reason","text","remainMs"}`: 알림 띄우기. 관리자 알림은 `remainMs` 없음
 * - `/psafety/alert/ack` 워치 → 폰 `{"alertId"}`: 워치가 알림을 띄움
 * - `/psafety/alert/cancel` 워치 → 폰 `{"alertId"}`: 작업자 '오알림 취소' 또는 관리자 '확인'
 * - `/psafety/alert/help` 워치 → 폰 `{"alertId"}`: 작업자 '도움이 필요해요'(C-11, 2026-11-26). 마감 전이어도 바로 관리자에게 보낸다
 * - `/psafety/alert/dismiss` 폰 → 워치 `{"alertId","result"}`: 워치 화면 닫기. `result`(11단계)는 CANCELLED·SENT·없음
 * - `/psafety/alert/check` 폰 → 워치 `{"pending"}`: 워치 홈 '확인 필요'(C-15, 2026-11-26). 관리자에게 보낸 생체 이상을 아직
 *   아무도 확인하지 않았으면 참이다. 참인 동안 1분마다(서버 통신과 상관없이) 다시 보내고, 워치는 3분 넘게 소식이 없으면 스스로
 *   끈다. 워치는 이 값만 따른다(스스로 켜지 않음)
 *
 * 디버그 화면의 시험 알림(번호가 `test-`로 시작)은 여기서 처리한다. 생체 이상 후보의 10초 취소 흐름(11단계)은
 * [StatusEngine]이 이 객체로 보내고, 워치의 ack·취소는 엔진으로 넘긴다. 관리자 워치로 넘기는 것은 10-3([ManagerWatchRelay]).
 */
object WatchAlerts {
    private const val TAG = "WatchAlerts"

    const val PATH_SHOW = "/psafety/alert/show"
    const val PATH_ACK = "/psafety/alert/ack"
    const val PATH_CANCEL = "/psafety/alert/cancel"
    const val PATH_HELP = "/psafety/alert/help"
    const val PATH_DISMISS = "/psafety/alert/dismiss"
    const val PATH_CHECK = "/psafety/alert/check"

    // 시험 알림 번호 앞에 붙인다. 이 번호의 취소는 폰이 바로 닫기로 답한다(진짜 알림 처리는 11단계).
    private const val TEST_PREFIX = "test-"

    // 워치의 ack를 기다리는 최대 시간. 넘기면 ack 없음으로 끝낸다.
    private const val ACK_TIMEOUT_MS = 10_000L

    // 디버그 화면에 보여 줄 최근 기록 수.
    private const val MAX_EVENTS = 20

    private val handler = Handler(Looper.getMainLooper())
    private var seq = 0

    /** ack를 기다리는 시험 알림. 보낸 시각(elapsedRealtime)과 끝났을 때 부를 콜백. */
    private class PendingTest(val alertId: String, val sentAt: Long, val callback: (Map<String, Any?>) -> Unit)

    private var pending: PendingTest? = null
    private val ackTimeout = Runnable { finishTest(null) }

    /** 최근 시험 기록(오래된 것부터). 메인 스레드에서만 고친다. */
    private val events = ArrayDeque<String>()

    /**
     * 연결된 워치에 시험 알림을 보내고, 워치 ack까지 걸린 시간을 [callback]으로 돌려준다.
     * [remainMs]가 있으면 작업자 알림(남은 초와 '오알림 취소'), 없으면 관리자 알림('확인')처럼 뜬다.
     * 결과: `alertId`, `sent`(전송 성공), `ackMs`(보낸 뒤 ack까지 ms, 없으면 null).
     */
    fun sendTest(context: Context, remainMs: Long?, callback: (Map<String, Any?>) -> Unit) {
        handler.post {
            // 앞 시험이 끝나지 않았으면 결과 없이 끝내고 새로 시작한다.
            finishTest(null)
            val alertId = "$TEST_PREFIX${System.currentTimeMillis() % 100000}-${++seq}"
            val body = JSONObject().put("alertId", alertId).put("reason", "TEST").put("text", "워치 알림 시험")
            if (remainMs != null) body.put("remainMs", remainMs)
            val sentAt = SystemClock.elapsedRealtime()
            pending = PendingTest(alertId, sentAt, callback)
            // logcat 시각으로 워치 수신 시각과 비교할 수 있게 벽시계도 남긴다.
            Log.i(TAG, "ALERT_SEND id=$alertId wall=${System.currentTimeMillis()} remainMs=$remainMs")
            WatchLink.sendToNearbyWatch(context, PATH_SHOW, body.toString()) { ok ->
                handler.post {
                    record("보냄 $alertId ${if (ok) "성공" else "실패"}")
                    if (!ok) finishTest(null, sent = false)
                }
            }
            handler.postDelayed(ackTimeout, ACK_TIMEOUT_MS)
        }
    }

    /**
     * 워치 화면을 닫으라고 보낸다. [result]가 있으면(11단계, CANCELLED·SENT) 워치가 "취소했습니다"·"이미 관리자에게 전송됨"을
     * 잠깐 보여 준 뒤 닫는다. 없으면 바로 닫는다(0.1.14 이하 워치는 result를 무시하고 닫음).
     */
    fun sendDismiss(context: Context, alertId: String, result: String? = null, callback: (Boolean) -> Unit = {}) {
        val json = JSONObject().put("alertId", alertId)
        if (result != null) json.put("result", result)
        val body = json.toString()
        WatchLink.sendToNearbyWatch(context, PATH_DISMISS, body) { ok ->
            handler.post { record("닫기 $alertId ${result ?: ""} ${if (ok) "성공" else "실패"}") }
            callback(ok)
        }
    }

    // adb로 시험 알림을 보내는 방송. debug 빌드에서만 등록한다.
    // 예: adb shell am broadcast -a com.safeshift.app.DEBUG_WATCH_ALERT --el remainMs 5000
    // (remainMs를 빼면 관리자 알림처럼 뜬다.) 결과는 logcat의 WatchAlerts 태그(ALERT_SEND·ALERT_ACK)로 본다.
    private const val ACTION_DEBUG_ALERT = "com.safeshift.app.DEBUG_WATCH_ALERT"
    private const val ACTION_DEBUG_DAY_PLAN = "com.safeshift.app.DEBUG_DAY_PLAN"
    private const val ACTION_DEBUG_SHIFT_PARAMS = "com.safeshift.app.DEBUG_SHIFT_PARAMS"
    private const val ACTION_DEBUG_ANOMALY = "com.safeshift.app.DEBUG_ANOMALY"
    private var debugTriggerRegistered = false

    /**
     * 휴식 15초 창처럼 사람이 맞추기 어려운 때에 알림 도착 시간을 재려고, PC가 adb로 시험 알림을 보내게 한다.
     * 앱이 debuggable(debug 빌드)일 때만 등록하므로 release 빌드에는 이 입구가 없다.
     */
    fun registerDebugTrigger(context: Context) {
        val app = context.applicationContext
        val debuggable = (app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable || debugTriggerRegistered) return
        debugTriggerRegistered = true
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, intent: android.content.Intent) {
                val remainMs = if (intent.hasExtra("remainMs")) intent.getLongExtra("remainMs", 0L) else null
                sendTest(app, remainMs) { Log.i(TAG, "DEBUG_ALERT_RESULT $it") }
            }
        }
        // 10단계 10-6 시험: 1분을 minuteMs로 줄인 하루 시간표를 지금 시각부터 워치에 보낸다(연결 끊김 중 구간 바꾸기 확인).
        // 예: adb shell am broadcast -a com.safeshift.app.DEBUG_DAY_PLAN --el minuteMs 5000 --ei work 50 --ei rest 10
        val planReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, intent: android.content.Intent) {
                val minuteMs = intent.getLongExtra("minuteMs", 5_000L)
                val params = DayPlan.Params(intent.getIntExtra("work", 50), intent.getIntExtra("rest", 10))
                val json = DayPlan.json(System.currentTimeMillis(), params, minuteMs)
                WatchLink.sendDayPlan(app, json) { ok -> Log.i(TAG, "DEBUG_DAY_PLAN sent=$ok minuteMs=$minuteMs bytes=${json.length}") }
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(
            app, planReceiver, android.content.IntentFilter(ACTION_DEBUG_DAY_PLAN), androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        )
        // 13단계 시험: 진행 중인 근무의 시간표 값(분)을 바꿔 점심 유예와 휴식·점심 자동 기록을 짧게 본다. 빼 놓은 값은 지금 값이다.
        // 폰 판정과 워치 하루 시간표가 함께 바뀐다(점심만 바꿔도 [DayPlan.id]가 달라진다). 시험 계정으로만 쓰고, 그 근무의 분석 기록은
        // 쓰지 않는다.
        // 예(근무 시작 3분 뒤부터 2분 점심): adb shell am broadcast -a com.safeshift.app.DEBUG_SHIFT_PARAMS --ei lunchStart 3 --ei lunch 2
        // 결과는 logcat StatusEngine 태그의 PLANNED_BREAK와 상태 보고로 본다.
        val shiftReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, intent: android.content.Intent) {
                val now = ShiftSchedule.active(app)?.params
                if (now == null) {
                    Log.i(TAG, "DEBUG_SHIFT_PARAMS ignored: no active shift")
                    return
                }
                // 휴식 창(T−2 ~ T+7)이 서로 겹치지 않게 작업·휴식은 10분 아래로 내리지 않는다.
                val params = DayPlan.Params(
                    workMinutes = intent.getIntExtra("work", now.workMinutes).coerceAtLeast(10),
                    breakMinutes = intent.getIntExtra("rest", now.breakMinutes).coerceAtLeast(10),
                    lunchStartMinutes = intent.getIntExtra("lunchStart", now.lunchStartMinutes).coerceAtLeast(1),
                    lunchMinutes = intent.getIntExtra("lunch", now.lunchMinutes).coerceAtLeast(1),
                )
                ShiftSchedule.overrideForDebug(app, params)
                WatchVitals.resendSchedule()
                StatusEngine.poke()
                Log.i(TAG, "DEBUG_SHIFT_PARAMS $params")
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(
            app, shiftReceiver, android.content.IntentFilter(ACTION_DEBUG_SHIFT_PARAMS), androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        )
        // 11단계 시험: 생체 이상 후보를 만든다. 반복 시험을 위해 쿨다운을 넘기고(skipCooldown), 열린 VITAL_ANOMALY를 먼저
        // 닫고(closeFirst), 만든 뒤 cancelAfterMs에 취소를 보낼 수 있다(마감 9.9초 무렵 취소 20회 시험).
        // 예: adb shell am broadcast -a com.safeshift.app.DEBUG_ANOMALY --ez skipCooldown true --ez closeFirst true --el cancelAfterMs 9900
        // 결과는 logcat StatusEngine 태그의 ALERT_RAISED·ALERT_CANCEL·ALERT_RESOLVED로 본다.
        val anomalyReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, intent: android.content.Intent) {
                val skipCooldown = intent.getBooleanExtra("skipCooldown", false)
                val cancelAfterMs = intent.getLongExtra("cancelAfterMs", -1L)
                val raise = {
                    StatusEngine.raiseAnomalyCandidate(
                        app, StatusEngine.SOURCE_DEBUG, null, null, skipCooldown,
                        callback = { error -> if (error != null) Log.i(TAG, "DEBUG_ANOMALY blocked: $error") },
                        onRaised = { key ->
                            // 취소는 워치에서 온 것처럼 메인 스레드에서 엔진으로 넣는다(엔진 스레드의 마감 처리와 겨루게).
                            if (cancelAfterMs >= 0) {
                                handler.postDelayed(
                                    { StatusEngine.cancelAnomalyAlert(app, key, StatusEngine.CANCEL_FROM_DEBUG) { Log.i(TAG, "DEBUG_ANOMALY_CANCEL key=$key result=$it") } },
                                    cancelAfterMs,
                                )
                            }
                        },
                    )
                }
                if (intent.getBooleanExtra("closeFirst", false)) {
                    StatusEngine.forceReason(app, Reasons.VITAL_ANOMALY, false) { raise() }
                } else {
                    raise()
                }
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(
            app, anomalyReceiver, android.content.IntentFilter(ACTION_DEBUG_ANOMALY), androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        )
        // adb shell의 방송을 받아야 하므로 EXPORTED로 등록한다(debug 빌드 한정).
        androidx.core.content.ContextCompat.registerReceiver(
            app, receiver, android.content.IntentFilter(ACTION_DEBUG_ALERT), androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        )
        Log.i(TAG, "debug alert trigger registered")
    }

    /**
     * 워치 홈 '확인 필요'(C-15)를 켜거나 끈다. 가까운 워치가 없으면 보내지 못한다. 결과는 [done]으로 알려 주고(다른 스레드),
     * 실패하면 [StatusEngine]이 다음 주기(1분)에 다시 보낸다.
     */
    fun sendCheckState(context: Context, pending: Boolean, done: (Boolean) -> Unit) {
        val body = JSONObject().put("pending", pending).toString()
        WatchLink.sendToNearbyWatch(context.applicationContext, PATH_CHECK, body) { ok ->
            Log.i(TAG, "CHECK_STATE pending=$pending sent=$ok")
            done(ok)
        }
    }

    /** 디버그 화면용 최근 기록을 돌려준다. */
    fun recentEvents(): List<String> = events.toList()

    /** [WatchLink]의 메시지 리스너가 알림 경로(ack·cancel·help)를 넘겨준다. 다른 경로면 false. */
    fun onMessage(context: Context, path: String, data: ByteArray): Boolean {
        if (path == PATH_HELP) {
            // '도움이 필요해요'(C-11)는 시험 알림 기록과 상관없이 상태 엔진으로 바로 넘긴다.
            val id = runCatching { JSONObject(String(data, Charsets.UTF_8)).optString("alertId") }.getOrDefault("")
            Log.i(TAG, "ALERT_HELP id=$id wall=${System.currentTimeMillis()}")
            if (id.isNotEmpty() && !id.startsWith(TEST_PREFIX)) StatusEngine.helpAnomalyAlert(context, id, StatusEngine.HELP_FROM_WATCH, null)
            // 시험 알림이면 폰이 바로 '전송됨'으로 닫아 워치 화면 흐름만 시험할 수 있게 한다.
            if (id.startsWith(TEST_PREFIX)) handler.post { record("도움 요청 $id"); sendDismiss(context, id, CancelRules.DismissResult.SENT) }
            return true
        }
        if (path != PATH_ACK && path != PATH_CANCEL) return false
        val alertId = try {
            JSONObject(String(data, Charsets.UTF_8)).optString("alertId")
        } catch (e: Exception) {
            Log.w(TAG, "bad $path payload", e)
            return true
        }
        val now = SystemClock.elapsedRealtime()
        Log.i(TAG, "${if (path == PATH_ACK) "ALERT_ACK" else "ALERT_CANCEL"} id=$alertId wall=${System.currentTimeMillis()}")
        // 11단계: 시험 알림이 아니면 상태 엔진의 생체 이상 알림이다. 취소·ack 처리는 엔진 한 곳에서 한다.
        // 관리자 워치의 '확인'(숫자 번호)도 여기로 오지만 엔진이 모르는 번호라 아무 일도 하지 않는다(관리자 처리는 AlertReplyListenerService).
        if (!alertId.startsWith(TEST_PREFIX) && alertId.isNotEmpty()) {
            if (path == PATH_ACK) {
                StatusEngine.onAlertAck(context, alertId)
            } else {
                StatusEngine.cancelAnomalyAlert(context, alertId, StatusEngine.CANCEL_FROM_WATCH, null)
            }
        }
        handler.post {
            val test = pending
            val sinceSend = if (test != null && test.alertId == alertId) "${now - test.sentAt}ms" else "-"
            if (path == PATH_ACK) {
                record("ack $alertId (보낸 뒤 $sinceSend)")
                if (test != null && test.alertId == alertId) finishTest(now - test.sentAt)
            } else {
                record("취소 $alertId")
                // 시험 알림은 폰이 바로 닫는다. 진짜 알림의 취소·마감 처리는 11단계에서 한 곳에서 한다.
                if (alertId.startsWith(TEST_PREFIX)) sendDismiss(context, alertId)
            }
        }
        return true
    }

    /** 기다리던 시험을 끝내고 결과를 콜백으로 돌려준다. 진행 중이 아니면 아무 일도 없다. */
    private fun finishTest(ackMs: Long?, sent: Boolean = true) {
        handler.removeCallbacks(ackTimeout)
        val test = pending ?: return
        pending = null
        if (ackMs == null && sent) record("ack 없음 ${test.alertId}")
        test.callback(mapOf("alertId" to test.alertId, "sent" to sent, "ackMs" to ackMs))
    }

    /** 최근 기록에 시각과 함께 한 줄을 더한다. */
    private fun record(line: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.KOREA).format(java.util.Date())
        events.addLast("$time $line")
        while (events.size > MAX_EVENTS) events.removeFirst()
    }
}
