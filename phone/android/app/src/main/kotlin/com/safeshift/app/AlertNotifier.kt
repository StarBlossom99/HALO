package com.safeshift.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.time.Instant

/**
 * 관리자 폰의 알림 푸시 처리(8단계, docs/step-plan.md 8단계). [SafeShiftMessagingService]가 받은 알림을 띄우고,
 * 서버에 받은 시각을 보고하고, 앱이 열려 있으면 Flutter 관리자 화면에 새로고침을 알린다.
 *
 * 순서는 알림(진동) → Flutter 알림 → 서버 보고다. 진동까지의 시간이 통보 지연 목표(3초)이므로 서버 보고(최대 10초)를
 * 기다리지 않고 먼저 띄운다. 앱이 꺼져 있어도 Flutter를 띄우지 않고 여기서 끝난다.
 */
object AlertNotifier {
    private const val TAG = "SafeShiftPush"

    // 알림 채널. 진동 패턴은 채널을 처음 만들 때 정해지고 그 뒤에는 바꿀 수 없으므로, 패턴을 바꾸면 채널 id도 바꾼다.
    const val CHANNEL_NORMAL = "alerts_normal_v1"
    // SOS 2차(2026-11-23): 긴급 채널을 알람 용도 소리로 바꿔 v2로 새로 만든다(무음·진동 모드에서도 울림). v1은 지운다.
    const val CHANNEL_URGENT = "alerts_urgent_v2"
    private const val CHANNEL_URGENT_OLD = "alerts_urgent_v1"

    // 알림을 눌러 앱을 열 때 넘기는 알림 번호 키. MainActivity가 읽어 Flutter 알림 상세로 보낸다.
    const val EXTRA_ALERT_ID = "safeshift.alertId"

    private const val PREFS = "alert_push"
    private const val KEY_RECENT = "recent_alert_ids"

    // 작업자가 취소한 SOS의 알림 번호(9단계). 취소 알림을 두 번 띄우지 않고, 취소 뒤 늦게 온 SOS 알림을 울리지 않는 데 쓴다.
    private const val KEY_CANCELLED = "cancelled_alert_ids"

    // 울린 재알림(14단계). 값은 PushRules.repeatKey(알림 번호, 회차)다.
    private const val KEY_REPEATS = "repeated_alert_keys"

    // 울린 SOS(알림 번호:받은 폰 시각, PR #139 리뷰). 다른 곳에서 처리된 SOS의 알람·관리자 워치를 정리하는 데 쓴다.
    private const val KEY_RINGING = "ringing_alerts"

    /** 앱이 열려 있을 때 Flutter로 알리는 통로. MainActivity가 엔진을 붙일 때 넣고 떼면 비운다. 메인 스레드에서 부른다. */
    @Volatile
    var flutterListener: ((method: String, args: Map<String, Any?>) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())

    // 수신 보고를 보내는 스레드. FCM 수신 스레드에서 서버 응답(최대 10초, 토큰 갱신이 끼면 더)을 기다리면 onMessageReceived의
    // 처리 시간 제한을 넘길 수 있어 넘긴다(PR #61 리뷰 5). 알림은 그 전에 이미 떠 있다.
    private val reporter = java.util.concurrent.Executors.newSingleThreadExecutor()

    /**
     * 알림 푸시 [push]를 처리한다. [receivedAtMs]는 FCM 서비스가 받은 폰 시각이다. 받는 스레드(FCM 작업 스레드)에서 부른다.
     * 관리자로 로그인해 있지 않으면 무시한다(로그아웃 뒤 늦게 온 푸시, 토큰이 앞 계정에 남은 경우).
     */
    fun handle(context: Context, push: AlertPush, receivedAtMs: Long) {
        val auth = AuthSession.get(context)
        val session = auth.current()
        if (session == null || session.role != "MANAGER") {
            Log.i(TAG, "alert ${push.alertId} ignored: not a manager session")
            return
        }
        // 통신이 끊긴 사이 SOS를 누르고 바로 취소하면 취소 푸시가 SOS 푸시보다 먼저 올 수 있다(9단계). 이미 취소된 SOS는 울리지 않는다.
        if (push.alertId in remembered(context, KEY_CANCELLED)) {
            Log.i(TAG, "alert ${push.alertId} ignored: already cancelled by the worker")
            return
        }
        // 14단계 미확인 재알림은 같은 알림 번호라도 회차마다 한 번씩 다시 울린다. 받은 시각 보고는 첫 알림만 한다.
        if (push.repeat > 0) {
            handleRepeat(context, push)
            return
        }
        if (!rememberOnce(context, KEY_RECENT, push.alertId)) {
            Log.i(TAG, "alert ${push.alertId} already shown")
            return
        }
        val shown = show(context, push)
        val shownAtMs = System.currentTimeMillis()
        Log.i(
            TAG,
            "alert ${push.alertId} ${push.reasonCode} urgent=${push.urgent} shown=$shown " +
                "phoneReceived=${Instant.ofEpochMilli(receivedAtMs)} phoneShown=${Instant.ofEpochMilli(shownAtMs)} " +
                "serverReceived=${push.receivedAt} serverSent=${push.sentAt}",
        )
        main.post { flutterListener?.invoke("alertPushed", mapOf("alertId" to push.alertId)) }
        reporter.execute { reportDelivered(auth, session.userId, push.alertId, receivedAtMs) }
        // 10단계: 관리자 워치에도 띄운다(워치가 없거나 끊겨 있으면 아무 일도 없음).
        ManagerWatchRelay.forward(context, push)
    }

    /**
     * 미확인 재알림 [push](14단계)를 처리한다. 아무도 확인하지 않아 서버가 다시 보낸 것이라, 같은 알림 줄을 다시 띄워 진동시키고
     * 관리자 워치에도 다시 보낸다. 같은 회차가 두 번 오면(FCM 재전송) 한 번만 울린다.
     */
    private fun handleRepeat(context: Context, push: AlertPush) {
        if (!rememberOnce(context, KEY_REPEATS, PushRules.repeatKey(push.alertId, push.repeat))) {
            Log.i(TAG, "alert ${push.alertId} repeat ${push.repeat} already shown")
            return
        }
        val shown = show(context, push)
        Log.i(TAG, "alert ${push.alertId} ${push.reasonCode} repeat=${push.repeat} shown=$shown serverSent=${push.sentAt}")
        main.post { flutterListener?.invoke("alertPushed", mapOf("alertId" to push.alertId)) }
        ManagerWatchRelay.forward(context, push)
    }

    /** 관리자 워치에서 확인한 뒤처럼, 앱이 열려 있으면 관리자 화면을 새로 읽게 한다(10단계). */
    fun refreshFlutter(alertId: Long) {
        main.post { flutterListener?.invoke("alertPushed", mapOf("alertId" to alertId)) }
    }

    /**
     * 작업자가 SOS를 취소했다는 푸시 [push]를 처리한다(9단계). 같은 알림 번호의 SOS 알림 줄을 '작업자가 SOS를 취소함'으로 바꿔
     * 일반 채널로 띄우고(긴급 진동을 다시 울리지 않음), 앱이 열려 있으면 관리자 화면을 새로고침한다. 받은 시각은 보고하지 않는다
     * (통보 지연은 SOS 알림으로 잰다). 관리자로 로그인해 있지 않으면 무시한다.
     */
    fun handleCancelled(context: Context, push: AlertPush) {
        val session = AuthSession.get(context).current()
        if (session == null || session.role != "MANAGER") {
            Log.i(TAG, "cancel ${push.alertId} ignored: not a manager session")
            return
        }
        if (!rememberOnce(context, KEY_CANCELLED, push.alertId)) {
            Log.i(TAG, "cancel ${push.alertId} already shown")
            return
        }
        // SOS 2차: 울리던 SOS 알람을 먼저 지우고(반복 소리 멈춤) 음량을 되돌린 뒤 취소 알림을 일반 채널로 띄운다.
        stopAlarm(context, push.alertId, dismissWatch = false)
        val shown = show(context, push)
        Log.i(TAG, "sos ${push.alertId} cancelled by the worker, shown=$shown serverSent=${push.sentAt}")
        // 10단계: 관리자 워치에 그 SOS가 떠 있으면 닫는다.
        ManagerWatchRelay.dismiss(context, push.alertId)
        main.post { flutterListener?.invoke("alertPushed", mapOf("alertId" to push.alertId)) }
    }

    /**
     * 관리자가 알림 [alertId]를 확인·대응 완료했거나 작업자가 SOS를 취소했다(SOS 2차). 울리던 SOS 알람 알림을 지워 반복 소리를
     * 멈추고 알람 음량을 되돌린다. [dismissWatch]면 관리자 워치에 떠 있는 같은 알림도 닫는다(폰에서 확인했을 때).
     */
    fun stopAlarm(context: Context, alertId: Long, dismissWatch: Boolean) {
        forgetRinging(context, alertId)
        val id = PushRules.notificationId(alertId)
        context.getSystemService(NotificationManager::class.java)?.cancel(id)
        AlarmVolume.restoreIfQuiet(context, ignoreId = id)
        if (dismissWatch) ManagerWatchRelay.dismiss(context, alertId)
        Log.i(TAG, "alarm $alertId stopped dismissWatch=$dismissWatch")
    }

    /**
     * 서버가 'SOS [alertId]를 누가 확인·대응 완료함'(`SOS_HANDLED`)을 보냈다(SOS 2차, PR #139 리뷰). 다른 관리자가 처리했어도
     * 이 폰의 SOS 알람과 관리자 워치를 바로 멈추고, 앱이 열려 있으면 관리자 화면을 새로 읽게 한다. 이 관리자가 처리한 것이면
     * 이미 멈춘 뒤라 아무 일도 없다. 관리자로 로그인해 있지 않으면 무시한다. FCM 수신 스레드에서 부른다.
     */
    fun handleHandled(context: Context, alertId: Long) {
        val session = AuthSession.get(context).current()
        if (session == null || session.role != "MANAGER") {
            Log.i(TAG, "handled $alertId ignored: not a manager session")
            return
        }
        Log.i(TAG, "sos $alertId handled by a manager")
        stopAlarm(context, alertId, dismissWatch = true)
        refreshFlutter(alertId)
    }

    /**
     * 이 폰에서 울린 SOS([KEY_RINGING])를 하나씩 서버에 물어, 더는 '확인 필요'(OPEN)가 아니면 알람을 멈춘다(PR #139 리뷰).
     * 다른 관리자가 먼저 확인·대응 완료했거나 작업자가 취소해 이 폰에 남은 알람을 정리하고, 관리자 워치에 떠 있는 같은 알림도
     * 닫는다. 관리자 화면이 알림을 새로 읽을 때(앱을 열 때·1분마다) Flutter가 부른다. 서버 호출을 기다리므로 별도 스레드에서 한다.
     *
     * 떠 있는 알림이 아니라 울린 SOS 기록으로 본다: 알림을 눌러 앱을 열면 알림은 사라져도 관리자 워치는 계속 울리기 때문이다.
     * '확인 필요' 목록과 비교하지 않는 것은 목록이 한 쪽(5개)보다 많으면 잘려서 판단할 수 없기 때문이다(시험에서 드러남).
     */
    fun checkRingingAlerts(context: Context) {
        val app = context.applicationContext
        reporter.execute {
            try {
                val auth = AuthSession.get(app)
                val session = auth.current()?.takeIf { it.role == "MANAGER" } ?: return@execute
                for (alertId in ringing(app).keys) {
                    val reply = ApiSender(auth).call(session.userId, "GET", "/api/manager/alerts/$alertId", null)
                    // 처리됐거나(OPEN이 아님) 서버에 없는 알림이면 멈춘다. 연결 실패 등은 다음에 다시 본다.
                    val status = reply.data()?.optString("alertStatus")
                    val closed = (reply.result == SendResult.SENT && status != null && status != "OPEN") || reply.status == 404
                    if (closed) {
                        Log.i(TAG, "alarm $alertId no longer open on the server ($status ${reply.status})")
                        stopAlarm(app, alertId, dismissWatch = true)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "check ringing alerts failed", e)
            }
        }
    }

    /** 울린 SOS 기록(알림 번호 → 받은 폰 시각). 알람을 멈추면 지운다. */
    @Synchronized
    private fun ringing(context: Context): Map<Long, Long> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_RINGING, emptySet()).orEmpty()
            .mapNotNull { entry ->
                val parts = entry.split(':')
                val id = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
                val at = parts.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
                id to at
            }.toMap()

    /** SOS [alertId]를 울렸다고 기록한다. */
    @Synchronized
    private fun rememberRinging(context: Context, alertId: Long) {
        val next = ringing(context) + (alertId to System.currentTimeMillis())
        saveRinging(context, next)
    }

    /** SOS [alertId]의 울림 기록을 지운다. */
    @Synchronized
    private fun forgetRinging(context: Context, alertId: Long) {
        val now = ringing(context)
        if (alertId in now) saveRinging(context, now - alertId)
    }

    private fun saveRinging(context: Context, map: Map<Long, Long>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_RINGING, map.map { (id, at) -> "$id:$at" }.toSet()).apply()
    }

    /** 알림 채널 두 개를 만든다. 이미 있으면 그대로 둔다. 앱을 켤 때도 불러 설정 화면에 채널이 미리 보이게 한다. */
    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.deleteNotificationChannel(CHANNEL_URGENT_OLD)
        val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT).build()
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_NORMAL, "위험 알림", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "작업자의 배터리 부족·미착용·연결 끊김·생체 이상 알림"
                enableVibration(true)
                vibrationPattern = PushRules.VIBRATE_NORMAL
                setSound(sound, audio)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_URGENT, "긴급 알림(SOS)", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "SOS 요청. 확인할 때까지 알람 소리와 진동을 되풀이한다(무음·진동 모드에서도)"
                enableVibration(true)
                vibrationPattern = PushRules.VIBRATE_URGENT
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: sound,
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build(),
                )
                // 방해 금지 무시는 사용자가 허용해야만 적용된다(없으면 '알람 허용' 설정을 따름).
                setBypassDnd(true)
            },
        )
    }

    /** 알림을 띄운다. 알림 권한이 없으면(Android 13+ 거부) 띄우지 못하고 false다. 같은 알림 번호는 같은 줄을 덮어쓴다. */
    private fun show(context: Context, push: AlertPush): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "alert ${push.alertId}: notification permission missing")
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        ensureChannels(context)
        val id = PushRules.notificationId(push.alertId)
        val open = PendingIntent.getActivity(
            context,
            id,
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_ALERT_ID, push.alertId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, if (push.urgent) CHANNEL_URGENT else CHANNEL_NORMAL)
            // 작은 아이콘은 흰 단색 HALO 아이콘(2026-11-26 팀 결정, 워치와 같은 그림).
            .setSmallIcon(R.drawable.ic_stat_halo)
            .setContentTitle(PushRules.title(push))
            .setContentText(
                when {
                    // 14단계 재알림: 아직 아무도 확인하지 않았다는 것을 문구로 알린다.
                    push.repeat > 0 -> "재알림 ${push.repeat}회 · 아직 아무도 확인하지 않았습니다"
                    push.urgent -> "긴급 · 눌러서 알림을 확인하세요"
                    else -> "눌러서 알림을 확인하세요"
                },
            )
            // 취소 알림은 같은 줄의 SOS 알림을 덮어쓰므로 시각이 바뀐 것을 보이게 한다.
            .setWhen(System.currentTimeMillis())
            .setCategory(if (push.urgent) Notification.CATEGORY_ALARM else Notification.CATEGORY_MESSAGE)
            .setContentIntent(open)
            // PR #139 리뷰: 알림을 쓸어 지우면 올려 둔 알람 음량을 되돌린다(다른 SOS 알람이 아직 있으면 그대로).
            .setDeleteIntent(
                PendingIntent.getBroadcast(
                    context,
                    id,
                    Intent(context, AlarmDismissReceiver::class.java).putExtra(AlarmDismissReceiver.EXTRA_NOTIFICATION_ID, id),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .setAutoCancel(true)
            .setShowWhen(true)
            .apply {
                // SOS만 빨간색으로 칠해 같은 HALO 아이콘인 다른 알림과 알림창에서 구분한다(PR #189 리뷰 1번).
                if (push.urgent) setColor(context.getColor(R.color.notification_sos))
            }
            .build()
        if (push.urgent) {
            // SOS 2차: 확인할 때까지(알림을 지우거나 알림 창을 열 때까지) 소리·진동을 되풀이하고, 그동안 알람 음량을 최대로 둔다.
            notification.flags = notification.flags or Notification.FLAG_INSISTENT
            AlarmVolume.raise(context)
            rememberRinging(context, push.alertId)
        }
        manager.notify(id, notification)
        return true
    }

    /**
     * [key] 목록에서 이 알림을 처음 받았으면 기억하고 true, 이미 있으면 false다. 앱이 꺼졌다 켜져도 기억하도록 파일에 둔다.
     * 목록은 울린 알림([KEY_RECENT]), 취소된 SOS([KEY_CANCELLED]), 울린 재알림([KEY_REPEATS], 14단계) 세 개다.
     */
    @Synchronized
    private fun rememberOnce(context: Context, key: String, alertId: Long): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = PushRules.remember(remembered(context, key), alertId) ?: return false
        prefs.edit().putString(key, next.joinToString(",")).apply()
        return true
    }

    /** [key] 목록에 기억한 알림 번호(오래된 것부터). */
    @Synchronized
    private fun remembered(context: Context, key: String): List<Long> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, "").orEmpty().split(',').mapNotNull { it.toLongOrNull() }

    /**
     * 서버에 받은 시각을 보고한다(`delivered_at`, 통보 지연 측정). 폰 시각과 보낸 시각을 함께 보내 서버가 시계 차이를 고친다.
     * 실패해도 다시 보내지 않는다. 알림은 이미 떴고, 지연 기록 하나가 빠질 뿐이다.
     */
    private fun reportDelivered(auth: AuthCore, userId: Long, alertId: Long, receivedAtMs: Long) {
        val body = JSONObject()
            .put("receivedAt", Instant.ofEpochMilli(receivedAtMs).toString())
            .put("sentAt", Instant.now().toString())
            .toString()
        val reply = ApiSender(auth).call(userId, "POST", "/api/manager/alerts/$alertId/delivered", body)
        Log.i(TAG, "alert $alertId delivered report ${reply.result} ${reply.status}")
    }
}
