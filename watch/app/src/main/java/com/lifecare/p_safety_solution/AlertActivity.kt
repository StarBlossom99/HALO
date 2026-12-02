package com.lifecare.p_safety_solution

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.content.ContextCompat

/**
 * 워치 전체 화면 알림(10단계 10-1, 2026-11-19 HALO 시안으로 다시 그림).
 *
 * [AlertPresenter]가 띄운다. 화면이 꺼져 있어도 켜고 잠금 화면 위에 보인다.
 * - 작업자 알림(마감 있음): 시안 W08 '나를 지키는 10초'. 링이 남은 시간만큼 줄고 '괜찮아요'(= 예전 '오알림 취소')를 누를 수 있다.
 *   마감이 지나거나 폰이 '전송됨'(SENT)으로 닫으면 W09 '관리자에게 알렸어요'를 '확인'을 누를 때까지 보인다.
 *   폰이 '취소됨'(CANCELLED)으로 닫으면 '취소했어요'를 잠깐 보인다. '도움이 필요해요'(C-11, 2026-11-26)를 누르면 폰에
 *   `/psafety/alert/help`를 보내고, 폰이 바로 관리자에게 보낸 뒤 '전송됨'으로 닫으면 W09를 보인다.
 * - 관리자 알림(마감 없음): 시안 M02 일반, M03 SOS, M06 다시 알림. '확인'을 누르면 폰이 서버에 반영한 뒤 닫기를 보내고,
 *   그때 M04 '확인했어요'를 잠깐 보인다. 닫기가 오지 않으면 다시 보내고 끝내 안 되면 "폰에서 확인해 주세요"를 띄운다.
 * 버튼은 폰에 `/psafety/alert/cancel`을 보내고(작업자 '괜찮아요', 관리자 '확인'), 폰의 `/psafety/alert/dismiss`로 닫힌다.
 * 관리자 알림이 떠 있는 동안 온 다른 알림은 [AlertPresenter]가 대기열에 두고, 이 화면은 '다음 알림 N건'만 보인다(2026-12-02).
 * 메시지 형식과 다시 보내기 규칙은 바꾸지 않았다.
 */
class AlertActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var kit: HaloKit
    private lateinit var screens: HaloScreens
    private lateinit var root: FrameLayout
    private var check10: Check10View? = null
    private var managerHolder: HaloScreens.ManagerAlertHolder? = null
    private var alertId: String? = null
    private var reasonText = ""
    private var reasonCode = ""
    private var deadline = 0L
    private var totalMs = 1L
    private var receiverRegistered = false

    // 폰이 닫으라고 하면 [AlertPresenter.close]가 보내는 방송을 받아 화면을 닫는다. 끝난 까닭이 있으면(11단계) 보여 준 뒤 닫는다.
    private val dismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val result = intent.getStringExtra(AlertPresenter.EXTRA_RESULT)
            when {
                result != null -> showResult(result)
                // '도움이 필요해요'를 눌렀는데 결과 없이 닫기가 오면, 폰에서 알림이 이미 만료된 것이다(로그아웃 등, 폰
                // StatusEngine.helpNow). 말없이 닫으면 도움이 간 줄 알 수 있으므로 보내지 못했다고 알리고 SOS를 안내한다(PR #191 리뷰).
                helpPressed -> showHelpNotSent()
                // 관리자가 '확인'을 눌러 폰이 서버에 반영하고 닫았다 → '확인했어요'.
                deadline <= 0L && confirmTries > 0 -> showManagerAck()
                // 관리자 알림이 폰에서 닫혔다(관리자 폰에서 확인 등). 기다리는 알림이 있으면 이 화면에서 바로 이어 띄운다(2026-12-02).
                deadline <= 0L && AlertPresenter.showNextNow(this@AlertActivity) -> Unit
                else -> finish()
            }
        }
    }

    // 관리자 알림 대기 건수가 바뀌면([AlertPresenter.ACTION_QUEUE]) 화면의 '다음 알림 N건'을 고친다(2026-12-02).
    private val queueReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            managerHolder?.setWaiting(intent.getIntExtra(AlertPresenter.EXTRA_WAITING, 0))
        }
    }

    // 작업자가 '괜찮아요'를 눌렀는지. 마감 뒤 화면을 고르는 데 쓴다.
    private var cancelPressed = false

    // 작업자 취소를 보낸 횟수. 닫기가 오지 않으면(메시지 유실) [CANCEL_RETRY_MS]마다 다시 보낸다. 폰은 같은 취소를 한 번만 처리한다.
    private var cancelTries = 0

    // 작업자가 '도움이 필요해요'를 눌렀는지(C-11)와 보낸 횟수. 취소처럼 닫기가 오지 않으면 다시 보낸다(폰은 한 번만 보냄).
    private var helpPressed = false
    private var helpTries = 0

    private val helpRetry = object : Runnable {
        override fun run() {
            val id = alertId ?: return
            if (helpTries >= CANCEL_MAX_TRIES) return
            helpTries++
            AlertPresenter.sendHelp(this@AlertActivity, id)
            handler.postDelayed(this, CANCEL_RETRY_MS)
        }
    }

    private val cancelRetry = object : Runnable {
        override fun run() {
            val id = alertId ?: return
            if (cancelTries >= CANCEL_MAX_TRIES) return
            cancelTries++
            AlertPresenter.sendCancel(this@AlertActivity, id)
            handler.postDelayed(this, CANCEL_RETRY_MS)
        }
    }

    // 250ms마다 남은 초와 링을 고친다. 마감이 지나면 '관리자에게 알렸어요'로 바꾸고(취소를 누르지 않았을 때),
    // 취소를 눌렀는데 폰 답이 없으면 마감 3초 뒤 닫는다.
    private val tick = object : Runnable {
        override fun run() {
            if (deadline <= 0L) return
            val leftMs = deadline - SystemClock.elapsedRealtime()
            if (leftMs <= 0 && !cancelPressed) {
                showSent()
                return
            }
            if (leftMs < -AUTO_CLOSE_AFTER_DEADLINE_MS) {
                AlertPresenter.close(this@AlertActivity)
                return
            }
            check10?.update(reasonText, ((leftMs + 999) / 1000).toInt(), leftMs.toFloat() / totalMs)
            handler.postDelayed(this, 250)
        }
    }

    /** 화면을 켜고 잠금 위에 보이게 한 뒤 알림 내용을 그린다. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        kit = HaloKit(this)
        screens = HaloScreens(kit)
        root = FrameLayout(this)
        setContentView(root)
        ContextCompat.registerReceiver(this, dismissReceiver, IntentFilter(AlertPresenter.ACTION_DISMISS), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(this, queueReceiver, IntentFilter(AlertPresenter.ACTION_QUEUE), ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        bind(intent)
    }

    /** 화면이 떠 있는 동안 새 알림이 오면 내용을 바꾼다. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 대기열에 알림이 들어와 앞으로 다시 불렀고(PR #248 리뷰 1번) 이미 같은 알림을 보이고 있으면, 다시 그리지 않고 대기 건수만 고친다.
        // 다시 그리면 '확인'을 보내고 폰의 닫기를 기다리던 재전송 예약과 '보내는 중' 버튼이 지워진다.
        val id = intent.getStringExtra(AlertPresenter.EXTRA_ALERT_ID)
        if (intent.getBooleanExtra(AlertPresenter.EXTRA_BRING_TO_FRONT, false) && id != null && id == alertId) {
            WatchLifecycleLog.log(applicationContext, "ALERT_FRONT id=$id waiting=${AlertPresenter.waitingCount()}")
            managerHolder?.setWaiting(AlertPresenter.waitingCount())
            return
        }
        setIntent(intent)
        bind(intent)
    }

    // 이 화면이 지금 앞에 보이는지(onResume ~ onPause). 07을 닫을 때 SOS 쪽으로 돌아갈지 정하는 데 쓴다.
    private var shownNow = false

    override fun onResume() {
        super.onResume()
        shownNow = true
        WatchLifecycleLog.log(applicationContext, "ALERT_ACTIVITY_SHOWN id=$alertId")
    }

    override fun onPause() {
        shownNow = false
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (receiverRegistered) {
            unregisterReceiver(dismissReceiver)
            unregisterReceiver(queueReceiver)
        }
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
        reasonText = intent.getStringExtra(AlertPresenter.EXTRA_TEXT) ?: "알림"
        reasonCode = intent.getStringExtra(AlertPresenter.EXTRA_REASON) ?: ""
        closeOnly = false
        cancelPressed = false
        helpPressed = false
        helpTries = 0
        confirmTries = 0
        // 앞 알림의 남은 초·다시 보내기·결과 닫기를 모두 멈추고 새 알림으로 시작한다.
        handler.removeCallbacksAndMessages(null)
        if (deadline > 0L) bindWorker() else bindManager(intent)
    }

    /** 작업자 10초 화면(W08). 링 전체 길이는 받은 순간의 남은 시간이다. */
    private fun bindWorker() {
        managerHolder = null
        totalMs = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        val view = Check10View(kit, HaloFeatures.HELP_BUTTON, onOk = { onWorkerOk() }, onHelp = { onWorkerHelp() })
        check10 = view
        root.replaceWith(view)
        handler.post(tick)
    }

    /** 관리자 알림(M02 일반·M03 SOS·M06 다시 알림). 폰이 보낸 글은 "이름\n사유" 두 줄이다. */
    private fun bindManager(intent: Intent) {
        check10 = null
        val lines = reasonText.split('\n')
        val name = lines.getOrNull(0).orEmpty()
        val title = lines.getOrNull(1)?.takeIf { it.isNotBlank() } ?: REASON_TITLES[reasonCode] ?: reasonText
        val zone = intent.getStringExtra(AlertPresenter.EXTRA_ZONE).orEmpty()
        val who = if (zone.isEmpty()) name else "$name · $zone"
        val repeat = intent.getIntExtra(AlertPresenter.EXTRA_REPEAT, 0)
        val hasLocation = intent.getBooleanExtra(AlertPresenter.EXTRA_HAS_LOCATION, false)
        // 대기했다 뜬 알림(2026-12-02)은 '방금' 대신 받은 지 얼마나 됐는지 보인다.
        val receivedAt = intent.getLongExtra(AlertPresenter.EXTRA_RECEIVED_ELAPSED, 0L)
        val ageMin = if (receivedAt > 0L) ((SystemClock.elapsedRealtime() - receivedAt) / 60_000L).toInt() else 0
        val whenText = if (ageMin >= 1) "${ageMin}분 전" else "방금"
        val kind = when {
            reasonCode == "SOS" -> HaloScreens.ManagerKind.SOS
            repeat > 0 -> HaloScreens.ManagerKind.RENOTIFY
            else -> HaloScreens.ManagerKind.NORMAL
        }
        val meta = when (kind) {
            HaloScreens.ManagerKind.SOS -> if (hasLocation) "위치 첨부됨 · $whenText" else whenText
            HaloScreens.ManagerKind.RENOTIFY -> "아직 확인하지 않았어요"
            HaloScreens.ManagerKind.NORMAL -> "$whenText · 진동 알림"
        }
        val sosTitle = if (kind == HaloScreens.ManagerKind.SOS) "SOS 요청" else title
        // 화면을 여는 사이에 대기 건수가 바뀌었을 수 있어 실린 값보다 지금 값을 쓴다.
        val waiting = AlertPresenter.waitingCount()
        val holder = screens.managerAlert(kind, sosTitle, who, meta, repeat, hasLocation, waiting) { onManagerConfirm() }
        managerHolder = holder
        root.replaceWith(holder.root)
    }

    /** 끝난 까닭 [result]를 보여 준다. 전송됨은 '확인'을 누를 때까지, 취소됨은 [RESULT_SHOW_MS] 동안. */
    private fun showResult(result: String) {
        when (result) {
            AlertPresenter.RESULT_SENT -> showSent()
            AlertPresenter.RESULT_CANCELLED -> {
                handler.removeCallbacksAndMessages(null)
                root.replaceWith(
                    screens.notice(R.drawable.halo_ic_check, "취소했어요", "관리자에게 보내지 않았어요", null,
                        badgeBg = HaloColors.OK_DOT, badgeFg = HaloColors.OK_INK),
                )
                handler.postDelayed({ finish() }, RESULT_SHOW_MS)
            }
            else -> finish()
        }
    }

    /** 도움 요청이 관리자에게 가지 않았음을 [RESULT_SHOW_MS]의 두 배 동안 보여 준다(글이 길어 조금 더 둔다). */
    private fun showHelpNotSent() {
        handler.removeCallbacksAndMessages(null)
        root.replaceWith(screens.notice(R.drawable.halo_ic_alert, "보내지 못했어요", "알림이 이미 끝났어요\n급하면 SOS를 누르세요", null))
        handler.postDelayed({ finish() }, RESULT_SHOW_MS * 2)
    }

    /** W09 관리자에게 알렸어요. '확인'을 누르거나 [SENT_SHOW_MS]가 지나면 닫고, 작업자는 앱 SOS 쪽으로 돌아간다. */
    private fun showSent() {
        handler.removeCallbacksAndMessages(null)
        // '관리자 확인 대기'(C-15)는 여기서 켜지 않고 폰이 보낸 값만 따른다(PR #191 리뷰). 시험 알림·디버그로 연 사유·폰이 만료시킨
        // 알림처럼 관리자에게 간 것이 없는데도 3분 동안 남는 일을 막는다. 진짜로 보냈으면 폰이 사유를 열 때 바로 켜짐을 보낸다.
        check10 = null
        root.replaceWith(screens.sentToManager { closeScreen() })
        handler.postDelayed({ closeScreen() }, SENT_SHOW_MS)
    }

    /** M04 확인했어요를 잠깐 보이고 닫는다. SOS 확인은 작업자 폰에도 알림이 가므로 문구가 다르다. */
    private fun showManagerAck() {
        handler.removeCallbacksAndMessages(null)
        val sub = if (reasonCode == "SOS") "작업자 폰에 알렸어요" else "확인으로 기록했어요"
        root.replaceWith(screens.managerAck(sub))
        // 기다리는 알림이 있으면 닫지 않고 이 화면에서 다음 알림으로 넘어간다(앞에 보이는 화면이라 열기가 막히지 않음, 2026-12-02).
        handler.postDelayed({ if (!AlertPresenter.showNextNow(this)) finish() }, ACK_SHOW_MS)
    }

    /** 결과 화면을 닫는다. 알림이 아직 남아 있으면(폰 닫기 전) 알림·진동도 함께 정리한다. */
    private fun closeScreen() {
        // 닫기 전에 본다(닫기를 시작하면 곧 onPause가 불린다).
        val wasShown = shownNow
        if (alertId != null && alertId == AlertPresenter.currentAlertId) AlertPresenter.close(this) else finish()
        if (wasShown) returnToSos()
        finish()
    }

    /**
     * 07을 닫으면 작업자 앱의 SOS 쪽으로 돌아간다(2026-11-30 팀 결정). 이 화면은 따로 된 작업이라 그냥 닫으면 시계 화면으로
     * 돌아가, SOS 원 안의 '관리자 확인 대기'를 보려면 앱을 다시 열어야 했다. SOS 쪽은 다시 보인 직후 0.5초 동안 탭을 세지 않으므로
     * ([SosHoldView.ignoreTapsFor]) '확인'을 누르던 손가락이 SOS로 이어지지 않는다. 관리자 워치는 해당 없다.
     * 07이 앞에 보일 때만 돌아간다. 측면 버튼으로 나간 뒤 60초 자동 닫힘이 오면 다른 것을 하던 중에 앱이 튀어나오기 때문이다
     * (PR #211 리뷰 2차 1번). 설정 쪽에 있었어도 SOS 쪽이 보이게 [MainActivity.EXTRA_SHOW_SOS]를 싣는다(같은 리뷰 2번).
     */
    private fun returnToSos() {
        if (WatchRole.isManager(this)) return
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    .putExtra(MainActivity.EXTRA_SHOW_SOS, true),
            )
        } catch (e: Exception) {
            WatchLifecycleLog.log(applicationContext, "RETURN_TO_SOS_FAILED ${e.javaClass.simpleName}: ${e.message}")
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
                // 폰이 깨어나지 않았거나 서버 반영에 실패했다. 확인이 조용히 사라지지 않게 알린다. 화면을 누르면 닫는다.
                WatchLifecycleLog.log(applicationContext, "ALERT_CONFIRM_UNANSWERED id=$id")
                closeOnly = true
                // 확인을 더 기다리지 않으므로 보낸 횟수를 지운다. 아래에서 화면을 누르면 [AlertPresenter.close]가 닫기 방송을 보내는데,
                // 횟수가 남아 있으면 dismissReceiver가 이를 폰의 확인 반영으로 보고 '확인했어요'를 띄웠다(확인되지 않았는데도, PR #248 리뷰).
                // 이 화면에서는 closeOnly가 다시 누르기를 막으므로 0으로 돌려도 확인을 또 보내지 않는다.
                confirmTries = 0
                val view = screens.notice(R.drawable.halo_ic_phone, "폰에서 확인해 주세요", "워치에서 보낸 확인이\n폰에 닿지 않았어요", "화면을 누르면 닫혀요")
                view.setOnClickListener { AlertPresenter.close(this@AlertActivity) }
                root.replaceWith(view)
            }
        }
    }

    // 관리자 확인이 실패해 화면을 누르면 닫히는 상태인지.
    private var closeOnly = false

    /** 작업자 '괜찮아요': 폰에 취소를 보내고 폰의 닫기를 기다린다. '도움이 필요해요'를 이미 눌렀으면 무시한다. */
    private fun onWorkerOk() {
        val id = alertId ?: return
        if (cancelPressed || helpPressed) return
        cancelPressed = true
        cancelTries = 0
        handler.removeCallbacks(cancelRetry)
        handler.post(cancelRetry)
        check10?.okButton?.apply {
            text = "취소 보냄"
            isEnabled = false
        }
    }

    /**
     * 작업자 '도움이 필요해요'(C-11): 폰에 바로 보내기를 보내고 폰의 '전송됨' 닫기를 기다린다. 폰 답이 없어도 10초 마감이 오면
     * 폰이 보내므로 화면은 그대로 마감까지 센다. '괜찮아요'를 이미 눌렀으면 무시한다.
     */
    private fun onWorkerHelp() {
        if (alertId == null || cancelPressed || helpPressed) return
        helpPressed = true
        helpTries = 0
        handler.removeCallbacks(helpRetry)
        handler.post(helpRetry)
        check10?.okButton?.isEnabled = false
        check10?.helpButton?.apply {
            text = "관리자에게 보내는 중"
            isEnabled = false
        }
    }

    /** 관리자 '확인': 폰이 서버에 반영한 뒤 보내는 닫기를 기다리며, 오지 않으면 [CONFIRM_RETRY_MS]마다 다시 보낸다. */
    private fun onManagerConfirm() {
        if (alertId == null || closeOnly || confirmTries > 0) return
        managerHolder?.button?.apply {
            text = "보내는 중"
            isEnabled = false
        }
        handler.removeCallbacks(confirmRetry)
        handler.post(confirmRetry)
    }

    companion object {
        // 폰이 닫지 않을 때(취소를 눌렀는데 답이 없을 때) 마감 뒤 스스로 닫기까지 기다리는 시간.
        private const val AUTO_CLOSE_AFTER_DEADLINE_MS = 3_000L

        // 관리자 '확인'을 보내는 최대 횟수와 간격. 3번(0·3·6초) 보내고 9초까지 닫기가 없으면 폰에서 확인하라고 한다.
        private const val CONFIRM_MAX_TRIES = 3
        private const val CONFIRM_RETRY_MS = 3_000L

        // 작업자 취소를 보내는 최대 횟수와 간격(11단계). 0·2·4·6초에 보내고, 그 뒤는 마감 처리(폰)에 맡긴다.
        private const val CANCEL_MAX_TRIES = 4
        private const val CANCEL_RETRY_MS = 2_000L

        // '취소했어요'를 보여 주는 시간.
        private const val RESULT_SHOW_MS = 2_000L

        // '관리자에게 알렸어요'를 '확인' 없이 두는 최대 시간. 화면이 계속 켜져 있지 않게 닫는다.
        private const val SENT_SHOW_MS = 60_000L

        // 관리자 '확인했어요'를 보여 주는 시간.
        private const val ACK_SHOW_MS = 3_000L

        // 폰 글에 사유가 없을 때 쓰는 관리자 화면 제목(서버 사유 코드 이름과 같게).
        private val REASON_TITLES = mapOf(
            "SOS" to "SOS 요청",
            "VITAL_ANOMALY" to "생체 이상",
            "LOW_BATTERY" to "워치 배터리 부족",
            "OFF_WRIST" to "워치 미착용",
            "WATCH_DISCONNECTED" to "워치 연결 끊김",
            "PHONE_OFFLINE" to "폰 연결 끊김",
            "MEASUREMENT_POOR" to "측정 불량",
        )
    }
}
