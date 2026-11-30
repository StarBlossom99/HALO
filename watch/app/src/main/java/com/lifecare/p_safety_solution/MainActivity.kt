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
import android.app.Application
import android.view.View
import android.widget.FrameLayout
import com.google.android.gms.wearable.Wearable

/**
 * 워치 앱 첫 화면. 작업자는 SOS · 설정, 관리자는 홈 · (알림 목록)을 좌우로 넘긴다.
 * 괄호 쪽은 [HaloFeatures]에서 켠 것만 보인다(지금 관리자는 홈 하나).
 * 2026-11-30 팀 결정으로 작업자 '내 몸의 신호' 쪽과 작업자 홈을 뺐다. 시각은 워치 기본 화면에 있고, 폰 연결 끊김·배터리 같은
 * 기기 알림은 그때그때 따로 뜨기 때문이다. 홈에 있던 주황 '확인 필요'(C-15)는 문구를 '관리자 확인 대기'로 바꿔 SOS 원 안으로, 홈 길게 누르기로 열던 설정은
 * SOS 다음 설정 쪽으로 옮겼다. 연동 전 작업자 워치는 연동 화면(W00, [HomeView]가 그림) 한 쪽만 보인다.
 * 작업자 SOS는 맨 앞 쪽이다(2026-11-20 앱 파트 결정): 홈 버튼 두 번으로 앱을 열면 바로 SOS가 보이게 하려는 것이다.
 * 앱 밖(홈 버튼·다른 앱·화면 꺼짐)에 나갔다 돌아오면 SOS 쪽으로 되돌린다. 이 앱의 다른 화면(설정·미리보기·알림)이
 * 위에 떴다 닫힐 때는 그대로 둔다([onStop]에서 그 화면 수로 가른다). 화면이 다시 보인 직후 잠깐은 SOS 원 탭을
 * 세지 않는다([SosHoldView.ignoreTapsFor], 길게 누르기는 받음). PR #127 리뷰 반영.
 *
 * - 관리자 홈 알약: 폰 연결(근처에 있는 폰이 있는지)과 워치 배터리. 화면이 보이는 동안 [REFRESH_MS]마다 다시 본다.
 *   같은 주기에 작업자 SOS 원 안의 '확인 필요'도 다시 그린다.
 * - 측정(폰 연동)을 켜지 않은 작업자 워치는 워치 연동 화면(추가 시안 W00)을 보이고, '연동 시작'을 누르면 권한을 받아
 *   측정을 켠다([WatchSettingsActivity]가 권한 요청과 측정 켜기·끄기를 맡는다).
 * - 디버그 빌드는 맨 뒤 쪽에 시안 화면 미리보기 목록([HaloPreviewActivity.listView])을 둔다.
 * - 설정(측정 상태·켜기/끄기·버전, 디버그 빌드는 화면 미리보기)은 작업자는 설정 쪽의 '설정 열기'로, 관리자와 연동 전 워치는
 *   홈을 길게 눌러 연다. 예전 첫 화면의 '연동 시작/해제' 버튼은 설정으로 옮겼다(폰이 근무 시작·종료로 측정을 켜고 끈다).
 */
class MainActivity : Activity() {
    private lateinit var kit: HaloKit
    private lateinit var screens: HaloScreens
    private lateinit var pager: HaloPager
    // 관리자 홈, 또는 연동 전 작업자의 워치 연동 화면. 연동한 작업자는 홈이 없어 null.
    private var home: HomeView? = null
    // 작업자 설정 쪽(쪽 표시 점을 다시 붙이려고 잡아 둔다). 작업자가 아니거나 연동 전이면 null.
    private var settingsPage: FrameLayout? = null
    // 쪽을 한 번이라도 만들었는지.
    private var built = false
    private val handler = Handler(Looper.getMainLooper())
    // 앱 밖에 나갔다 돌아왔는지(홈 버튼·다른 앱·화면 꺼짐). 돌아오면 SOS 쪽으로 되돌린다.
    // 앱 위에 다른 화면이 뜬 것은 여기에 넣지 않는다. 손으로 세우는 표시 대신 시스템이 알려 주는 화면 시작·멈춤만 본다
    // (PR #127 리뷰 구조 의견). 새 화면을 추가해도 따로 할 일이 없다.
    private var backFromOutside = false
    // 지금 시작된(보이는) 이 앱의 다른 화면 수. [screenCounter]가 센다.
    private var otherScreensStarted = 0

    // 이 앱의 다른 화면이 시작·멈출 때마다 [otherScreensStarted]를 고친다.
    private val screenCounter = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            if (activity !== this@MainActivity) otherScreensStarted++
        }

        override fun onActivityStopped(activity: Activity) {
            if (activity !== this@MainActivity) otherScreensStarted = (otherScreensStarted - 1).coerceAtLeast(0)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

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
            // 폰 연결 확인은 홈의 '폰 연결' 알약용이라 홈이 있을 때(관리자·연동 전)만 한다. 연동한 작업자는 홈이 없어 건너뛰고
            // '관리자 확인 대기'만 다시 그린다(PR #211 리뷰 3번, 배터리). checkPhone은 성공·실패 모두 render()를 부르므로
            // 홈이 있을 때 여기서 한 번 더 그리면 10초마다 두 번 그려 화면이 깜박일 수 있어 부르지 않는다(PR #191 리뷰).
            if (home != null) checkPhone() else render()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kit = HaloKit(this)
        screens = HaloScreens(kit)
        pager = HaloPager(this) { index -> updateDots(index) }
        setContentView(pager)
        application.registerActivityLifecycleCallbacks(screenCounter)
        // SOS 2차: 알람이 울리던 중 앱이 죽어 최대로 올린 알람 음량이 남아 있으면 되돌린다.
        WatchAlarm.restoreIfQuiet(this)
        // 10-4: 사용자가 측정을 켜 둔 채 서비스가 죽어 있으면(프로세스 종료 등) 앱을 여는 것만으로 되살린다.
        SamsungTrackingService.startIfEnabled(this, "activity open")
    }

    override fun onResume() {
        super.onResume()
        buildPages()
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { readBattery(it) }
        render()
        handler.post(refresh)
        // 앱 밖에서 돌아왔거나, 07을 닫고 돌아왔으면(EXTRA_SHOW_SOS) 첫 쪽(작업자 SOS)으로 넘긴다. 07은 앱의 다른 화면으로 세어져
        // backFromOutside가 거짓으로 남으므로, 설정 쪽을 보던 중이었다면 extra가 없으면 설정 쪽에 머문다(PR #211 리뷰 2차 2번).
        val showSos = intent?.getBooleanExtra(EXTRA_SHOW_SOS, false) == true
        if (showSos) intent?.removeExtra(EXTRA_SHOW_SOS)
        if (backFromOutside || showSos) {
            backFromOutside = false
            showFirstPage()
        }
        // 화면이 다시 보인 직후 닿은 탭은 SOS로 세지 않는다(알림 화면에서 연달아 누르던 손가락).
        sosView()?.ignoreTapsFor(TAP_GUARD_MS)
    }

    // REORDER_TO_FRONT로 다시 열리면 새 인텐트가 여기로 온다. onResume이 extra를 읽도록 바꿔 둔다.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onStop() {
        // 앱의 다른 화면(설정·미리보기·알림·기기 안내)이 떠서 멈춘 게 아니면(홈 버튼·다른 앱·화면 꺼짐) 앱 밖으로 나간 것이다.
        // 새 화면은 이 화면이 멈추기 전에 시작되므로, 이때 다른 화면 수가 0이면 앱 밖이다.
        // onUserLeaveHint는 앱이 직접 연 화면·서비스가 띄운 알림에서도 불려서 쓰지 않는다(2026-11-20 실기기 확인).
        if (otherScreensStarted == 0 && !isChangingConfigurations) backFromOutside = true
        super.onStop()
    }

    override fun onDestroy() {
        application.unregisterActivityLifecycleCallbacks(screenCounter)
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun sosView(): SosHoldView? =
        (0 until pager.childCount).map { pager.getChildAt(it) }.filterIsInstance<SosHoldView>().firstOrNull()

    /** 첫 쪽으로 바로 넘긴다. 작업자는 SOS(있을 때), 아니면 홈이다. 이미 그 쪽이면 그대로 둔다. */
    private fun showFirstPage() {
        val index = (0 until pager.childCount).firstOrNull { pager.getChildAt(it) is SosHoldView } ?: 0
        // goTo가 쪽이 바뀔 때 updateDots를 부르므로 여기서 다시 부르지 않는다.
        if (index != pager.current) pager.goTo(index, animate = false)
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
        if (built && wasManager == manager && wasPaired == paired) return
        built = true
        home = null
        settingsPage = null
        val pages = mutableListOf<View>()
        if (manager || !paired) {
            // 관리자 홈, 또는 연동 전 작업자의 워치 연동 화면 한 쪽. 길게 누르면 설정으로 간다.
            val view = HomeView(kit, manager) { startMeasuring() }.apply {
                isLongClickable = true
                setOnLongClickListener {
                    openSettings()
                    true
                }
            }
            home = view
            pages += view
            if (manager && HaloFeatures.MANAGER_LIST) pages += screens.managerList(0, emptyList())
        } else {
            // 작업자: SOS를 맨 앞(첫 화면)에 두고, 그 뒤로 설정 쪽. 누르면 폰에 SOS 요청을 보내고 SOS 진행 화면을 연다(SOS 2차, WatchSos).
            if (HaloFeatures.WATCH_SOS) pages += SosHoldView(kit) { WatchSos.request(this) }
            pages += (screens.settingsEntry { openSettings() } as FrameLayout).also { settingsPage = it }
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
        // 쪽 구성이 바뀌면 예전 쪽 번호가 다른 쪽을 가리키므로 첫 쪽(작업자 SOS, 아니면 홈)으로 간다(PR #127 리뷰 4번).
        showFirstPage()
        updateDots(pager.current)
    }

    private fun openSettings() {
        startActivity(Intent(this, WatchSettingsActivity::class.java))
    }

    /** 쪽 표시 점을 지금 쪽에 맞춘다. */
    private fun updateDots(index: Int) {
        val count = pager.childCount
        home?.setDots(count, index)
        settingsPage?.let { page ->
            page.findViewWithTag<View>(DOTS_TAG)?.let { page.removeView(it) }
            page.addView(kit.pageDots(count, index).apply { tag = DOTS_TAG })
        }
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

    private fun render() {
        if (!built) return
        // C-15: 관리자에게 보낸 생체 이상을 아직 아무도 확인하지 않았으면 SOS 원 안에 주황 '관리자 확인 대기'.
        sosView()?.setCheckPending(!manager && HaloFeatures.CHECK_PENDING && WatchCheckState.isPending(this))
        home?.render(
            HomeState(
                phoneConnected = phoneConnected,
                battery = battery,
                charging = charging,
                needsStart = !manager && !TrackingPrefs.isEnabled(this),
            ),
        )
    }

    /** '연동 시작': 설정 화면을 열어 권한을 받고 측정을 켠다. */
    private fun startMeasuring() {
        startActivity(Intent(this, WatchSettingsActivity::class.java).putExtra(WatchSettingsActivity.EXTRA_AUTO_START, true))
    }

    companion object {
        /** 07을 닫고 돌아올 때 싣는 표시. 있으면 지금 쪽과 상관없이 첫 쪽(작업자 SOS)으로 넘긴다. */
        const val EXTRA_SHOW_SOS = "show_sos"

        private const val DOTS_TAG = "halo_dots"

        // 화면이 다시 보인 뒤 이 시간 동안은 SOS 원 탭을 세지 않는다(길게 누르기는 받음).
        private const val TAP_GUARD_MS = 500L

        // 폰 연결을 다시 보는 간격.
        private const val REFRESH_MS = 10_000L
    }
}
