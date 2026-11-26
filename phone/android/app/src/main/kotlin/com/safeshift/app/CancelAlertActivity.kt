package com.safeshift.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * 작업자 폰의 전체 화면 취소 화면(11단계). 워치가 알림을 띄우지 못했을 때 [CancelNotice]가 띄운다.
 *
 * 문구, 남은 초, 큰 '오알림 취소' 버튼과 '도움이 필요해요' 버튼(C-11, 2026-11-26 팀 결정)을 보여 준다. '오알림 취소'는
 * [StatusEngine.cancelAnomalyAlert]를, '도움이 필요해요'는 10초를 기다리지 않고 바로 보내는 [StatusEngine.helpAnomalyAlert]를
 * 부르고, 결과에 따라 "취소했습니다" 또는 "관리자에게 전송됨"을 2초 보여 준 뒤 닫는다. 남은 시간은 폰 시각 마감으로 센다(타이머는 폰에만 있음).
 * Flutter 엔진과 상관없이 뜨도록 네이티브 화면으로 만든다.
 */
class CancelAlertActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var title: TextView
    private lateinit var countdown: TextView
    private lateinit var button: Button

    // '도움이 필요해요'(C-11). 누르면 마감을 기다리지 않고 바로 관리자에게 보낸다.
    private lateinit var helpButton: Button
    private var key: String? = null
    private var deadlineAt = 0L
    private var finishing = false

    // 작업자가 이 화면에서 '오알림 취소'를 눌렀는지. 전송 결과 문구를 고르는 데 쓴다.
    private var cancelPressed = false

    // 작업자가 '도움이 필요해요'를 눌렀는지. 전송 결과 문구를 고르는 데 쓴다.
    private var helpPressed = false

    // 취소·마감으로 끝났다는 방송. 같은 알림이면 결과를 보여 주고 닫는다.
    private val closeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getStringExtra(CancelNotice.EXTRA_KEY) != key) return
            showResult(intent.getStringExtra(CancelNotice.EXTRA_RESULT))
        }
    }

    // 250ms마다 남은 초를 고친다. 마감이 지나면 '전송됨'을 보여 주고, 닫기 방송이 오지 않아도 3초 뒤 닫는다.
    private val tick = object : Runnable {
        override fun run() {
            if (finishing) return
            val leftMs = deadlineAt - System.currentTimeMillis()
            if (leftMs <= 0) {
                countdown.text = "전송됨"
                button.isEnabled = false
                helpButton.isEnabled = false
                handler.postDelayed({ finish() }, AUTO_CLOSE_MS)
                return
            }
            countdown.text = "${(leftMs + 999) / 1000}초"
            handler.postDelayed(this, 250)
        }
    }

    /** 잠금 화면 위에 띄우고 화면을 켠 뒤 내용을 그린다. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(buildLayout())
        ContextCompat.registerReceiver(this, closeReceiver, IntentFilter(CancelNotice.ACTION_CLOSE), ContextCompat.RECEIVER_NOT_EXPORTED)
        bind(intent)
    }

    /** 화면이 떠 있는 동안 새 알림이 오면 내용을 바꾼다. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bind(intent)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        unregisterReceiver(closeReceiver)
        super.onDestroy()
    }

    /** 알림 번호와 마감을 읽어 화면을 맞춘다. 값이 없으면 닫는다. */
    private fun bind(intent: Intent) {
        val id = intent.getStringExtra(CancelNotice.EXTRA_KEY)
        val deadline = intent.getLongExtra(CancelNotice.EXTRA_DEADLINE, 0L)
        if (id == null || deadline <= 0L) {
            finish()
            return
        }
        key = id
        deadlineAt = deadline
        finishing = false
        cancelPressed = false
        helpPressed = false
        title.text = CancelNotice.TEXT
        button.text = "오알림 취소"
        button.isEnabled = true
        helpButton.text = "도움이 필요해요"
        helpButton.isEnabled = true
        // 앞 알림의 결과 화면에서 숨겼을 수 있으므로 다시 보인다.
        helpButton.visibility = View.VISIBLE
        handler.removeCallbacksAndMessages(null)
        handler.post(tick)
    }

    /** 버튼: 상태 엔진에 취소를 보내고 결과를 보여 준다. */
    private fun onCancelPressed() {
        val id = key ?: return
        cancelPressed = true
        button.isEnabled = false
        helpButton.isEnabled = false
        button.text = "취소 보내는 중"
        StatusEngine.cancelAnomalyAlert(this, id, StatusEngine.CANCEL_FROM_PHONE) { result ->
            runOnUiThread { showResult(result) }
        }
    }

    /** '도움이 필요해요': 10초를 기다리지 않고 바로 관리자에게 보내고 결과를 보여 준다(C-11). */
    private fun onHelpPressed() {
        val id = key ?: return
        helpPressed = true
        button.isEnabled = false
        helpButton.isEnabled = false
        helpButton.text = "관리자에게 보내는 중"
        StatusEngine.helpAnomalyAlert(this, id, StatusEngine.HELP_FROM_PHONE) { result ->
            runOnUiThread { showResult(result) }
        }
    }

    /** 결과 [result](CANCELLED·SENT·그 밖)를 보여 주고 잠시 뒤 닫는다. 여러 번 와도 한 번만 닫는다. */
    private fun showResult(result: String?) {
        if (finishing) return
        finishing = true
        handler.removeCallbacks(tick)
        button.isEnabled = false
        helpButton.isEnabled = false
        countdown.text = ""
        // 취소를 누른 뒤 전송됐으면 "이미 …", 누르지 않고 마감이 왔으면 "관리자에게 전송됨"(워치 AlertActivity와 같음, PR #83 리뷰).
        title.text = when (result) {
            CancelRules.DismissResult.CANCELLED -> "취소했습니다"
            CancelRules.DismissResult.SENT -> when {
                // '도움이 필요해요'로 보냈으면 관리자가 곧 온다는 뜻으로 알린다.
                helpPressed -> "관리자에게 알렸습니다"
                cancelPressed -> "이미 관리자에게 전송됨"
                else -> "관리자에게 전송됨"
            }
            // 도움을 청했는데 알림이 이미 만료됐으면(로그아웃 등) 관리자에게 가지 않은 것을 알리고 SOS를 안내한다(PR #191 리뷰).
            CancelRules.State.EXPIRED.name -> if (helpPressed) "알림이 끝나 보내지 못했습니다. 급하면 SOS를 누르세요" else "알림이 끝났습니다"
            else -> "알림을 찾지 못했습니다"
        }
        button.text = "닫는 중"
        // 결과 문구를 보여 주는 동안 글자 없는 빈 버튼이 남지 않게 숨긴다(PR #191 리뷰). 다음 알림이 오면 다시 보인다.
        helpButton.visibility = View.GONE
        handler.postDelayed({ finish() }, RESULT_SHOW_MS)
    }

    /** 문구·남은 초·버튼을 세로로 놓는다. 장갑 낀 손으로 누를 수 있게 버튼을 크게 둔다. */
    private fun buildLayout(): LinearLayout {
        val pad = dp(24)
        title = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
        }
        countdown = TextView(this).apply {
            setTextColor(Color.rgb(0xFF, 0x6B, 0x6B))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 64f)
            gravity = Gravity.CENTER
        }
        button = Button(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setOnClickListener { onCancelPressed() }
        }
        helpButton = Button(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setOnClickListener { onHelpPressed() }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(0x1A, 0x1A, 0x1A))
            setPadding(pad, pad, pad, pad)
            addView(title)
            addView(countdown, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
                bottomMargin = dp(16)
            })
            addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(96)))
            // '도움이 필요해요'는 취소 버튼과 잘못 누르지 않게 간격을 두고 아래에 놓는다.
            addView(helpButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(80)).apply {
                topMargin = dp(24)
            })
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        // 결과 문구를 보여 주는 시간.
        private const val RESULT_SHOW_MS = 2_000L

        // 마감 뒤 닫기 방송이 오지 않을 때 스스로 닫기까지 기다리는 시간.
        private const val AUTO_CLOSE_MS = 3_000L
    }
}
