package com.lifecare.p_safety_solution

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.google.android.gms.wearable.Wearable
import org.json.JSONObject

/**
 * 폰이 보낸 알림을 워치에 띄우고 닫는 곳(10단계 10-1).
 *
 * 흐름:
 * 1. 폰 → `/psafety/alert/show` `{"alertId","reason","text","remainMs"}`를 [PhoneMessageListenerService]가
 *    받아 [show]를 부른다. 측정 서비스가 꺼져 있어도(관리자 워치 포함) 시스템이 앱을 띄워 준다.
 * 2. 전체 화면 알림(full-screen intent)으로 [AlertActivity]를 띄운다. 화면이 꺼져 있으면 켜진다.
 *    진동은 알림 채널이 아니라 여기서 직접 울린다(알람 용도라 방해 금지 영향을 덜 받는다).
 * 3. 알림을 올리면 폰에 `/psafety/alert/ack` `{"alertId"}`를 보낸다(11단계: 2초 안에 안 오면 폰에도 띄움).
 * 4. 화면의 버튼은 `/psafety/alert/cancel` `{"alertId"}`를 보낸다(작업자 '오알림 취소', 관리자 '확인').
 * 5. 폰 → `/psafety/alert/dismiss` `{"alertId","result"}`면 [dismiss]로 알림과 화면을 닫는다. 11단계부터 `result`가
 *    CANCELLED면 "취소했습니다", SENT면 "이미 관리자에게 전송됨"을 잠깐 보여 준 뒤 닫는다.
 *
 * 마감은 시각이 아니라 남은 ms(`remainMs`)로 받는다. 워치와 폰의 시계가 다를 수 있어, 받은 순간부터
 * 워치의 [SystemClock.elapsedRealtime]으로 센다. 관리자 알림은 `remainMs`가 없다.
 *
 * 관리자 알림 대기열(2026-12-02): 화면에는 알림 하나만 띄우되, 떠 있는 동안 온 관리자 알림은 덮어쓰지 않고 [queue]에 둔다.
 * 그 전에는 뒤 알림이 앞 알림을 덮어 앞 알림을 워치에서 확인할 수 없었다(PR #76 리뷰).
 * - 새 알림이 오면 진동하고(SOS 알람이 울리는 중이면 빼고) 화면에 '다음 알림 N건'을 보인다. 폰에는 받자마자 받음(`ack`)을 보낸다.
 * - SOS가 오면 SOS가 아닌 지금 알림을 대기열 맨 앞으로 돌리고 SOS를 바로 띄운다.
 * - 지금 알림이 닫히면([close]) [NEXT_DELAY_MS] 뒤 다음 알림을 띄운다('확인했어요' 3초가 끝난 뒤). 순서는 SOS 먼저, 그다음 받은 순서다.
 * - 대기 중인 알림을 폰이 닫으면(관리자 폰에서 확인 등) 대기열에서 조용히 뺀다. 같은 번호가 다시 오면(미확인 다시 알림) 자리를 지키고
 *   회차만 고친다.
 * - 대기열은 앱 프로세스 메모리에만 있다. 프로세스가 죽으면 잃지만, 알림은 관리자 폰에 모두 남는다.
 * - SOS가 아닌 알림을 다른 관리자가 처리했거나 서버가 자동 해제하면 관리자 폰에 푸시가 없어 닫기가 오지 않는다. 그런 알림은 대기했다가
 *   뜰 수 있어 받은 지 얼마나 됐는지('N분 전')를 보이고, '확인'을 누르면 폰이 서버에 반영(이미 처리됐으면 409)한 뒤 닫는다.
 * 작업자 알림(마감 있음)은 대기열을 쓰지 않는다(폰이 10초 취소를 하나씩 올림).
 */
object AlertPresenter {
    private const val TAG = "AlertPresenter"

    // 알림 채널. 중요도 HIGH여야 전체 화면 알림·헤드업이 뜬다. 소리·진동은 여기서 직접 낸다.
    private const val CHANNEL_ID = "safeshift_alert"

    // 시스템 알림은 하나만 둔다. 지금 화면의 알림으로 같은 번호를 덮어쓴다(대기 중인 알림은 [queue]에 있음).
    private const val NOTIFICATION_ID = 2001

    // 지금 알림이 닫힌 뒤 다음 알림을 띄우기까지 기다리는 시간. '확인했어요'(AlertActivity ACK_SHOW_MS 3초)가 끝난 뒤다.
    private const val NEXT_DELAY_MS = 3_500L

    // 대기열을 지키는 잠금. 알림 메시지는 리스너 스레드에서, 화면의 닫기는 메인 스레드에서 온다.
    private val lock = Any()

    /** 관리자 알림 한 건. 폰이 보낸 값 그대로다. */
    private data class Item(
        val alertId: String,
        val sourceNodeId: String,
        val text: String,
        val reason: String,
        val repeat: Int,
        val zone: String,
        val hasLocation: Boolean,
        // 워치가 받은 시각(elapsedRealtime). 대기했다 뜬 알림에 'N분 전'을 보이는 데 쓴다.
        val receivedAt: Long = SystemClock.elapsedRealtime(),
    ) {
        val sos get() = reason == REASON_SOS
    }

    // 지금 화면에 띄운 관리자 알림(작업자 알림이면 null). SOS가 끼어들 때 대기열로 돌리는 데 쓴다.
    private var currentItem: Item? = null

    // 아직 띄우지 않은 관리자 알림, 받은 순서.
    private val queue = ArrayList<Item>()

    private val mainHandler = Handler(Looper.getMainLooper())

    // [close] 뒤 다음 알림을 띄우는 예비 타이머. 보통은 떠 있는 [AlertActivity]가 '확인했어요'를 마치며 [showNextNow]를 먼저 부른다
    // (앞에 보이는 화면에서 열어야 Android의 백그라운드 화면 열기 제한에 걸리지 않음). 화면이 없을 때(밀어서 닫음 등)만 이 타이머가 연다.
    private var appContext: Context? = null
    private val showNextRunnable = Runnable { appContext?.let { showNextNow(it, "timer") } }

    /**
     * 아무 알림도 떠 있지 않으면 대기열의 다음 관리자 알림(SOS 먼저, 그다음 받은 순서)을 띄우고 참을 돌려준다.
     * 이미 다른 알림이 떠 있거나 대기열이 비었으면 거짓이다.
     */
    fun showNextNow(context: Context, by: String = "screen"): Boolean {
        val app = context.applicationContext
        mainHandler.removeCallbacks(showNextRunnable)
        val next = synchronized(lock) {
            if (currentAlertId != null || queue.isEmpty()) return false
            val i = queue.indexOfFirst { it.sos }.takeIf { it >= 0 } ?: 0
            queue.removeAt(i).also { claim(it) }
        }
        WatchLifecycleLog.log(app, "ALERT_QUEUE_NEXT id=${next.alertId} left=${waitingCount()} by=$by")
        present(app, next, 0L)
        return true
    }

    /** 대기 중인 관리자 알림 수. */
    fun waitingCount(): Int = synchronized(lock) { queue.size }

    /**
     * 대기 중인 관리자 알림을 모두 버린다(관리자 로그아웃 등으로 역할이 바뀜). 지금 떠 있는 알림은 그대로 둔다(예전과 같음).
     * 로그아웃한 뒤에 지난 알림이 차례로 뜨지 않게 한다.
     */
    fun clearQueue(context: Context, reason: String) {
        val app = context.applicationContext
        val dropped = synchronized(lock) { queue.size.also { queue.clear() } }
        mainHandler.removeCallbacks(showNextRunnable)
        if (dropped == 0) return
        WatchLifecycleLog.log(app, "ALERT_QUEUE_CLEARED dropped=$dropped reason=$reason")
        app.sendBroadcast(Intent(ACTION_QUEUE).setPackage(app.packageName).putExtra(EXTRA_WAITING, 0))
    }

    // [AlertActivity]에 넘기는 값과, 화면을 닫으라고 알리는 방송.
    const val EXTRA_ALERT_ID = "alertId"
    const val EXTRA_TEXT = "text"
    const val EXTRA_REASON = "reason"
    const val EXTRA_DEADLINE_ELAPSED = "deadlineElapsed"

    // HALO 시안 관리자 화면용 선택 값. 폰이 아직 보내지 않으면 기본값(0·없음·거짓)으로 그린다.
    // repeat: 미확인 다시 알림 회차(14단계 푸시의 repeat), zone: 작업자 구역 이름, hasLocation: SOS에 위치가 붙었는지.
    const val EXTRA_REPEAT = "repeat"
    const val EXTRA_ZONE = "zone"
    const val EXTRA_HAS_LOCATION = "hasLocation"
    const val ACTION_DISMISS = "com.lifecare.p_safety_solution.ALERT_DISMISS"

    // 관리자 알림 대기 건수. 화면을 열 때 싣고, 바뀌면 [ACTION_QUEUE]로 알린다(닫기 방송과 따로 둬 화면이 닫히지 않게).
    const val EXTRA_WAITING = "waiting"

    // 대기열에 알림이 들어와 지금 알림 화면을 다시 앞으로 띄울 때 붙인다. 같은 알림을 보이는 화면은 다시 그리지 않는다.
    const val EXTRA_BRING_TO_FRONT = "bringToFront"

    // 워치가 알림을 받은 시각(elapsedRealtime). 관리자 화면이 '방금'·'N분 전'을 고르는 데 쓴다.
    const val EXTRA_RECEIVED_ELAPSED = "receivedElapsed"
    const val ACTION_QUEUE = "com.lifecare.p_safety_solution.ALERT_QUEUE"

    // 닫기 방송에 싣는 끝난 까닭(11단계). 폰 `CancelRules.DismissResult`와 값이 같아야 한다.
    const val EXTRA_RESULT = "result"
    const val RESULT_CANCELLED = "CANCELLED"
    const val RESULT_SENT = "SENT"

    // 작업자 SOS 알림의 사유 코드(서버 ReasonCode). 관리자 워치에서 알람 소리를 낸다.
    private const val REASON_SOS = "SOS"

    // 진동 무늬(ms): 0.6초 울림, 0.3초 쉼을 4번. 약 3.6초.
    private val VIBRATION_PATTERN = longArrayOf(0, 600, 300, 600, 300, 600, 300, 600)

    /** 지금 화면에 띄운 알림. 폰이 닫으라고 하거나 버튼을 눌렀을 때 같은 알림인지 확인하는 데 쓴다. */
    @Volatile
    var currentAlertId: String? = null
        private set

    /** 알림을 보낸 폰. 버튼을 누르면 이 폰으로 회신한다. */
    @Volatile
    private var phoneNodeId: String? = null

    /** 대기열에서 이번에 띄울 알림 [item]을 지금 알림으로 정한다. [lock] 안에서 부른다. */
    private fun claim(item: Item) {
        currentAlertId = item.alertId
        currentItem = item
        phoneNodeId = item.sourceNodeId
    }

    /** 대기열에서 무엇을 할지. */
    private enum class Decision { SHOW, PREEMPTED, QUEUED, UPDATED_IN_QUEUE }

    /**
     * 폰이 보낸 알림 JSON을 풀어 워치에 띄우거나 대기열에 두고, 폰에 받았다고 알린다. 형식이 틀리면 버린다.
     * 관리자 알림 대기열 규칙은 이 객체 맨 위 설명에 있다.
     */
    fun show(context: Context, sourceNodeId: String, payload: ByteArray) {
        val app = context.applicationContext
        appContext = app
        val json = try {
            JSONObject(String(payload, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "bad alert payload", e)
            return
        }
        val alertId = json.optString("alertId").takeIf { it.isNotEmpty() } ?: return
        val item = Item(
            alertId = alertId,
            sourceNodeId = sourceNodeId,
            text = json.optString("text", "알림"),
            reason = json.optString("reason", ""),
            repeat = json.optInt("repeat", 0),
            zone = json.optString("zone", ""),
            hasLocation = json.optBoolean("hasLocation", false),
        )
        WatchLifecycleLog.log(app, "ALERT_SHOW id=$alertId reason=${item.reason} remainMs=${json.optLong("remainMs", -1)}")
        // remainMs가 있으면(작업자 10초 알림) 대기열 없이 바로 띄운다. 받은 순간 기준의 워치 시계 마감으로 바꾼다.
        if (json.has("remainMs")) {
            synchronized(lock) {
                currentAlertId = alertId
                currentItem = null
                phoneNodeId = sourceNodeId
            }
            present(app, item, SystemClock.elapsedRealtime() + json.optLong("remainMs"))
            sendToPhone(app, WatchDataRelay.PATH_ALERT_ACK, alertId, sourceNodeId)
            return
        }
        // 관리자 알림: 띄울지, 대기열에 둘지 정한다.
        var currentIsSos = false
        var front: Item? = null
        val decision = synchronized(lock) {
            val current = currentItem
            val queued = queue.indexOfFirst { it.alertId == alertId }
            when {
                // 아무것도 안 떠 있거나(작업자 알림이 떠 있던 것도 덮음, 예전과 같음) 지금 알림이 다시 왔으면 바로 띄운다.
                currentAlertId == null || current == null || current.alertId == alertId -> {
                    claim(item)
                    Decision.SHOW
                }
                // 이미 기다리는 알림이 다시 왔다(미확인 다시 알림): 자리를 지키고 내용만 바꾼다.
                queued >= 0 -> {
                    queue[queued] = item.copy(receivedAt = queue[queued].receivedAt)
                    currentIsSos = current.sos
                    front = current
                    Decision.UPDATED_IN_QUEUE
                }
                // SOS가 SOS 아닌 알림을 앞지른다. 지금 알림은 대기열 맨 앞으로 돌린다.
                item.sos && !current.sos -> {
                    queue.add(0, current)
                    claim(item)
                    Decision.PREEMPTED
                }
                else -> {
                    queue.add(item)
                    currentIsSos = current.sos
                    front = current
                    Decision.QUEUED
                }
            }
        }
        if (decision == Decision.SHOW || decision == Decision.PREEMPTED) {
            if (decision == Decision.PREEMPTED) WatchLifecycleLog.log(app, "ALERT_PREEMPTED by=$alertId waiting=${waitingCount()}")
            mainHandler.removeCallbacks(showNextRunnable)
            present(app, item, 0L)
        } else {
            val waiting = waitingCount()
            WatchLifecycleLog.log(app, "ALERT_QUEUED id=$alertId reason=${item.reason} decision=$decision waiting=$waiting")
            // 새 알림이 왔다는 것을 진동으로 알린다. SOS 알람이 울리는 중이면 그 진동을 끊지 않게 건너뛴다.
            if (!currentIsSos) vibrate(app)
            app.sendBroadcast(Intent(ACTION_QUEUE).setPackage(app.packageName).putExtra(EXTRA_WAITING, waiting))
            // 화면을 나가 있었어도 지금 알림과 '다음 알림 N건'을 다시 보게 한다.
            front?.let { bringToFront(app, it) }
        }
        sendToPhone(app, WatchDataRelay.PATH_ALERT_ACK, alertId, sourceNodeId)
    }

    /** [item]을 화면에 띄운다(진동·화면 깨우기·화면 열기·시스템 알림). [deadline]이 0이면 관리자 알림이다. */
    /** [item]을 여는 [AlertActivity] 인텐트. [deadline]이 0이면 관리자 알림이다. */
    private fun alertIntent(app: Context, item: Item, deadline: Long): Intent =
        Intent(app, AlertActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_ALERT_ID, item.alertId)
            .putExtra(EXTRA_TEXT, item.text)
            .putExtra(EXTRA_REASON, item.reason)
            .putExtra(EXTRA_DEADLINE_ELAPSED, deadline)
            .putExtra(EXTRA_REPEAT, item.repeat)
            .putExtra(EXTRA_ZONE, item.zone)
            .putExtra(EXTRA_HAS_LOCATION, item.hasLocation)
            .putExtra(EXTRA_WAITING, waitingCount())
            .putExtra(EXTRA_RECEIVED_ELAPSED, item.receivedAt)

    /**
     * 대기열에 알림이 들어왔을 때 지금 관리자 알림 [item]의 화면을 다시 앞으로 띄운다(PR #248 리뷰 1번). 관리자가 '확인' 없이 측면 버튼으로
     * 시계 화면에 나가 있으면, 예전에는 새 알림이 전체 화면으로 떴는데 대기열 뒤로는 진동만 오고 화면이 뜨지 않았다. 진동은 [show]가
     * 이미 울렸고 시스템 알림도 그대로라 화면만 깨워 연다. [EXTRA_BRING_TO_FRONT]가 붙어 있어, 같은 알림을 보이고 있는 화면은 다시 그리지
     * 않고 대기 건수만 고친다('확인'을 보내고 폰의 닫기를 기다리는 중이면 그 재전송 예약이 지워지지 않게).
     */
    private fun bringToFront(app: Context, item: Item) {
        wakeScreen(app)
        try {
            app.startActivity(alertIntent(app, item, 0L).putExtra(EXTRA_BRING_TO_FRONT, true))
        } catch (e: Exception) {
            WatchLifecycleLog.log(app, "ALERT_FRONT_FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun present(app: Context, item: Item, deadline: Long) {
        val alertId = item.alertId
        val text = item.text
        val reason = item.reason
        val intent = alertIntent(app, item, deadline)
        val pending = PendingIntent.getActivity(
            app, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // 순서: 진동(바로 알게) → 화면 깨우기 → 화면 열기 → 알림 등록(화면이 안 열릴 때를 대비한 예비).
        // 2026-11-16 실기기(SM-R935N, Wear OS 16): 화면이 꺼져 있을 때 전체 화면 알림이 화면을 켜지도
        // 화면을 띄우지도 않았다(진동만 옴). 그래서 화면을 직접 깨우고 직접 연다. 알림을 먼저 올리면
        // 화면 열기가 약 0.7초 늦어져 순서를 바꿨다.
        // SOS 2차: 작업자 SOS(관리자 워치)는 알람 소리를 '확인'할 때까지 반복한다(진동도 WatchAlarm이 반복). 다른 알림은 진동만.
        if (reason == REASON_SOS) WatchAlarm.start(app, null, "manager sos $alertId") else vibrate(app)
        wakeScreen(app)
        val started = try {
            app.startActivity(intent)
            true
        } catch (e: Exception) {
            WatchLifecycleLog.log(app, "ALERT_ACTIVITY_START_FAILED ${e.javaClass.simpleName}: ${e.message}")
            false
        }
        val manager = app.getSystemService(NotificationManager::class.java)
        ensureChannel(manager)
        // Android 14+는 전체 화면 알림 권한이 따로 있다. 없으면 헤드업 알림으로만 뜬다.
        val canFullScreen = Build.VERSION.SDK_INT < 34 || manager.canUseFullScreenIntent()
        val notification = Notification.Builder(app, CHANNEL_ID)
            // 작은 아이콘은 알파만 쓰이므로 흰 단색 HALO 아이콘을 쓴다(이슈 #108, 런처 그림은 흰 네모로 보임).
            .setSmallIcon(R.drawable.ic_stat_halo)
            .setContentTitle("HALO")
            .setContentText(text)
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(pending)
            .setFullScreenIntent(pending, true)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // 알림 권한(POST_NOTIFICATIONS)이 없으면 여기서 막힌다. 진동과 화면은 이미 처리했다.
            WatchLifecycleLog.log(app, "ALERT_NOTIFY_DENIED ${e.message}")
        }
        WatchLifecycleLog.log(app, "ALERT_POSTED id=$alertId fullScreen=$canFullScreen startActivity=$started")
    }

    /** 폰이 닫으라고 한 알림이 지금 알림이면 알림과 화면을 닫는다. 다른 번호면 이미 바뀐 것이라 무시한다. */
    fun dismiss(context: Context, payload: ByteArray) {
        val app = context.applicationContext
        val json = try {
            JSONObject(String(payload, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "bad dismiss payload", e)
            return
        }
        val alertId = json.optString("alertId")
        // 11단계: 끝난 까닭(CANCELLED·SENT). 없으면 그냥 닫는다(관리자 확인, 시험 알림).
        val result = json.optString("result").ifEmpty { null }
        WatchLifecycleLog.log(app, "ALERT_DISMISS id=$alertId result=$result current=$currentAlertId")
        if (alertId == currentAlertId) {
            close(app, result)
            return
        }
        // 대기 중인 관리자 알림이 닫혔다(관리자 폰에서 확인·대응 완료 등). 띄우지 않고 대기열에서 뺀다.
        val removed = synchronized(lock) { queue.removeAll { it.alertId == alertId } }
        if (removed) {
            val waiting = waitingCount()
            WatchLifecycleLog.log(app, "ALERT_QUEUE_REMOVED id=$alertId waiting=$waiting")
            app.sendBroadcast(Intent(ACTION_QUEUE).setPackage(app.packageName).putExtra(EXTRA_WAITING, waiting))
        }
    }

    /** 화면의 버튼(작업자 '오알림 취소', 관리자 '확인')을 누르면 폰에 알린다. */
    fun sendCancel(context: Context, alertId: String) {
        WatchLifecycleLog.log(context.applicationContext, "ALERT_CANCEL_PRESSED id=$alertId")
        sendToPhone(context.applicationContext, WatchDataRelay.PATH_ALERT_CANCEL, alertId)
    }

    /** 작업자 '도움이 필요해요'(C-11)를 폰에 보낸다. 폰은 같은 요청을 한 번만 처리한다. */
    fun sendHelp(context: Context, alertId: String) {
        WatchLifecycleLog.log(context.applicationContext, "ALERT_HELP_PRESSED id=$alertId")
        sendToPhone(context.applicationContext, WatchDataRelay.PATH_ALERT_HELP, alertId)
    }

    /**
     * 알림·진동을 멈추고 떠 있는 화면에 닫으라고 알린다. [result](11단계, CANCELLED·SENT)가 있으면 화면이 그 결과를
     * 잠깐 보여 준 뒤 닫는다. 기다리는 관리자 알림이 있으면 [NEXT_DELAY_MS] 뒤 다음 알림을 띄운다.
     */
    fun close(context: Context, result: String? = null) {
        val app = context.applicationContext
        appContext = app
        val hasNext = synchronized(lock) {
            currentAlertId = null
            currentItem = null
            queue.isNotEmpty()
        }
        app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        vibrator(app)?.cancel()
        // SOS 알람이 울리고 있으면 멈추고 음량을 되돌린다(관리자 확인·작업자 취소로 닫힘).
        WatchAlarm.stop(app, "alert closed")
        app.sendBroadcast(Intent(ACTION_DISMISS).setPackage(app.packageName).putExtra(EXTRA_RESULT, result))
        mainHandler.removeCallbacks(showNextRunnable)
        if (hasNext) mainHandler.postDelayed(showNextRunnable, NEXT_DELAY_MS)
    }

    /** 알림 채널을 만든다(이미 있으면 그대로). 채널 진동은 끄고 [vibrate]로 직접 울린다. */
    private fun ensureChannel(manager: NotificationManager) {
        val channel = NotificationChannel(CHANNEL_ID, "HALO 알림", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    /** 알람 용도로 진동을 울린다. 알람 용도는 방해 금지 모드에서도 울리는 경우가 많다. */
    private fun vibrate(context: Context) {
        val vibrator = vibrator(context) ?: return
        val effect = VibrationEffect.createWaveform(VIBRATION_PATTERN, -1)
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(effect, android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ALARM).build())
        }
    }

    /**
     * 꺼진 화면을 잠깐 켠다. 화면이 켜진 뒤에는 [AlertActivity]의 화면 켜짐 유지가 이어받는다.
     * 화면을 켜는 wake lock은 오래된 방식이지만, Wear OS에서 전체 화면 알림이 화면을 켜지 않아 쓴다.
     */
    @Suppress("DEPRECATION")
    private fun wakeScreen(context: Context) {
        val power = context.getSystemService(android.os.PowerManager::class.java) ?: return
        val lock = power.newWakeLock(
            android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "safeshift:alertWake",
        )
        lock.acquire(WAKE_SCREEN_MS)
    }

    // 화면을 깨워 두는 시간. 화면이 뜨면 AlertActivity가 켜짐을 유지한다.
    private const val WAKE_SCREEN_MS = 5_000L

    /** 기기의 기본 진동기를 돌려준다. */
    private fun vibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }

    /** 알림을 보낸 폰에 `{"alertId"}`를 보낸다. 폰을 모르면(앱이 다시 떴을 때 등) 연결된 기기 전부에 보낸다. */
    private fun sendToPhone(context: Context, path: String, alertId: String, nodeId: String? = null) {
        val body = JSONObject().put("alertId", alertId).toString().toByteArray(Charsets.UTF_8)
        val client = Wearable.getMessageClient(context)
        // 대기열에 둔 알림의 받음은 지금 화면의 폰이 아니라 그 알림을 보낸 폰([nodeId])에 보낸다.
        val node = nodeId ?: phoneNodeId
        if (node != null) {
            client.sendMessage(node, path, body).addOnFailureListener { e -> Log.w(TAG, "send $path failed", e) }
            return
        }
        Wearable.getNodeClient(context).connectedNodes.addOnSuccessListener { nodes ->
            nodes.forEach { n ->
                client.sendMessage(n.id, path, body).addOnFailureListener { e -> Log.w(TAG, "send $path failed", e) }
            }
        }
    }
}
