package com.safeshift.app

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * SOS 알람이 울리는 동안 알람 음량을 최대로 올리고, 끝나면 되돌린다(SOS 2차, 2026-11-23 앱 파트 결정).
 *
 * SOS 소리는 알람 용도 알림 채널로 낸다(관리자 [AlertNotifier.CHANNEL_URGENT], 작업자 [SosNotice]). 알람 용도는 무음·진동
 * 모드에서도 알람 음량으로 울린다. 방해 금지 모드에서 '알람 허용'을 꺼 두었으면 앱이 넘을 수 없다.
 * 되돌릴 음량은 파일에 두어, 울리던 중 앱이 죽어도 다음 [restoreIfQuiet]에서 되돌린다.
 */
object AlarmVolume {
    private const val TAG = "AlarmVolume"
    private const val PREFS = "alarm_volume"
    private const val KEY_SAVED = "saved_alarm_volume"

    /** 지금 알람 음량을 기억하고(처음 한 번만) 최대로 올린다. 못 바꾸면(기기 정책) 지금 음량으로 울린다. */
    @Synchronized
    fun raise(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        try {
            if (!prefs.contains(KEY_SAVED)) {
                prefs.edit().putInt(KEY_SAVED, audio.getStreamVolume(AudioManager.STREAM_ALARM)).commit()
            }
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: Exception) {
            Log.w(TAG, "raise failed", e)
        }
    }

    /** 기억해 둔 음량으로 되돌린다. 없으면 아무 일도 없다. */
    @Synchronized
    fun restore(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_SAVED)) return
        try {
            context.getSystemService(AudioManager::class.java)
                ?.setStreamVolume(AudioManager.STREAM_ALARM, prefs.getInt(KEY_SAVED, 0), 0)
        } catch (e: Exception) {
            Log.w(TAG, "restore failed", e)
        }
        prefs.edit().remove(KEY_SAVED).apply()
    }

    /**
     * SOS 알람 알림이 하나도 떠 있지 않으면 음량을 되돌린다. 알림을 눌러 앱을 열거나 알림 창을 열면 반복 소리가 멈추는데
     * 앱은 그걸 모르므로, 앱 화면이 보일 때([MainActivity.onResume]) 부른다. [ignoreId]는 방금 지운 알림 id다(지우기가
     * 비동기라 목록에 잠깐 남아 있을 수 있어 뺀다). 다른 작업자의 SOS 알람이 아직 울리면 되돌리지 않는다.
     */
    fun restoreIfQuiet(context: Context, ignoreId: Int? = null) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val ringing = try {
            manager.activeNotifications.any {
                it.id != ignoreId &&
                    // 알림이 여러 개면 Android가 자동 묶음 알림(요약)을 만들고 그 채널이 긴급 채널로 잡힐 수 있다. 요약은 소리를
                    // 내지 않으므로 뺀다(PR #139 리뷰 시험: 요약 때문에 음량이 최대로 남음).
                    it.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY == 0 &&
                    (it.notification.channelId == AlertNotifier.CHANNEL_URGENT || it.notification.channelId == SosNotice.ALARM_CHANNEL)
            }
        } catch (e: Exception) {
            false
        }
        if (!ringing) restore(context)
    }
}
