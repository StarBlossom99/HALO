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

/**
 * 작업자 폰의 SOS 진행 알림(9단계). 관리자가 확인하거나 대응 완료하면 앱이 꺼져 있어도 작업자가 알 수 있게 띄운다.
 * 앱이 열려 있으면 SOS 화면도 2초 안에 바뀐다(WorkController 주기 조회).
 *
 * SOS 2차(2026-11-23): SOS를 열면(폰·워치 어느 쪽에서 눌렀든) [showAlarm]이 알람 소리를 반복한다. 주변 사람이 듣게 하려는
 * 것이다. 관리자 확인·작업자 취소·대응 완료([stopAlarm]) 또는 최대 [ALARM_MAX_MS] 뒤 멈춘다(2026-11-20 앱 파트 결정).
 * 알림 창을 열어도 반복 소리는 멈춘다(Android 반복 알림 규칙).
 */
object SosNotice {
    // 채널 id. 진동 설정을 바꾸면 id도 바꾼다(채널 설정은 처음 만들 때 정해짐).
    private const val CHANNEL = "sos_progress_v1"

    /** SOS 알람 채널(SOS 2차). 알람 용도 소리라 무음·진동 모드에서도 울린다. */
    const val ALARM_CHANNEL = "sos_alarm_v1"

    /** 작업자 알람의 최대 시간. */
    const val ALARM_MAX_MS = 60_000L

    // 작업자 SOS 알림 id. 마지막 SOS 하나만 보이므로 한 id를 덮어쓴다. 다른 알림(2001, 100000~)과 겹치지 않는다.
    private const val NOTIFICATION_ID = 3001

    // 지금 알람 알림을 띄워 두었는지. 알람이 아닌 진행 알림은 [stopAlarm]이 지우지 않는다.
    @Volatile
    private var alarmShown = false

    /** SOS를 열었다: 알람 음량을 최대로 올리고 반복 소리 알림을 띄운다. [ALARM_MAX_MS] 뒤 시스템이 알림을 지운다. */
    fun showAlarm(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!canNotify(context)) return false
        val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        manager.createNotificationChannel(
            NotificationChannel(ALARM_CHANNEL, "SOS 알람", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "내가 SOS를 보냈을 때 주변에 알리는 알람 소리(최대 60초)"
                enableVibration(true)
                vibrationPattern = PushRules.VIBRATE_URGENT
                setSound(sound, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
                // 방해 금지 무시는 사용자가 허용해야만 적용된다(없으면 '알람 허용' 설정을 따름).
                setBypassDnd(true)
            },
        )
        AlarmVolume.raise(context)
        val notification = Notification.Builder(context, ALARM_CHANNEL)
            // 작은 아이콘은 흰 단색 HALO 아이콘(2026-11-26 팀 결정, 워치와 같은 그림).
            .setSmallIcon(R.drawable.ic_stat_halo)
            .setContentTitle("SOS를 보냈습니다")
            .setContentText("관리자에게 알리고 있어요. 주변에도 소리로 알려요.")
            .setCategory(Notification.CATEGORY_ALARM)
            // 내가 보낸 SOS 알람은 빨간색으로 칠해 다른 HALO 알림과 구분한다(PR #189 리뷰 1번).
            .setColor(context.getColor(R.color.notification_sos))
            .setContentIntent(openApp(context))
            .setTimeoutAfter(ALARM_MAX_MS)
            .setShowWhen(true)
            .build()
        // 반복 알림: 알림을 지우거나 알림 창을 열 때까지 소리·진동을 되풀이한다.
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        manager.cancel(NOTIFICATION_ID)
        manager.notify(NOTIFICATION_ID, notification)
        alarmShown = true
        return true
    }

    /** 알람을 멈추고 음량을 되돌린다. 알람이 떠 있지 않으면 진행 알림은 그대로 둔다. */
    fun stopAlarm(context: Context) {
        if (alarmShown) {
            alarmShown = false
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
        AlarmVolume.restore(context)
    }

    /** 관리자가 SOS를 확인했다. 알람은 멈춘다. */
    fun showAcknowledged(context: Context): Boolean {
        stopAlarm(context)
        return show(context, "관리자가 SOS를 확인했습니다", "도움이 오고 있습니다. 안전한 곳에서 기다려 주세요.")
    }

    /** 관리자가 대응 완료해 SOS가 해제됐다. 알람은 멈춘다. */
    fun showResolved(context: Context): Boolean {
        stopAlarm(context)
        return show(context, "SOS가 해제되었습니다", "관리자가 대응을 완료했습니다.")
    }

    /** 알림 권한이 있는지(Android 13+ 거부면 띄우지 못함). */
    private fun canNotify(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** 알림을 누르면 앱을 연다. */
    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        NOTIFICATION_ID,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** 알림을 띄운다. 알림 권한이 없으면(Android 13+ 거부) 띄우지 못하고 false다. */
    private fun show(context: Context, title: String, text: String): Boolean {
        if (!canNotify(context)) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "SOS 진행", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "내가 보낸 SOS를 관리자가 확인하거나 해제했을 때"
                enableVibration(true)
            },
        )
        manager.notify(
            NOTIFICATION_ID,
            Notification.Builder(context, CHANNEL)
                // 작은 아이콘은 흰 단색 HALO 아이콘(2026-11-26 팀 결정, 워치와 같은 그림).
                .setSmallIcon(R.drawable.ic_stat_halo)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .setShowWhen(true)
                .build(),
        )
        return true
    }
}
