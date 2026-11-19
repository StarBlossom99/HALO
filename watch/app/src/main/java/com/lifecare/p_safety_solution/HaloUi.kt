package com.lifecare.p_safety_solution

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * HALO 워치 시안(artifact "HALO 워치 앱 UI/UX")을 그리는 공통 부품.
 *
 * 시안은 지름 384px 원 하나가 워치 화면 전체다. [HaloScale]이 시안 px를 실제 화면 px로 바꿔(화면 지름 ÷ 384),
 * 크기·글자·여백을 시안 숫자 그대로 적어도 워치 크기(40mm·44mm 등)에 맞게 늘거나 준다.
 * 색은 시안에 쓰인 값을 [HaloColors]에 모아 둔다. 화면 조합은 [HaloScreens]가 한다.
 */
class HaloScale(context: Context) {
    // 화면의 짧은 변을 시안 원 지름 384로 나눈 배율.
    private val factor: Float = context.resources.displayMetrics.let { minOf(it.widthPixels, it.heightPixels) } / 384f

    /** 시안 px [design]을 실제 화면 px로 바꾼다. */
    fun px(design: Float): Int = (design * factor).toInt()

    /** 정수 시안 px용. */
    fun px(design: Int): Int = px(design.toFloat())

    /** 시안 px를 float 화면 px로(선 굵기·글자 크기). */
    fun f(design: Float): Float = design * factor
}

/** 시안에 쓰인 색. 이름은 쓰임새 기준이다. */
object HaloColors {
    const val BLACK = 0xFF000000.toInt()
    const val WHITE = 0xFFFFFFFF.toInt()
    const val BRAND = 0xFFADBCFF.toInt()          // HALO 글자, 정보 점
    const val OK_BG = 0xFF163A33.toInt()          // '정상'·'폰 연결됨' 알약 배경
    const val OK_FG = 0xFFB7F5E2.toInt()
    const val OK_DOT = 0xFF32D583.toInt()         // 초록 점, 확인 배지
    const val OK_INK = 0xFF06281A.toInt()         // 초록 배지 위 아이콘
    const val CHIP_BG = 0xFF1A1D24.toInt()        // 배터리 칩, 안내 카드
    const val CHIP_FG = 0xFFC4C9D2.toInt()
    const val WARN = 0xFFF79009.toInt()           // 주황(주의) 배지·버튼·링
    const val WARN_INK = 0xFF2A1600.toInt()       // 주황 위 글자·아이콘
    const val WARN_TEXT = 0xFFFEC84B.toInt()      // 주황 글자
    const val WARN_BG = 0xFF2A1A06.toInt()        // 10초·알렸어요 화면 배경
    const val WARN_TRACK = 0xFF4A3210.toInt()     // 10초 링 바탕
    const val WARN_PILL = 0xFF3D2A0E.toInt()      // 주황 알약·'확인' 버튼 배경
    const val WARN_SUB = 0xFFE4D3B8.toInt()       // 알렸어요 보조 글자
    const val SOS = 0xFFD92D20.toInt()            // SOS 버튼·누르는 중 배경
    const val SOS_TRACK = 0xFF9A1C13.toInt()
    const val SOS_BG = 0xFF3A0D0D.toInt()         // SOS 전달·관리자 SOS 배경
    const val SOS_RED = 0xFFF04438.toInt()        // SOS 배지·단계 막대·링
    const val SOS_STEP_OFF = 0xFF4A2424.toInt()
    const val SOS_SUB = 0xFFF3C9C5.toInt()
    const val SOS_PIN = 0xFFFDA29B.toInt()
    const val SOS_BTN_INK = 0xFFB42318.toInt()
    const val MUTED = 0xFFA7ADB8.toInt()          // 보조 글자
    const val OFF_BG = 0xFF2C313B.toInt()         // '근무 전' 알약 배경(추가 시안)
    const val OFF_FG = 0xFFD0D5DD.toInt()
    const val OFF_DOT = 0xFF98A2B3.toInt()
    const val STEP_OFF_TEXT = 0xFF8A92A1.toInt()
    const val DOT_OFF = 0xFF4A505C.toInt()        // 쪽 표시 점(꺼짐)
    const val BLUE_BTN = 0xFF3B5BFD.toInt()       // 관리자 '확인' 버튼
    const val CARD = 0xFF1F2A55.toInt()           // 내 몸의 신호 칸
    const val CARD_LABEL = 0xFFB4C3FF.toInt()
    const val UNIT = 0xFFD0D5DD.toInt()
    const val CARD_NOTE = 0xFFD0D9E5.toInt()
    const val LIST_SUB = 0xFFE4E7EC.toInt()
}

/**
 * 시안 부품을 만드는 함수 모음. 모두 [HaloScale] 기준 시안 px로 받는다.
 * 글자 크기는 시안보다 약 1.4~1.6배 키운 값을 쓴다. 시안 1px이 실제 워치(40mm 432px·44mm 480px, 밀도 약 340)에서 약 0.53dp라
 * 시안의 11~15px 글자는 6~8sp로 너무 작았다(2026-11-19 실기기, 사용자 요청: 40·44mm 모두 한눈에 보이게).
 */
class HaloKit(val context: Context) {
    val s = HaloScale(context)

    /** 글자. [size]는 시안 px, [weight]는 100~900, [spacing]은 em 단위 자간. */
    fun text(
        value: CharSequence,
        size: Float,
        weight: Int,
        color: Int,
        spacing: Float = -0.02f,
        lineHeight: Float = 1.3f,
    ): TextView = TextView(context).apply {
        text = value
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, s.f(size))
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
        letterSpacing = spacing
        gravity = Gravity.CENTER
        includeFontPadding = false
        setLineSpacing(0f, lineHeight)
    }

    /** 선 아이콘. [res]는 halo_ic_*, [size]는 시안 px. */
    fun icon(res: Int, size: Float, color: Int): ImageView = ImageView(context).apply {
        setImageDrawable(ContextCompat.getDrawable(context, res)?.mutate()?.apply { setTint(color) })
        layoutParams = LinearLayout.LayoutParams(s.px(size), s.px(size))
    }

    /** 둥근 배지: 지름 [size] 원 안에 아이콘. */
    fun badge(res: Int, size: Float, iconSize: Float, bg: Int, fg: Int): FrameLayout = FrameLayout(context).apply {
        background = oval(bg)
        addView(icon(res, iconSize, fg), FrameLayout.LayoutParams(s.px(iconSize), s.px(iconSize), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(s.px(size), s.px(size))
    }

    /** 원 모양 배경. */
    fun oval(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    /** 모서리 [radius](시안 px)인 둥근 사각 배경. 999면 알약 모양. */
    fun round(color: Int, radius: Float): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = s.f(radius)
    }

    /** 점 하나(지름 [size]). */
    fun dot(color: Int, size: Float): View = View(context).apply {
        background = oval(color)
        layoutParams = LinearLayout.LayoutParams(s.px(size), s.px(size))
    }

    /** 점 + 글자 알약('정상', '폰 연결됨', '확인 필요 2명'). [tail]이 있으면 뒤에 붙인다(배터리 칩). */
    fun pill(
        label: String,
        bg: Int,
        fg: Int,
        dotColor: Int?,
        size: Float = 21f,
        padV: Float = 8f,
        padH: Float = 15f,
        dotSize: Float = 11f,
        tail: View? = null,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = round(bg, 999f)
        // 뒤에 칩이 붙으면 위아래·오른쪽 여백을 5로 줄인다(시안 padding 4px 4px 4px 12px를 키운 값).
        setPadding(s.px(padH), s.px(if (tail != null) 5f else padV), s.px(if (tail != null) 5f else padH), s.px(if (tail != null) 5f else padV))
        if (dotColor != null) addView(dot(dotColor, dotSize))
        addView(text(label, size, 700, fg), LinearLayout.LayoutParams(-2, -2).apply { marginStart = if (dotColor != null) s.px(8) else 0 })
        if (tail != null) addView(tail, LinearLayout.LayoutParams(-2, -2).apply { marginStart = s.px(8) })
    }

    /** 글자만 있는 작은 칩('긴급', '다시 알림 · 1회', '확인 필요'). */
    fun chip(label: String, bg: Int, fg: Int, size: Float = 17f, padV: Float = 6f, padH: Float = 14f): TextView =
        text(label, size, 700, fg).apply {
            background = round(bg, 999f)
            setPadding(s.px(padH), s.px(padV), s.px(padH), s.px(padV))
        }

    /** 알약 모양 버튼. 누르면 물결 효과가 난다. */
    fun button(label: String, width: Float, height: Float, bg: Int, fg: Int, size: Float, onClick: () -> Unit): TextView =
        text(label, size, 800, fg).apply {
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), round(bg, 999f), null)
            layoutParams = LinearLayout.LayoutParams(s.px(width), s.px(height))
            isClickable = true
            setOnClickListener { onClick() }
        }

    /** 세로로 쌓는 가운데 정렬 묶음. 자식 사이 간격은 [gap](시안 px)이다. */
    fun column(gap: Float, vararg children: View): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        children.forEachIndexed { i, child ->
            val lp = (child.layoutParams as? LinearLayout.LayoutParams) ?: LinearLayout.LayoutParams(-2, -2)
            if (i > 0) lp.topMargin += s.px(gap)
            lp.gravity = Gravity.CENTER_HORIZONTAL
            addView(child, lp)
        }
    }

    /** 가로 묶음. */
    fun row(gap: Float, vararg children: View): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        children.forEachIndexed { i, child ->
            val lp = (child.layoutParams as? LinearLayout.LayoutParams) ?: LinearLayout.LayoutParams(-2, -2)
            if (i > 0) lp.marginStart += s.px(gap)
            lp.gravity = Gravity.CENTER_VERTICAL
            addView(child, lp)
        }
    }

    /** 위쪽 여백 [top]을 준다(시안 margin-top). 같은 뷰를 돌려준다. */
    fun <T : View> T.mt(top: Float): T = apply {
        val lp = (layoutParams as? LinearLayout.LayoutParams) ?: LinearLayout.LayoutParams(-2, -2)
        lp.topMargin = s.px(top)
        layoutParams = lp
    }

    /**
     * 화면 바탕: 배경색 [bg] 위에 [content]를 놓는다. [top]이 null이면 세로 가운데, 있으면 위에서 그만큼 내려 놓는다
     * (시안의 안내 화면은 padding-top 86). [padH]는 둥근 가장자리를 피하는 좌우 여백이다.
     */
    fun screen(bg: Int, content: View, top: Float? = null, padH: Float = 54f, vararg overlays: View): FrameLayout =
        FrameLayout(context).apply {
            setBackgroundColor(bg)
            overlays.forEach { addView(it, FrameLayout.LayoutParams(-1, -1)) }
            val lp = FrameLayout.LayoutParams(-1, -2, if (top == null) Gravity.CENTER else Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            if (top != null) lp.topMargin = s.px(top)
            lp.leftMargin = s.px(padH)
            lp.rightMargin = s.px(padH)
            addView(content, lp)
        }

    /** 화면 아래쪽(시안 top 344) 쪽 표시 점. [count]개 중 [index]번째를 길게 그린다. 한 쪽뿐이면 그리지 않는다. */
    fun pageDots(count: Int, index: Int): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_HORIZONTAL
        if (count > 1) {
            repeat(count) { i ->
                val on = i == index
                addView(View(context).apply { background = round(if (on) HaloColors.WHITE else HaloColors.DOT_OFF, 3f) },
                    LinearLayout.LayoutParams(s.px(if (on) 14 else 6), s.px(6)).apply { if (i > 0) marginStart = s.px(5) })
            }
        }
        layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = s.px(344) }
    }
}

/**
 * 화면 가장자리를 도는 원형 링. 바탕 원([trackColor])과, 12시부터 시계 방향으로 [progress](0~1)만큼 칠한 호([color])를 그린다.
 * 시안의 10초 남은 시간(r178·굵기 10), SOS 누르는 중(r174·16), 관리자 알림 테두리(r178·6, 꽉 찬 링)에 쓴다.
 * [radius]·[stroke]는 시안 px(384 원 기준)다.
 */
class RingView(context: Context, private val radius: Float, private val stroke: Float, private val color: Int, private val trackColor: Int?) : View(context) {
    private val scale = HaloScale(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = scale.f(stroke)
    }
    private val oval = RectF()

    /** 칠할 비율(0~1). 바꾸면 다시 그린다. */
    var progress: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = scale.f(radius)
        oval.set(cx - r, cy - r, cx + r, cy + r)
        if (trackColor != null) {
            paint.color = trackColor
            canvas.drawOval(oval, paint)
        }
        paint.color = color
        if (progress >= 1f) canvas.drawOval(oval, paint) else if (progress > 0f) canvas.drawArc(oval, -90f, 360f * progress, false, paint)
    }
}

/** 뷰 그룹의 자식을 모두 지우고 [view] 하나만 꽉 차게 넣는다. */
fun ViewGroup.replaceWith(view: View) {
    removeAllViews()
    addView(view, ViewGroup.LayoutParams(-1, -1))
}

/** 알파를 섞은 색(시안 rgba). */
fun withAlpha(color: Int, alpha: Float): Int = Color.argb((alpha * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))
