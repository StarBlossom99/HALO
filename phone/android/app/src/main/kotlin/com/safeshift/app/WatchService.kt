package com.safeshift.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/**
 * 화면이 꺼져도 워치 수신을 이어 가는 포그라운드 서비스. 작업자로 로그인했을 때만 켠다.
 *
 * 수신 자체는 [WatchLink]의 리스너가 한다. 이 서비스는 앱 프로세스를 살려 두고, 근무 중에는 주기적으로 워치에
 * 상태를 물어 연결이 돌아왔을 때 배터리·착용 값과 일정이 다시 맞춰지게 한다. 근무 밖에는 센서 없는 일정만 다시 보낸다.
 */
class WatchService : Service() {
    private val handler = Handler(Looper.getMainLooper())

    // 화면이 꺼지면 CPU가 잠들어 아래 주기 작업이 멈추므로 서비스가 도는 동안 CPU를 깨워 둔다.
    private var wakeLock: PowerManager.WakeLock? = null

    /** 주기 작업. 하나가 실패해도 다음 주기가 예약되도록 순서를 지킨다. */
    private val heartbeat = object : Runnable {
        override fun run() {
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            // 근무 중에만 워치에 상태(배터리·착용·앱 정보)를 묻는다. 근무 밖에는 묻지 않고 센서 없는 일정만 다시 알린다(2026-11-25).
            // 세션·근무 기록을 읽다 실패해도 아래 기록은 남긴다.
            runCatching {
                if (StatusEngine.phaseNow(applicationContext)?.onDuty == true) {
                    WatchLink.requestWatchState(applicationContext)
                } else {
                    WatchVitals.remindOffDuty()
                }
            }.onFailure { Log.w(TAG, "watch heartbeat failed", it) }
            WatchVitals.writeSummary()
        }
    }

    /** 알림을 띄워 포그라운드로 올리고 수신을 시작한다. */
    override fun onCreate() {
        super.onCreate()
        if (!hasConnectPermission(this)) {
            // 시스템이 재시작한 경우 권한이 없을 수 있다. connectedDevice 유형은 이 권한이 필요하다.
            Log.w(TAG, "BLUETOOTH_CONNECT missing, stopping")
            stopSelf()
            return
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "safeshift:watchRelay")
            ?.apply {
                setReferenceCounted(false)
                acquire()
            }
        WatchLink.ensureListening(applicationContext)
        // 10단계 시험용: debug 빌드에서만 adb로 워치 알림 시험을 보낼 수 있게 한다(release는 아무 일도 없음).
        WatchAlerts.registerDebugTrigger(applicationContext)
        // 상태 엔진(6단계)도 화면과 상관없이 이 서비스가 도는 동안 판정하고 서버에 보낸다.
        StatusEngine.start(applicationContext)
        // 13단계 분석기도 이 서비스가 도는 동안 휴식마다 그날을 분석하고 근무 종료 뒤 확정·학습한다(작업자 계정일 때만).
        AnalysisRunner.start(applicationContext)
        VitalsLog.write(applicationContext, "service created")
        heartbeat.run()
    }

    /** 시스템이 프로세스를 죽여도 다시 켜지도록 START_STICKY를 돌려준다. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        VitalsLog.write(applicationContext, "service start intent=${intent != null}")
        return START_STICKY
    }

    /** 주기 작업을 멈추고 CPU 잠금을 푼다. */
    override fun onDestroy() {
        handler.removeCallbacks(heartbeat)
        StatusEngine.stop()
        AnalysisRunner.stop()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        VitalsLog.write(applicationContext, "service destroyed")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 포그라운드 서비스에 필요한 알림을 만든다. 채널은 처음 한 번만 실제로 만들어진다. */
    private fun buildNotification(): Notification {
        val channel = NotificationChannel(CHANNEL_ID, "워치 연결", NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("HALO")
            .setContentText("워치 수신 중")
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "WatchService"
        private const val CHANNEL_ID = "watch_connection"
        private const val NOTIFICATION_ID = 3102

        // 워치에 상태를 묻고 수신 기록을 남기는 간격.
        private const val HEARTBEAT_INTERVAL_MS = 60_000L

        // 작업자로 로그인해 수신 서비스를 켰는지 기록하는 곳. 재부팅 뒤에는 이 표시와 함께 네이티브 세션
        // (AuthSession)에 작업자 세션이 실제로 남아 있는지도 본다(2026-11-09, PR #23 뒤로 부팅 때도 세션을 읽을 수 있음).
        private const val PREFS = "watch_service"
        private const val KEY_ENABLED = "enabled"

        // 서버가 주는 작업자 역할 이름. 관리자(MANAGER)는 워치 수신을 켜지 않는다.
        /** 작업자 역할 이름. 서버 `Role.WORKER`와 같다. */
        const val WORKER_ROLE = "WORKER"

        /** connectedDevice 포그라운드 서비스에 필요한 권한이 있는지. */
        fun hasConnectPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

        /** 작업자 로그인 뒤 서비스를 켜고, 재부팅 때도 켜지도록 표시한다. 켜졌는지 돌려준다. */
        fun enable(context: Context): Boolean {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, true).apply()
            return start(context)
        }

        /** 로그아웃하면 서비스를 끄고 표시와 메모리의 최신값을 지운다. */
        fun disable(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, false).apply()
            context.stopService(Intent(context, WatchService::class.java))
            WatchVitals.clear()
        }

        /**
         * 재부팅이나 앱 업데이트 뒤 호출한다. 작업자로 켠 표시가 있고, 작업자 세션이 지금도 남아 있을 때만 켠다.
         *
         * 화면 없이 도는 동안 서버가 세션을 거절하면 네이티브가 세션을 지우지만 이 표시는 남는다. 세션을 보지 않으면
         * 로그아웃된 폰에서 재부팅 때마다 서비스가 다시 켜진다. 표시는 지우지 않는다. Keystore가 잠깐 세션을 못 읽은
         * 경우라면 앱을 열 때 다시 켜지게 하기 위해서다. 세션 읽기는 저장값만 보므로 부팅 리시버에서 불러도 된다.
         */
        fun startIfEnabled(context: Context) {
            if (!context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)) return
            val role = AuthSession.get(context).current()?.role
            if (role != WORKER_ROLE) {
                Log.i(TAG, "worker session not found (role=$role), not starting after boot/update")
                VitalsLog.write(context, "boot start skipped: no worker session")
                return
            }
            start(context)
        }

        /** 서비스를 켠다. 시스템이 거부해도 앱이 죽지 않게 실패로만 돌려준다. */
        private fun start(context: Context): Boolean {
            if (!hasConnectPermission(context)) return false
            return try {
                context.startForegroundService(Intent(context, WatchService::class.java))
                true
            } catch (e: IllegalStateException) {
                Log.w(TAG, "startForegroundService rejected", e)
                false
            } catch (e: SecurityException) {
                Log.w(TAG, "startForegroundService rejected", e)
                false
            }
        }
    }
}
