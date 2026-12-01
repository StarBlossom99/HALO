package com.safeshift.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 재부팅이나 앱 업데이트 뒤 앱을 열지 않아도 작업자의 워치 수신을 다시 시작한다. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // 관리자나 로그아웃 상태에서는 켜지 않도록 작업자로 켠 표시와 네이티브 작업자 세션을 함께 확인한다.
        WatchService.startIfEnabled(context.applicationContext)
        // 재부팅하면 알람이 사라지므로 원시값 보관 기간 삭제(매일 0시) 알람을 다시 건다. 역할과 상관없이 걸고,
        // 측정값 파일이 없는 폰(관리자)에서는 알람이 울려도 아무것도 하지 않는다.
        RetentionAlarm.schedule(context.applicationContext)
    }
}
