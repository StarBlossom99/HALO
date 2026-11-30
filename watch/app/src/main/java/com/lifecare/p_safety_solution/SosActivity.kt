package com.lifecare.p_safety_solution

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * 작업자 워치 SOS 진행 화면(SOS 2차, 2026-11-23). [WatchSos]의 상태를 시안대로 그린다.
 *
 * - 보내는 중(시안 10-A)·전달됨(10)·관리자 확인(12)·대응 완료(12-A): 4단계 막대. 전달됨에는 위치 표시.
 * - 보내지 못했어요(11): '다시 보내기'를 누르면 요청을 다시 보낸다. 근무 밖 거절(11-B)은 버튼 없이 문구만 보인다.
 * - 대응 완료·취소: 결과를 [RESULT_SHOW_MS] 동안 보인 뒤 닫는다.
 *
 * SOS 취소는 폰에서만 한다(워치에 취소 경로를 두지 않음). 화면을 옆으로 밀어 닫아도 SOS는 그대로 진행되고, 진행 중이면
 * 상태가 바뀔 때 다시 열린다.
 */
class SosActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var screens: HaloScreens
    private lateinit var root: FrameLayout

    // 마지막으로 그린 상태. 같은 상태면 다시 그리지 않는다.
    private var shown: WatchSos.State? = null

    /** 화면을 켜고 잠금 위에 보이게 한 뒤 지금 상태를 그린다. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        screens = HaloScreens(HaloKit(this))
        root = FrameLayout(this)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        WatchSos.listener = { render() }
        render()
    }

    override fun onPause() {
        if (WatchSos.listener != null) WatchSos.listener = null
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        WatchSos.screenClosed()
        super.onDestroy()
    }

    /** [WatchSos.state]를 그린다. 상태가 없으면 닫는다. */
    private fun render() {
        val state = WatchSos.state
        if (state == null) {
            finish()
            return
        }
        if (state == shown) return
        shown = state
        handler.removeCallbacksAndMessages(null)
        // 보내는 동안·관리자 확인 전에는 화면을 켜 둔다(진행을 바로 보게).
        val keepOn = state.stage == WatchSos.Stage.SENDING || state.stage == WatchSos.Stage.DELIVERED
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = when (state.stage) {
            WatchSos.Stage.SENDING -> screens.sosStatus(HaloScreens.SosStep.SENDING, state.withLocation)
            WatchSos.Stage.DELIVERED -> screens.sosStatus(HaloScreens.SosStep.DELIVERED, state.withLocation)
            WatchSos.Stage.ACKNOWLEDGED -> screens.sosStatus(HaloScreens.SosStep.ACKNOWLEDGED, state.withLocation)
            // 근무 밖 거절은 다시 보내도 막히므로 '다시 보내기' 없이 문구만 보인다(추가 시안 11-B).
            WatchSos.Stage.FAILED -> if (state.retryable) screens.sosFailed(state.failText.orEmpty()) { WatchSos.request(this) }
            else screens.sosRefused(state.failText.orEmpty())
            // 시안 12-A: 4칸 막대가 모두 켜진 대응 완료 화면. 잠깐 보인 뒤 닫는다.
            WatchSos.Stage.RESOLVED -> screens.sosStatus(HaloScreens.SosStep.RESOLVED, state.withLocation)
                .also { handler.postDelayed({ finish() }, RESULT_SHOW_MS) }
            WatchSos.Stage.CANCELLED -> closingNotice("SOS를 취소했어요", "관리자에게\n취소를 알렸어요")
        }
        root.replaceWith(view)
    }

    /** 끝난 SOS 결과 화면. 잠깐 보인 뒤 닫는다. */
    private fun closingNotice(title: String, sub: String) = screens.notice(
        R.drawable.halo_ic_check, title, sub, null, badgeBg = HaloColors.OK_DOT, badgeFg = HaloColors.OK_INK,
    ).also { handler.postDelayed({ finish() }, RESULT_SHOW_MS) }

    private companion object {
        // 대응 완료·취소 결과를 보이는 시간.
        const val RESULT_SHOW_MS = 3_000L
    }
}
