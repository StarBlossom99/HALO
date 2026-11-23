package com.safeshift.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 관리자 폰 알림을 쓸어 지웠을 때 받는다(PR #139 리뷰). SOS 알람 알림이었다면 올려 둔 알람 음량을 되돌린다.
 * 다른 SOS 알람 알림이 아직 있으면 [AlarmVolume.restoreIfQuiet]가 그대로 둔다. 매니페스트에 내보내지 않음으로 등록한다.
 */
class AlarmDismissReceiver : BroadcastReceiver() {
    companion object {
        // 지워진 알림 id. 지우기가 비동기라 알림 목록에 잠깐 남아 있을 수 있어 빼고 센다.
        const val EXTRA_NOTIFICATION_ID = "safeshift.notificationId"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1).takeIf { it > 0 }
        AlarmVolume.restoreIfQuiet(context.applicationContext, ignoreId = id)
    }
}
