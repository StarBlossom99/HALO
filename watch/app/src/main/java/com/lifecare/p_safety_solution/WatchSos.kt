package com.lifecare.p_safety_solution

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.google.android.gms.wearable.Wearable
import org.json.JSONObject
import java.util.UUID

/**
 * 작업자 워치 SOS(SOS 2차, 2026-11-23). 경로 문자열은 폰 `WatchSos.kt`와 같아야 하므로 함께 바꾼다. 형식은 docs/guide.md "워치·폰 메시지".
 *
 * - 워치 → 폰 `/psafety/sos/request` `{"requestId"}`: SOS 원을 1.5초 누르거나 3번 탭하면 보낸다. 폰은 폰 SOS 버튼과 같은
 *   `StatusEngine.sosAction`으로 SOS를 연다(이미 열려 있으면 그대로).
 * - 폰 → 워치 `/psafety/sos/state` `{"eventId","stage","location","requestId"?,"error"?}`: 폰이 SOS를 열거나 단계가 바뀔
 *   때마다 보낸다(폰에서 누른 SOS도). `stage`는 폰 SosStage(SENDING·RECEIVED·ACKNOWLEDGED·RESOLVED·CANCELLED)이거나,
 *   SOS를 열 수 없을 때 FAILED와 `error`(폰 문구)다. 근무 밖이라 거절했으면 `code` OFF_DUTY가 붙는다(2026-11-26).
 *
 * 요청을 보낸 뒤 [REPLY_TIMEOUT_MS] 안에 폰의 상태가 오지 않으면 W12b '보내지 못했어요'를 보인다. 그동안 [RESEND_MS]마다 다시 보낸다
 * (폰은 같은 요청 번호를 한 번만 처리한다). 새 SOS가 열리면 알람을 최대 60초 울리고, 관리자 확인·대응 완료·취소가 오면 멈춘다.
 */
object WatchSos {
    /** 워치 화면이 보이는 SOS 단계. */
    enum class Stage { SENDING, DELIVERED, ACKNOWLEDGED, RESOLVED, CANCELLED, FAILED }

    /**
     * 화면에 그릴 SOS 상태. [failText]는 FAILED일 때 설명 문구다. [retryable]은 FAILED에서 '다시 보내기'를 보일지다.
     * 근무 밖이라 거절됐으면(OFF_DUTY) 다시 보내도 같은 이유로 막히므로 거짓이다(2026-11-30).
     */
    data class State(val stage: Stage, val withLocation: Boolean, val failText: String?, val retryable: Boolean = true)

    // 다시 보내는 간격과, 폰 답을 기다리는 최대 시간.
    private const val RESEND_MS = 2_000L
    private const val REPLY_TIMEOUT_MS = 8_000L

    // 작업자 워치 알람의 최대 시간(2026-11-20 앱 파트 결정: 관리자 확인·작업자 취소·최대 60초).
    const val WORKER_ALARM_MS = 60_000L

    // 연결이 끊겼을 때 문구(시안 W12b).
    private const val TEXT_DISCONNECTED = "워치와 폰 연결이 끊겼어요\n폰에서 SOS를 눌러 주세요"

    // 폰이 근무 밖이라 SOS를 거절했다는 표시(FAILED의 `code`, 2026-11-26). 폰 `SosRules.CODE_OFF_DUTY`와 같다.
    private const val CODE_OFF_DUTY = "OFF_DUTY"

    private val handler = Handler(Looper.getMainLooper())

    /** 지금 상태. 보낸 SOS가 없으면 null. 메인 스레드에서만 바꾼다. */
    @Volatile
    var state: State? = null
        private set

    /** 상태가 바뀌면 부르는 화면 콜백([SosActivity]가 넣고 뺀다). 메인 스레드에서 부른다. */
    var listener: (() -> Unit)? = null

    // 답을 기다리는 요청 번호. 답이 오면 비운다.
    private var pendingRequestId: String? = null
    private var appContext: Context? = null

    // 알람을 울린 SOS 번호를 두는 파일. 같은 SOS의 상태가 다시 와도 두 번 울리지 않게 하고, SOS가 열린 동안 워치 앱
    // 프로세스가 다시 시작돼도 새 SOS로 보지 않게 파일에 둔다(PR #139 리뷰).
    private const val PREFS = "watch_sos"
    private const val KEY_ALARMED = "alarmed_event_id"

    private fun alarmedEventId(app: Context): String? =
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ALARMED, null)

    private fun setAlarmedEventId(app: Context, eventId: String) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ALARMED, eventId).apply()
    }

    private val resend = object : Runnable {
        override fun run() {
            val id = pendingRequestId ?: return
            appContext?.let { sendRequest(it, id) }
            handler.postDelayed(this, RESEND_MS)
        }
    }

    private val replyTimeout = Runnable {
        val app = appContext ?: return@Runnable
        if (pendingRequestId == null) return@Runnable
        WatchLifecycleLog.log(app, "SOS_REQUEST_NO_REPLY id=$pendingRequestId")
        fail(TEXT_DISCONNECTED)
    }

    /** SOS 원을 눌렀다. 폰에 요청을 보내고 SOS 화면을 연다. 메인 스레드에서 부른다. */
    fun request(context: Context) {
        val app = context.applicationContext
        appContext = app
        val id = UUID.randomUUID().toString()
        pendingRequestId = id
        WatchLifecycleLog.log(app, "SOS_TRIGGERED request=$id")
        setState(State(Stage.SENDING, false, null))
        handler.removeCallbacks(resend)
        handler.removeCallbacks(replyTimeout)
        handler.post(resend)
        handler.postDelayed(replyTimeout, REPLY_TIMEOUT_MS)
        openScreen(app)
    }

    /** 폰이 보낸 SOS 상태 [payload]를 반영한다. [PhoneMessageListenerService]가 부른다. */
    fun onState(context: Context, payload: ByteArray) {
        val app = context.applicationContext
        val json = try {
            JSONObject(String(payload, Charsets.UTF_8))
        } catch (e: Exception) {
            return
        }
        handler.post { apply(app, json) }
    }

    /** 상태 하나를 반영한다. 메인 스레드에서 부른다. */
    private fun apply(app: Context, json: JSONObject) {
        appContext = app
        // 관리자 워치는 작업자 SOS를 보내지 않는다(관리자 알림은 /psafety/alert/show로 온다).
        if (WatchRole.isManager(app)) return
        val phoneStage = json.optString("stage")
        val eventId = json.optString("eventId")
        val withLocation = json.optString("location") == "QUEUED"
        WatchLifecycleLog.log(app, "SOS_STATE stage=$phoneStage event=$eventId pending=${pendingRequestId != null}")
        if (phoneStage == "FAILED") {
            // 내가 보낸 요청의 실패만 보인다(폰 문구 그대로, 예: 작업자로 로그인되어 있지 않습니다).
            val requestId = json.optString("requestId")
            if (pendingRequestId != null && (requestId.isEmpty() || requestId == pendingRequestId)) {
                // 폰 문구 뒤에 안내를 붙인다. 문구가 없으면 안내가 이미 들어 있는 기본 문구를 그대로 쓴다(PR #139 리뷰).
                // 근무 밖이라 거절됐으면(OFF_DUTY, 2026-11-26) 폰에서도 막히므로 안내를 붙이지 않는다.
                val error = json.optString("error").takeIf { it.isNotEmpty() }
                val offDuty = json.optString("code") == CODE_OFF_DUTY
                fail(
                    when {
                        error == null -> TEXT_DISCONNECTED
                        offDuty -> error
                        else -> error + "\n폰에서 SOS를 눌러 주세요"
                    },
                    retryable = !offDuty,
                )
            }
            return
        }
        val stage = when (phoneStage) {
            "SENDING" -> Stage.SENDING
            "RECEIVED" -> Stage.DELIVERED
            "ACKNOWLEDGED" -> Stage.ACKNOWLEDGED
            "RESOLVED" -> Stage.RESOLVED
            "CANCELLED" -> Stage.CANCELLED
            else -> return
        }
        // 폰이 답했으니 다시 보내기를 멈춘다.
        stopWaiting()
        val open = stage == Stage.SENDING || stage == Stage.DELIVERED
        // 이미 알람을 울린(이 워치가 아는) SOS인지.
        val known = eventId.isNotEmpty() && eventId == alarmedEventId(app)
        if (open && eventId.isNotEmpty() && !known) {
            // 새 SOS(워치나 폰에서 누름): 알람을 울리고 SOS 화면을 연다.
            setAlarmedEventId(app, eventId)
            WatchAlarm.start(app, WORKER_ALARM_MS, "worker sos")
            setState(State(stage, withLocation, null))
            openScreen(app)
            return
        }
        // 모르는 SOS의 확인·해제·취소는 무시한다(PR #139 리뷰: 실패 화면이 끝난 지난 SOS 상태로 바뀌지 않게).
        if (!known) return
        if (!open) WatchAlarm.stop(app, "sos ${stage.name.lowercase()}")
        if (state == null) {
            // 화면 상태가 없다: 이미 끝난 SOS를 닫았거나, SOS가 열린 동안 워치 앱이 다시 시작됐다. 진행 중(보내는 중·전달됨·
            // 확인함)이면 이어서 보이고, 끝난 상태(해제·취소)는 따로 띄우지 않는다.
            if (stage == Stage.RESOLVED || stage == Stage.CANCELLED) return
        }
        val changed = state?.stage != stage
        setState(State(stage, withLocation, null))
        // 화면을 쓸어 닫았어도 단계가 바뀌면 다시 연다(PR #139 리뷰: 확인함·대응 완료를 보이게).
        if (changed && listener == null) openScreen(app)
    }

    /** 실패 화면으로 바꾼다. */
    private fun fail(text: String, retryable: Boolean = true) {
        stopWaiting()
        setState(State(Stage.FAILED, false, text, retryable))
    }

    /** 다시 보내기와 답 기다리기를 멈춘다. */
    private fun stopWaiting() {
        pendingRequestId = null
        handler.removeCallbacks(resend)
        handler.removeCallbacks(replyTimeout)
    }

    /** 화면을 닫았다. 끝난 SOS(실패·해제·취소)면 상태를 비운다. 진행 중이면 남겨 다시 열 때 보인다. */
    fun screenClosed() {
        val s = state ?: return
        if (s.stage == Stage.FAILED || s.stage == Stage.RESOLVED || s.stage == Stage.CANCELLED) state = null
    }

    private fun setState(next: State) {
        state = next
        listener?.invoke()
    }

    /** 가까이 연결된 폰에 요청을 보낸다. 가까운 폰이 없으면 바로 실패로 본다. */
    private fun sendRequest(context: Context, requestId: String) {
        val body = JSONObject().put("requestId", requestId).toString().toByteArray(Charsets.UTF_8)
        Wearable.getNodeClient(context).connectedNodes.addOnSuccessListener { nodes ->
            val near = nodes.filter { it.isNearby }
            if (near.isEmpty()) {
                handler.post {
                    if (pendingRequestId == requestId) {
                        WatchLifecycleLog.log(context, "SOS_REQUEST_NO_PHONE")
                        fail(TEXT_DISCONNECTED)
                    }
                }
                return@addOnSuccessListener
            }
            near.forEach { node ->
                Wearable.getMessageClient(context).sendMessage(node.id, WatchDataRelay.PATH_SOS_REQUEST, body)
                    .addOnFailureListener { e -> WatchLifecycleLog.log(context, "SOS_REQUEST_SEND_FAILED ${e.message}") }
            }
        }.addOnFailureListener { e -> WatchLifecycleLog.log(context, "SOS_REQUEST_NODES_FAILED ${e.message}") }
    }

    /** SOS 화면을 연다(이미 떠 있으면 그대로). 화면이 꺼져 있으면 켠다. */
    private fun openScreen(context: Context) {
        try {
            context.startActivity(
                Intent(context, SosActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        } catch (e: Exception) {
            WatchLifecycleLog.log(context, "SOS_SCREEN_START_FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
