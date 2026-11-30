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
 * 로그인이 끝났다는 알림(C-4, 2026-11-26 팀 결정). 서버가 갱신을 거절하면 폰 세션이 지워진다([AuthCore.refresh]).
 * 거절은 갱신 응답을 받지 못한 채 refresh 토큰 유예(30분)가 지났을 때, 계정을 로그아웃했을 때(`POST /api/auth/logout`),
 * refresh 토큰이 만료됐을 때(14일) 난다. 통신이 끊긴 동안의 갱신은 서버에 닿지 않아 토큰이 바뀌지 않으므로, 오래 끊기는
 * 것만으로는 나지 않는다(2026-11-30 실기기 확인). 그때 작업자는 모르는 채 상태 보고가 끊기므로(관리자에게는 3분 뒤
 * PHONE_OFFLINE이 감) 다시 로그인하라고 알린다. 누르면 앱이 열리고 앱은 로그인 화면을 보인다. 다시 로그인하거나 직접
 * 로그아웃하면 지운다.
 */
object SessionNotice {
    private const val CHANNEL_ID = "session_expired"
    private const val NOTIFICATION_ID = 2201

    /**
     * 알림을 띄운다. [role]은 지워진 세션의 역할이고 문구만 고른다. 알림 권한이 없으면(Android 13+ 거부) 띄우지 않고
     * false를 돌려준다.
     */
    fun show(context: Context, role: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        // 놓치면 상태 보고가 계속 끊기므로 소리·팝업이 있는 중요도로 만든다. 채널은 처음 한 번만 실제로 만들어진다.
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "다시 로그인 안내", NotificationManager.IMPORTANCE_HIGH),
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_halo)
            .setContentTitle("로그인이 끝났습니다")
            .setContentText("앱을 열어 다시 로그인해 주세요")
            .setStyle(Notification.BigTextStyle().bigText(bodyFor(role)))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
        return true
    }

    /** 알림을 지운다(다시 로그인했거나 직접 로그아웃). */
    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    /** 역할별 본문. 작업자는 상태 보고가, 관리자는 화면 새로고침이 멈춘다는 것을 알린다. */
    fun bodyFor(role: String): String = if (role == "MANAGER") {
        "로그인이 끝났습니다. 앱을 열어 다시 로그인해 주세요. 다시 로그인하기 전에는 관리자 화면을 새로 불러오지 못합니다."
    } else {
        "로그인이 끝났습니다. 앱을 열어 다시 로그인해 주세요. 다시 로그인하기 전에는 내 상태를 관리자에게 보내지 못합니다."
    }
}
