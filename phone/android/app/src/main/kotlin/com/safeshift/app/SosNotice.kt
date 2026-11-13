package com.safeshift.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * 작업자 폰의 SOS 진행 알림(9단계). 관리자가 확인하거나 대응 완료하면 앱이 꺼져 있어도 작업자가 알 수 있게 띄운다.
 * 앱이 열려 있으면 SOS 화면도 2초 안에 바뀐다(WorkController 주기 조회).
 */
object SosNotice {
    // 채널 id. 진동 설정을 바꾸면 id도 바꾼다(채널 설정은 처음 만들 때 정해짐).
    private const val CHANNEL = "sos_progress_v1"

    // 작업자 SOS 알림 id. 마지막 SOS 하나만 보이므로 한 id를 덮어쓴다. 다른 알림(2001, 100000~)과 겹치지 않는다.
    private const val NOTIFICATION_ID = 3001

    /** 관리자가 SOS를 확인했다. */
    fun showAcknowledged(context: Context) =
        show(context, "관리자가 SOS를 확인했습니다", "도움이 오고 있습니다. 안전한 곳에서 기다려 주세요.")

    /** 관리자가 대응 완료해 SOS가 해제됐다. */
    fun showResolved(context: Context) =
        show(context, "SOS가 해제되었습니다", "관리자가 대응을 완료했습니다.")

    /** 알림을 띄운다. 알림 권한이 없으면(Android 13+ 거부) 띄우지 못하고 false다. */
    private fun show(context: Context, title: String, text: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "SOS 진행", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "내가 보낸 SOS를 관리자가 확인하거나 해제했을 때"
                enableVibration(true)
            },
        )
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            NOTIFICATION_ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setShowWhen(true)
                .build(),
        )
        return true
    }
}
