package com.safeshift.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.Calendar
import java.util.TimeZone

/**
 * 원시 측정값 보관 기간 삭제를 매일 0시에 돌리는 알람(2026-12-01).
 *
 * 전에는 측정값을 새로 저장할 때만 지워서, 근무가 없으면 3일이 지나도 남았다. 이제 측정한 날짜 + 3일의 0시에
 * 근무와 상관없이 지운다([VitalsStore.retentionCutoff]). 정확한 알람이 허용돼 있으면(`SCHEDULE_EXACT_ALARM`, 기기·버전에 따라
 * 처음부터 허용되거나 설정에서 켜야 함) 0시 정각에 울리고, 아니면 절전 중에도 울리는 일반 알람으로 건다. 일반 알람은 시스템이
 * 늦출 수 있어(SM-S926N Android 16에서 1시간 창) 0시~1시 사이에 지워질 수 있다. 늦거나 빠진 알람은 앱 시작([WatchVitals.init])과
 * 측정값 저장 때의 확인이 메운다.
 *
 * 재부팅하면 알람이 사라지므로 [BootReceiver]가, 앱이 켜질 때마다 [WatchVitals.init]이 다시 건다.
 * 같은 PendingIntent로 걸어 두 번 걸어도 하나만 남는다.
 */
object RetentionAlarm {
    private const val TAG = "RetentionAlarm"

    // 알람을 받는 리시버에 붙이는 동작 이름. 다른 방송과 구분한다.
    const val ACTION = "com.safeshift.app.RETENTION_MIDNIGHT"

    /** [nowMs] 다음에 오는 0시(폰 시간대). 0시 정각이면 다음 날 0시다. */
    internal fun nextMidnight(nowMs: Long, zone: TimeZone = TimeZone.getDefault()): Long {
        val cal = Calendar.getInstance(zone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_MONTH, 1)
        }
        return cal.timeInMillis
    }

    /** 다음 0시에 [RetentionReceiver]가 불리도록 건다. 실패해도 저장 때 확인이 있으므로 로그만 남긴다. */
    fun schedule(context: Context) {
        try {
            val app = context.applicationContext
            val alarm = app.getSystemService(AlarmManager::class.java) ?: return
            val at = nextMidnight(System.currentTimeMillis())
            // 정확한 알람이 허용된 폰은 0시 정각에, 아니면 시스템이 조금 늦출 수 있는 알람으로 건다.
            val exact = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S || alarm.canScheduleExactAlarms()
            if (exact) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(app))
            } else {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(app))
            }
            Log.i(TAG, "next prune alarm at $at exact=$exact")
        } catch (e: Exception) {
            Log.w(TAG, "schedule failed", e)
        }
    }

    // 리시버를 부르는 PendingIntent. 앱 안에서만 쓰므로 명시적 인텐트에 IMMUTABLE로 만든다.
    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, RetentionReceiver::class.java).setAction(ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

/** 0시 알람을 받아 보관 기간이 지난 측정값을 지우고 다음 0시 알람을 건다. */
class RetentionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != RetentionAlarm.ACTION) return
        val app = context.applicationContext
        // 다음 알람부터 건다. 지우다 프로세스가 죽어도 내일 0시 알람은 남는다.
        RetentionAlarm.schedule(app)
        // DB를 여는 일(SQLCipher 키 풀기, 처음이면 수 초)은 메인 스레드에서 하지 않는다.
        val pending = goAsync()
        Thread {
            try {
                VitalsStore.pruneExpiredIfPresent(app)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
