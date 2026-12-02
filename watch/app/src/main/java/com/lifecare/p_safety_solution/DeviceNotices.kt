package com.lifecare.p_safety_solution

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.Vibrator
import android.os.VibrationEffect
import android.os.VibratorManager
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.google.android.gms.wearable.Wearable

/**
 * 작업자 워치의 기기 안내 화면(HALO 시안 W16 배터리 부족, W17 폰 연결 끊김).
 *
 * 워치 혼자 알 수 있는 것(배터리, 폰이 근처에 있는지)만 [DeviceNoticeWatcher]가 보고 띄운다. 조건이 풀리면(충전 시작, 다시 연결)
 * 스스로 닫힌다. 맥박 신호 약함(W14, 측정 불량 판정)은 워치에 따로 보이지 않기로 했다(2026-11-30 팀 결정, 착용 안내는 폰 알림으로 감).
 */
object DeviceNotices {
    const val KIND_BATTERY = "BATTERY"
    const val KIND_PHONE = "PHONE"
    const val EXTRA_KIND = "kind"
    const val EXTRA_PERCENT = "percent"
    // 배터리 안내에서 폰이 근처에 있어 관리자에게 배터리 사유가 갔는지. 거짓이면 '알렸어요' 대신 충전만 안내한다.
    const val EXTRA_REPORTED = "reported"
    const val ACTION_CLOSE = "com.lifecare.p_safety_solution.DEVICE_NOTICE_CLOSE"

    /** [kind] 안내를 띄운다. 생체 이상·관리자 알림 화면이 떠 있으면 그것을 가리지 않게 띄우지 않는다(거짓을 돌려준다). */
    fun show(context: Context, kind: String, percent: Int? = null, reported: Boolean = true): Boolean {
        val app = context.applicationContext
        if (AlertPresenter.currentAlertId != null) return false
        WatchLifecycleLog.log(app, "DEVICE_NOTICE_SHOW $kind percent=$percent reported=$reported")
        vibrateOnce(app)
        return try {
            app.startActivity(
                Intent(app, DeviceNoticeActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_KIND, kind)
                    .putExtra(EXTRA_PERCENT, percent ?: -1)
                    .putExtra(EXTRA_REPORTED, reported),
            )
            true
        } catch (e: Exception) {
            WatchLifecycleLog.log(app, "DEVICE_NOTICE_START_FAILED ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /** 떠 있는 [kind] 안내를 닫는다. */
    fun close(context: Context, kind: String) {
        val app = context.applicationContext
        WatchLifecycleLog.log(app, "DEVICE_NOTICE_CLOSE $kind")
        app.sendBroadcast(Intent(ACTION_CLOSE).setPackage(app.packageName).putExtra(EXTRA_KIND, kind))
    }

    /** 짧게 한 번 진동한다(0.4초). 생체 이상 알림보다 가볍게. */
    private fun vibrateOnce(context: Context) {
        val vibrator = context.getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
        val effect = VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE)
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
        } else {
            vibrator.vibrate(effect)
        }
    }
}

/**
 * 기기 안내 화면. 화면을 누르면 지금은 닫고(조건이 그대로면 다시 띄우지 않음), 조건이 풀리면 [DeviceNotices.close]로 닫힌다.
 */
class DeviceNoticeActivity : Activity() {
    private lateinit var root: FrameLayout
    private var kind: String? = null

    // 같은 종류의 닫기 방송이 오면 닫는다.
    private val closeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getStringExtra(DeviceNotices.EXTRA_KIND) == kind) finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = FrameLayout(this)
        setContentView(root)
        ContextCompat.registerReceiver(this, closeReceiver, IntentFilter(DeviceNotices.ACTION_CLOSE), ContextCompat.RECEIVER_NOT_EXPORTED)
        bind(intent)
        // 화면이 계속 켜져 있지 않게 [SHOW_MS] 뒤에는 닫는다(조건은 감시가 계속 본다).
        Handler(mainLooper).postDelayed({ finish() }, SHOW_MS)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bind(intent)
    }

    override fun onDestroy() {
        unregisterReceiver(closeReceiver)
        super.onDestroy()
    }

    private fun bind(intent: Intent) {
        kind = intent.getStringExtra(DeviceNotices.EXTRA_KIND)
        val view = noticeView(
            HaloScreens(HaloKit(this)),
            kind,
            intent.getIntExtra(DeviceNotices.EXTRA_PERCENT, -1),
            intent.getBooleanExtra(DeviceNotices.EXTRA_REPORTED, true),
        ) ?: run {
            finish()
            return
        }
        view.setOnClickListener { finish() }
        root.replaceWith(view)
    }

    companion object {
        // 안내 화면을 켜 두는 최대 시간.
        private const val SHOW_MS = 60_000L

        /**
         * [kind] 안내 화면(시안 문구 그대로). 미리보기도 이 함수를 쓴다.
         * 배터리 안내는 [reported]가 거짓(폰이 근처에 없음)이면 관리자 통보를 말하지 않는다. 그때 폰은 워치 배터리를 받지 못해
         * 배터리 사유를 열 수 없고, 관리자가 보는 것은 연결 끊김이기 때문이다(PR #102 리뷰 3번).
         */
        fun noticeView(screens: HaloScreens, kind: String?, percent: Int, reported: Boolean = true) = when (kind) {
            DeviceNotices.KIND_BATTERY -> screens.notice(
                R.drawable.halo_ic_battery,
                if (percent >= 0) "배터리 $percent%" else "배터리 부족",
                if (reported) "관리자에게 ‘배터리 부족’으로\n알렸어요" else "배터리가 부족해요\n지금 충전해 주세요",
                "충전을 시작하면 알림이 닫혀요",
            )
            DeviceNotices.KIND_PHONE -> screens.notice(
                R.drawable.halo_ic_wifi_off,
                "폰과 연결이 끊겼어요",
                "폰을 가까이 두고\n블루투스를 켜 주세요",
                "다시 연결되면 자동으로 닫혀요",
            )
            else -> null
        }
    }
}

/**
 * 측정 서비스([SamsungTrackingService]) 안에서 배터리와 폰 연결을 보고 기기 안내를 띄우고 닫는다.
 *
 * 폰의 사유 판정(`StatusRules`)과 같은 기준을 쓴다. 그래야 워치의 "관리자에게 알렸어요"가 실제와 맞는다.
 * - 배터리: 근무 중 10% 이하이고 충전 중이 아니면 띄우고, 충전을 시작하거나 15% 이상이면 닫는다.
 * - 폰 연결: 근무 중 근처(isNearby) 폰이 60초 넘게 없으면 띄우고, 다시 보이면 닫는다(폰 연결 끊김 사유도 60초).
 *   평소에는 20초마다, 폰이 안 보이기 시작하면 5초마다 확인한다(2026-11-19 실기기: 20초 간격이면 다시 연결 뒤 닫히기까지 40초 걸림).
 * - 근무 중 = 하루 시간표가 있고 지금 구간이 '끝'이 아니며, 점심과 점심 끝 5분 유예 안이 아님(점심에는 벗거나 충전해도 됨).
 * - 재부팅·서비스 재시작으로 저장해 둔 시간표를 이어 돌 때는([onPlanResumed]) 폰이 확인해 줄 때까지 근무 중으로 보지 않는다.
 *   근무 종료를 폰 없이 맞으면 옛 시간표가 그대로 남아(#89) 퇴근 뒤 집에서 안내가 뜰 수 있기 때문이다(PR #102 리뷰 2번).
 *   폰이 시간표를 보내 주거나([onPlanFromPhone]), 근처 폰이 [PLAN_TRUST_NEARBY_MS] 동안 이어서 보이면 믿는다.
 *   폰은 근무 종료 일정을 못 보냈으면 다음 watch_info(1분마다) 때 다시 보내 옛 시간표를 지우므로, 그 시간을 기다리는 것이다.
 *   대신 근무 중 재부팅 뒤 폰도 멀리 있으면 폰 연결 끊김 안내는 뜨지 않는다(관리자 쪽은 서버 PHONE_OFFLINE이 그대로 간다).
 * - 폰 응답 없음 측정 멈춤(2026-11-25 팀 결정, 2026-12-02 기준을 바꿈): 하루 시간표가 있는데 폰이 [PHONE_AWAY_PAUSE_MS] 동안
 *   이어서 받아 주지 않으면 [onPhoneAway]로 측정을 멈추게 하고, 다시 받아 주면 이어 재게 한다. 근무 종료를 폰 없이 맞거나
 *   (끊긴 채 종료, 방전·재부팅 뒤 옛 시간표를 이어 돎) 퇴근 뒤 폰과 떨어져 있으면 최대 근무 시작 + 12시간까지 재며 배터리를 쓰던
 *   것을 막는다. 근무 중 잠깐 끊김(연결 끊김 사유 60초)은 그대로 잰다.
 *   "받아 줌"은 폰의 청크 ACK, 근무 중 1분마다 오는 상태 요청(`set_interval`), 센서 다시 켜기 요청, 일정(하루 시간표·`set_schedule`)이다
 *   ([onPhoneActive], [onPhoneContact]). 모두 작업자로 로그인한 폰만 보낸다.
 *   - 처음(PR #164)에는 근처(`isNearby`) 폰이 보이는지만 봐서, 폰 블루투스만 꺼지고 Wi-Fi·클라우드로 데이터가 계속 가는 동안에도
 *     30분 뒤 멈췄다. ACK는 청크를 보낸 워치에 바로 답하므로 클라우드로도 와서 이제 멈추지 않는다.
 *   - 끊긴 채 근무를 끝내고 로그아웃한 폰은 근처에 보여도 ACK·일정을 보내지 않아(동의·로그인이 없으면 저장도 ACK도 안 함), 예전에는
 *     옛 시간표대로 계속 쟀다. 이제 마지막으로 받아 준 때부터 30분 뒤 멈춘다.
 *   - 대신 근무 중 폰 앱이 죽어(업데이트 뒤 열지 않음 등) 30분 넘게 받지 못하면 그때부터 멈추고, 앱이 다시 켜져 ACK하면 이어 잰다.
 *     그사이 값은 원래도 폰에 저장되지 않으며, 관리자에게는 서버 폰 끊김(`PHONE_OFFLINE`)·연결 끊김이 간다.
 */
class DeviceNoticeWatcher(
    private val context: Context,
    private val handler: Handler,
    private val planProvider: () -> WatchDayPlan?,
    private val onPhoneAway: (paused: Boolean) -> Unit = {},
) {
    private var batteryShown = false
    private var phoneShown = false
    // 근처 폰이 처음 안 보인 시각(elapsedRealtime). 보이면 0.
    private var phoneMissingSince = 0L
    // 지금 하루 시간표를 믿을 수 있는지. 저장해 둔 시간표로 다시 시작했으면 거짓으로 시작한다.
    private var planTrusted = true
    // 시간표를 아직 믿지 못할 때 근처 폰이 이어서 보이기 시작한 시각(elapsedRealtime). 안 보이면 0.
    private var nearbySince = 0L
    // 마지막 확인에서 근처 폰이 보였는지(배터리 안내 문구에 쓴다). 아직 모르면 null.
    private var lastNearby: Boolean? = null
    // 폰이 마지막으로 받아 준 시각(elapsedRealtime, [onPhoneActive]·[onPhoneContact]). 서비스가 켜진 때부터 센다.
    // 근무 여부([onDuty])와 상관없이 센다. 믿지 못하는 옛 시간표를 이어 도는 때가 바로 멈춰야 하는 경우이기 때문이다.
    private var lastPhoneActiveAt = SystemClock.elapsedRealtime()
    // 폰 응답 없음으로 측정을 멈추게 했는지.
    private var awayPaused = false


    private val phoneCheck = object : Runnable {
        override fun run() {
            // 측정 서비스의 다른 타이머처럼 예외가 나도 다음 확인을 반드시 다시 건다.
            try {
                checkPhone()
                // 점심 끝·근무 종료처럼 배터리가 그대로여도 근무 여부가 바뀔 수 있어 배터리도 함께 다시 본다.
                checkBattery()
            } catch (e: Exception) {
                WatchLifecycleLog.log(context, "DEVICE_NOTICE_CHECK_FAILED ${e.javaClass.simpleName}: ${e.message}")
            }
            // 폰이 안 보이는 동안(끊김 의심·안내 표시 중)은 자주 확인해, 다시 연결되면 몇 초 안에 닫고 60초 판정도 덜 늦게 한다.
            // 폰 멀어짐으로 측정을 멈춘 뒤에는 배터리를 아끼려고 평소 간격으로 돌아간다(다시 이어 재기가 최대 20초 늦어짐, PR #164 리뷰).
            val fast = !awayPaused && (phoneMissingSince != 0L || phoneShown)
            handler.postDelayed(this, if (fast) PHONE_CHECK_FAST_MS else PHONE_CHECK_MS)
        }
    }

    fun start() {
        handler.postDelayed(phoneCheck, PHONE_CHECK_MS)
    }

    /** 저장해 둔 시간표로 다시 시작했다(재부팅·서비스 재시작). 폰 확인 전까지 안내를 띄우지 않는다. */
    fun onPlanResumed() {
        planTrusted = false
        nearbySince = 0L
        WatchLifecycleLog.log(context, "DEVICE_NOTICE_PLAN_UNTRUSTED")
    }

    /** 폰이 하루 시간표를 보냈다(같은 시간표를 다시 보낸 경우 포함). 이제 시간표를 믿는다. */
    fun onPlanFromPhone() {
        if (!planTrusted) WatchLifecycleLog.log(context, "DEVICE_NOTICE_PLAN_TRUSTED phone")
        planTrusted = true
        onPhoneContact()
    }

    /**
     * 폰이 일정을 보냈다(하루 시간표·`set_schedule`). 폰이 받아 주므로 응답 없음 시간을 처음부터 다시 센다. 측정 서비스는 이 메시지를
     * 받으면 멈춤을 스스로 푸므로 [onPhoneAway]는 부르지 않는다.
     */
    fun onPhoneContact() {
        lastPhoneActiveAt = SystemClock.elapsedRealtime()
        awayPaused = false
    }

    /**
     * 폰이 청크를 ACK했거나 근무 중 상태 요청(`set_interval`)·센서 다시 켜기를 보냈다. 응답 없음 시간을 처음부터 다시 세고,
     * 그 때문에 멈춰 있었으면 바로 이어 재게 한다. 멈춘 동안에도 ACK받지 못한 청크는 20초마다 다시 보내므로([WatchDataRelay.pump])
     * 폰이 다시 받기 시작하면 곧 ACK가 와서 풀린다.
     */
    fun onPhoneActive() {
        lastPhoneActiveAt = SystemClock.elapsedRealtime()
        if (!awayPaused) return
        awayPaused = false
        WatchLifecycleLog.log(context, "PHONE_ACTIVE_AGAIN")
        onPhoneAway(false)
    }

    fun stop() {
        handler.removeCallbacks(phoneCheck)
        if (batteryShown) DeviceNotices.close(context, DeviceNotices.KIND_BATTERY)
        if (phoneShown) DeviceNotices.close(context, DeviceNotices.KIND_PHONE)
        batteryShown = false
        phoneShown = false
    }

    /** 배터리가 바뀔 때마다 부른다. */
    fun onBattery(percent: Int, charging: Boolean) {
        val open = onDuty() && percent <= BATTERY_OPEN_AT_OR_BELOW && !charging
        val close = charging || percent >= BATTERY_CLOSE_AT_OR_ABOVE || !onDuty()
        if (open && !batteryShown) {
            // 폰이 근처에 보일 때만 관리자에게 배터리 사유가 간다. 모르거나 안 보이면 충전만 안내한다.
            batteryShown = DeviceNotices.show(context, DeviceNotices.KIND_BATTERY, percent, reported = lastNearby == true)
        } else if (close && batteryShown) {
            batteryShown = false
            DeviceNotices.close(context, DeviceNotices.KIND_BATTERY)
        }
    }

    /** 고정 방송(ACTION_BATTERY_CHANGED)에서 지금 배터리를 읽어 [onBattery]에 넘긴다. */
    private fun checkBattery() {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return
        onBattery(level * 100 / scale, intent.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0)
    }

    /** 근처 폰이 있는지 보고 안내를 띄우거나 닫는다. */
    private fun checkPhone() {
        Wearable.getNodeClient(context).connectedNodes.addOnCompleteListener { task ->
            val nearby = task.isSuccessful && task.result.orEmpty().any { it.isNearby }
            val now = SystemClock.elapsedRealtime()
            lastNearby = nearby
            updatePlanTrust(nearby, now)
            updatePhoneAway(now)
            if (nearby || !onDuty()) {
                phoneMissingSince = 0L
                if (phoneShown) {
                    phoneShown = false
                    DeviceNotices.close(context, DeviceNotices.KIND_PHONE)
                }
                return@addOnCompleteListener
            }
            if (phoneMissingSince == 0L) phoneMissingSince = now
            if (!phoneShown && now - phoneMissingSince >= PHONE_MISSING_MS) {
                phoneShown = DeviceNotices.show(context, DeviceNotices.KIND_PHONE)
            }
        }
    }

    /** 시간표를 아직 못 믿을 때, 근처 폰이 [PLAN_TRUST_NEARBY_MS] 동안 이어서 보이면 믿는다(그동안 폰이 옛 시간표를 지울 수 있음). */
    private fun updatePlanTrust(nearby: Boolean, now: Long) {
        if (planTrusted) return
        if (!nearby) {
            nearbySince = 0L
            return
        }
        if (nearbySince == 0L) nearbySince = now
        if (now - nearbySince >= PLAN_TRUST_NEARBY_MS) {
            planTrusted = true
            WatchLifecycleLog.log(context, "DEVICE_NOTICE_PLAN_TRUSTED nearby")
        }
    }

    /**
     * 하루 시간표가 있는데 폰이 [PHONE_AWAY_PAUSE_MS] 동안 이어서 받아 주지 않으면 측정을 멈추게 한다. 근처에 보이는지는 보지 않는다.
     * 푸는 일은 [onPhoneActive]·[onPhoneContact]가 한다(근처에 보이기만 하고 받아 주지 않는 폰으로는 풀지 않음).
     */
    private fun updatePhoneAway(now: Long) {
        if (awayPaused || planProvider() == null) return
        val silentMs = now - lastPhoneActiveAt
        if (silentMs < PHONE_AWAY_PAUSE_MS) return
        awayPaused = true
        WatchLifecycleLog.log(context, "PHONE_SILENT ${silentMs / 1000}s")
        onPhoneAway(true)
    }

    /** 지금 근무 중이라 기기 사유가 열리는 때인지. 저장해 둔 시간표를 아직 못 믿으면 근무 중으로 보지 않는다. */
    private fun onDuty(): Boolean {
        if (!planTrusted) return false
        val plan = planProvider() ?: return false
        val now = System.currentTimeMillis()
        val index = plan.indexAt(now)
        if (index < 0) return false
        val segment = plan.segments[index]
        if (segment.name == "end" || segment.name == "lunch") return false
        // 점심 끝 5분 유예: 바로 앞 구간이 점심이면 지금 구간 시작부터 5분은 아직 열지 않는다.
        val previous = plan.segments.getOrNull(index - 1)
        if (previous?.name == "lunch" && now - segment.at < LUNCH_GRACE_MS) return false
        return true
    }

    private companion object {
        // 폰 StatusRules와 같은 배터리 기준.
        const val BATTERY_OPEN_AT_OR_BELOW = 10
        const val BATTERY_CLOSE_AT_OR_ABOVE = 15

        // 폰 연결을 보는 간격과, 끊김으로 볼 시간(폰 연결 끊김 사유와 같은 60초).
        const val PHONE_CHECK_MS = 20_000L
        const val PHONE_CHECK_FAST_MS = 5_000L
        const val PHONE_MISSING_MS = 60_000L

        // 점심 끝 유예(폰과 같은 5분).
        const val LUNCH_GRACE_MS = 5 * 60_000L

        // 저장해 둔 시간표를 믿기 전에 근처 폰이 이어서 보여야 하는 시간. 폰이 watch_info(1분마다)를 받고 근무 종료 일정을
        // 다시 보낼 여유를 둔 값이다.
        const val PLAN_TRUST_NEARBY_MS = 2 * 60_000L

        // 하루 시간표 측정을 멈추기 전에 근처 폰이 이어서 안 보여야 하는 시간(2026-11-25 팀 결정, 임시값).
        // 근무 중 잠깐 끊김은 견디고, 퇴근 뒤 폰과 오래 떨어진 경우만 멈춘다.
        const val PHONE_AWAY_PAUSE_MS = 30 * 60_000L
    }
}
