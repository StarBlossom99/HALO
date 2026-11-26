package com.safeshift.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

/**
 * 작업자 폰의 생체 이상 취소 알림(11단계). 워치가 2초 안에 알림을 띄웠다고 답하지 않거나 워치에 보내지 못했을 때
 * [StatusEngine]이 띄운다(guide.md "워치가 알림을 받았다는 응답(ACK)이 없으면 폰 화면에도 취소 버튼을 띄운다").
 *
 * - 전체 화면 알림으로 [CancelAlertActivity]를 띄운다. 화면이 꺼져 있거나 잠겨 있어도 켜진다(권한이 없으면 헤드업 알림).
 * - 알림의 '오알림 취소' 버튼은 화면을 열지 않고 [CancelActionReceiver]로 바로 취소한다. '도움이 필요해요' 버튼(C-11)은
 *   같은 리시버로 10초를 기다리지 않고 바로 관리자에게 보낸다.
 * - 취소·마감으로 끝나면 [close]가 알림을 지우고 떠 있는 화면에 결과를 알린다.
 *
 * Flutter 화면이 없어도 동작해야 해서 네이티브로 만든다(CLAUDE.md "10초 타이머는 네이티브").
 */
object CancelNotice {
    private const val TAG = "CancelNotice"

    // 채널 id. 진동 설정을 바꾸면 id도 바꾼다(채널 설정은 처음 만들 때 정해짐).
    private const val CHANNEL = "vital_cancel_v1"

    // 대기 중인 알림은 하나뿐이라 한 id를 덮어쓴다. 다른 알림(2001, 3001, 100000~)과 겹치지 않는다.
    private const val NOTIFICATION_ID = 3101

    // 화면·알림 버튼에 넘기는 값과, 떠 있는 화면에 끝났음을 알리는 방송.
    const val EXTRA_KEY = "safeshift.cancel.key"
    const val EXTRA_DEADLINE = "safeshift.cancel.deadline"
    const val EXTRA_RESULT = "safeshift.cancel.result"
    const val ACTION_CLOSE = "com.safeshift.app.CANCEL_CLOSE"
    const val ACTION_CANCEL = "com.safeshift.app.CANCEL_FROM_NOTIFICATION"
    const val ACTION_HELP = "com.safeshift.app.HELP_FROM_NOTIFICATION"

    // 화면에 보여 줄 문구. 워치 화면과 같은 뜻으로 맞춘다.
    const val TEXT = "생체 신호 이상이 감지됐습니다"

    /**
     * 알림 [key]의 취소 알림을 띄운다. [deadlineAt]은 폰 시각 마감(ms)이다. 알림 권한이 없으면 화면만 직접 열어 본다.
     * 결과(알림을 올렸는지)를 돌려준다.
     */
    fun show(context: Context, key: String, deadlineAt: Long): Boolean {
        val app = context.applicationContext
        val screen = Intent(app, CancelAlertActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_KEY, key)
            .putExtra(EXTRA_DEADLINE, deadlineAt)
        val screenIntent = PendingIntent.getActivity(
            app, NOTIFICATION_ID, screen, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            // 알림을 못 올리면 화면이라도 연다. 포그라운드 서비스가 있는 동안 백그라운드 화면 열기가 막힐 수 있어 기록만 남긴다.
            Log.w(TAG, "notification permission missing, opening screen directly")
            runCatching { app.startActivity(screen) }.onFailure { Log.w(TAG, "screen start failed", it) }
            return false
        }
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "생체 이상 취소", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "워치에서 알림을 받지 못했을 때 폰에서 10초 안에 오알림을 취소한다"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 600, 300, 600, 300, 600)
            },
        )
        val cancelAction = PendingIntent.getBroadcast(
            app,
            NOTIFICATION_ID,
            Intent(app, CancelActionReceiver::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_KEY, key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // '도움이 필요해요'(C-11). 요청 코드를 달리해 취소 버튼과 PendingIntent가 겹치지 않게 한다.
        val helpAction = PendingIntent.getBroadcast(
            app,
            NOTIFICATION_ID + 1,
            Intent(app, CancelActionReceiver::class.java).setAction(ACTION_HELP).putExtra(EXTRA_KEY, key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val remaining = (deadlineAt - System.currentTimeMillis()).coerceAtLeast(0L)
        val notification = Notification.Builder(app, CHANNEL)
            // 작은 아이콘은 흰 단색 HALO 아이콘(2026-11-26 팀 결정, 워치와 같은 그림).
            .setSmallIcon(R.drawable.ic_stat_halo)
            .setContentTitle(TEXT)
            .setContentText("10초 안에 취소하지 않으면 관리자에게 알립니다")
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(screenIntent)
            .setFullScreenIntent(screenIntent, true)
            .addAction(Notification.Action.Builder(null, "오알림 취소", cancelAction).build())
            .addAction(Notification.Action.Builder(null, "도움이 필요해요", helpAction).build())
            // 남은 시간을 알림에도 거꾸로 센다.
            .setWhen(deadlineAt)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            // 마감 뒤에는 저절로 사라진다(닫기가 늦어도 남지 않게).
            .setTimeoutAfter(remaining + 3_000L)
            .setOngoing(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
        // 화면이 켜져 있으면 전체 화면 알림이 위쪽 알림으로만 뜬다(Android 동작, 2026-11-17 실기기 확인). 앱 화면이 앞에 있을
        // 때는 뒤에서 화면을 여는 제한에 걸리지 않으므로 취소 화면을 바로 연다. 다른 앱을 쓰는 중이면 위쪽 알림의 버튼으로 취소한다.
        if (MainActivity.visible) {
            runCatching { app.startActivity(screen) }.onFailure { Log.w(TAG, "screen start failed", it) }
        }
        return true
    }

    /** 알림 [key]가 끝났다([result]: CANCELLED·SENT). 알림을 지우고 떠 있는 화면에 결과를 알린다. */
    fun close(context: Context, key: String, result: String) {
        val app = context.applicationContext
        app.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        app.sendBroadcast(
            Intent(ACTION_CLOSE).setPackage(app.packageName).putExtra(EXTRA_KEY, key).putExtra(EXTRA_RESULT, result),
        )
    }
}

/**
 * 알림의 '오알림 취소'·'도움이 필요해요'(C-11) 버튼을 받는 리시버(앱 안에서만, exported=false). 처리는 상태 엔진 한 곳에서 한다.
 */
class CancelActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.getStringExtra(CancelNotice.EXTRA_KEY) ?: return
        when (intent.action) {
            CancelNotice.ACTION_CANCEL -> StatusEngine.cancelAnomalyAlert(context, key, StatusEngine.CANCEL_FROM_PHONE, null)
            CancelNotice.ACTION_HELP -> StatusEngine.helpAnomalyAlert(context, key, StatusEngine.HELP_FROM_PHONE, null)
        }
    }
}
