package com.lifecare.p_safety_solution

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 워치 재부팅·앱 업데이트 뒤 측정 서비스를 다시 켜는 리시버(10단계 10-4).
 *
 * 지금까지는 OS의 START_STICKY 재시작만 있어, 재부팅하면 사용자가 워치 앱을 열어 '연동 시작'을 다시
 * 눌러야 측정이 이어졌다. 사용자가 측정을 켜 둔 상태([TrackingPrefs])일 때만 켠다.
 * - BOOT_COMPLETED: 재부팅 뒤
 * - MY_PACKAGE_REPLACED: 새 APK를 덮어 설치하면 프로세스가 죽고 서비스도 멈추므로 그 뒤
 */
class BootReceiver : BroadcastReceiver() {
    /** 받은 방송이 재부팅·업데이트일 때만 측정 서비스를 되살린다. */
    override fun onReceive(context: Context, intent: Intent) {
        val reason = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> "boot"
            Intent.ACTION_MY_PACKAGE_REPLACED -> "package replaced"
            else -> return
        }
        WatchLifecycleLog.log(context.applicationContext, "BOOT_RECEIVER action=$reason enabled=${TrackingPrefs.isEnabled(context)}")
        SamsungTrackingService.startIfEnabled(context, reason)
    }
}
