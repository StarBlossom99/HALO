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
 * 다시 동의 알림(7단계, docs/guide.md "다시 동의 전의 틈" 3). 서버의 동의 값이 거짓으로 바뀌어 폰이 워치 데이터
 * 저장을 멈추면 작업자에게 알린다. 누르면 앱이 열리고, 앱은 시작할 때 `/api/me`를 읽어 동의 화면으로 보낸다.
 * 다시 동의해 서버 값이 참으로 돌아오면 지운다.
 */
object ConsentNotice {
    private const val CHANNEL_ID = "consent_required"
    private const val NOTIFICATION_ID = 2001

    /** 알림을 띄운다. 알림 권한이 없으면(Android 13+ 거부) 띄우지 않고 false를 돌려준다. */
    fun show(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        // 작업자가 놓치지 않게 소리·팝업이 있는 중요도로 만든다. 채널은 처음 한 번만 실제로 만들어진다.
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "다시 동의 안내", NotificationManager.IMPORTANCE_HIGH),
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            // 작은 아이콘은 흰 단색 HALO 아이콘(2026-11-26 팀 결정, 워치와 같은 그림).
            .setSmallIcon(R.drawable.ic_stat_halo)
            .setContentTitle("동의 내용이 바뀌었습니다")
            .setContentText("앱을 열어 다시 동의해 주세요")
            .setStyle(Notification.BigTextStyle().bigText("동의 내용이 바뀌었습니다. 앱을 열어 다시 동의해 주세요. 다시 동의하기 전에는 워치 측정값을 저장하지 않고 근무를 시작할 수 없습니다."))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
        return true
    }

    /** 알림을 지운다(다시 동의했거나 로그아웃). */
    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }
}
