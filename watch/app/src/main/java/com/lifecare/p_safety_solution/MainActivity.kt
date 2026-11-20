package com.lifecare.p_safety_solution

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import com.google.android.gms.wearable.Wearable

/**
 * 워치 앱 첫 화면(HALO 시안 홈). 작업자는 (SOS) · 홈 · 내 몸의 신호, 관리자는 홈 · (알림 목록)을 좌우로 넘긴다.
 * 괄호 쪽은 [HaloFeatures]에서 켠 것만 보인다(지금 작업자는 홈 · 내 몸의 신호, 관리자는 홈 하나).
 * 작업자 SOS는 맨 앞 쪽이다(2026-11-20 앱 파트 결정): 홈 버튼 두 번으로 앱을 열면 바로 SOS가 보이게 하려는 것이다.
 * 앱 밖(워치 화면·다른 앱)에 나갔다 돌아오면 SOS 쪽으로 되돌린다. 앱 안 화면(설정·미리보기)에서 돌아올 때는 그대로 둔다.
 * 내 몸의 신호는 워치 자기 측정값([WatchSignals])을 화면이 보이는 동안 [REFRESH_MS]마다 다시 그린다.
 *
 * - 홈 알약: 폰 연결(근처에 있는 폰이 있는지)과 워치 배터리. 화면이 보이는 동안 [REFRESH_MS]마다 다시 본다.
 * - 측정(폰 연동)을 켜지 않은 워치는 홈 대신 워치 연동 화면(추가 시안 W00)을 보이고, '연동 시작'을 누르면 권한을 받아
 *   측정을 켠다([WatchSettingsActivity]가 권한 요청과 측정 켜기·끄기를 맡는다).
 * - 작업자 홈 상태 알약: 근무 시작 전·근무 끝이면 회색 '근무 전'(워치 하루 시간표로 앎). 근무 중 '정상'과 '확인 필요'는
 *   폰 → 워치 경로가 필요해 [HaloFeatures]로 꺼 두었다.
 * - 디버그 빌드는 맨 뒤 쪽에 시안 화면 미리보기 목록([HaloPreviewActivity.listView])을 둔다.
 * - 홈을 길게 누르면 설정(측정 상태·켜기/끄기·버전, 디버그 빌드는 화면 미리보기)으로 간다. 예전 첫 화면의
 *   '연동 시작/해제' 버튼은 시안 홈에 없어 설정으로 옮겼다(폰이 근무 시작·종료로 측정을 켜고 끈다).
 */
class MainActivity : Activity() {
    private lateinit var kit: HaloKit
    private lateinit var screens: HaloScreens
    private lateinit var pager: HaloPager
    private lateinit var home: HomeView
    // 내 몸의 신호 쪽을 담는 틀(값이 바뀌면 안의 화면만 바꾼다). 꺼져 있거나 관리자면 null.
    private var signalsPage: FrameLayout? = null
    private val handler = Handler(Looper.getMainLooper())
    // 앱 안 화면(설정·미리보기)을 여는 중인지. 그 화면 때문에 멈춘 것은 앱 밖으로 나간 것으로 보지 않는다.
    private var openingOwnScreen = false
    // 앱 밖에 나갔다 돌아왔는지. 돌아오면 SOS 쪽으로 되돌린다.
    private var backFromOutside = false

    // 마지막으로 확인한 폰 연결. 처음에는 모름(null).
    private var phoneConnected: Boolean? = null
    private var battery: Int? = null
    private var charging = false
    private var manager = false
    // 측정(폰 연동)이 켜져 있는지. 관리자는 측정을 켜지 않으므로 늘 참으로 본다.
    private var paired = true

    // 배터리가 바뀌면 알약을 다시 그린다.
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            readBattery(intent)
            render()
        }
    }

    // 화면이 보이는 동안 폰 연결을 주기적으로 다시 본다.
    private val refresh = object : Runnable {
        override fun run() {
            checkPhone()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kit = HaloKit(this)
        screens = HaloScreens(kit)
        pager = HaloPager(this) { index -> updateDots(index) }
        setContentView(pager)
        // 10-4: 사용자가 측정을 켜 둔 채 서비스가 죽어 있으면(프로세스 종료 등) 앱을 여는 것만으로 되살린다.
        SamsungTrackingService.startIfEnabled(this, "activity open")
    }

    override fun onResume() {
        super.onResume()
        buildPages()
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { readBattery(it) }
        render()
        handler.post(refresh)
        if (backFromOutside) {
            backFromOutside = false
            showSosPage()
        }
    }

    override fun onStop() {
        // 앱 안 화면을 연 게 아니면(홈 버튼·화면 꺼짐·다른 앱) 다음에 보일 때 SOS 쪽부터 보인다.
        if (!openingOwnScreen && !isChangingConfigurations) backFromOutside = true
        openingOwnScreen = false
        super.onStop()
    }

    /** 앱 안 화면을 연다. 돌아왔을 때 보던 쪽을 그대로 두려고 [openingOwnScreen]을 세운다. */
    private fun openOwnScreen(intent: Intent) {
        openingOwnScreen = true
        startActivity(intent)
    }

    /** SOS 쪽이 있으면 그 쪽으로 바로 넘긴다(작업자·연동 뒤·[HaloFeatures.WATCH_SOS]일 때만 있음). */
    private fun showSosPage() {
        val index = (0 until pager.childCount).firstOrNull { pager.getChildAt(it) is SosHoldView } ?: return
        pager.goTo(index, animate = false)
        updateDots(index)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        unregisterReceiver(batteryReceiver)
        super.onPause()
    }

    /** 역할과 연동 여부에 맞춰 쪽을 다시 만든다. 역할은 폰이 보내고 연동은 설정에서 바뀌므로 화면을 다시 볼 때마다 확인한다. */
    private fun buildPages() {
        val wasManager = manager
        val wasPaired = paired
        manager = WatchRole.isManager(this)
        paired = manager || TrackingPrefs.isEnabled(this)
        if (::home.isInitialized && wasManager == manager && wasPaired == paired) return
        home = HomeView(kit, manager) { startMeasuring() }.apply {
            isLongClickable = true
            setOnLongClickListener {
                openOwnScreen(Intent(this@MainActivity, WatchSettingsActivity::class.java))
                true
            }
        }
        val pages = mutableListOf<View>(home)
        signalsPage = null
        if (!paired) {
            // 연동 전: 연동 화면(홈이 그림) 한 쪽만. 신호·SOS 쪽은 연동 뒤에 붙는다.
        } else if (!manager) {
            // 작업자: SOS를 맨 앞(첫 화면)에 두고, 그 뒤로 홈 · 내 몸의 신호.
            // 워치 → 폰 SOS 경로를 붙일 때 여기서 보낸다. 그 전까지는 눌린 것만 워치 로그에 남긴다(실기기 시험용).
            if (HaloFeatures.WATCH_SOS) pages.add(0, SosHoldView(kit) { WatchLifecycleLog.log(this, "SOS_TRIGGERED (no phone path yet)") })
            if (HaloFeatures.SIGNALS_PAGE) pages += FrameLayout(this).also { signalsPage = it }
        } else if (HaloFeatures.MANAGER_LIST) {
            pages += screens.managerList(0, emptyList())
        }
        // 디버그 빌드만: 맨 뒤 쪽에 시안 화면 미리보기 목록을 둔다. 고르면 그 화면을 미리보기로 연다(폰에 보내지 않음).
        // 연동 전에는 연동 화면 한 쪽만 둔다(점 없음, PR #118 리뷰 2번).
        if (paired && HaloFeatures.isDebuggable(this)) {
            val names = HaloPreviewActivity.boards(kit, screens).map { it.first }
            pages += HaloPreviewActivity.listView(kit, names) { i ->
                openOwnScreen(Intent(this, HaloPreviewActivity::class.java).putExtra(HaloPreviewActivity.EXTRA_INDEX, i))
            }
        }
        pager.setPages(pages)
        updateDots(pager.current)
    }

    /** 쪽 표시 점을 지금 쪽에 맞춘다. */
    private fun updateDots(index: Int) {
        val count = pager.childCount
        home.setDots(count, index)
        renderSignals()
        (0 until count).map { pager.getChildAt(it) }.filterIsInstance<SosHoldView>().forEach { it.setDots(count, index) }
    }

    private fun readBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) battery = level * 100 / scale
        charging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    /**
     * 근처(isNearby)에 연결된 기기가 있는지 본다. 폰 블루투스가 꺼져도 Wi-Fi·클라우드로 목록에 남을 수 있어
     * 근처인 기기만 '연결됨'으로 센다(폰 연결 판정과 같은 기준, CLAUDE.md "워치·폰 통신 규칙").
     */
    private fun checkPhone() {
        Wearable.getNodeClient(this).connectedNodes
            .addOnSuccessListener { nodes ->
                phoneConnected = nodes.any { it.isNearby }
                render()
            }
            .addOnFailureListener {
                phoneConnected = false
                render()
            }
    }

    /** 내 몸의 신호 쪽을 최신 워치 값으로 다시 그리고, 그 쪽의 쪽 표시 점을 붙인다. */
    private fun renderSignals() {
        val page = signalsPage ?: return
        val view = screens.signals(WatchSignals.current()) as FrameLayout
        val index = (0 until pager.childCount).indexOfFirst { pager.getChildAt(it) === page }
        view.addView(kit.pageDots(pager.childCount, index))
        page.replaceWith(view)
    }

    private fun render() {
        if (!::home.isInitialized) return
        renderSignals()
        home.render(
            HomeState(
                phoneConnected = phoneConnected,
                battery = battery,
                charging = charging,
                status = if (!manager && SamsungTrackingService.isOffDuty()) WorkerStatus.OFF_DUTY else null,
                needsStart = !manager && !TrackingPrefs.isEnabled(this),
            ),
        )
    }

    /** '연동 시작': 설정 화면을 열어 권한을 받고 측정을 켠다. */
    private fun startMeasuring() {
        openOwnScreen(Intent(this, WatchSettingsActivity::class.java).putExtra(WatchSettingsActivity.EXTRA_AUTO_START, true))
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private companion object {
        // 폰 연결을 다시 보는 간격.
        const val REFRESH_MS = 10_000L
    }
}
