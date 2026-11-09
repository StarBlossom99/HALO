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
    }
}
