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
 * 워치 다시 착용 안내(13단계, step-plan 13단계 6-1번). 판정 휴식이 2번 연속 품질 보류(접촉·박동 불규칙)면 작업자 폰에 띄운다.
 * 3번째도 보류면 측정 불량(`MEASUREMENT_POOR`)이 열려 관리자에게 간다. 측정 불량이 닫히면 지운다.
 * 워치 화면 안내('맥박 신호 약함', HaloFeatures)는 새 워치↔폰 경로가 필요해 팀 공지 뒤 붙인다.
 */
object PoorNotice {
    private const val CHANNEL_ID = "measurement_poor"
    private const val NOTIFICATION_ID = 2101

    /** 알림을 띄운다. 알림 권한이 없으면(Android 13+ 거부) 띄우지 않고 false를 돌려준다. */
    fun show(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "워치 착용 안내", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            // 작은 아이콘은 흰 단색 HALO 아이콘(2026-11-26 팀 결정, 워치와 같은 그림).
            .setSmallIcon(R.drawable.ic_stat_halo)
            .setContentTitle("워치를 다시 착용해 주세요")
            .setContentText("심박이 잘 잡히지 않고 있어요")
            .setStyle(Notification.BigTextStyle().bigText(
                "최근 휴식 두 번 동안 심박이 잘 잡히지 않았어요. 워치를 손목뼈 위쪽에 꼭 맞게 다시 차 주세요. " +
                    "다음 휴식에도 잡히지 않으면 관리자에게 측정 불량으로 알려집니다."))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
        return true
    }

    /** 알림을 지운다(측정 불량이 닫힘). */
    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }
}
