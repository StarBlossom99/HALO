package com.lifecare.p_safety_solution

import android.annotation.SuppressLint
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import java.util.Locale

/**
 * HALO 워치 시안의 화면 17개를 조립하는 곳. 화면 이름 앞의 W·M 번호는 시안 보드 이름(W04-signals 등)과 같다.
 * 모든 크기는 시안 px(지름 384 원 기준)이고 [HaloKit]가 실제 화면 크기로 바꾼다.
 * 화면은 값만 받아 그리고, 메시지를 보내거나 받는 일은 각 Activity가 한다.
 */

/**
 * 작업자 홈 상태 알약(시안 Main). 같은 자리에 하나만 뜬다.
 * - [NORMAL] '정상': 폰 → 워치 상태 경로가 필요해 아직 쓰지 않는다([HaloFeatures.STATUS_PILL]).
 * - [OFF_DUTY] '근무 전': 근무 시작 전·근무 끝(워치의 하루 시간표로 안다, 추가 시안).
 * - [CHECK] '확인 필요': 10초 확인 뒤 관리자에게 알린 다음, 관리자가 확인할 때까지([WatchCheckState], 2026-11-26 C-15로 켬,
 *   [HaloFeatures.CHECK_PENDING], 추가 시안).
 */
enum class WorkerStatus(val label: String, val bg: Int, val fg: Int, val dot: Int) {
    NORMAL("정상", HaloColors.OK_BG, HaloColors.OK_FG, HaloColors.OK_DOT),
    OFF_DUTY("근무 전", HaloColors.OFF_BG, HaloColors.OFF_FG, HaloColors.OFF_DOT),
    CHECK("확인 필요", HaloColors.WARN_PILL, HaloColors.WARN_TEXT, HaloColors.WARN),
}

/** 홈 화면에 그릴 값. null은 '아직 모름'이다. */
data class HomeState(
    val phoneConnected: Boolean?,
    val battery: Int?,
    val charging: Boolean = false,
    // 작업자 상태 알약. null이면 그리지 않는다(근무 중인데 '정상' 경로가 아직 없을 때).
    val status: WorkerStatus? = null,
    // 측정(폰 연동)을 켜지 않은 워치면 홈 대신 워치 연동 화면(W00)을 보인다.
    val needsStart: Boolean = false,
    // 관리자: 확인이 필요한 알림 수. 경로를 붙이기 전에는 null이라 폰 연결 알약을 대신 보인다.
    val pendingCount: Int? = null,
)

/**
 * 홈(시안 Main 작업자 · 근무 전, M01 관리자 · 알림 대기). HALO 글자, 큰 시각, 상태 알약을 세로로 놓는다.
 * 시각은 [TextClock]이라 스스로 바뀐다. [render]로 알약만 다시 그린다.
 */
class HomeView(private val kit: HaloKit, private val manager: Boolean, private val onStart: () -> Unit) : FrameLayout(kit.context) {
    private val s = kit.s
    // 알약은 세로로 쌓는다(상태 알약 위, 폰 연결 아래). 키운 글자로 한 줄에 두 개를 놓으면 둥근 가장자리를 넘는다.
    private val pills = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }

    // 홈 내용(HALO·시각·알약)과 워치 연동 화면. 연동 전이면 연동 화면만 보인다.
    private lateinit var homeContent: View
    private val pairView: View = HaloScreens(kit).pair(onStart).apply { visibility = View.GONE }

    init {
        setBackgroundColor(HaloColors.BLACK)
        val title = kit.text("HALO", 22f, 900, HaloColors.BRAND, spacing = 0.16f).apply {
            // 자간이 글자 뒤에만 붙어 왼쪽으로 쏠리므로 시안처럼 앞에도 같은 만큼 띄운다.
            setPadding(s.px(22 * 0.16f), 0, 0, 0)
        }
        val clock = TextClock(context).apply {
            format12Hour = "HH:mm"
            format24Hour = "HH:mm"
            setTextColor(HaloColors.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, s.f(96f))
            typeface = Typeface.create(Typeface.DEFAULT, 300, false)
            letterSpacing = -0.03f
            includeFontPadding = false
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        val content = kit.column(4f, title, clock, pills)
        homeContent = content
        // 쪽 표시 점(위 344)과 겹치지 않게 가운데보다 조금 위에 둔다.
        addView(content, LayoutParams(-1, -2, Gravity.CENTER).apply {
            leftMargin = s.px(24)
            rightMargin = s.px(24)
            bottomMargin = s.px(16)
        })
        addView(pairView, LayoutParams(-1, -1))
    }

    // 길게 누르기(설정 열기)를 끌기와 구분하려고 누른 자리를 기억한다.
    private var touchDownX = 0f
    private var touchDownY = 0f

    /**
     * 손가락이 slop 넘게 움직이면 길게 누르기를 취소한다. 쪽이 하나뿐이면(연동 화면 등) 쪽 넘기기가 터치를 가로채지 않아,
     * 천천히 옆으로 끄는 동작이 길게 누르기로 잡혀 설정이 열렸다(2026-11-19 실기기).
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = ev.x
                touchDownY = ev.y
            }
            MotionEvent.ACTION_MOVE -> {
                val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
                if (kotlin.math.abs(ev.x - touchDownX) > slop || kotlin.math.abs(ev.y - touchDownY) > slop) cancelLongPress()
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** 쪽 표시 점을 붙인다. 쪽이 하나면 아무것도 그리지 않는다. */
    fun setDots(count: Int, index: Int) {
        findViewWithTag<View>(DOTS_TAG)?.let { removeView(it) }
        addView(kit.pageDots(count, index).apply { tag = DOTS_TAG })
    }

    /** 알약 줄을 [state]에 맞춰 다시 그린다. */
    fun render(state: HomeState) {
        pills.removeAllViews()
        // 연동 전이면 홈 대신 워치 연동 화면(W00)만 보인다(쪽 표시 점도 가리지 않게 홈 내용만 숨김).
        pairView.visibility = if (state.needsStart) View.VISIBLE else View.GONE
        homeContent.visibility = if (state.needsStart) View.GONE else View.VISIBLE
        if (state.needsStart) return
        if (manager && state.pendingCount != null) {
            val label = if (state.pendingCount > 0) "확인 필요 ${state.pendingCount}명" else "모두 확인했어요"
            val (bg, fg, dot) = if (state.pendingCount > 0) Triple(HaloColors.WARN_PILL, HaloColors.WARN_TEXT, HaloColors.WARN)
            else Triple(HaloColors.OK_BG, HaloColors.OK_FG, HaloColors.OK_DOT)
            pills.addView(kit.pill(label, bg, fg, dot, size = 22f, padV = 9f, padH = 16f, dotSize = 12f), LinearLayout.LayoutParams(-2, -2))
            return
        }
        if (!manager && state.status != null) {
            pills.addView(kit.pill(state.status.label, state.status.bg, state.status.fg, state.status.dot), LinearLayout.LayoutParams(-2, -2))
        }
        // 배터리 칩: 워치 자기 배터리. 충전 중이면 앞에 표시를 붙인다.
        val chip = state.battery?.let {
            kit.text(if (state.charging) "⚡$it%" else "$it%", 19f, 700, HaloColors.CHIP_FG).apply {
                background = kit.round(HaloColors.CHIP_BG, 999f)
                setPadding(s.px(11), s.px(4), s.px(11), s.px(4))
            }
        }
        val phone = when (state.phoneConnected) {
            true -> kit.pill("폰 연결됨", HaloColors.OK_BG, HaloColors.OK_FG, HaloColors.OK_DOT, tail = chip)
            false -> kit.pill("폰 연결 끊김", HaloColors.WARN_PILL, HaloColors.WARN_TEXT, HaloColors.WARN, tail = chip)
            null -> kit.pill("연결 확인 중", HaloColors.CHIP_BG, HaloColors.CHIP_FG, HaloColors.DOT_OFF, tail = chip)
        }
        pills.addView(phone, LinearLayout.LayoutParams(-2, -2).apply { if (pills.childCount > 0) topMargin = s.px(8) })
    }

    private companion object {
        const val DOTS_TAG = "halo_dots"
    }
}

/** 내 몸의 신호 값(W04). 값이 없으면 '–'로 그린다. */
data class SignalValues(val hr: Int?, val ibi: Int?, val skinTemp: Double?, val spo2: Int?, val measuredAt: String?)

/** 시안 화면을 만드는 함수 모음. */
class HaloScreens(val kit: HaloKit) {
    private val s = kit.s

    /** W04 내 몸의 신호: 제목, 측정 시각, 2×2 값 칸. */
    fun signals(v: SignalValues): View {
        fun cell(iconRes: Int, label: String, value: String, unit: String): View = LinearLayout(kit.context).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.round(HaloColors.CARD, 20f)
            setPadding(s.px(12), s.px(9), s.px(10), s.px(9))
            addView(kit.row(4f, kit.icon(iconRes, 17f, HaloColors.CARD_LABEL), kit.text(label, 16f, 700, HaloColors.CARD_LABEL)).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL })
            addView(LinearLayout(kit.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(kit.text(value, 34f, 800, HaloColors.WHITE, lineHeight = 1.15f))
                addView(kit.text(unit, 15f, 600, HaloColors.UNIT), LinearLayout.LayoutParams(-2, -2).apply { marginStart = s.px(3); bottomMargin = s.px(4) })
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = s.px(2) })
        }
        fun grid(a: View, b: View) = LinearLayout(kit.context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(a, LinearLayout.LayoutParams(0, -2, 1f))
            addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = s.px(6) })
        }
        val dash = "–"
        val table = LinearLayout(kit.context).apply {
            orientation = LinearLayout.VERTICAL
            addView(grid(
                cell(R.drawable.halo_ic_heart, "심박", v.hr?.toString() ?: dash, "bpm"),
                cell(R.drawable.halo_ic_activity, "박동 간격", v.ibi?.toString() ?: dash, "ms"),
            ))
            addView(grid(
                cell(R.drawable.halo_ic_thermo, "피부 온도", v.skinTemp?.let { "%.1f".format(it) } ?: dash, "°C"),
                cell(R.drawable.halo_ic_droplet, "산소포화도", v.spo2?.toString() ?: dash, "%"),
            ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = s.px(6) })
            layoutParams = LinearLayout.LayoutParams(s.px(292), -2)
        }
        val content = kit.column(
            8f,
            kit.text("내 몸의 신호", 22f, 800, HaloColors.WHITE),
            kit.text(v.measuredAt?.let { "$it 측정" } ?: "아직 값이 없어요", 16f, 500, HaloColors.CHIP_FG).apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = -s.px(5) } },
            table.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = s.px(2) },
        )
        // 쪽 표시 점(위 344)과 겹치지 않게 조금 위로 올린다.
        return kit.screen(HaloColors.BLACK, content, top = 52f, padH = 30f)
    }

    /** W09 관리자에게 알렸어요: 느낌표 배지(시안 07), 문구, '확인' 버튼. */
    fun sentToManager(onConfirm: () -> Unit): View = with(kit) {
        val content = column(
            6f,
            badge(R.drawable.halo_ic_alert, 60f, 32f, HaloColors.WARN, HaloColors.WARN_INK),
            text("관리자에게 알렸어요", 28f, 800, HaloColors.WARN_TEXT).mt(6f),
            text("곧 관리자가 확인해요\n안전한 곳에서 잠시 쉬어 주세요", 19f, 500, HaloColors.WARN_SUB, lineHeight = 1.35f),
            button("확인", 156f, 58f, HaloColors.WARN_PILL, HaloColors.WARN_TEXT, 23f, onConfirm).mt(10f),
        )
        screen(HaloColors.WARN_BG, content, padH = 30f)
    }

    /**
     * 위에서 86 내려 놓는 안내 화면(W14 맥박 신호 약함, W16 배터리 부족, W17 폰 연결 끊김)과, 같은 모양의 짧은 결과 화면.
     * [badgeBg]·[badgeFg]로 배지 색을 바꾼다(기본 주황). [hint]는 노란 글자 한 줄이다.
     */
    fun notice(
        iconRes: Int,
        title: String,
        sub: String,
        hint: String?,
        bg: Int = HaloColors.BLACK,
        badgeBg: Int = HaloColors.WARN,
        badgeFg: Int = HaloColors.WARN_INK,
        subColor: Int = HaloColors.MUTED,
    ): View = with(kit) {
        val views = mutableListOf<View>(
            badge(iconRes, 56f, 30f, badgeBg, badgeFg),
            text(title, 30f, 800, HaloColors.WHITE).mt(10f),
            text(sub, 20f, 500, subColor, lineHeight = 1.35f).mt(8f),
        )
        if (hint != null) views += text(hint, 18f, 700, HaloColors.WARN_TEXT).mt(14f)
        screen(bg, column(0f, *views.toTypedArray()), top = 66f, padH = 30f)
    }

    /** [notice]와 같은 배치(배지·제목·설명)에 안내 줄 대신 버튼(148×44)을 둔 화면. */
    private fun prompt(
        iconRes: Int,
        title: String,
        titleSize: Float,
        sub: String,
        bg: Int,
        badgeBg: Int,
        subColor: Int,
        button: String,
        buttonBg: Int,
        buttonFg: Int,
        onClick: () -> Unit,
    ): View = with(kit) {
        screen(
            bg,
            column(
                0f,
                badge(iconRes, 56f, 30f, badgeBg, HaloColors.WHITE),
                text(title, titleSize, 800, HaloColors.WHITE).mt(10f),
                text(sub, 19f, 500, subColor, lineHeight = 1.35f).mt(8f),
                button(button, 184f, 58f, buttonBg, buttonFg, 23f, onClick).mt(14f),
            ),
            top = 62f,
            padH = 30f,
        )
    }

    /** W00 워치 연동(작업자·관리자 공통): 처음 켤 때와 연동이 풀렸을 때. '연동 시작'은 설정에서 권한을 받고 측정을 켠다. */
    fun pair(onStart: () -> Unit): View = prompt(
        R.drawable.halo_ic_link, "폰과 연동해 주세요", 30f, "HALO 폰 앱을 켜 두고\n아래 버튼을 눌러 주세요",
        HaloColors.BLACK, HaloColors.BLUE_BTN, HaloColors.CHIP_FG, "연동 시작", HaloColors.BLUE_BTN, HaloColors.WHITE, onStart,
    )

    /**
     * W12b SOS 전송 실패: SOS가 폰까지 가지 못했거나 폰이 열 수 없었을 때([WatchSos]). [sub]는 까닭 문구다
     * (기본은 시안의 "워치와 폰 연결이 끊겼어요").
     */
    fun sosFailed(sub: String = "워치와 폰 연결이 끊겼어요\n폰에서 SOS를 눌러 주세요", onRetry: () -> Unit): View = prompt(
        R.drawable.halo_ic_alert, "SOS를 보내지 못했어요", 28f, sub,
        HaloColors.SOS_BG, HaloColors.SOS_RED, HaloColors.SOS_SUB, "다시 보내기", HaloColors.WHITE, HaloColors.SOS_BTN_INK, onRetry,
    )

    /** SOS 진행 단계. 4단계 막대에서 켜지는 칸 수와 같다(순서 = 칸 번호). */
    enum class SosStep { SENDING, DELIVERED, ACKNOWLEDGED, RESOLVED }

    /**
     * SOS 진행 화면(HALO 워치 시안 10-A 보내는 중, 10 전달됨, 12 관리자 확인, 12-A 대응 완료). 배지, 제목, 4단계 막대
     * (보내는 중 · 전달됨 · 관리자 확인 · 대응 완료)와 단계별 문구를 놓는다. 막대는 시안대로 제목 바로 아래에 두고,
     * 대응 완료만 시안대로 설명 문구 아래에 둔다. 위치 표시는 전달됨에서만 보인다(시안 10 '위치 함께 보냄').
     */
    fun sosStatus(step: SosStep, withLocation: Boolean): View = with(kit) {
        val done = step == SosStep.ACKNOWLEDGED || step == SosStep.RESOLVED
        fun cell(label: String, on: Boolean): View = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(View(context).apply { background = round(if (on) HaloColors.SOS_RED else HaloColors.SOS_STEP_OFF, 4f) }, LinearLayout.LayoutParams(-1, s.px(7)))
            // 4칸이라 칸 폭이 약 72라 '관리자 확인'이 겨우 들어간다. 줄이 바뀌지 않게 한 줄로 묶는다.
            addView(text(label, 13f, 700, if (on) HaloColors.WHITE else HaloColors.STEP_OFF_TEXT, spacing = -0.04f).apply { maxLines = 1 },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = s.px(5) })
        }
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf("보내는 중", "전달됨", "관리자 확인", "대응 완료").forEachIndexed { i, label ->
                addView(cell(label, i <= step.ordinal), LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = s.px(4) })
            }
            layoutParams = LinearLayout.LayoutParams(s.px(300), -2)
        }
        val badgeView = if (done) badge(R.drawable.halo_ic_check, 52f, 28f, HaloColors.OK_DOT, HaloColors.OK_INK)
        else badge(R.drawable.halo_ic_alert, 52f, 28f, HaloColors.SOS_RED, HaloColors.WHITE)
        val title = when (step) {
            SosStep.SENDING -> "SOS 보내는 중"
            SosStep.DELIVERED -> "SOS 요청 중"
            SosStep.ACKNOWLEDGED -> "관리자가 확인했어요"
            SosStep.RESOLVED -> "대응이 완료됐어요"
        }
        val views = mutableListOf<View>(badgeView, text(title, 29f, if (done) 800 else 900, HaloColors.WHITE).mt(8f))
        fun sub(value: String) = text(value, 18f, 500, if (done) HaloColors.MUTED else HaloColors.SOS_SUB, lineHeight = 1.3f)
        when (step) {
            SosStep.SENDING -> {
                views += bar.mt(14f)
                views += text("전송 결과를 확인하고 있어요", 16f, 700, HaloColors.SOS_PIN).mt(12f)
            }
            SosStep.DELIVERED -> {
                views += bar.mt(14f)
                if (withLocation) {
                    views += row(5f, icon(R.drawable.halo_ic_pin, 17f, HaloColors.SOS_PIN), text("위치 함께 보냄", 16f, 700, HaloColors.SOS_PIN)).mt(12f)
                }
                views += text("관리자에게 전달됐어요", 20f, 800, HaloColors.WHITE).mt(if (withLocation) 6f else 12f)
                views += sub("안전한 곳에서 기다려 주세요").mt(4f)
            }
            SosStep.ACKNOWLEDGED -> {
                views += bar.mt(14f)
                views += sub("곧 도착하거나 연락할 거예요").mt(12f)
            }
            SosStep.RESOLVED -> {
                views += sub("관리자가 대응 완료를 기록했어요").mt(6f)
                views += bar.mt(14f)
            }
        }
        // 단계마다 줄 수가 달라 세로 가운데에 둔다(가장 긴 전달됨도 둥근 가장자리 안에 들어감).
        screen(HaloColors.SOS_BG, column(0f, *views.toTypedArray()), padH = 30f)
    }

    /** 관리자 알림 종류. 시안 M02 일반(진동), M03 SOS, M06 다시 알림. */
    enum class ManagerKind { NORMAL, SOS, RENOTIFY }

    /** 관리자 알림 화면의 '확인' 버튼을 바꿀 수 있게 돌려준다. */
    class ManagerAlertHolder(val root: View, val button: TextView)

    /**
     * M02·M03·M06 관리자 알림. [title]은 사유('워치 미착용'), [who]는 '이름 · 구역', [meta]는 아래 작은 글자,
     * [repeat]는 다시 알림 회차(M06 칩).
     */
    fun managerAlert(kind: ManagerKind, title: String, who: String, meta: String, repeat: Int, withPin: Boolean, onConfirm: () -> Unit): ManagerAlertHolder = with(kit) {
        val sos = kind == ManagerKind.SOS
        val button = if (sos) button("확인", 180f, 60f, HaloColors.WHITE, HaloColors.SOS_BTN_INK, 25f, onConfirm)
        else button("확인", 180f, 60f, HaloColors.BLUE_BTN, HaloColors.WHITE, 24f, onConfirm)
        val head: View = when (kind) {
            // 시안 19: 느낌표 배지.
            ManagerKind.NORMAL -> badge(R.drawable.halo_ic_alert, 50f, 27f, HaloColors.WARN, HaloColors.WARN_INK)
            ManagerKind.SOS -> chip("긴급", HaloColors.SOS_RED, HaloColors.WHITE)
            ManagerKind.RENOTIFY -> chip("다시 알림 · ${repeat}회", HaloColors.WARN, HaloColors.WARN_INK)
        }
        // 위치 핀은 위치가 실제로 붙은 SOS([withPin])에만 그린다.
        val metaView: View = if (sos && withPin) row(5f, icon(R.drawable.halo_ic_pin, 17f, HaloColors.SOS_PIN), text(meta, 17f, 600, HaloColors.SOS_PIN))
        else text(meta, 17f, if (sos) 600 else 500, if (sos) HaloColors.SOS_PIN else HaloColors.MUTED)
        val content = column(
            5f,
            head,
            text(title, if (sos) 34f else 29f, if (sos) 900 else 800, if (sos) HaloColors.WHITE else HaloColors.WARN_TEXT),
            text(who, 21f, 700, HaloColors.WHITE),
            metaView,
            button.mt(8f),
        )
        val ring = if (sos) RingView(context, 176f, 10f, HaloColors.SOS_RED, null) else RingView(context, 178f, 6f, HaloColors.WARN, null)
        ManagerAlertHolder(screen(if (sos) HaloColors.SOS_BG else HaloColors.BLACK, content, null, 34f, ring), button)
    }

    /** M04 확인했어요: 초록 배지, 문구, '대응 완료는 폰에서' 안내 카드. */
    fun managerAck(sub: String): View = with(kit) {
        val card = row(
            8f,
            icon(R.drawable.halo_ic_phone, 21f, HaloColors.BRAND),
            text("대응 완료는 메모와 함께\n폰에서 기록해요", 17f, 600, HaloColors.CARD_NOTE, lineHeight = 1.3f).apply { gravity = Gravity.START },
        ).apply {
            background = round(HaloColors.CHIP_BG, 18f)
            setPadding(s.px(16), s.px(10), s.px(16), s.px(10))
        }
        val content = column(
            6f,
            badge(R.drawable.halo_ic_check, 58f, 32f, HaloColors.OK_DOT, HaloColors.OK_INK),
            text("확인했어요", 30f, 800, HaloColors.WHITE),
            text(sub, 19f, 500, HaloColors.MUTED),
            card.mt(8f),
        )
        screen(HaloColors.BLACK, content, padH = 30f)
    }

    /** 관리자 알림 목록 한 줄. [tone]은 색 묶음(SOS 빨강, WARN 주황, INFO 파랑). */
    data class ListItem(val tone: Tone, val kind: String, val name: String, val sub: String, val state: String)
    enum class Tone { SOS, WARN, INFO }

    /** M05 알림 목록: 머리 문구와 줄 3개까지. */
    fun managerList(pending: Int, items: List<ListItem>): View = with(kit) {
        fun line(item: ListItem): View {
            // 색 묶음: 배경, 점, 종류 글자, 칩 배경, 칩 글자.
            val c = when (item.tone) {
                Tone.SOS -> intArrayOf(0xFF4A1C22.toInt(), 0xFFFF8A80.toInt(), 0xFFFFB4AB.toInt(), 0xFFFDA29B.toInt(), 0xFF3A0D0D.toInt())
                Tone.WARN -> intArrayOf(0xFF4A3412.toInt(), 0xFFFDB022.toInt(), 0xFFFEC84B.toInt(), 0xFFFEC84B.toInt(), 0xFF2A1600.toInt())
                Tone.INFO -> intArrayOf(0xFF263463.toInt(), 0xFFADBCFF.toInt(), 0xFFC4CFFF.toInt(), 0xFFADBCFF.toInt(), 0xFF122140.toInt())
            }
            val middle = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.BOTTOM
                    addView(text(item.kind, 17f, 700, c[2]))
                    addView(text(item.name, 20f, 800, HaloColors.WHITE), LinearLayout.LayoutParams(-2, -2).apply { marginStart = s.px(6) })
                })
                addView(text(item.sub, 15f, 500, HaloColors.LIST_SUB).apply { gravity = Gravity.START }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = s.px(1) })
            }
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = round(c[0], 20f)
                setPadding(s.px(14), s.px(7), s.px(12), s.px(7))
                addView(dot(c[1], 10f))
                addView(middle, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = s.px(9) })
                addView(chip(item.state, c[3], c[4], 14f, 4f, 8f), LinearLayout.LayoutParams(-2, -2).apply { marginStart = s.px(8) })
                layoutParams = LinearLayout.LayoutParams(s.px(300), -2)
            }
        }
        val views = mutableListOf<View>(text("알림 · 확인 필요 $pending", 19f, 800, HaloColors.WHITE))
        items.take(3).forEach { views += line(it) }
        // 세로 가운데에 둔다(줄 3개여도 쪽 표시 점 위 344보다 위에서 끝남).
        screen(HaloColors.BLACK, column(5f, *views.toTypedArray()), padH = 20f)
    }
}

/**
 * W08 나를 지키는 10초. 화면 가장자리 링이 남은 시간만큼 줄고, 가운데에 사유·'괜찮으세요?'·남은 초·'괜찮아요' 버튼이 있다.
 * '도움이 필요해요'는 [HaloFeatures.HELP_BUTTON]이 켜졌을 때만 보인다(2026-11-26 C-11로 켬, 누르면 바로 관리자에게).
 */
class Check10View(private val kit: HaloKit, showHelp: Boolean, onOk: () -> Unit, onHelp: () -> Unit) : FrameLayout(kit.context) {
    private val ring = RingView(context, 178f, 10f, HaloColors.WARN, HaloColors.WARN_TRACK)
    private val reason = kit.text("", 21f, 700, HaloColors.WARN_TEXT)
    private val seconds = kit.text("", 66f, 800, HaloColors.WHITE, spacing = -0.04f, lineHeight = 1f)

    /** '괜찮아요' 버튼. 누른 뒤 글자를 바꾸는 데 쓴다. */
    val okButton: TextView = kit.button("괜찮아요", 204f, 64f, HaloColors.WARN, HaloColors.WARN_INK, 26f, onOk)

    /** '도움이 필요해요' 글자 버튼. 꺼져 있으면 null이다. 누른 뒤 글자를 바꾸는 데 쓴다. */
    var helpButton: TextView? = null
        private set

    init {
        val views = mutableListOf<View>(
            reason,
            kit.text("괜찮으세요?", 27f, 800, HaloColors.WHITE),
            seconds.apply { layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = kit.s.px(2); bottomMargin = kit.s.px(2) } },
            okButton,
        )
        if (showHelp) {
            views += kit.text("도움이 필요해요", 18f, 600, HaloColors.WARN_TEXT).apply {
                paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
                minHeight = kit.s.px(44)
                setPadding(kit.s.px(12), kit.s.px(8), kit.s.px(12), kit.s.px(8))
                isClickable = true
                setOnClickListener { onHelp() }
            }.also { helpButton = it }
        }
        val content = kit.column(4f, *views.toTypedArray())
        replaceWithScreen(kit.screen(HaloColors.WARN_BG, content, null, 34f, ring))
    }

    private fun replaceWithScreen(v: View) = addView(v, LayoutParams(-1, -1))

    /** 사유 문구 [reasonText], 남은 초 [left](0이면 '0'), 링 비율 [fraction]을 그린다. */
    fun update(reasonText: String, left: Int, fraction: Float) {
        reason.text = reasonText
        seconds.text = left.coerceAtLeast(0).toString()
        ring.progress = fraction
    }
}

/**
 * W10 SOS(길게 누르기 전) → W11 누르는 중. 작업자 워치의 첫 쪽이다(2026-11-20 앱 파트 결정).
 *
 * 빨간 원으로 SOS를 보내는 방법은 두 가지이고, 어느 쪽이든 [onTriggered]를 한 번 부른다(2026-11-20, 3초 길게 누르기에서 바꿈).
 * - **길게 누르기:** [HOLD_MS](1.5초) 동안 누르고 있는다. [HOLD_SHOW_MS]가 지나야 W11(누르는 중) 화면으로 바뀌어,
 *   짧은 탭마다 화면이 빨갛게 깜빡이지 않는다. 다 차기 전에 손을 떼면 처음 화면으로 돌아간다.
 * - **연속 탭:** 짧게(누른 시간 < [HOLD_SHOW_MS]) [TAP_COUNT](3)번, 탭 사이 [TAP_GAP_MS] 안에 누른다.
 *   2번이 아니라 3번인 것은 버튼 두 번으로 앱을 연 직후 손끝이 닿는 것만으로 보내지지 않게 하려는 것이다.
 *
 * 쪽 넘기기: 누르는 중 화면이 뜨기 전까지는 부모([HaloPager])가 가로로 끄는 것을 가로챌 수 있다(원 위에서 밀어도 넘어감).
 * 누르는 중 화면이 뜬 뒤에는 가로채지 못하게 해, 누르다 손가락이 조금 밀려도 취소되지 않는다.
 * 보낸 뒤 [FIRE_COOLDOWN_MS] 동안은 다시 보내지 않는다(길게 누르기와 탭이 겹쳐 두 번 가는 것을 막음).
 */
@SuppressLint("ViewConstructor")
class SosHoldView(private val kit: HaloKit, private val onTriggered: () -> Unit) : FrameLayout(kit.context) {
    private val s = kit.s
    private val handler = Handler(Looper.getMainLooper())
    // 지금 누르고 있는 손가락이 닿은 시각(0이면 누르고 있지 않음).
    private var pressedAt = 0L
    // 누르는 중 화면(W11)을 띄웠는지. 띄운 뒤 손을 떼면 탭이 아니라 길게 누르기 취소다.
    private var holdShown = false
    // 이어서 센 짧은 탭 수와 마지막 탭에서 손을 뗀 시각.
    private var taps = 0
    private var lastTapUpAt = 0L
    // 마지막으로 보낸 시각(겹쳐 보내기 막기).
    private var firedAt = 0L
    // 이 시각 전에 닿은 손가락은 탭으로 세지 않는다([ignoreTapsFor]). 길게 누르기는 그대로 받는다.
    private var tapsAllowedAt = 0L
    // 지금 누르고 있는 손가락을 탭으로 셀 수 있는지(닿은 순간 [tapsAllowedAt]을 지났는지).
    private var downCountsAsTap = true
    // 빨간 원. 누르는 순간 조금 줄여 눌렸다는 것을 바로 보인다.
    private val circle: View
    private val ring = RingView(context, 174f, 16f, HaloColors.WHITE, HaloColors.SOS_TRACK)
    private val holdLeft = kit.text("", 24f, 800, HaloColors.WHITE)
    private val idle: View
    private val hold: View
    private val dots = FrameLayout(context)

    // 누르는 동안 50ms마다 링과 남은 시간을 고치고, 다 차면 보낸다. [HOLD_SHOW_MS] 뒤 첫 실행에서 W11을 띄운다.
    private val tick = object : Runnable {
        override fun run() {
            if (pressedAt == 0L) return
            val elapsed = SystemClock.elapsedRealtime() - pressedAt
            if (!holdShown) {
                holdShown = true
                taps = 0
                // 이제부터는 길게 누르기다. 손가락이 조금 밀려도 쪽 넘기기로 바뀌지 않게 한다.
                parent?.requestDisallowInterceptTouchEvent(true)
                idle.visibility = GONE
                dots.visibility = GONE
                hold.visibility = VISIBLE
            }
            ring.progress = elapsed.toFloat() / HOLD_MS
            holdLeft.text = leftText(HOLD_MS - elapsed)
            if (elapsed >= HOLD_MS) {
                pressedAt = 0L
                showIdle()
                fire()
            } else {
                handler.postDelayed(this, 50)
            }
        }
    }

    init {
        setBackgroundColor(HaloColors.BLACK)
        // 처음 화면: 지름 272 빨간 원과 그 둘레 8px 옅은 빛(시안 box-shadow).
        // 안내 문구는 HALO 워치 시안 08(HALO-watch-screens-merged.html)대로 SOS 아래 두 줄이다.
        circle = kit.column(
            4f,
            kit.text("SOS", 80f, 900, HaloColors.WHITE, spacing = 0.02f, lineHeight = 1f),
            with(kit) { text("1.5초 길게 누르기", 21f, 800, HaloColors.WHITE).mt(8f) },
            kit.text("또는 화면 3번 터치", 21f, 800, HaloColors.WHITE),
        ).apply {
            gravity = Gravity.CENTER
            background = kit.oval(HaloColors.SOS)
            setPadding(s.px(20), 0, s.px(20), 0)
        }
        idle = FrameLayout(context).apply {
            addView(View(context).apply { background = kit.oval(withAlpha(HaloColors.SOS, 0.22f)) }, LayoutParams(s.px(288), s.px(288), Gravity.CENTER))
            addView(circle, LayoutParams(s.px(272), s.px(272), Gravity.CENTER))
        }
        hold = kit.screen(
            HaloColors.SOS,
            kit.column(
                16f,
                kit.text("손을 떼면 취소돼요", 22f, 700, HaloColors.WHITE),
                kit.text("SOS", 84f, 900, HaloColors.WHITE, spacing = 0.02f, lineHeight = 1f),
                holdLeft,
            ),
            null, 54f, ring,
        )
        addView(idle, LayoutParams(-1, -1))
        addView(hold, LayoutParams(-1, -1))
        addView(dots, LayoutParams(-1, -1))
        showIdle()
    }

    /** 쪽 표시 점을 붙인다(처음 화면에서만 보인다). */
    fun setDots(count: Int, index: Int) {
        dots.removeAllViews()
        dots.addView(kit.pageDots(count, index))
    }

    private fun showIdle() {
        handler.removeCallbacks(tick)
        holdShown = false
        circle.scaleX = 1f
        circle.scaleY = 1f
        idle.visibility = VISIBLE
        dots.visibility = VISIBLE
        hold.visibility = GONE
    }

    /** 미리보기용: 누르는 중 화면을 [fraction]만큼 찬 모습으로 멈춰 보인다. */
    fun showHoldStill(fraction: Float) {
        idle.visibility = GONE
        dots.visibility = GONE
        hold.visibility = VISIBLE
        ring.progress = fraction
        holdLeft.text = leftText((HOLD_MS * (1 - fraction)).toLong())
    }

    // 남은 시간 문구. 1.5초라 0.1초 단위로 보인다(예: "0.8초 남았어요", 시안 09).
    private fun leftText(remainMs: Long): String =
        String.format(Locale.KOREA, "%.1f초 남았어요", remainMs.coerceAtLeast(100L) / 1000f)

    /**
     * 앞으로 [ms] 동안 닿은 손가락은 탭으로 세지 않는다. 앱 화면이 다시 보일 때 부른다.
     * 알림 화면의 버튼을 연달아 누르던 손가락이, 알림이 닫힌 뒤 SOS 원에 닿아 3번 탭으로 보내지는 것을 막는다(PR #127 리뷰 2번).
     * 길게 누르기(1.5초)는 실수로 되기 어려워 막지 않는다. 홈 버튼 두 번으로 열자마자 길게 눌러도 보내진다.
     */
    fun ignoreTapsFor(ms: Long) {
        tapsAllowedAt = SystemClock.elapsedRealtime() + ms
        taps = 0
        lastTapUpAt = 0L
    }

    // SOS를 보낸다. 방금 보냈으면 무시한다(PR #127 리뷰 1번).
    // 막혔을 때도 탭 수는 버리고, 쿨다운을 그 시각부터 다시 센다. 그래서 쉬지 않고 계속 두드리는 동안은
    // 처음 한 번만 보내지고, 3초 동안 손을 쉬어야 다시 보낼 수 있다(쿨다운이 끝날 때마다 새로 보내지지 않게).
    private fun fire() {
        val now = SystemClock.elapsedRealtime()
        taps = 0
        lastTapUpAt = 0L
        val blocked = firedAt != 0L && now - firedAt < FIRE_COOLDOWN_MS
        firedAt = now
        if (blocked) return
        onTriggered()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 빨간 원 안을 눌렀을 때만 시작한다.
                val dx = event.x - width / 2f
                val dy = event.y - height / 2f
                if (dx * dx + dy * dy > (s.f(136f)) * (s.f(136f))) return false
                val now = SystemClock.elapsedRealtime()
                // 앞 탭에서 너무 오래 지났으면 탭 수를 처음부터 센다.
                if (lastTapUpAt == 0L || now - lastTapUpAt > TAP_GAP_MS) taps = 0
                pressedAt = now
                downCountsAsTap = now >= tapsAllowedAt
                holdShown = false
                ring.progress = 0f
                // 누르는 순간 짧게 진동하고 원을 조금 줄인다. 누르는 중 화면은 0.25초 뒤에 떠서 그전에도 눌린 줄 알게 한다(리뷰 5번).
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                circle.scaleX = 0.94f
                circle.scaleY = 0.94f
                handler.removeCallbacks(tick)
                handler.postDelayed(tick, HOLD_SHOW_MS)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (pressedAt == 0L) return true
                val wasHold = holdShown
                pressedAt = 0L
                showIdle()
                if (!wasHold && !downCountsAsTap) {
                    // 화면이 막 다시 보였을 때 닿은 짧은 탭: 세지 않는다([ignoreTapsFor]).
                    taps = 0
                    lastTapUpAt = 0L
                } else if (!wasHold) {
                    // 짧은 탭: 횟수를 세고, 다 차면 보낸다.
                    taps++
                    lastTapUpAt = SystemClock.elapsedRealtime()
                    if (taps >= TAP_COUNT) fire()
                } else {
                    // 길게 누르다 다 차기 전에 뗌: 취소. 탭으로 세지 않는다.
                    taps = 0
                    lastTapUpAt = 0L
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                // 쪽 넘기기가 가로챘거나 화면이 사라짐: 아무것도 보내지 않고 탭 수도 버린다.
                if (pressedAt != 0L) {
                    pressedAt = 0L
                    showIdle()
                }
                taps = 0
                lastTapUpAt = 0L
                return true
            }
        }
        return pressedAt != 0L
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    companion object {
        // 길게 누르는 시간. 폰 SOS 버튼과 같은 1.5초다(2026-11-20, 3초에서 줄임).
        const val HOLD_MS = 1_500L

        // 이만큼 누르고 있어야 누르는 중 화면(W11)으로 바뀐다. 이보다 짧게 떼면 탭으로 센다.
        const val HOLD_SHOW_MS = 250L

        // 연속 탭으로 보내는 횟수와, 앞 탭에서 손을 뗀 뒤 다음 탭까지 허용하는 시간.
        const val TAP_COUNT = 3
        const val TAP_GAP_MS = 500L

        // 한 번 보낸 뒤 다시 보내지 않는 시간.
        const val FIRE_COOLDOWN_MS = 3_000L
    }
}
