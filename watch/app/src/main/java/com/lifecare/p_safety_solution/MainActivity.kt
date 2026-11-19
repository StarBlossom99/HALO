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
 * 워치 앱 첫 화면(HALO 시안 홈). 작업자는 홈 · 내 몸의 신호 · (SOS), 관리자는 홈 · (알림 목록)을 좌우로 넘긴다.
 * 괄호 쪽은 [HaloFeatures]에서 켠 것만 보인다(지금 작업자는 홈 · 내 몸의 신호, 관리자는 홈 하나).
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
                startActivity(Intent(this@MainActivity, WatchSettingsActivity::class.java))
                true
            }
        }
        val pages = mutableListOf<View>(home)
        signalsPage = null
        if (!paired) {
            // 연동 전: 연동 화면(홈이 그림) 한 쪽만. 신호·SOS 쪽은 연동 뒤에 붙는다.
        } else if (!manager) {
            if (HaloFeatures.SIGNALS_PAGE) pages += FrameLayout(this).also { signalsPage = it }
            if (HaloFeatures.WATCH_SOS) pages += SosHoldView(kit) { /* 워치 → 폰 SOS 경로를 붙일 때 여기서 보낸다. */ }
        } else if (HaloFeatures.MANAGER_LIST) {
            pages += screens.managerList(0, emptyList())
        }
        // 디버그 빌드만: 맨 뒤 쪽에 시안 화면 미리보기 목록을 둔다. 고르면 그 화면을 미리보기로 연다(폰에 보내지 않음).
        // 연동 전에는 연동 화면 한 쪽만 둔다(점 없음, PR #118 리뷰 2번).
        if (paired && HaloFeatures.isDebuggable(this)) {
            val names = HaloPreviewActivity.boards(kit, screens).map { it.first }
            pages += HaloPreviewActivity.listView(kit, names) { i ->
                startActivity(Intent(this, HaloPreviewActivity::class.java).putExtra(HaloPreviewActivity.EXTRA_INDEX, i))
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
        startActivity(Intent(this, WatchSettingsActivity::class.java).putExtra(WatchSettingsActivity.EXTRA_AUTO_START, true))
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
