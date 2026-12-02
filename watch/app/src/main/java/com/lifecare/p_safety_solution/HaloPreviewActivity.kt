package com.lifecare.p_safety_solution

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * HALO 워치 시안 화면 미리보기(디버그 빌드 전용, 설정 화면에서 연다).
 *
 * 아직 실제로 켜지 않은 화면(관리자 목록 등)까지 시안 보드 17개, 추가 시안 4개,
 * 배터리 부족의 폰 없음 문구를 예시 값으로 보여 준다.
 * 목록에서 고르면 그 화면이 뜨고, 뒤로 가기를 누르면 목록으로 돌아온다. 디버그 빌드는 같은 목록을 홈
 * 다음 쪽([MainActivity])에도 두고, 거기서 고르면 이 화면을 [EXTRA_INDEX]로 열어 그 보드만 보인다. 버튼을 눌러도 폰에 아무것도 보내지 않는다.
 * 예시 이름은 실제 사람과 겹치지 않게 '작업자1' 같은 이름을 쓴다.
 */
class HaloPreviewActivity : Activity() {
    private lateinit var kit: HaloKit
    private lateinit var screens: HaloScreens
    private lateinit var root: FrameLayout
    private lateinit var list: View
    private var showingScreen = false

    private var directOpen = false

    // 시안 보드 이름과 화면을 만드는 함수.
    private val boards: List<Pair<String, () -> View>> by lazy { boards(kit, screens) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kit = HaloKit(this)
        screens = HaloScreens(kit)
        root = FrameLayout(this).apply { setBackgroundColor(HaloColors.BLACK) }
        list = listView(kit, boards.map { it.first }) { i -> open(boards[i].second()) }
        root.addView(list)
        setContentView(root)
        // 홈의 미리보기 목록 쪽에서 고르고 들어왔으면 그 화면을 바로 보이고, 뒤로 가기에 홈으로 돌아간다.
        val index = intent.getIntExtra(EXTRA_INDEX, -1)
        if (index in boards.indices) {
            directOpen = true
            open(boards[index].second())
        }
    }

    private fun open(view: View) {
        showingScreen = true
        list.visibility = View.GONE
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        // 진짜 알림 화면과 헷갈리지 않게 위에 작은 '미리보기' 칩을 둔다(PR #118 리뷰 3번).
        val s = kit.s
        root.addView(kit.text("미리보기", 16f, 700, HaloColors.CHIP_FG).apply {
            background = kit.round(HaloColors.CHIP_BG, 10f)
            setPadding(s.px(8), s.px(2), s.px(8), s.px(2))
        }, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL).apply {
            topMargin = s.px(10)
        })
    }

    /** 화면을 보는 중이면 목록으로 돌아가고, 목록이면 닫는다. */
    @Deprecated("Activity 기본 뒤로 가기를 그대로 쓴다")
    override fun onBackPressed() {
        if (showingScreen && directOpen) {
            finish()
        } else if (showingScreen) {
            showingScreen = false
            root.removeViews(1, root.childCount - 1)
            list.visibility = View.VISIBLE
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    companion object {
        /** 홈 미리보기 목록에서 고른 보드 번호. 있으면 목록 없이 그 보드를 바로 보인다. */
        const val EXTRA_INDEX = "preview_index"

        /** 보드 이름 목록(둥근 화면이라 위아래 여백을 크게 둔다). 위아래로 굴리고, 누르면 [onPick]에 번호를 넘긴다. */
        fun listView(kit: HaloKit, names: List<String>, onPick: (Int) -> Unit): View {
            val context = kit.context
            val s = kit.s
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(s.px(48), s.px(70), s.px(48), s.px(90))
                addView(kit.text("화면 미리보기", 22f, 800, HaloColors.BRAND))
            }
            names.forEachIndexed { index, name ->
                column.addView(kit.text(name, 19f, 600, HaloColors.WHITE).apply {
                    background = kit.round(HaloColors.CHIP_BG, 16f)
                    setPadding(s.px(14), s.px(12), s.px(14), s.px(12))
                    setOnClickListener { onPick(index) }
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = s.px(8) })
            }
            return ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                setBackgroundColor(HaloColors.BLACK)
                addView(column)
            }
        }

        /** 미리보기 보드 목록(이름, 화면 만들기). 버튼을 눌러도 폰에 아무것도 보내지 않는다. */
        fun boards(kit: HaloKit, screens: HaloScreens): List<Pair<String, () -> View>> {
            // 미리보기 홈(관리자). 쪽 점은 관리자 2쪽(홈 · 알림 목록)으로 그린다.
            fun home(manager: Boolean, state: HomeState): View = HomeView(kit, manager) {}.apply {
                render(state)
                setDots(2, 0)
            }
            return listOf(
            // 추가 시안(2026-11-19): 근무 전·근무 끝, 확인 필요(꺼 둠), 워치 연동.
            "작업자·관리자 · 워치 연동" to { screens.pair {} },
            "작업자 · 나를 지키는 10초" to { Check10View(kit, true, {}, {}).apply { update("회복이 느려요", 7, 0.7f) } },
            "작업자 · 관리자에게 알렸어요" to { screens.sentToManager {} },
            // 작업자 쪽 점은 release 배치(SOS · 설정 2쪽)로 그린다. 디버그 앱은 맨 뒤에 미리보기 목록이 붙어 3쪽이다(PR #211 리뷰 4번).
            "작업자 · SOS (누르기 전)" to { SosHoldView(kit) {}.apply { setDots(2, 0) } },
            "작업자 · SOS (관리자 확인 대기)" to { SosHoldView(kit) {}.apply { setDots(2, 0); setCheckPending(true) } },
            "작업자 · 설정 쪽" to { (screens.settingsEntry {} as FrameLayout).apply { addView(kit.pageDots(2, 1)) } },
            "작업자 · SOS 누르는 중" to { SosHoldView(kit) {}.apply { showHoldStill(0.67f) } },
            "작업자 · SOS 보내는 중" to { screens.sosStatus(HaloScreens.SosStep.SENDING, withLocation = false) },
            "작업자 · SOS 전달됨" to { screens.sosStatus(HaloScreens.SosStep.DELIVERED, withLocation = true) },
            "작업자 · SOS 관리자 확인" to { screens.sosStatus(HaloScreens.SosStep.ACKNOWLEDGED, withLocation = true) },
            "작업자 · SOS 대응 완료" to { screens.sosStatus(HaloScreens.SosStep.RESOLVED, withLocation = true) },
            "작업자 · SOS 전송 실패" to { screens.sosFailed(onRetry = {}) },
            "작업자 · SOS 보낼 수 없음 (근무 밖)" to { screens.sosRefused("근무 중에만 SOS를\n보낼 수 있어요") },
            "작업자 · 배터리 부족" to { DeviceNoticeActivity.noticeView(screens, DeviceNotices.KIND_BATTERY, 8)!! },
            // 폰이 근처에 없을 때는 관리자 통보를 말하지 않는다(PR #102 리뷰 3번).
            "작업자 · 배터리 부족 (폰 없음)" to { DeviceNoticeActivity.noticeView(screens, DeviceNotices.KIND_BATTERY, 8, reported = false)!! },
            "작업자 · 폰 연결 끊김" to { DeviceNoticeActivity.noticeView(screens, DeviceNotices.KIND_PHONE, -1)!! },
            "관리자 · 알림 대기" to { home(true, HomeState(true, 64, pendingCount = 2)) },
            "관리자 · 일반 알림" to { screens.managerAlert(HaloScreens.ManagerKind.NORMAL, "워치 미착용", "작업자2 · C동 출고", "방금 · 진동 알림", 0, false) {}.root },
            "관리자 · SOS 알림" to { screens.managerAlert(HaloScreens.ManagerKind.SOS, "SOS 요청", "작업자1 · A동 상차", "위치 첨부됨 · 방금", 0, true) {}.root },
            // 2026-12-02 대기열: 가장 긴 SOS(위치 핀)·다시 알림 화면에 '다음 알림 N건' 줄을 더해 40mm에서 넘치지 않는지 본다.
            "관리자 · SOS + 대기 2건" to { screens.managerAlert(HaloScreens.ManagerKind.SOS, "SOS 요청", "작업자1 · A동 상차", "위치 첨부됨 · 방금", 0, true, 2) {}.root },
            "관리자 · 다시 알림 + 대기 3건" to { screens.managerAlert(HaloScreens.ManagerKind.RENOTIFY, "폰 연결 끊김", "작업자4 · C동 출고", "7분째 확인하지 않았어요", 1, false, 3) {}.root },
            "관리자 · 확인함" to { screens.managerAck("작업자 폰에 알렸어요") },
            "관리자 · 알림 목록" to {
                screens.managerList(
                    2,
                    listOf(
                        HaloScreens.ListItem(HaloScreens.Tone.SOS, "SOS", "작업자1", "A동 상차 · 방금", "확인 필요"),
                        HaloScreens.ListItem(HaloScreens.Tone.WARN, "미착용", "작업자2", "C동 출고 · 4분 전", "확인 필요"),
                        HaloScreens.ListItem(HaloScreens.Tone.INFO, "배터리", "작업자3", "C동 출고 · 12분 전", "대응 중"),
                    ),
                ).also { v -> (v as FrameLayout).addView(kit.pageDots(2, 1)) }
            },
            "관리자 · 다시 알림" to { screens.managerAlert(HaloScreens.ManagerKind.RENOTIFY, "폰 연결 끊김", "작업자4 · C동 출고", "7분째 확인하지 않았어요", 1, false) {}.root },
        )
        }
    }
}
