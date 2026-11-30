package com.lifecare.p_safety_solution

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 좌우로 넘기는 쪽 묶음(작업자 SOS · 홈, 디버그 빌드는 화면 미리보기 목록까지).
 *
 * ViewPager 라이브러리를 더하지 않으려고 직접 만든 단순한 것이다. 쪽을 나란히 두고(translationX), 가로로 끌면 따라오고,
 * 손을 떼면 폭의 1/4 넘게 끌었거나 빠르게 밀었을 때 다음 쪽으로 넘어간다. 세로 움직임이나 짧은 터치는 쪽 안의 버튼이 받는다.
 * 쪽이 하나면 넘기지 않는다. Wear OS의 '밀어서 닫기'와 겹치지 않게 테마에서 windowSwipeToDismiss를 끈다.
 */
@SuppressLint("ViewConstructor")
class HaloPager(context: Context, private val onPageChanged: (Int) -> Unit) : FrameLayout(context) {
    private val pages = mutableListOf<View>()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var dragging = false

    /** 지금 보이는 쪽 번호. */
    var current = 0
        private set

    /** 쪽들을 [views]로 바꾼다. 지금 쪽 번호는 범위 안으로 맞춘다. */
    fun setPages(views: List<View>) {
        removeAllViews()
        pages.clear()
        pages += views
        views.forEach { addView(it, LayoutParams(-1, -1)) }
        current = current.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        layoutPages(0f)
    }

    /** [index] 쪽으로 넘긴다. */
    fun goTo(index: Int, animate: Boolean = true) {
        val target = index.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        val changed = target != current
        current = target
        pages.forEachIndexed { i, v ->
            val x = (i - current) * width.toFloat()
            if (animate) v.animate().translationX(x).setDuration(180).start() else v.translationX = x
        }
        if (changed) onPageChanged(current)
    }

    // 쪽을 지금 쪽 기준으로 나란히 놓는다. [drag]만큼 함께 민다.
    private fun layoutPages(drag: Float) {
        pages.forEachIndexed { i, v -> v.translationX = (i - current) * width.toFloat() + drag }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutPages(0f)
    }

    /** 가로로 slop 넘게 움직이면 쪽 넘기기로 가로챈다. 그 전까지는 쪽 안의 뷰가 터치를 받는다. */
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (pages.size < 2) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                downTime = ev.eventTime
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (abs(dx) > slop && abs(dx) > abs(dy)) {
                    dragging = true
                    return true
                }
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (pages.size < 2) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downTime = ev.eventTime
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                var dx = ev.x - downX
                // 처음·마지막 쪽 바깥으로는 조금만 끌리게 한다.
                if ((current == 0 && dx > 0) || (current == pages.size - 1 && dx < 0)) dx /= 3f
                layoutPages(dx)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dx = ev.x - downX
                val fast = abs(dx) > slop * 2 && (ev.eventTime - downTime) < 250
                val next = when {
                    (dx < -width / 4f || (fast && dx < 0)) -> current + 1
                    (dx > width / 4f || (fast && dx > 0)) -> current - 1
                    else -> current
                }
                dragging = false
                goTo(next)
                return true
            }
        }
        return false
    }
}
