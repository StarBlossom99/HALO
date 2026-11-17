package com.lifecare.p_safety_solution

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 워치 전체 화면 알림(10단계 10-1, 화면은 10-2·10-3에서 다듬는다).
 *
 * [AlertPresenter]가 전체 화면 알림으로 띄운다. 화면이 꺼져 있어도 켜고 잠금 화면 위에 보인다.
 * - 작업자 알림(마감 있음): 사유 문구, 남은 초, '오알림 취소' 버튼
 * - 관리자 알림(마감 없음): 사유 문구, '확인' 버튼
 * 버튼을 누르면 폰에 `/psafety/alert/cancel`을 보내고, 폰의 `/psafety/alert/dismiss`로 닫힌다.
 * 관리자 '확인'은 폰이 서버에 반영해야 닫기가 오므로, 오지 않으면 다시 보내고 끝내 안 되면 "폰에서 확인해 주세요"를 띄운다.
 * 폰이 닫지 않아도 마감 3초 뒤에는 스스로 닫는다(화면이 계속 켜져 있지 않게).
 */
class AlertActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var countdown: TextView
    private lateinit var textView: TextView
    private lateinit var button: Button
    private var alertId: String? = null
    private var deadline = 0L
    private var receiverRegistered = false

    // 폰이 닫으라고 하면 [AlertPresenter.close]가 보내는 방송을 받아 화면을 닫는다. 끝난 까닭이 있으면(11단계) 보여 준 뒤 닫는다.
    private val dismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val result = intent.getStringExtra(AlertPresenter.EXTRA_RESULT)
            if (result == null) finish() else showResult(result)
        }
    }

    /** 끝난 까닭 [result]를 [RESULT_SHOW_MS] 동안 보여 주고 닫는다. 남은 초·다시 보내기는 멈춘다. */
    private fun showResult(result: String) {
        handler.removeCallbacksAndMessages(null)
        countdown.visibility = TextView.GONE
        textView.text = when (result) {
            AlertPresenter.RESULT_CANCELLED -> "취소했습니다"
            AlertPresenter.RESULT_SENT -> if (cancelPressed) "이미 관리자에게 전송됨" else "관리자에게 전송됨"
            else -> "알림 끝"
        }
        button.isEnabled = false
        button.text = "닫는 중"
        handler.postDelayed({ finish() }, RESULT_SHOW_MS)
    }

    // 작업자가 '오알림 취소'를 눌렀는지. 마감 뒤 전송 결과 문구를 고르는 데 쓴다.
    private var cancelPressed = false

    // 작업자 취소를 보낸 횟수. 닫기가 오지 않으면(메시지 유실) [CANCEL_RETRY_MS]마다 다시 보낸다. 폰은 같은 취소를 한 번만 처리한다.
    private var cancelTries = 0

    private val cancelRetry = object : Runnable {
        override fun run() {
            val id = alertId ?: return
            if (cancelTries >= CANCEL_MAX_TRIES) return
            cancelTries++
            AlertPresenter.sendCancel(this@AlertActivity, id)
            handler.postDelayed(this, CANCEL_RETRY_MS)
        }
    }

    // 1초마다 남은 초를 고친다. 마감 3초 뒤에도 떠 있으면 닫는다.
    private val tick = object : Runnable {
        override fun run() {
            if (deadline <= 0L) return
            val leftMs = deadline - SystemClock.elapsedRealtime()
            if (leftMs < -AUTO_CLOSE_AFTER_DEADLINE_MS) {
                AlertPresenter.close(this@AlertActivity)
                return
            }
            countdown.text = if (leftMs > 0) "${(leftMs + 999) / 1000}초" else "전송됨"
            handler.postDelayed(this, 250)
        }
    }

    /** 화면을 켜고 잠금 위에 보이게 한 뒤 알림 내용을 그린다. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildLayout())
        ContextCompat.registerReceiver(this, dismissReceiver, IntentFilter(AlertPresenter.ACTION_DISMISS), ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        bind(intent)
    }

    /** 화면이 떠 있는 동안 새 알림이 오면 내용을 바꾼다. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bind(intent)
    }

    override fun onResume() {
        super.onResume()
        WatchLifecycleLog.log(applicationContext, "ALERT_ACTIVITY_SHOWN id=$alertId")
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (receiverRegistered) unregisterReceiver(dismissReceiver)
        super.onDestroy()
    }

    /** 알림 내용을 화면에 넣는다. 이미 닫힌 알림(폰이 먼저 닫음)이면 바로 끝낸다. */
    private fun bind(intent: Intent) {
        val id = intent.getStringExtra(AlertPresenter.EXTRA_ALERT_ID)
        if (id == null || id != AlertPresenter.currentAlertId) {
            finish()
            return
        }
        alertId = id
        deadline = intent.getLongExtra(AlertPresenter.EXTRA_DEADLINE_ELAPSED, 0L)
        textView.text = intent.getStringExtra(AlertPresenter.EXTRA_TEXT) ?: "알림"
        val worker = deadline > 0L
        button.text = if (worker) "오알림 취소" else "확인"
        button.isEnabled = true
        closeOnly = false
        cancelPressed = false
        // 앞 알림의 남은 초·다시 보내기·결과 닫기를 모두 멈추고 새 알림으로 시작한다.
        handler.removeCallbacksAndMessages(null)
        countdown.visibility = if (worker) TextView.VISIBLE else TextView.GONE
        if (worker) handler.post(tick)
    }

    /** 문구·남은 초·버튼을 세로로 놓는다. 둥근 화면 가장자리를 피하려고 안쪽 여백을 크게 둔다. */
    private fun buildLayout(): LinearLayout {
        val pad = dp(28)
        textView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
        }
        countdown = TextView(this).apply {
            setTextColor(ContextCompat.getColor(this@AlertActivity, R.color.brand_red))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            gravity = Gravity.CENTER
        }
        button = Button(this).apply {
            setBackgroundResource(R.drawable.btn_pill_stop)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setOnClickListener { onButton() }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(pad, pad, pad, pad)
            addView(textView)
            addView(countdown)
            addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(8) })
        }
    }

    // 관리자 '확인'을 보낸 횟수. 폰이 서버에 반영하고 닫기를 보내면 화면이 닫힌다.
    private var confirmTries = 0

    // 관리자 '확인'을 다시 보내거나, 끝내 닫기가 오지 않으면 폰에서 확인하라고 안내한다(10-3).
    private val confirmRetry = object : Runnable {
        override fun run() {
            val id = alertId ?: return
            if (confirmTries < CONFIRM_MAX_TRIES) {
                confirmTries++
                AlertPresenter.sendCancel(this@AlertActivity, id)
                handler.postDelayed(this, CONFIRM_RETRY_MS)
            } else {
                // 폰이 깨어나지 않았거나 서버 반영에 실패했다. 확인이 조용히 사라지지 않게 알린다.
                WatchLifecycleLog.log(applicationContext, "ALERT_CONFIRM_UNANSWERED id=$id")
                textView.text = "폰에서 확인해 주세요"
                button.text = "닫기"
                button.isEnabled = true
                closeOnly = true
            }
        }
    }

    // 관리자 확인이 실패해 버튼이 '닫기'가 됐는지.
    private var closeOnly = false

    /**
     * 버튼을 누르면 폰에 알린다. 작업자 취소는 폰의 닫기를 기다린다. 관리자 '확인'은 폰이 서버에 반영한 뒤
     * 보내는 닫기를 기다리며, 닫기가 오지 않으면 [CONFIRM_RETRY_MS]마다 다시 보낸다.
     */
    private fun onButton() {
        val id = alertId ?: return
        if (closeOnly) {
            AlertPresenter.close(this)
            return
        }
        button.isEnabled = false
        if (deadline <= 0L) {
            button.text = "보내는 중"
            confirmTries = 0
            handler.removeCallbacks(confirmRetry)
            handler.post(confirmRetry)
        } else {
            cancelPressed = true
            cancelTries = 0
            handler.removeCallbacks(cancelRetry)
            handler.post(cancelRetry)
            button.text = "취소 보냄"
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        // 폰이 닫지 않을 때 마감 뒤 스스로 닫기까지 기다리는 시간.
        private const val AUTO_CLOSE_AFTER_DEADLINE_MS = 3_000L

        // 관리자 '확인'을 보내는 최대 횟수와 간격. 3번(0·3·6초) 보내고 9초까지 닫기가 없으면 폰에서 확인하라고 한다.
        private const val CONFIRM_MAX_TRIES = 3
        private const val CONFIRM_RETRY_MS = 3_000L

        // 작업자 취소를 보내는 최대 횟수와 간격(11단계). 0·2·4·6초에 보내고, 그 뒤는 마감 처리(폰)에 맡긴다.
        private const val CANCEL_MAX_TRIES = 4
        private const val CANCEL_RETRY_MS = 2_000L

        // 끝난 까닭(취소함·전송됨)을 보여 주는 시간.
        private const val RESULT_SHOW_MS = 2_000L
    }
}
