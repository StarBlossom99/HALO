package com.lifecare.p_safety_solution

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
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
 */
object AlertPresenter {
    private const val TAG = "AlertPresenter"

    // 알림 채널. 중요도 HIGH여야 전체 화면 알림·헤드업이 뜬다. 소리·진동은 여기서 직접 낸다.
    private const val CHANNEL_ID = "safeshift_alert"

    // 알림 하나만 띄운다. 새 알림이 오면 같은 번호로 덮어써 화면에는 마지막 알림만 남는다.
    private const val NOTIFICATION_ID = 2001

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

    /** 폰이 보낸 알림 JSON을 풀어 워치에 띄우고 폰에 받았다고 알린다. 형식이 틀리면 버린다. */
    fun show(context: Context, sourceNodeId: String, payload: ByteArray) {
        val app = context.applicationContext
        val json = try {
            JSONObject(String(payload, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "bad alert payload", e)
            return
        }
        val alertId = json.optString("alertId").takeIf { it.isNotEmpty() } ?: return
        val text = json.optString("text", "알림")
        val reason = json.optString("reason", "")
        // remainMs가 없으면(관리자 알림) 마감이 없다. 있으면 받은 순간 기준의 워치 시계 마감으로 바꾼다.
        val deadline = if (json.has("remainMs")) SystemClock.elapsedRealtime() + json.optLong("remainMs") else 0L
        currentAlertId = alertId
        phoneNodeId = sourceNodeId
        WatchLifecycleLog.log(app, "ALERT_SHOW id=$alertId reason=$reason remainMs=${json.optLong("remainMs", -1)}")

        val intent = Intent(app, AlertActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_ALERT_ID, alertId)
            .putExtra(EXTRA_TEXT, text)
            .putExtra(EXTRA_REASON, reason)
            .putExtra(EXTRA_DEADLINE_ELAPSED, deadline)
            .putExtra(EXTRA_REPEAT, json.optInt("repeat", 0))
            .putExtra(EXTRA_ZONE, json.optString("zone", ""))
            .putExtra(EXTRA_HAS_LOCATION, json.optBoolean("hasLocation", false))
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
        sendToPhone(app, WatchDataRelay.PATH_ALERT_ACK, alertId)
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
        if (alertId != currentAlertId) return
        close(app, result)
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
     * 잠깐 보여 준 뒤 닫는다.
     */
    fun close(context: Context, result: String? = null) {
        val app = context.applicationContext
        currentAlertId = null
        app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        vibrator(app)?.cancel()
        // SOS 알람이 울리고 있으면 멈추고 음량을 되돌린다(관리자 확인·작업자 취소로 닫힘).
        WatchAlarm.stop(app, "alert closed")
        app.sendBroadcast(Intent(ACTION_DISMISS).setPackage(app.packageName).putExtra(EXTRA_RESULT, result))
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
    private fun sendToPhone(context: Context, path: String, alertId: String) {
        val body = JSONObject().put("alertId", alertId).toString().toByteArray(Charsets.UTF_8)
        val client = Wearable.getMessageClient(context)
        val node = phoneNodeId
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
