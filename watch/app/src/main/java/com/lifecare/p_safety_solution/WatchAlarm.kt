package com.lifecare.p_safety_solution

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager

/**
 * SOS 알람 소리(SOS 2차, 2026-11-23). 작업자 워치(내가 보낸 SOS)와 관리자 워치(작업자 SOS 알림)가 쓴다.
 *
 * - 알람 용도(`USAGE_ALARM`)로 기본 알람음을 반복해 울린다. 알람 용도는 무음·진동 모드에서도 소리가 난다.
 *   방해 금지 모드에서 '알람 허용'을 꺼 두었으면 앱이 넘을 수 없다(사용자가 허용해야 함).
 * - 울리는 동안 알람 음량을 최대로 올리고, 멈출 때 원래 음량으로 되돌린다. 되돌릴 값은 파일에 두어, 울리던 중
 *   앱이 죽어도 다음 [stop]이나 [restoreIfQuiet]에서 되돌린다.
 * - 진동도 함께 반복한다(소리를 못 듣는 곳에서도 알 수 있게).
 * - [maxMs]가 있으면 그 시간 뒤 스스로 멈춘다(작업자 최대 60초). 관리자는 확인할 때까지 울린다(2026-11-20 앱 파트 결정).
 */
object WatchAlarm {
    private const val PREFS = "watch_alarm"
    private const val KEY_SAVED_VOLUME = "saved_alarm_volume"

    // 진동 무늬(ms): 0.8초 울림, 0.4초 쉼을 되풀이한다.
    private val VIBRATION = longArrayOf(0, 800, 400)

    private val handler = Handler(Looper.getMainLooper())
    private var ringtone: Ringtone? = null

    /** 지금 울리고 있는지. */
    @Volatile
    var ringing = false
        private set

    // [maxMs]가 지나면 멈춘다.
    private var appContext: Context? = null
    private val timeout = Runnable { appContext?.let { stop(it, "timeout") } }

    /** 알람을 울린다. 이미 울리고 있으면 처음부터 다시 센다. [reason]은 워치 로그에 남긴다. 메인 스레드가 아니어도 된다. */
    fun start(context: Context, maxMs: Long?, reason: String) {
        val app = context.applicationContext
        handler.post {
            appContext = app
            handler.removeCallbacks(timeout)
            stopSound(app)
            raiseVolume(app)
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ringtone = try {
                uri?.let { RingtoneManager.getRingtone(app, it) }?.apply {
                    audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    isLooping = true
                    play()
                }
            } catch (e: Exception) {
                // 알람음을 못 열어도 진동은 울린다.
                WatchLifecycleLog.log(app, "ALARM_SOUND_FAILED ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            vibrator(app)?.vibrate(
                VibrationEffect.createWaveform(VIBRATION, 0),
                VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM),
            )
            ringing = true
            if (maxMs != null) handler.postDelayed(timeout, maxMs)
            WatchLifecycleLog.log(app, "ALARM_START reason=$reason sound=${ringtone != null} maxMs=$maxMs")
        }
    }

    /** 알람을 멈추고 음량을 되돌린다. 울리고 있지 않아도 되돌릴 음량이 남아 있으면 되돌린다. */
    fun stop(context: Context, reason: String) {
        val app = context.applicationContext
        handler.post {
            handler.removeCallbacks(timeout)
            val was = ringing
            stopSound(app)
            restoreVolume(app)
            if (was) WatchLifecycleLog.log(app, "ALARM_STOP reason=$reason")
        }
    }

    /** 울리지 않는데 올려 둔 음량이 남아 있으면(울리던 중 앱이 죽음) 되돌린다. 앱이 뜰 때 부른다. */
    fun restoreIfQuiet(context: Context) {
        val app = context.applicationContext
        handler.post { if (!ringing) restoreVolume(app) }
    }

    /** 소리와 진동만 멈춘다. */
    private fun stopSound(context: Context) {
        try {
            ringtone?.stop()
        } catch (_: Exception) {
        }
        ringtone = null
        vibrator(context)?.cancel()
        ringing = false
    }

    /** 지금 알람 음량을 기억하고(처음 한 번만) 최대로 올린다. */
    private fun raiseVolume(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        try {
            if (!prefs.contains(KEY_SAVED_VOLUME)) {
                prefs.edit().putInt(KEY_SAVED_VOLUME, audio.getStreamVolume(AudioManager.STREAM_ALARM)).commit()
            }
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (e: Exception) {
            // 음량을 못 바꿔도(기기 정책) 지금 음량으로 울린다.
            WatchLifecycleLog.log(context, "ALARM_VOLUME_FAILED ${e.javaClass.simpleName}")
        }
    }

    /** 기억해 둔 알람 음량으로 되돌린다. 없으면 아무 일도 없다. */
    private fun restoreVolume(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_SAVED_VOLUME)) return
        val saved = prefs.getInt(KEY_SAVED_VOLUME, 0)
        try {
            context.getSystemService(AudioManager::class.java)?.setStreamVolume(AudioManager.STREAM_ALARM, saved, 0)
        } catch (_: Exception) {
        }
        prefs.edit().remove(KEY_SAVED_VOLUME).apply()
    }

    /** 기기의 기본 진동기. */
    private fun vibrator(context: Context) = context.getSystemService(VibratorManager::class.java)?.defaultVibrator
}
