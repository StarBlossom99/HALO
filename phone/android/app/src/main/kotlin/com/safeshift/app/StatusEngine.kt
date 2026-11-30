package com.safeshift.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 폰 상태 엔진(6단계). 열린 사유 목록으로 상태(NORMAL/WARNING)를 정하고, 사유가 열리거나 닫힐 때마다 서버에 보낸다.
 *
 * - 판정: [TICK_MS]마다, 그리고 워치 메시지를 받을 때마다([poke]) [StatusRules]로 규칙 사유 3개를 다시 정한다.
 * - 근무 버튼: [workAction]이 `work_events`에 시각을 남기고 근무 단계를 서버에 보낸다. 근무 시작·종료면 워치 일정을 바꾼다.
 * - 휴식·점심 자동 기록: [TICK_MS]마다 시간표의 휴식·점심 시작·끝이 지났으면 버튼을 누른 것처럼 남기고 보낸다([recordPlannedBreaks]).
 *   점심과 점심 끝 5분에는 규칙 사유 3개를 새로 열지 않는다([inLunchGrace]).
 * - 서버 전송: 바뀐 상태와 근무 단계를 먼저 `outbox`에 저장하고, 전송 스레드가 넣은 순서대로 하나씩 보낸다.
 *   실패하면 간격을 늘려 다시 보낸다. 로그인 세션이 없으면(서버가 refresh 토큰을 거절) 다시 로그인할 때까지 멈춘다.
 * - 하트비트: [HEARTBEAT_MS]마다 보낸다. outbox에 넣지 않는다(마지막 시각만 의미가 있다). 7단계부터 워치 배터리와
 *   마지막 워치 수신 시각을 싣고, 응답의 `consentAgreed`로 동의 값을 맞춘다(앱을 열지 않아도 1분 안에 저장이 멈춤).
 * - 다시 동의(7단계): 근무 시작이 403 `CONSENT_REQUIRED`로 거절되면 폰 근무 단계를 근무 전으로 되돌린다.
 *   동의가 거짓이 되면 작업자에게 다시 동의 알림을 띄운다(docs/guide.md "다시 동의 전의 틈").
 * - SOS(9단계): [sosAction]이 SOS 사유를 열거나(작업자가 누름) 취소 표시와 함께 닫는다. 위치는 SOS를 붙잡지 않고 찾는 대로
 *   outbox로 따로 보낸다. 관리자 확인·대응 완료는 FCM([onSosPush])과 하트비트 응답의 `sos`로 받아 반영한다. 대응 완료면
 *   SOS 사유를 닫아 보고한다(docs/step-plan.md 9단계 설계).
 * - 생체 이상 10초 취소(11단계): [raiseAnomalyCandidate]가 `local_alerts`에 대기로 적고 워치에 알림을 보낸다. 워치 ack가
 *   2초 안에 없으면 폰에도 취소 화면을 띄운다. 취소([cancelAnomalyAlert])가 마감 전에 오면 취소로 남기고 서버에 보내지 않는다.
 *   마감이 지나면 VITAL_ANOMALY 사유를 열어 보고한다. 둘 다 이 스레드에서만 바꾸고, 지금 시각이 마감 전인지로만 가르므로
 *   하나만 남는다([CancelRules]).
 *
 * 화면이 없어도 돌아야 하므로 [WatchService]가 켜고 끈다. 판정과 DB 쓰기는 이 객체의 스레드 하나에서만 하고,
 * 서버 호출은 전송 스레드에서 한다(최대 20초 기다리므로 판정을 막지 않게).
 */
object StatusEngine {
    private const val TAG = "StatusEngine"

    // 규칙을 다시 판정하고 outbox를 확인하는 간격.
    private const val TICK_MS = 5_000L

    // 하트비트 간격(step-plan 6단계, 1분).
    private const val HEARTBEAT_MS = 60_000L

    private const val PATH_STATUS = "/api/worker/status"
    private const val PATH_PHASE = "/api/worker/phase"
    private const val PATH_HEARTBEAT = "/api/worker/heartbeat"
    private const val PATH_SOS_LOCATION = "/api/worker/sos/location"

    // 근무 시작 403 중 동의가 없어서 거절한 것을 가르는 서버 코드(7단계, 서버 WorkerStatusService.CONSENT_REQUIRED).
    private const val CONSENT_REQUIRED = "CONSENT_REQUIRED"

    private val thread = HandlerThread("status-engine").apply { start() }
    private val handler = Handler(thread.looper)

    // 근무 시작 전 워치 확인에서 워치 응답을 기다리는 최대 시간과 다시 보는 간격(PR #56 리뷰 1).
    // 연결된 워치의 응답은 보통 1초 안에 오고(1단계 왕복 측정), 꺼졌거나 멀리 있으면 5초 뒤 막는다.
    private const val WATCH_CHECK_WAIT_MS = 5_000L
    private const val WATCH_CHECK_POLL_MS = 250L
    // 기다리는 동안 다시 물어보는 간격. 워치 측정 서비스가 죽어 있으면 첫 요청은 되살리기만 하고 답하지 않기 때문이다.
    private const val WATCH_CHECK_ASK_MS = 1_500L

    // 근무 시작이 워치 응답을 기다리는 중인지(이 객체의 스레드에서만 읽고 쓴다). 기다리는 동안(최대 5초) 들어온 다른 근무
    // 동작이 근무 시작보다 먼저 기록되지 않게 막는다(PR #56 승인 리뷰). 화면도 바쁠 때 버튼을 막지만 네이티브에서 한 번 더 지킨다.
    private var awaitingWorkStart = false

    // 서버 호출 전용 스레드. 하나로 두어 outbox 순서를 지킨다.
    private val network = Executors.newSingleThreadExecutor()

    // 전송 스레드에 outbox 처리가 이미 예약돼 있는지. 판정마다 작업이 쌓이지 않게 한다.
    private val flushQueued = AtomicBoolean(false)

    private lateinit var appContext: Context
    private val sender by lazy { ApiSender(AuthSession.get(appContext)) }

    /** 지금 계정의 근무 단계. 워치 일정을 고르는 [WatchVitals]도 읽는다. */
    @Volatile
    var phase: WorkPhase = WorkPhase.BEFORE_WORK
        private set

    /**
     * 지금 로그인한 작업자의 근무 단계. 작업자 로그인이 아니면 null이다. 앱이 켜진 직후처럼 아직 읽지 않았으면 근무 기록에서
     * 바로 읽는다. 기본값(근무 전)을 쓰면 근무 중인 워치에 센서 없는 일정을 보내 하루 시간표를 지우기 때문이다. 어느 스레드에서나 부른다.
     */
    fun phaseNow(context: Context): WorkPhase? {
        val app = context.applicationContext
        val userId = AuthSession.get(app).current()?.takeIf { it.role == WatchService.WORKER_ROLE }?.userId ?: return null
        if (loadedUserId == userId) return phase
        return StatusRules.phaseOf(StatusStore.lastWorkEvent(app, userId)?.first)
    }

    // 아래는 이 객체의 스레드에서만 쓴다.
    private var running = false

    // 동의 철회로 폰 데이터를 지우는 중이면 결과를 기다리는 콜백들. 아니면 null이다(14단계).
    private var finishing: MutableList<(String?) -> Unit>? = null

    // 근무 단계를 읽어 온 계정. 다른 계정으로 로그인하면 다시 읽는다. 쓰기는 이 객체의 스레드에서만, 읽기는 [phaseNow]도 한다.
    @Volatile
    private var loadedUserId: Long? = null
    private var phaseSince: Long? = null

    // 엔진을 켠 시각과 근무를 시작한 시각. 끊김(60초)은 둘 중 늦은 시각부터 센다.
    private var startedAt = 0L
    private var dutySince = 0L
    private var lastHeartbeatAt = 0L

    // 마지막 하트비트가 통신 실패나 서버 일시 오류(RETRY)였는지. 전송 스레드에서 쓰고 읽는다(로그는 핸들러 스레드에서도 읽음).
    // 다시 연결되면 바로 하트비트를 보내는 데 쓴다(이슈 #173).
    @Volatile
    private var heartbeatFailed = false

    // 휴식·점심을 마지막으로 자동 기록한 때(부팅 뒤 시간). 바로 뒤의 휴게 버튼을 막는 데 쓴다([StatusRules.breakButton]).
    private var lastPlannedAt: Long? = null

    // 네트워크 복구 알림. 앱 프로세스가 사는 동안 한 번만 등록한다(엔진을 멈춰도 running을 보고 무시한다).
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // 디버그 화면에 보여 줄 마지막 전송 결과.
    @Volatile
    private var lastSend: String? = null

    private val tick = object : Runnable {
        override fun run() {
            // 하나가 실패해도 다음 주기가 예약되도록 먼저 예약한다(WatchService와 같은 이유).
            handler.postDelayed(this, TICK_MS)
            guarded("planned breaks") { recordDueBreaks() }
            guarded("tick") { evaluateNow() }
            guarded("heartbeat") { heartbeatIfDue() }
            flushOutbox()
        }
    }

    private val evaluate = Runnable { guarded("evaluate") { evaluateNow() } }

    /** 판정과 전송을 시작한다. 여러 번 불러도 한 번만 돈다. 다시 로그인했으면 미뤄 둔 보고를 바로 보낸다. */
    fun start(context: Context) {
        appContext = context.applicationContext
        handler.post {
            if (running) return@post
            running = true
            startedAt = System.currentTimeMillis()
            lastHeartbeatAt = 0L
            guarded("start") { StatusStore.retryOutboxNow(appContext) }
            // 앱이 죽은 사이 대기 중이던 생체 이상 알림(11단계)을 이어서 처리한다.
            guarded("recover alerts") { recoverAlerts() }
            // 14단계: 앱이 죽어 마치지 못한 동의 철회의 지우기를 마저 한다.
            guarded("resume withdraw") { finishPendingWithdraw { } }
            guarded("network callback") { listenNetwork() }
            tick.run()
        }
    }

    /**
     * 인터넷이 되는 네트워크가 생기면(비행기 모드 해제, Wi-Fi 재연결) 미뤄 둔 보고를 바로 보낸다. 재시도 간격이
     * 5분까지 늘어나 있어도 복구 즉시 관리자에게 가게 하기 위해서다(6단계 비행기 모드 시험에서 42초 늦음). 한 번만 등록한다.
     */
    private fun listenNetwork() {
        if (networkCallback != null) return
        val connectivity = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
                handler.post {
                    if (!running) return@post
                    guarded("network retry") { StatusStore.retryOutboxNow(appContext) }
                    flushOutbox()
                }
            }
        }
        connectivity.registerDefaultNetworkCallback(callback, handler)
        networkCallback = callback
    }

    /**
     * 판정과 전송을 멈춘다(로그아웃). 열린 사유와 outbox는 계정별로 남겨 같은 계정이 다시 로그인하면 이어 쓴다.
     * 10초 대기 중인 생체 이상 알림(11단계)은 만료(EXPIRED)로 끝내고 타이머와 화면을 닫는다(PR #83 리뷰 2). 로그아웃하면
     * 서버로 보낼 로그인 정보가 없고, 로그아웃 뒤에 마감이 와서 경고를 여는 일이 없게 하기 위해서다.
     */
    fun stop() {
        handler.post {
            running = false
            loadedUserId = null
            handler.removeCallbacks(tick)
            handler.removeCallbacks(evaluate)
            if (this::appContext.isInitialized) guarded("expire alerts") { expirePendingAlerts("logout") }
            // 로그아웃하면 워치 홈 '확인 필요'(C-15)도 끈다. 다음 로그인 계정과 섞이지 않게 기억한 값도 비운다.
            // 켜짐을 보냈는데 결과를 아직 모르는 경우도 있으므로 꺼짐이 확인된 때만 빼고 보낸다.
            if (this::appContext.isInitialized && watchCheckSent != false) WatchAlerts.sendCheckState(appContext, false) {}
            watchCheckSeq++
            watchCheckSent = null
            lastVitalServer = null
        }
    }

    /** 대기 중인 생체 이상 알림을 모두 만료로 끝내고 워치·폰 화면을 닫는다. [why]는 기록용 까닭이다. 이 객체의 스레드에서 부른다. */
    private fun expirePendingAlerts(why: String) {
        val now = System.currentTimeMillis()
        StatusStore.pendingAlerts(appContext).forEach { expireAlert(it, now, why) }
    }

    /** 대기 중인 알림 [alert]을 만료로 끝낸다. 보내지 않았으므로 워치·폰 화면은 결과 문구 없이 닫는다. */
    private fun expireAlert(alert: StatusStore.LocalAlert, now: Long, why: String) {
        handler.removeCallbacksAndMessages(alert.key)
        StatusStore.resolveAlertOnly(appContext, StatusStore.AlertResolution(alert.key, CancelRules.State.EXPIRED, now, null))
        WatchAlerts.sendDismiss(appContext, alert.key)
        CancelNotice.close(appContext, alert.key, CancelRules.State.EXPIRED.name)
        Log.i(TAG, "ALERT_RESOLVED key=${alert.key} state=EXPIRED why=$why")
        VitalsLog.write(appContext, "anomaly alert ${alert.key} expired ($why)")
    }

    /** 워치 메시지를 받았을 때 바로 다시 판정하게 한다. 메시지가 몰려도 한 번만 판정한다. */
    fun poke() {
        if (!this::appContext.isInitialized) return
        handler.removeCallbacks(evaluate)
        handler.post(evaluate)
    }

    /** 근무 시작 화면에서 잰 반응 검사 결과(7단계). [reactionMsJson]은 회차별 반응 시간 JSON 배열이다. */
    data class PvtResult(val takenAt: Long, val reactionMsJson: String, val meanMs: Int)

    /**
     * 근무 버튼 [action]을 처리하고 결과를 [callback]으로 알려 준다. 할 수 없으면 오류 문구를, 되면 null을 준다.
     * 근무 시작은 수집 동의가 있어야 한다(2026-11-05 결정, 서버도 다시 검사한다).
     * 7단계부터 근무 시작은 근무 시작 설문 [survey]와 함께 오고, 고른 구역만 서버로 보낸다. 설문이 없으면(디버그 경로)
     * 설문 없이 근무만 시작한다. 근무 시작 화면에서 반응 검사를 했으면 [pvt]를 그 근무 시작 기록에 이어 남긴다.
     */
    fun workAction(
        context: Context,
        action: WorkAction,
        survey: StatusStore.StartSurvey?,
        pvt: PvtResult?,
        callback: (String?) -> Unit,
    ) {
        appContext = context.applicationContext
        handler.post {
            if (awaitingWorkStart) {
                callback("이전 동작을 처리하는 중입니다")
                return@post
            }
            // 근무 시작은 워치가 연결·착용돼 있어야 한다(시안 v6, 2026-11-11 팀 결정). 설문을 쓰는 사이 워치가 끊길 수 있어
            // 화면의 사전 확인과 별도로 기록 직전에 다시 본다. 서버는 착용을 모르므로 폰에서만 막는다.
            if (action == WorkAction.START_WORK) {
                awaitingWorkStart = true
                awaitWatchReady { problem ->
                    awaitingWorkStart = false
                    callback(problem ?: runWorkAction(action, survey, pvt))
                }
            } else {
                callback(runWorkAction(action, survey, pvt))
            }
        }
    }

    /** [doWorkAction]을 실행하고, 예외가 나면 오류 문구로 바꾼다. 이 객체의 스레드에서 부른다. */
    private fun runWorkAction(action: WorkAction, survey: StatusStore.StartSurvey?, pvt: PvtResult?): String? = try {
        doWorkAction(action, survey, pvt)
    } catch (e: Exception) {
        Log.w(TAG, "work action $action failed", e)
        "기록하지 못했습니다: ${e.message ?: e.javaClass.simpleName}"
    }

    /**
     * 근무 시작 화면을 열기 전에 워치가 근무를 시작할 수 있는 상태인지 확인해 [callback]으로 문구(막힘)나 null(통과)을 준다.
     * 판정은 [awaitWatchReady]와 같다(시안 v6, 2026-11-11).
     */
    fun checkWatchForWorkStart(context: Context, callback: (String?) -> Unit) {
        appContext = context.applicationContext
        handler.post { awaitWatchReady(callback) }
    }

    /**
     * 워치가 근무를 시작할 수 있는 상태인지 판정해 [callback]으로 알려 준다(이 객체의 스레드에서 부름). 지금 값으로 통과하면
     * 바로 null을 준다. 아니면 워치에 상태를 다시 보내 달라고 하고 [WATCH_CHECK_WAIT_MS] 동안 [WATCH_CHECK_POLL_MS]마다
     * 다시 본다. 그래도 안 되면 마지막 문구를 준다.
     *
     * 근무 밖에는 워치가 아무것도 보내지 않고 폰도 묻지 않으므로(2026-11-25) 근무 시작을 누른 이때만 물어본다(묻고 기다리는 방법은
     * PR #56 리뷰 1). 근무 밖에 벗은 것은 폰이 모르므로 착용은 방금 받은 값만 믿는다([WatchVitals.freshWorn]). 요청에 대한 워치 응답이
     * 수신 시각과 착용 값을 채우므로, 연결된 워치는 보통 1초 안에 통과한다.
     */
    private fun awaitWatchReady(callback: (String?) -> Unit) {
        val start = System.currentTimeMillis()
        if (StatusRules.watchStartProblem(WatchVitals.freshWorn(start), WatchVitals.lastReceivedAt, start) == null) {
            callback(null)
            return
        }
        WatchLink.requestWatchState(appContext)
        var askedAt = start
        val poll = object : Runnable {
            override fun run() {
                val now = System.currentTimeMillis()
                val problem = StatusRules.watchStartProblem(WatchVitals.freshWorn(now), WatchVitals.lastReceivedAt, now)
                if (problem == null || now - start >= WATCH_CHECK_WAIT_MS) {
                    callback(problem)
                } else {
                    if (now - askedAt >= WATCH_CHECK_ASK_MS) {
                        askedAt = now
                        WatchLink.requestWatchState(appContext)
                    }
                    handler.postDelayed(this, WATCH_CHECK_POLL_MS)
                }
            }
        }
        handler.postDelayed(poll, WATCH_CHECK_POLL_MS)
    }

    /** 디버그 메뉴: [reason]을 강제로 열거나 닫는다. 강제로 연 사유는 규칙이 닫지 않는다. 근무 종료 때 닫는 사유는 닫힌다. */
    fun forceReason(context: Context, reason: String, open: Boolean, callback: (String?) -> Unit) {
        appContext = context.applicationContext
        handler.post {
            val error = try {
                val userId = currentUserId() ?: throw IllegalStateException("작업자로 로그인되어 있지 않습니다")
                val now = System.currentTimeMillis()
                val current = StatusStore.reasons(appContext, userId)
                val next = current.filter { it.reason != reason } +
                    if (open) listOf(StatusStore.ActiveReason(reason, current.firstOrNull { it.reason == reason }?.openedAt ?: now, true)) else emptyList()
                commitIfChanged(userId, current, next, now)
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            callback(error)
        }
    }

    /**
     * 분석기가 정하는 사유(13단계 측정 불량)를 열거나 닫는다. 규칙 사유가 아니라서 규칙 판정은 건드리지 않고(applyRules), 근무 중일
     * 때만 연다. 바뀌면 상태 보고를 보낸다. 결과(못 했으면 이유)를 [callback]으로 준다.
     */
    fun setAnalysisReason(context: Context, reason: String, open: Boolean, callback: (String?) -> Unit = {}) {
        appContext = context.applicationContext
        handler.post {
            val error = try {
                val userId = currentUserId() ?: throw IllegalStateException("작업자로 로그인되어 있지 않습니다")
                loadPhase(userId)
                val now = System.currentTimeMillis()
                val current = StatusStore.reasons(appContext, userId)
                val has = current.any { it.reason == reason }
                when {
                    open && !phase.onDuty -> "근무 중이 아닙니다"
                    open && !has -> { commitIfChanged(userId, current, current + StatusStore.ActiveReason(reason, now, false), now); null }
                    !open && has -> { commitIfChanged(userId, current, current.filter { it.reason != reason }, now); null }
                    else -> null
                }
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            callback(error)
        }
    }

    /** 화면에 보여 줄 지금 상태를 [callback]으로 알려 준다. 키는 lib/common/watch/watch_link.dart `WorkState`와 같다. */
    fun state(context: Context, callback: (Map<String, Any?>) -> Unit) {
        appContext = context.applicationContext
        handler.post {
            val result = try {
                val userId = currentUserId()
                if (userId == null) {
                    mapOf("phase" to WorkPhase.BEFORE_WORK.name, "reasons" to emptyList<Any>(), "loggedIn" to false)
                } else {
                    loadPhase(userId)
                    val nowMs = System.currentTimeMillis()
                    val dayStart = nowMs - 24 * 60 * 60_000L
                    // 어제 이전에 근무를 끝냈으면 화면에는 근무 전으로 보인다(엔진의 phase는 그대로, 2026-11-30).
                    val shown = StatusRules.shownPhase(phase, phaseSince, nowMs, ZoneId.systemDefault())
                    mapOf(
                        "loggedIn" to true,
                        "phase" to shown.name,
                        "phaseSince" to if (shown == phase) phaseSince else null,
                        // 새 SOS를 열 수 있는지(2026-11-26). 화면은 이 값만 쓴다(PR #192 리뷰 5). 없으면 화면이 막지 않는다.
                        "canOpenSos" to SosRules.canOpen(phase),
                        "consent" to WorkerSession.consentOf(appContext, userId),
                        "reasons" to StatusStore.reasons(appContext, userId).map {
                            mapOf("reason" to it.reason, "openedAt" to it.openedAt, "forced" to it.forced)
                        },
                        "outboxPending" to StatusStore.outboxCount(appContext, userId),
                        "lastSend" to lastSend,
                        "workEvents" to StatusStore.workEvents(appContext, userId, dayStart),
                        "sos" to sosMap(userId),
                        // 13단계 기준선 학습 진행(분석기가 아직 읽히지 않았으면 없음).
                        "analysis" to AnalysisRunner.progress?.takeIf { it.userId == userId }?.let {
                            mapOf("learnedRests" to it.learnedRests, "learningRests" to it.learningRests, "baselineReady" to it.baselineReady)
                        },
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "state failed", e)
                val shown = StatusRules.shownPhase(phase, phaseSince, System.currentTimeMillis(), ZoneId.systemDefault())
                mapOf("phase" to shown.name, "reasons" to emptyList<Any>(), "error" to (e.message ?: e.javaClass.simpleName))
            }
            callback(result)
        }
    }

    /** 근무 버튼 처리. 이 객체의 스레드에서 부른다. */
    private fun doWorkAction(action: WorkAction, survey: StatusStore.StartSurvey?, pvt: PvtResult?): String? {
        val userId = currentUserId() ?: return "작업자로 로그인되어 있지 않습니다"
        loadPhase(userId)
        if (action == WorkAction.START_WORK && !WorkerSession.consentOf(appContext, userId)) {
            return "수집 동의 후 근무를 시작할 수 있습니다"
        }
        // 시간표의 휴식·점심 중 지났는데 아직 안 남긴 것을 먼저 남긴다. 근무 종료를 먼저 남기면 그 휴게를 잃는다. 실패해도 근무
        // 버튼은 막지 않는다.
        guarded("planned breaks") { recordPlannedBreaks(userId, System.currentTimeMillis()) }
        // 자동 기록과 겹친 휴게 버튼(PR #171 리뷰): 이미 그 단계가 됐으면 성공으로, 바로 뒤에 반대로 눌렀으면 안내만 한다.
        val sinceAuto = lastPlannedAt?.let { SystemClock.elapsedRealtime() - it }
        when (StatusRules.breakButton(action, phase, sinceAuto)) {
            StatusRules.BreakButton.ALREADY -> {
                VitalsLog.write(appContext, "work $action already recorded by schedule")
                return null
            }
            StatusRules.BreakButton.TOO_SOON -> {
                VitalsLog.write(appContext, "work $action ignored ${sinceAuto}ms after planned event")
                return "방금 시간표대로 휴게가 ${if (phase == WorkPhase.BREAK) "시작됐어요" else "끝났어요"}. 1분 뒤에 다시 눌러 주세요"
            }
            StatusRules.BreakButton.PROCEED -> Unit
        }
        val events = StatusRules.eventsFor(phase, action) ?: return "지금은 할 수 없는 동작입니다"
        // 10단계 10-6: 근무 시작 때 고른 구역의 오늘 근무 시간표를 받는다(최대 약 3초, 실패하면 마지막 값·기본값).
        // 근무 시작 시각은 받은 뒤로 잡아 워치 하루 시간표의 기준선이 실제 시작과 맞게 한다.
        val fetched = if (action == WorkAction.START_WORK) ShiftSchedule.fetch(appContext, userId, survey?.zoneId) else null
        val now = System.currentTimeMillis()
        val wasCollecting = phase.collecting
        val nextPhase = events.last().phaseAfter
        // 서버는 누른 버튼(workEvent)으로 근무 이력을 만든다(7단계). 휴게 중 근무 종료는 기록이 둘(휴게 끝, 근무 끝)이지만
        // 마지막 것(WORK_END) 하나만 보낸다(docs/guide.md "근무 이력 규칙").
        val body = JSONObject()
            .put("phase", nextPhase.name)
            .put("workEvent", events.last().name)
            .put("changedAt", iso(now))
            .put("clientEventId", UUID.randomUUID().toString())
        val zoneId = survey?.zoneId
        if (action == WorkAction.START_WORK && zoneId != null) body.put("zoneId", zoneId)
        // 이 근무에 쓴 시간표 번호(10단계). 기본값이면 보내지 않는다.
        fetched?.scheduleId?.let { body.put("scheduleId", it) }
        val report = StatusStore.OutboxItem("PUT", PATH_PHASE, body.toString())
        // 11단계(PR #83 리뷰 2): 10초 대기 중인 생체 이상 알림이 있는데 근무를 끝내면, 근무 중에 생긴 이상이므로 마감을 기다리지 않고
        // 바로 관리자에게 보낸다. 근무 종료 보고보다 먼저 outbox에 넣어 서버가 근무 중에 받은 이상으로 기록하게 한다.
        // 그다음 아래 근무 종료 처리가 VITAL_ANOMALY 사유를 닫는다.
        if (action == WorkAction.END_WORK) {
            StatusStore.pendingAlerts(appContext).filter { it.userId == userId }.forEach { sendToManager(it, now) }
        }
        if (action == WorkAction.START_WORK && survey != null) {
            // 근무 시작 기록·설문·보고를 한 트랜잭션으로 남긴다(guide.md "근무 시작 설문"). 반응 검사는 그 근무 시작에 잇는다.
            val eventId = StatusStore.addWorkStartWithSurvey(appContext, userId, now, survey, report)
            if (pvt != null) {
                StatusStore.addPvtResult(appContext, userId, pvt.takenAt, pvt.reactionMsJson, pvt.meanMs, eventId)
            }
        } else {
            StatusStore.addWorkEvents(appContext, userId, events, now, report)
        }
        phase = nextPhase
        phaseSince = now
        if (action == WorkAction.START_WORK) dutySince = now
        // 10단계: 워치에 보낼 하루 시간표의 기준(근무 시작 시각·시간표)을 남기고, 근무가 끝나면 지운다.
        if (fetched != null) ShiftSchedule.start(appContext, now, fetched)
        if (action == WorkAction.END_WORK) ShiftSchedule.clear(appContext)
        VitalsLog.write(appContext, "work $action -> $nextPhase")
        // 13단계 분석기: 근무 시작이면 빈 근무 행을 만들고, 종료면 확정을 기다리기 시작한다.
        if (action == WorkAction.START_WORK || action == WorkAction.END_WORK) AnalysisRunner.poke()

        // 근무 종료면 배터리·미착용·연결 끊김 사유를 닫는다. 디버그로 강제로 연 것도 닫는다. 나머지는 규칙대로 다시 정한다.
        val current = StatusStore.reasons(appContext, userId)
        val kept = if (action == WorkAction.END_WORK) current.filter { it.reason !in Reasons.CLOSED_AT_WORK_END } else current
        commitIfChanged(userId, current, applyRules(kept, now), now)

        if (wasCollecting != phase.collecting) WatchVitals.resendSchedule()
        flushOutbox()
        // 근무 밖에는 하트비트에 워치 값을 싣지 않으므로(2026-11-25) 서버의 마지막 수신 시각이 옛 값이다. 관리자 화면이 '어제부터
        // 수신 없음'으로 보이지 않게 근무를 시작하면 바로 한 번 보낸다.
        if (action == WorkAction.START_WORK) {
            lastHeartbeatAt = 0L
            guarded("work start heartbeat") { heartbeatIfDue() }
        }
        return null
    }

    /** 주기마다 지난 휴식·점심을 자동으로 남긴다. 이 객체의 스레드에서 부른다. */
    private fun recordDueBreaks() {
        if (!running) return
        val userId = currentUserId() ?: return
        loadPhase(userId)
        recordPlannedBreaks(userId, System.currentTimeMillis())
    }

    /**
     * 시간표의 휴식·점심 시작·끝 중 [now]까지 지났는데 아직 남기지 않은 것을 버튼을 누른 것과 같은 기록·보고로 남긴다(2026-11-13 결정,
     * 휴게 버튼을 없애려는 것). 시각은 지금이 아니라 시간표의 시각이라, 앱이 죽었다 켜져도 서버 휴게 합계가 맞는다. 기록과 보고를
     * 하나씩 한 트랜잭션으로 남기므로 도중에 앱이 죽어도 다음 주기에 남은 것부터 잇는다. 근무 단계가 작업 중과 휴게 사이에서만
     * 바뀌어 워치 일정은 다시 보내지 않는다. [loadPhase]를 부른 뒤 이 객체의 스레드에서 부른다.
     */
    private fun recordPlannedBreaks(userId: Long, now: Long) {
        if (!phase.onDuty) return
        val since = phaseSince ?: return
        val shift = ShiftSchedule.active(appContext) ?: return
        val due = StatusRules.plannedEvents(phase, since, now, DayPlan.breaks(shift.startMs, shift.params))
        if (due.isEmpty() || !isShiftOf(userId, shift)) return
        due.forEach { (type, at) ->
            val body = JSONObject()
                .put("phase", type.phaseAfter.name)
                .put("workEvent", type.name)
                .put("changedAt", iso(at))
                .put("clientEventId", UUID.randomUUID().toString())
            StatusStore.addWorkEvents(appContext, userId, listOf(type), at, StatusStore.OutboxItem("PUT", PATH_PHASE, body.toString()))
            phase = type.phaseAfter
            phaseSince = at
            lastPlannedAt = SystemClock.elapsedRealtime()
            Log.i(TAG, "PLANNED_BREAK type=$type at=$at lateMs=${now - at}")
            VitalsLog.write(appContext, "work planned $type -> ${type.phaseAfter} lateMs=${now - at}")
        }
        flushOutbox()
    }

    /** 점심이거나 점심 끝 5분 유예 안인지([DayPlan.inLunchGrace]). 근무 밖이거나 시간표가 없으면 거짓이다. */
    private fun inLunchGrace(now: Long): Boolean {
        if (!phase.onDuty) return false
        val shift = ShiftSchedule.active(appContext) ?: return false
        if (!DayPlan.inLunchGrace(shift.startMs, shift.params, now)) return false
        val userId = currentUserId() ?: return false
        return isShiftOf(userId, shift)
    }

    /**
     * 시간표 [shift]가 [userId] 계정의 지금 근무 것인지. 시간표는 계정을 가리지 않고 폰에 하나만 있어, 한 폰에서 계정을 바꾸면
     * 다른 사람 것일 수 있다. 마지막 근무 시작 시각으로 맞춰 본다([AnalysisRunner]와 같은 확인).
     */
    private fun isShiftOf(userId: Long, shift: ShiftSchedule.Active): Boolean =
        StatusStore.lastWorkStartAt(appContext, userId) == shift.startMs

    /** 규칙으로 다시 판정하고, 열린 사유가 바뀌었으면 저장하고 보낸다. 이 객체의 스레드에서 부른다. */
    private fun evaluateNow() {
        if (!running) return
        val userId = currentUserId() ?: return
        loadPhase(userId)
        val now = System.currentTimeMillis()
        val current = StatusStore.reasons(appContext, userId)
        commitIfChanged(userId, current, applyRules(current, now), now)
    }

    /**
     * [current]에 규칙을 적용한 다음 사유 목록. 강제로 연 사유와 규칙이 다루지 않는 사유는 그대로 둔다.
     * 새로 연 사유의 시각은 [now]다.
     */
    private fun applyRules(current: List<StatusStore.ActiveReason>, now: Long): List<StatusStore.ActiveReason> {
        val inputs = StatusInputs(
            phase = phase,
            batteryPercent = WatchVitals.batteryPercent,
            charging = WatchVitals.charging,
            worn = WatchVitals.worn,
            lastReceivedAt = WatchVitals.lastReceivedAt,
            watchSince = maxOf(startedAt, dutySince),
            now = now,
            lunchGrace = inLunchGrace(now),
        )
        val ruledOpen = current.filter { it.reason in Reasons.RULED }.map { it.reason }.toSet()
        val ruledNext = StatusRules.evaluate(ruledOpen, inputs)
        val kept = current.filter { it.forced || it.reason !in Reasons.RULED || it.reason in ruledNext }
        val keptNames = kept.map { it.reason }.toSet()
        return kept + (ruledNext - keptNames).map { StatusStore.ActiveReason(it, now, false) }
    }

    /**
     * 열린 사유 이름이 바뀌었으면 [next]를 저장하고 상태 보고를 outbox에 넣는다.
     * SOS를 열거나 닫을 때(9단계)는 보고 번호 [eventId]를 SOS 기록과 맞추고, 작업자 취소면 [sosCancelled]를 실어 보내며,
     * 바뀐 SOS 기록 [sos]를 사유·보고와 같은 트랜잭션으로 저장한다.
     */
    private fun commitIfChanged(
        userId: Long,
        current: List<StatusStore.ActiveReason>,
        next: List<StatusStore.ActiveReason>,
        now: Long,
        eventId: String = UUID.randomUUID().toString(),
        sosCancelled: Boolean = false,
        sos: SosRecord? = null,
        alert: StatusStore.AlertResolution? = null,
    ) {
        if (current.map { it.reason to it.forced }.toSet() == next.map { it.reason to it.forced }.toSet()) return
        val before = current.map { it.reason }.toSet()
        val after = next.map { it.reason }.toSet()
        if (before == after) {
            // 강제 표시만 바뀌었다(규칙으로 열린 사유를 디버그로 다시 연 경우). 서버에 보낼 변화가 없으므로 저장만 한다.
            StatusStore.replaceReasons(appContext, userId, next, report = null, now = now)
            return
        }
        val body = JSONObject()
            .put("status", if (after.isEmpty()) "NORMAL" else "WARNING")
            .put("reasons", JSONArray(next.map { it.reason }))
            .put("changedAt", iso(now))
            .put("clientEventId", eventId)
        // 취소 표시는 작업자가 취소 버튼을 누른 보고에만 싣는다. 서버는 표시 없이 SOS가 빠진 보고를 취소로 보지 않는다.
        if (sosCancelled) body.put("sosCancelled", true)
        StatusStore.replaceReasons(appContext, userId, next, StatusStore.OutboxItem("PUT", PATH_STATUS, body.toString()), now, sos, alert)
        VitalsLog.write(appContext, "status ${body.getString("status")} reasons=$after (was $before)")
        flushOutbox()
        // 생체 이상 사유가 열리거나 닫히면 워치 홈 '확인 필요'도 맞춘다(C-15).
        syncWatchCheck(userId, refresh = false)
    }

    // 하트비트로 받은 마지막 생체 이상 알림의 (보고 번호, 서버 상태). 워치 '확인 필요'(C-15)를 정하는 데 쓴다.
    private var lastVitalServer: Pair<String?, String?>? = null

    // 워치가 마지막으로 받은 것이 확인된 '확인 필요' 값. 처음(null)이거나 바뀌면 보낸다. 전송에 성공했을 때만 바꿔, 실패하면
    // 다음 주기(1분)에 다시 보낸다(PR #191 리뷰: 끄기 전송이 실패하면 워치에 최대 3분 남던 문제).
    private var watchCheckSent: Boolean? = null

    // '확인 필요' 전송 차례 번호. 늦게 온 전송 결과가 그 뒤에 보낸 값이나 로그아웃 정리를 덮어쓰지 않게 한다.
    private var watchCheckSeq = 0

    /**
     * 워치 홈 '확인 필요'(C-15, 2026-11-26)를 지금 상태에 맞춘다. 값이 바뀌었을 때 보내고, [refresh]이면(1분마다 [heartbeatIfDue])
     * 켜져 있는 동안 다시 보낸다(워치는 3분 넘게 소식이 없으면 스스로 끔, 메시지 유실 대비). 다시 보내기는 서버 하트비트가
     * 성공했는지와 상관없다. 작업장 통신이 끊겨도 관리자가 확인하기 전에 워치 표시가 꺼지지 않게 하려는 것이다(PR #191 리뷰).
     * 이 객체의 스레드에서 부른다.
     */
    private fun syncWatchCheck(userId: Long, refresh: Boolean) {
        if (currentUserId() != userId) return
        val vital = StatusStore.reasons(appContext, userId).firstOrNull { it.reason == Reasons.VITAL_ANOMALY }
        val latest = StatusStore.latestSentAlertKey(appContext, userId)
        // 서버 상태는 이 폰이 마지막으로 보낸 알림의 것만 믿는다. 아직 모르면 null(확인 전으로 봄).
        val server = lastVitalServer?.takeIf { it.first != null && it.first == latest }?.second
        val pending = CancelRules.watchCheckPending(vital != null, vital?.forced == true, server)
        if (pending == watchCheckSent && !(pending && refresh)) return
        val seq = ++watchCheckSeq
        WatchAlerts.sendCheckState(appContext, pending) { ok ->
            // 결과는 다른 스레드에서 오므로 이 객체의 스레드로 넘긴다. 이 전송이 마지막 것이고 성공했을 때만 기억한다.
            handler.post { if (ok && seq == watchCheckSeq) watchCheckSent = pending }
        }
    }

    /**
     * 하트비트 시각이 됐으면 보낸다. 워치 연결 여부는 연결 끊김 사유와 같은 60초 기준이다. 7단계부터 워치 배터리 %·충전 여부와
     * 그 값을 받은 시각, 마지막 워치 수신 시각을 싣는다(아직 받지 못한 값은 빼서 서버가 앞 값을 두게 한다). 동의가 없어
     * 워치 데이터를 받지 않는 동안에도 보낸다. 다시 동의했는지 이 응답으로 알기 때문이다.
     * 근무 밖에는 워치 값을 싣지 않는다(2026-11-25). 워치가 보내지 않는 때라 '연결 끊김'이 아니라 '정보 없음'으로 보이게 한다.
     */
    private fun heartbeatIfDue() {
        if (!running) return
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatAt < HEARTBEAT_MS) return
        val userId = currentUserId() ?: return
        lastHeartbeatAt = now
        // 워치 '확인 필요'(C-15)는 하트비트 응답을 기다리지 않고 1분마다 맞춘다. 통신이 끊겨도 켜진 표시를 다시 보내고,
        // 못 보낸 끄기도 다시 보낸다(PR #191 리뷰). 서버 상태는 마지막으로 받은 값을 쓴다.
        guarded("watch check") { syncWatchCheck(userId, refresh = true) }
        val received = WatchVitals.lastReceivedAt
        val connected = received != null && now - received < StatusRules.DISCONNECTED_AFTER_MS
        loadPhase(userId)
        val onDuty = phase.onDuty
        val body = JSONObject()
        if (onDuty) body.put("watchConnected", connected)
        val battery = WatchVitals.batteryPercent
        val batteryAt = WatchVitals.batteryReceivedAt
        if (onDuty && battery != null && batteryAt != null) {
            body.put("watchBattery", battery.coerceIn(0, 100))
                .put("watchCharging", WatchVitals.charging == true)
                .put("watchBatteryAt", iso(batteryAt))
        }
        if (onDuty && received != null) body.put("watchLastReceivedAt", iso(received))
        // 서버가 폰 시각을 서버 시계로 고치도록 이 하트비트를 보낸 폰 시각을 함께 보낸다(PR #51 리뷰 8).
        body.put("sentAt", iso(now))
        network.execute {
            val reply = guardedCall { sender.call(userId, "POST", PATH_HEARTBEAT, body.toString()) }
            // 서버가 받지 않은 것(DROPPED)·세션 없음은 통신 문제가 아니라 다시 연결됐다고 바로 보내지 않는다.
            if (reply.result == SendResult.SENT) heartbeatFailed = false
            if (reply.result == SendResult.RETRY) heartbeatFailed = true
            if (reply.result != SendResult.SENT) {
                Log.d(TAG, "heartbeat ${reply.result}")
                return@execute
            }
            // 7단계 서버만 consentAgreed를 준다. 없으면(옛 서버) 동의 값을 건드리지 않는다.
            val data = reply.data()
            if (data != null && data.has("consentAgreed")) {
                val agreed = data.optBoolean("consentAgreed")
                handler.post { guarded("server consent") { applyServerConsent(userId, agreed, "heartbeat", now) } }
            }
            // 11단계 서버는 마지막 생체 이상 알림 상태를 싣는다. FCM(VITAL_RESOLVED)을 놓쳐도 1분 안에 대응 완료를 따라잡는다.
            val vital = data?.optJSONObject("vital")
            if (vital != null) {
                val eventId = vital.optString("clientEventId").ifEmpty { null }
                val status = vital.optString("alertStatus").ifEmpty { null }
                handler.post { guarded("heartbeat vital") { applyServerVital(userId, eventId, status, "heartbeat") } }
            }
            // 9단계 서버는 이 작업자의 마지막 SOS 상태를 싣는다. FCM(확인·해제)을 놓쳐도 1분 안에 따라잡는다.
            val sos = data?.optJSONObject("sos")
            if (sos != null) {
                val eventId = sos.optString("clientEventId").ifEmpty { null }
                val status = sos.optString("alertStatus").ifEmpty { null }
                handler.post { guarded("heartbeat sos") { applyServerSos(userId, eventId, status, "heartbeat") } }
            }
        }
    }

    /**
     * 서버의 동의 값 [agreed]로 네이티브 동의 값을 맞춘다. 거짓이 되면 [WorkerSession.accepts]가 바로 워치 데이터 저장·ACK를
     * 멈추고(워치는 보관했다가 다시 동의하면 다시 보냄), 작업자에게 다시 동의 알림을 띄운다. 참으로 돌아오면 알림을 지운다.
     * 그 사이 모은 데이터는 지우지 않는다(앞 동의가 유효할 때 모은 것, guide.md "다시 동의 전의 틈" 4).
     */
    private fun applyServerConsent(userId: Long, agreed: Boolean, source: String, askedAt: Long) {
        // 남아 있는 철회가 있으면 먼저 처리한다. 지우기로 이어졌으면 동의 값도 거기서 바꾸고 '다시 동의' 알림은 띄우지 않는다.
        if (followUpWithdraw(userId, agreed, askedAt) { }) return
        val consent = ConsentWithdraw.effectiveConsent(appContext, userId, agreed, askedAt)
        if (!WorkerSession.updateConsent(appContext, userId, consent)) return
        VitalsLog.write(appContext, "consent -> $agreed ($source)")
        if (agreed) {
            ConsentNotice.cancel(appContext)
        } else if (!ConsentNotice.show(appContext)) {
            VitalsLog.write(appContext, "consent notice not shown: notification permission missing")
        }
    }

    /**
     * 동의 철회(14단계, step-plan 14단계 "동의 철회"). 되면 null, 안 되면 작업자에게 보일 문구를 [callback]으로 준다.
     * [callback]은 이 객체의 스레드나 전송 스레드에서 불린다.
     *
     * 1. 근무 중이거나 SOS가 열려 있으면 하지 않는다(서버도 근무 중이면 409로 막는다).
     * 2. 미뤄 둔 보고(근무 종료 등)를 먼저 보낸다. 보고가 남아 있으면 서버가 아직 근무 중으로 알 수 있어 하지 않는다.
     * 3. 요청 표시([ConsentWithdraw.Stage.REQUESTED])를 남기고 서버에 철회를 보낸다. 응답을 받지 못하면 표시를 남겨, 다음에 서버가
     *    알려 준 동의 값으로 정한다([followUpWithdraw]).
     * 4. 서버가 받으면 그 표시와 철회 시각을 남기고 [finishWithdraw]가 폰 동의를 거짓으로 두고 생체 데이터를 지운다.
     */
    fun withdrawConsent(context: Context, callback: (String?) -> Unit) {
        appContext = context.applicationContext
        handler.post {
            try {
                startWithdraw(callback)
            } catch (e: Exception) {
                Log.w(TAG, "withdraw failed", e)
                callback("철회하지 못했어요: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** [withdrawConsent]의 1~3. 이 객체의 스레드에서 부른다. */
    private fun startWithdraw(callback: (String?) -> Unit) {
        val userId = currentUserId() ?: return callback(ConsentWithdraw.TEXT_NOT_WORKER)
        // 서버는 이미 철회했고 지우기만 남았으면 서버를 다시 부르지 않고 마저 지운다.
        if (ConsentWithdraw.pendingOf(appContext, userId)?.stage == ConsentWithdraw.Stage.SERVER_DONE) return finishWithdraw(userId, callback)
        loadPhase(userId)
        if (phase.onDuty) return callback(ConsentWithdraw.TEXT_ON_DUTY)
        if (StatusStore.reasons(appContext, userId).any { it.reason == Reasons.SOS }) return callback(ConsentWithdraw.TEXT_SOS_OPEN)
        VitalsLog.write(appContext, "consent withdraw requested")
        // 미뤄 둔 보고를 지금 보내게 한다. 전송 스레드가 하나라 아래 철회 요청은 그 보고들을 보낸 뒤에 실행된다.
        StatusStore.retryOutboxNow(appContext)
        flushOutbox()
        network.execute {
            try {
                if (StatusStore.outboxCount(appContext, userId) > 0) {
                    VitalsLog.write(appContext, "consent withdraw stopped: outbox not empty")
                    callback(ConsentWithdraw.TEXT_OUTBOX)
                    return@execute
                }
                ConsentWithdraw.markRequested(appContext, userId, System.currentTimeMillis())
                val reply = guardedCall { sender.call(userId, "POST", ConsentWithdraw.PATH, null) }
                when (ConsentWithdraw.afterReply(reply)) {
                    ConsentWithdraw.Step.WIPE -> {
                        ConsentWithdraw.markServerDone(appContext, userId, System.currentTimeMillis())
                        handler.post { finishWithdraw(userId, callback) }
                        return@execute
                    }
                    // 서버가 분명히 거절했다. 폰 데이터는 그대로 두고 그만둔다(작업자가 다시 누른다).
                    ConsentWithdraw.Step.CLEAR -> ConsentWithdraw.clearPending(appContext)
                    // 서버가 받았는지 모른다. 표시를 남겨 서버가 알려 줄 동의 값으로 정한다.
                    ConsentWithdraw.Step.KEEP -> Unit
                }
                VitalsLog.write(appContext, "consent withdraw failed: ${reply.result} ${reply.status}")
                callback(ConsentWithdraw.failureText(reply))
            } catch (e: Exception) {
                Log.w(TAG, "withdraw send failed", e)
                callback(ConsentWithdraw.TEXT_CHECKING)
            }
        }
    }

    /**
     * 서버가 철회를 받았다. 폰 동의를 거짓으로 두고(워치 데이터 저장·ACK가 바로 멈춤) 생체 데이터를 지운다. 이 객체의 스레드에서 부른다.
     *
     * - `status.db`: `local_alerts`·`work_events`·`daily_surveys`·`pvt_results`를 지우고 근무 종료 하나를 남긴다. 근무 단계가
     *   근무 종료가 되어 워치에 센서 없는 일정을 보낸다(근무 전으로 돌아가면 센서가 다시 켜짐, [StatusStore.wipeWorkerData]).
     * - `vitals.db`의 원시 측정값, 수집 기록 라벨, 화면의 최신 값.
     * - `analysis.db`와 메모리의 분석기([AnalysisRunner.forget], 분석기 스레드에서).
     * - 마지막으로 폰 동작 기록 파일. 분석기가 지우는 동안 쓴 줄까지 지우려고 맨 뒤에 한다.
     *
     * 부르기 전에 [ConsentWithdraw.markServerDone]을 남겨 둔다. 지우다 실패하면 그 표시가 남아 앱을 열 때·상태 엔진이 켜질 때·동의 값을
     * 받을 때·다시 동의하기 전에 다시 한다. 이미 지우는 중이면 그 결과를 함께 받는다. 다시 동의하기 전에 지우기를 끝내므로
     * ([finishPendingWithdraw]) 근무 중일 수 없지만, 근무 중이면 지금 근무의 기록까지 지우게 되므로 하지 않는다(안전장치).
     */
    private fun finishWithdraw(userId: Long, callback: (String?) -> Unit) {
        val waiting = finishing
        if (waiting != null) {
            waiting += callback
            return
        }
        loadPhase(userId)
        if (phase.onDuty) return callback(ConsentWithdraw.TEXT_ON_DUTY)
        val callbacks = mutableListOf(callback)
        finishing = callbacks
        val done: (String?) -> Unit = { problem ->
            finishing = null
            callbacks.forEach { it(problem) }
        }
        try {
            val now = System.currentTimeMillis()
            WorkerSession.updateConsent(appContext, userId, false)
            // 서버 동의가 풀렸다는 '다시 동의' 알림은 작업자가 스스로 철회했으므로 띄우지 않는다.
            ConsentNotice.cancel(appContext)
            StatusStore.wipeWorkerData(appContext, userId, now)
            // 근무 기록을 다시 읽는다. 근무 단계가 근무 종료가 되고, 수집 여부가 바뀌었으면 워치에 일정을 다시 보낸다.
            loadedUserId = null
            loadPhase(userId)
            VitalsStore.wipe(appContext)
            CollectLabelStore.wipe(appContext)
            WatchVitals.clear()
        } catch (e: Exception) {
            Log.w(TAG, "withdraw wipe failed", e)
            VitalsLog.write(appContext, "consent withdrawn, wipe failed: ${e.javaClass.simpleName}")
            done(ConsentWithdraw.TEXT_WIPE_FAILED)
            return
        }
        AnalysisRunner.forget(appContext, userId) { error ->
            handler.post {
                VitalsLog.clear(appContext)
                if (error != null) {
                    VitalsLog.write(appContext, "consent withdrawn, analysis wipe failed: ${error.javaClass.simpleName}")
                    done(ConsentWithdraw.TEXT_WIPE_FAILED)
                } else {
                    ConsentWithdraw.clearPending(appContext)
                    VitalsLog.write(appContext, "consent withdrawn: phone data wiped")
                    done(null)
                }
            }
        }
    }

    /**
     * 서버는 철회했는데 지우기를 마치지 못한 것이 있으면 마저 지우고 결과를 [callback]으로 준다(없거나 다 지웠으면 null, 아니면 문구).
     * 앱을 열 때(동의 화면이라 수신 서비스가 꺼져 있어도)와 다시 동의하기 전에 화면이 부른다. 서버가 철회했는지 아직 모르면
     * 지우지 않고 [ConsentWithdraw.TEXT_CHECKING]을 준다. 다시 동의한 뒤 늦게 지우면 새로 동의한 뒤의 값까지 지우기 때문이다(PR #145 리뷰).
     */
    fun finishPendingWithdraw(context: Context, callback: (String?) -> Unit) {
        appContext = context.applicationContext
        handler.post {
            try {
                finishPendingWithdraw(callback)
            } catch (e: Exception) {
                Log.w(TAG, "finish withdraw failed", e)
                callback(ConsentWithdraw.TEXT_WIPE_FAILED)
            }
        }
    }

    /** 위 함수의 본문. 지금 로그인한 계정의 것만 하고 서버를 부르지 않는다. 이 객체의 스레드에서 부른다. */
    private fun finishPendingWithdraw(callback: (String?) -> Unit) {
        val userId = currentUserId() ?: return callback(null)
        when (ConsentWithdraw.pendingOf(appContext, userId)?.stage) {
            null -> callback(null)
            ConsentWithdraw.Stage.REQUESTED -> callback(ConsentWithdraw.TEXT_CHECKING)
            ConsentWithdraw.Stage.SERVER_DONE -> {
                VitalsLog.write(appContext, "resuming consent withdraw wipe")
                finishWithdraw(userId, callback)
            }
        }
    }

    /**
     * 화면이 알려 준 동의 값과 등록 워치를 저장하고 남아 있는 철회를 처리한 뒤 [done]을 부른다. [askedAt]은 동의 값을 서버에 물은
     * 시각이고, 서버에 묻지 않은 복사본이면 null이다([ConsentWithdraw.onServerConsent]). [userId]가 null이면 저장한 값을 지운다(로그아웃).
     * 저장과 지우기가 부른 순서대로 되게 모두 이 객체의 스레드에서 한다.
     */
    fun setWorkerSession(context: Context, userId: Long?, consent: Boolean, nodeId: String?, askedAt: Long?, done: () -> Unit) {
        appContext = context.applicationContext
        handler.post {
            try {
                if (userId == null) {
                    WorkerSession.clear(appContext)
                    return@post done()
                }
                val effective = ConsentWithdraw.effectiveConsent(appContext, userId, consent, askedAt)
                WorkerSession.set(appContext, userId, effective, nodeId)
                // 앱에서 다시 동의했으면 다시 동의 알림(7단계)을 지운다.
                if (effective) ConsentNotice.cancel(appContext)
                if (currentUserId() == userId && followUpWithdraw(userId, consent, askedAt, done)) return@post
            } catch (e: Exception) {
                Log.w(TAG, "set worker session failed", e)
            }
            done()
        }
    }

    /**
     * 남아 있는 철회를 동의 값 [agreed]로 처리한다([ConsentWithdraw.onServerConsent]). 지우기를 시작했으면 참이고, 끝나면 [done]을 부른다.
     * 근무 중이면 지우지 않고 거짓이다. 이 객체의 스레드에서 부른다.
     */
    private fun followUpWithdraw(userId: Long, agreed: Boolean, askedAt: Long?, done: () -> Unit): Boolean {
        val pending = ConsentWithdraw.pendingOf(appContext, userId) ?: return false
        when (ConsentWithdraw.onServerConsent(pending, agreed, askedAt)) {
            ConsentWithdraw.Step.KEEP -> return false
            ConsentWithdraw.Step.CLEAR -> {
                ConsentWithdraw.clearPending(appContext)
                VitalsLog.write(appContext, "consent withdraw not applied by server, request cleared")
                return false
            }
            ConsentWithdraw.Step.WIPE -> {
                loadPhase(userId)
                if (phase.onDuty) return false
                if (pending.stage == ConsentWithdraw.Stage.REQUESTED) {
                    VitalsLog.write(appContext, "server had withdrawn consent (reply lost), wiping")
                    ConsentWithdraw.markServerDone(appContext, userId, System.currentTimeMillis())
                }
                finishWithdraw(userId) { problem ->
                    VitalsLog.write(appContext, "followed up consent withdraw: ${problem ?: "done"}")
                    done()
                }
                return true
            }
        }
    }

    /**
     * [startedAt]에 시작한 근무 시작 보고가 동의 없음(403 CONSENT_REQUIRED)으로 거절됐다. 서버는 근무 전이므로 폰도 근무 전으로
     * 되돌린다: `work_events`에 되돌린 기록을 남기고, 근무 중에만 여는 사유(배터리·미착용·연결 끊김)를 닫는다. 동의 값도 거짓으로
     * 바꾼다. 폰의 지금 근무가 그 근무일 때만 되돌린다(PR #51 리뷰 2): 그사이 근무를 끝냈거나 새 근무를 시작했으면 단계는 그대로
     * 둔다. 이 객체의 스레드에서 부른다.
     */
    private fun onWorkStartRejected(userId: Long, startedAt: Long, askedAt: Long) {
        applyServerConsent(userId, false, "work start 403", askedAt)
        if (currentUserId() != userId) return
        loadPhase(userId)
        if (!phase.onDuty || StatusStore.lastWorkStartAt(appContext, userId) != startedAt) {
            VitalsLog.write(appContext, "rejected work start is not the current shift, phase kept")
            return
        }
        val now = System.currentTimeMillis()
        val wasCollecting = phase.collecting
        StatusStore.addWorkEvents(appContext, userId, listOf(WorkEventType.WORK_START_REJECTED), now, report = null)
        phase = WorkPhase.BEFORE_WORK
        phaseSince = now
        dutySince = 0L
        VitalsLog.write(appContext, "work start rejected by server (consent required) -> BEFORE_WORK")
        val current = StatusStore.reasons(appContext, userId)
        commitIfChanged(userId, current, applyRules(current.filter { it.reason !in Reasons.CLOSED_AT_WORK_END }, now), now)
        if (wasCollecting != phase.collecting) WatchVitals.resendSchedule()
    }

    /**
     * 전송 스레드에서 지금 로그인한 계정의 outbox를 넣은 순서대로 보낸다. 맨 앞 행이 실패하면 뒤 행을 보내지 않고
     * 기다린다(순서 보장). 다른 계정의 행은 그 계정이 다시 로그인하면 보낸다. 이미 예약돼 있으면 다시 예약하지 않는다.
     */
    private fun flushOutbox() {
        if (!this::appContext.isInitialized || !flushQueued.compareAndSet(false, true)) return
        network.execute {
            flushQueued.set(false)
            guarded("flush") {
                val userId = currentUserId() ?: return@guarded
                var retriedSent = false
                var anySent = false
                while (true) {
                    val row = StatusStore.firstOutbox(appContext, userId) ?: break
                    val now = System.currentTimeMillis()
                    if (row.nextAttemptAt > now) break
                    val reply = guardedCall { sender.call(row.userId, row.method, row.path, row.body) }
                    val result = reply.result
                    lastSend = "${row.path} $result"
                    when (result) {
                        SendResult.SENT -> {
                            // 재시도 끝에 보냈으면 남긴다. 통신 복구 뒤 얼마 만에 서버에 닿았는지 이 기록으로 잰다.
                            if (row.attempts > 0) VitalsLog.write(appContext, "outbox sent ${row.path} after ${row.attempts} retries")
                            StatusStore.deleteOutbox(appContext, row.id)
                            anySent = true
                            if (row.attempts > 0) retriedSent = true
                            // SOS를 연 보고가 서버에 닿았으면 작업자 화면을 '서버 접수'로 바꾼다(9단계).
                            if (row.path == PATH_STATUS) {
                                val body = row.body
                                handler.post { guarded("sos received") { markSosReceived(row.userId, body) } }
                            }
                        }
                        SendResult.DROPPED -> {
                            // 서버가 받지 않을 요청(400·403·404 등)이다. 기록만 남기고 버려 뒤 보고가 막히지 않게 한다.
                            VitalsLog.write(appContext, "outbox dropped ${row.path} id=${row.id} status=${reply.status}")
                            StatusStore.deleteOutbox(appContext, row.id)
                            // 동의 없음으로 거절됐다(7단계). 서버는 근무를 여는 보고만 이렇게 거절한다(PR #51 리뷰 1).
                            if (row.path == PATH_PHASE && reply.status == 403 && reply.code() == CONSENT_REQUIRED) {
                                val startedAt = StatusRules.workStartAtOf(row.body)
                                if (startedAt != null) {
                                    // 거절된 근무에 속한 휴게·종료 보고만, 다음 행을 보내기 전에 이 스레드에서 지운다.
                                    // 그 뒤 새로 시작한 근무의 보고는 남긴다(PR #51 리뷰 2).
                                    val later = StatusStore.outboxAfter(appContext, row.userId, PATH_PHASE, row.id)
                                    val ids = StatusRules.reportsOfRejectedShift(later.map { it.first to StatusRules.workEventOf(it.second) })
                                    StatusStore.deleteOutboxIds(appContext, ids)
                                    VitalsLog.write(appContext, "consent required: dropped ${ids.size} reports of the rejected shift")
                                    handler.post { guarded("work start rejected") { onWorkStartRejected(row.userId, startedAt, now) } }
                                } else {
                                    // 근무 시작이 아닌 보고(옛 서버)면 근무는 되돌리지 않고 다시 동의만 안내한다.
                                    handler.post { guarded("consent required") { applyServerConsent(row.userId, false, "phase 403", now) } }
                                }
                            }
                        }
                        SendResult.RETRY -> {
                            val attempts = row.attempts + 1
                            StatusStore.deferOutbox(appContext, row.id, attempts, now + StatusRules.retryDelayMs(attempts))
                            break
                        }
                        // 세션이 없거나 그사이 다른 계정으로 바뀌었다. 행은 남겨 둔다.
                        SendResult.NO_SESSION -> break
                    }
                }
                // 끊겼다 다시 연결됐으면 다음 하트비트를 기다리지 않고 바로 보낸다(이슈 #173). 하트비트는 이 스레드의 큐에서
                // 방금 보낸 보고 뒤에 간다.
                if (anySent && StatusRules.heartbeatAfterOutbox(retriedSent, heartbeatFailed)) {
                    handler.post {
                        guarded("reconnect heartbeat") {
                            VitalsLog.write(appContext, "reconnect heartbeat (retried=$retriedSent heartbeatFailed=$heartbeatFailed)")
                            lastHeartbeatAt = 0L
                            heartbeatIfDue()
                        }
                    }
                }
            }
        }
    }

    /**
     * 작업자가 SOS를 누르거나([open] 참) 취소했다(9단계). 결과를 [callback]으로 준다(되면 null, 안 되면 문구).
     *
     * - 열기: SOS 사유를 열고 그 보고를 outbox 맨 뒤에 넣어 바로 보낸다. 근무 중(휴게·점심 포함)에만 열 수 있다
     *   ([SosRules.canOpen], 2026-11-26. 서버는 근무 단계를 보지 않으므로 폰이 막는다). 이미 열려 있으면 다시 보내지 않고
     *   근무 밖이어도 성공으로 답한다(워치가 진행 중인 SOS를 다시 받게). 그다음 위치를 찾아 따로 보낸다.
     * - 취소: SOS 사유를 닫고 취소 표시(`sosCancelled`)를 실어 보낸다. 관리자가 먼저 대응 완료했으면 서버가 취소를 받지 않는다
     *   (먼저 닫은 쪽이 남음). 관리자에게는 서버가 '작업자가 취소함'을 보낸다.
     */
    fun sosAction(context: Context, open: Boolean, callback: (SosRefusal?) -> Unit) {
        appContext = context.applicationContext
        handler.post {
            val refusal = try {
                if (open) openSos() else cancelSos()?.let { SosRefusal(it) }
            } catch (e: Exception) {
                Log.w(TAG, "sos action failed", e)
                SosRefusal("기록하지 못했습니다: ${e.message ?: e.javaClass.simpleName}")
            }
            callback(refusal)
        }
    }

    /** SOS를 연다. 이 객체의 스레드에서 부른다. */
    private fun openSos(): SosRefusal? {
        val userId = currentUserId() ?: return SosRefusal("작업자로 로그인되어 있지 않습니다")
        loadPhase(userId)
        val now = System.currentTimeMillis()
        val current = StatusStore.reasons(appContext, userId)
        if (current.any { it.reason == Reasons.SOS }) return null
        if (!SosRules.canOpen(phase)) {
            VitalsLog.write(appContext, "sos rejected: phase=$phase")
            return SosRefusal.OFF_DUTY
        }
        val eventId = UUID.randomUUID().toString()
        val record = SosRecord(eventId, now, SosStage.SENDING, SosLocation.LOCATING, now)
        commitIfChanged(
            userId, current, current + StatusStore.ActiveReason(Reasons.SOS, now, false), now,
            eventId = eventId, sos = record,
        )
        VitalsLog.write(appContext, "sos opened")
        // SOS 2차: 작업자 폰 알람(최대 60초)과 워치 진행 상태.
        SosNotice.showAlarm(appContext)
        handler.removeCallbacks(sosAlarmTimeout)
        handler.postDelayed(sosAlarmTimeout, SosNotice.ALARM_MAX_MS)
        syncSosToWatch(userId)
        SosLocator.locate(appContext) { location ->
            handler.post { guarded("sos location") { onSosLocation(userId, eventId, location?.latitude, location?.longitude) } }
        }
        return null
    }

    /** SOS를 취소한다. 이 객체의 스레드에서 부른다. */
    private fun cancelSos(): String? {
        val userId = currentUserId() ?: return "작업자로 로그인되어 있지 않습니다"
        loadPhase(userId)
        val now = System.currentTimeMillis()
        val current = StatusStore.reasons(appContext, userId)
        if (current.none { it.reason == Reasons.SOS }) return "진행 중인 SOS가 없습니다"
        val record = StatusStore.sos(appContext, userId)
        commitIfChanged(
            userId, current, current.filter { it.reason != Reasons.SOS }, now,
            sosCancelled = true,
            sos = record?.copy(stage = SosStage.CANCELLED, changedAt = now),
        )
        VitalsLog.write(appContext, "sos cancelled by worker")
        SosNotice.stopAlarm(appContext)
        syncSosToWatch(userId)
        return null
    }

    // SOS 2차: 작업자 알람을 최대 시간 뒤 멈춘다(알림은 시스템이 지우고, 여기서는 음량을 되돌림).
    private val sosAlarmTimeout = Runnable { guarded("sos alarm timeout") { SosNotice.stopAlarm(appContext) } }

    /** 이 계정의 마지막 SOS를 워치에 보낸다(SOS 2차). 이 객체의 스레드에서 부른다. */
    private fun syncSosToWatch(userId: Long) {
        val record = StatusStore.sos(appContext, userId) ?: return
        WatchSos.sendState(appContext, record)
    }

    /**
     * 지금 SOS 상태를 워치에 다시 보낸다(워치가 요청을 다시 보냈을 때, [WatchSos]). SOS가 없으면 아무 일도 없다.
     * [eventId]를 주면 마지막 SOS가 그 SOS일 때만 보낸다(PR #139 리뷰: 다시 온 요청에 끝난 다른 SOS를 보내지 않게).
     */
    fun pushSosToWatch(context: Context, eventId: String? = null) {
        appContext = context.applicationContext
        handler.post {
            guarded("sos to watch") {
                val userId = currentUserId() ?: return@guarded
                val record = StatusStore.sos(appContext, userId) ?: return@guarded
                if (eventId == null || record.clientEventId == eventId) WatchSos.sendState(appContext, record)
            }
        }
    }

    /** 이 계정의 마지막 SOS 번호. 없거나 작업자로 로그인해 있지 않으면 null이다. [sosAction] 결과를 받은 뒤 [WatchSos]가 부른다. */
    fun currentSosEventId(context: Context): String? {
        appContext = context.applicationContext
        val userId = currentUserId() ?: return null
        return StatusStore.sos(appContext, userId)?.clientEventId
    }

    /**
     * SOS [eventId]의 위치를 찾았다(못 찾았으면 둘 다 null). 그 SOS가 아직 이 계정의 마지막 SOS면 위치 보고를 outbox에 넣는다.
     * 그사이 취소·해제됐어도 보낸다(관리자가 처리 기록에서 어디서 눌렀는지 본다). 서버는 처음 온 위치만 남긴다.
     */
    private fun onSosLocation(userId: Long, eventId: String, latitude: Double?, longitude: Double?) {
        val record = StatusStore.sos(appContext, userId)?.takeIf { it.clientEventId == eventId } ?: return
        val now = System.currentTimeMillis()
        if (latitude == null || longitude == null || !SosRules.validLocation(latitude, longitude)) {
            StatusStore.saveSos(appContext, userId, record.copy(location = SosLocation.UNAVAILABLE))
            VitalsLog.write(appContext, "sos location unavailable")
            syncSosToWatch(userId)
            return
        }
        val report = StatusStore.OutboxItem("PUT", PATH_SOS_LOCATION, SosRules.locationBody(eventId, latitude, longitude))
        StatusStore.saveSosLocation(appContext, userId, record.copy(location = SosLocation.QUEUED), report, now)
        VitalsLog.write(appContext, "sos location queued")
        syncSosToWatch(userId)
        flushOutbox()
    }

    /**
     * 위치를 보내지 못한 마지막 SOS의 위치를 다시 찾는다(9단계). 위치 권한을 나중에 허용했거나 위치 서비스를 켠 뒤 SOS 화면에서
     * 부른다. 이미 위치를 보냈거나 찾는 중이면 아무것도 하지 않는다. 결과를 [callback]으로 준다(되면 null, 안 되면 문구).
     */
    fun retrySosLocation(context: Context, callback: (String?) -> Unit) {
        appContext = context.applicationContext
        handler.post {
            val error = try {
                val userId = currentUserId() ?: throw IllegalStateException("작업자로 로그인되어 있지 않습니다")
                val record = StatusStore.sos(appContext, userId) ?: throw IllegalStateException("보낸 SOS가 없습니다")
                val now = System.currentTimeMillis()
                // '찾는 중'에 멈춘 것(찾는 사이 앱이 죽음)도 다시 찾는다(PR #66 리뷰 2).
                if (SosRules.effectiveLocation(record, now) == SosLocation.UNAVAILABLE) {
                    // 변경 시각도 지금으로 바꿔, 이번 찾기가 끝나기 전에 '멈춤'으로 보지 않게 한다.
                    StatusStore.saveSos(appContext, userId, record.copy(location = SosLocation.LOCATING, changedAt = now))
                    val eventId = record.clientEventId
                    SosLocator.locate(appContext) { location ->
                        handler.post { guarded("sos location") { onSosLocation(userId, eventId, location?.latitude, location?.longitude) } }
                    }
                }
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            callback(error)
        }
    }

    /** SOS를 연 보고 [body]가 서버에 닿았으면 '서버 접수'로 바꾼다. 이 객체의 스레드에서 부른다. */
    private fun markSosReceived(userId: Long, body: String) {
        val record = StatusStore.sos(appContext, userId) ?: return
        if (!SosRules.opensRecord(body, record)) return
        StatusStore.saveSos(appContext, userId, record.copy(stage = SosStage.RECEIVED, changedAt = System.currentTimeMillis()))
        VitalsLog.write(appContext, "sos received by server")
        syncSosToWatch(userId)
    }

    /**
     * 작업자 폰으로 온 SOS 확인·해제 푸시(9단계). [SafeShiftMessagingService]가 FCM 작업 스레드에서 부르고, 처리는 이 객체의
     * 스레드에서 한다. 작업자로 로그인해 있지 않으면(로그아웃 뒤 늦게 온 푸시) 무시한다.
     */
    fun onSosPush(context: Context, push: SosPush) {
        appContext = context.applicationContext
        handler.post {
            guarded("sos push") {
                val userId = currentUserId() ?: return@guarded
                val status = if (push.resolved) SosRules.SERVER_RESOLVED else SosRules.SERVER_ACKNOWLEDGED
                applyServerSos(userId, push.clientEventId, status, "push")
            }
        }
    }

    /**
     * 서버의 SOS 상태 [status]를 이 계정의 마지막 SOS에 반영한다(푸시·하트비트 공통). 다른 SOS면 무시한다([SosRules.onServer]).
     * 관리자 확인·해제를 처음 반영할 때만 작업자 알림을 띄워, 푸시와 하트비트가 겹쳐도 한 번만 울린다. 이 객체의 스레드에서 부른다.
     */
    private fun applyServerSos(userId: Long, eventId: String?, status: String?, source: String) {
        if (currentUserId() != userId) return
        val record = StatusStore.sos(appContext, userId) ?: return
        val now = System.currentTimeMillis()
        when (SosRules.onServer(record, eventId, status)) {
            SosServerAction.NONE -> return
            SosServerAction.MARK_RECEIVED ->
                StatusStore.saveSos(appContext, userId, record.copy(stage = SosStage.RECEIVED, changedAt = now))
            SosServerAction.MARK_ACKNOWLEDGED -> {
                StatusStore.saveSos(appContext, userId, record.copy(stage = SosStage.ACKNOWLEDGED, changedAt = now))
                SosNotice.showAcknowledged(appContext)
            }
            // 관리자 대응 완료. 폰이 먼저 '취소함'으로 적었어도 서버가 취소를 받지 않았으면 여기서 '대응 완료'로 바로잡는다.
            SosServerAction.CLOSE_RESOLVED -> {
                loadPhase(userId)
                val resolved = record.copy(stage = SosStage.RESOLVED, changedAt = now)
                val current = StatusStore.reasons(appContext, userId)
                if (current.any { it.reason == Reasons.SOS }) {
                    // 취소가 아니므로 표시 없이 닫는다. 서버 알림은 이미 대응 완료라 그대로 남는다.
                    commitIfChanged(userId, current, current.filter { it.reason != Reasons.SOS }, now, sos = resolved)
                } else {
                    StatusStore.saveSos(appContext, userId, resolved)
                }
                SosNotice.showResolved(appContext)
            }
        }
        VitalsLog.write(appContext, "sos server $status ($source)")
        syncSosToWatch(userId)
    }

    // ---------------------------------------------------------------- 11단계: 생체 이상 10초 취소

    /** 취소가 온 곳. `local_alerts.cancel_source`에 남는다. */
    const val CANCEL_FROM_WATCH = "WATCH"
    const val CANCEL_FROM_PHONE = "PHONE"
    const val CANCEL_FROM_DEBUG = "DEBUG"

    // '도움이 필요해요'를 누른 곳(C-11). 로그에만 남긴다.
    const val HELP_FROM_WATCH = "WATCH"
    const val HELP_FROM_PHONE = "PHONE"

    /** 후보를 만든 곳: 디버그. 13단계 분석기는 RECOVERY·MIN_SAFETY·PULSE_LOSS를 쓴다(AnalysisRules.AlertItem.source). */
    const val SOURCE_DEBUG = "DEBUG"

    // 워치에 보낼 알림 문구.
    private const val ANOMALY_TEXT = "생체 신호 이상이 감지됐습니다"

    /**
     * 생체 이상 후보를 알린다. 알릴 수 없으면([CancelRules.raiseBlock]) 이유를, 알렸으면 null을 [callback]으로 준다.
     * [onRaised]는 알렸을 때 알림 번호를 받는다(디버그 반복 시험이 취소를 보낼 때 씀). [evidence]는 판정 근거 JSON이다.
     */
    fun raiseAnomalyCandidate(
        context: Context,
        source: String,
        evidence: String?,
        baselineVersion: String?,
        skipCooldown: Boolean,
        callback: (String?) -> Unit,
        onRaised: (String) -> Unit = {},
    ) {
        appContext = context.applicationContext
        handler.post {
            val error = try {
                raiseNow(source, evidence, baselineVersion, skipCooldown, onRaised)
            } catch (e: Exception) {
                Log.w(TAG, "raise anomaly failed", e)
                "기록하지 못했습니다: ${e.message ?: e.javaClass.simpleName}"
            }
            callback(error)
        }
    }

    /** 후보를 대기로 적고 워치에 보내고 타이머를 건다. 이 객체의 스레드에서 부른다. */
    private fun raiseNow(
        source: String,
        evidence: String?,
        baselineVersion: String?,
        skipCooldown: Boolean,
        onRaised: (String) -> Unit,
    ): String? {
        val userId = currentUserId() ?: return "작업자로 로그인되어 있지 않습니다"
        loadPhase(userId)
        val now = System.currentTimeMillis()
        val block = CancelRules.raiseBlock(
            onDuty = phase.onDuty,
            pending = StatusStore.pendingAlerts(appContext).any { it.userId == userId },
            reasonOpen = StatusStore.reasons(appContext, userId).any { it.reason == Reasons.VITAL_ANOMALY },
            lastCancelledAt = StatusStore.lastCancelledAt(appContext, userId, Reasons.VITAL_ANOMALY),
            now = now,
            skipCooldown = skipCooldown,
        )
        if (block != null) {
            VitalsLog.write(appContext, "anomaly candidate skipped: $block")
            return block
        }
        val key = UUID.randomUUID().toString()
        val deadlineAt = now + CancelRules.DEADLINE_MS
        StatusStore.addAlert(appContext, userId, key, Reasons.VITAL_ANOMALY, source, evidence, baselineVersion, now, deadlineAt)
        scheduleAlertTimers(key, now, now + CancelRules.ACK_WAIT_MS, deadlineAt)
        Log.i(TAG, "ALERT_RAISED key=$key source=$source wall=$now")
        VitalsLog.write(appContext, "anomaly alert raised $key ($source)")
        // 마감은 시각이 아니라 남은 ms로 보낸다(워치와 폰 시계가 다를 수 있음, guide.md "워치·폰 메시지").
        val body = JSONObject()
            .put("alertId", key)
            .put("reason", Reasons.VITAL_ANOMALY)
            .put("text", ANOMALY_TEXT)
            .put("remainMs", CancelRules.DEADLINE_MS)
            .toString()
        WatchLink.sendToNearbyWatch(appContext, WatchAlerts.PATH_SHOW, body) { ok ->
            handler.post {
                guarded("alert sent") {
                    if (ok) {
                        StatusStore.markAlert(appContext, key, "watch_sent", 1L)
                    } else {
                        // 워치에 보내지 못했다(연결 끊김). ack를 기다리지 않고 바로 폰에 띄운다.
                        Log.i(TAG, "ALERT_WATCH_SEND_FAILED key=$key")
                        promptOnPhone(key)
                    }
                }
            }
        }
        onRaised(key)
        return null
    }

    /** 알림 [key]의 ack 확인(2초)과 마감 타이머를 건다. 알림 번호를 토큰으로 써서 끝나면 한꺼번에 지운다. */
    private fun scheduleAlertTimers(key: String, now: Long, ackCheckAt: Long, deadlineAt: Long) {
        val base = android.os.SystemClock.uptimeMillis()
        handler.postAtTime({ guarded("alert ack check") { onAckCheck(key) } }, key, base + (ackCheckAt - now).coerceAtLeast(0L))
        handler.postAtTime({ guarded("alert deadline") { onAlertDeadline(key) } }, key, base + CancelRules.remainingMs(deadlineAt, now))
    }

    /** 2초가 지났는데 워치 ack가 없으면 폰에 취소 화면을 띄운다. */
    private fun onAckCheck(key: String) {
        val alert = StatusStore.alert(appContext, key) ?: return
        if (CancelRules.needsPhonePrompt(alert.state, alert.watchAckAt != null, alert.phonePromptAt != null)) {
            Log.i(TAG, "ALERT_NO_ACK key=$key")
            promptOnPhone(key)
        }
    }

    /** 폰 취소 화면을 띄우고 그 시각을 남긴다. 대기 중이 아니거나 이미 띄웠으면 아무 일도 없다. */
    private fun promptOnPhone(key: String) {
        val alert = StatusStore.alert(appContext, key) ?: return
        if (alert.state != CancelRules.State.PENDING || alert.phonePromptAt != null) return
        StatusStore.markAlert(appContext, key, "phone_prompt_at", System.currentTimeMillis())
        val shown = CancelNotice.show(appContext, key, alert.deadlineAt)
        VitalsLog.write(appContext, "anomaly alert $key phone prompt shown=$shown")
    }

    /** 마감 타이머. 아직 대기 중이면 관리자에게 보낸다. 폰 시계가 조금 빨리 깨웠으면 남은 만큼 다시 기다린다. */
    private fun onAlertDeadline(key: String) {
        val alert = StatusStore.alert(appContext, key) ?: return
        if (!CancelRules.sendsAtDeadline(alert.state)) return
        val now = System.currentTimeMillis()
        if (now < alert.deadlineAt) {
            handler.postAtTime(
                { guarded("alert deadline") { onAlertDeadline(key) } }, key,
                android.os.SystemClock.uptimeMillis() + CancelRules.remainingMs(alert.deadlineAt, now),
            )
            return
        }
        sendToManager(alert, now)
    }

    /**
     * 대기 중인 알림 [alert]을 관리자에게 보낸다: VITAL_ANOMALY 사유를 열고(보고 번호 = 알림 번호) 알림 상태를 SENT로 같은
     * 트랜잭션에서 바꾼다. 사유가 이미 열려 있으면(디버그로 강제로 연 경우) 새 보고 없이 상태만 바꾼다. 워치·폰 화면에 '전송됨'을 알린다.
     */
    private fun sendToManager(alert: StatusStore.LocalAlert, now: Long) {
        handler.removeCallbacksAndMessages(alert.key)
        val resolution = StatusStore.AlertResolution(alert.key, CancelRules.State.SENT, now, null)
        val current = StatusStore.reasons(appContext, alert.userId)
        if (current.any { it.reason == Reasons.VITAL_ANOMALY }) {
            // 사유가 이미 열려 있으면 서버에 보낼 변화가 없어 상태만 SENT로 바꾼다. 후보는 사유가 열려 있으면 만들지 않으므로
            // (CancelRules.raiseBlock) 대기 중에 디버그로 사유를 강제로 연 경우에만 생긴다. 워치에는 그대로 '전송됨'이 뜬다(PR #83 리뷰).
            StatusStore.resolveAlertOnly(appContext, resolution)
        } else {
            commitIfChanged(
                alert.userId, current, current + StatusStore.ActiveReason(Reasons.VITAL_ANOMALY, now, false), now,
                eventId = alert.key, alert = resolution,
            )
        }
        Log.i(TAG, "ALERT_RESOLVED key=${alert.key} state=SENT afterMs=${now - alert.createdAt} wall=$now")
        VitalsLog.write(appContext, "anomaly alert ${alert.key} sent to manager")
        finishAlert(alert.key, CancelRules.DismissResult.SENT)
    }

    /** 워치와 폰 화면에 알림 [key]가 끝났다고 알린다([result]: CANCELLED·SENT). */
    private fun finishAlert(key: String, result: String) {
        WatchAlerts.sendDismiss(appContext, key, result)
        CancelNotice.close(appContext, key, result)
    }

    /**
     * 워치·폰 화면·디버그에서 온 취소. 결과(CANCELLED·SENT, 모르는 알림이면 UNKNOWN)를 [callback]으로 준다.
     * 마감 전이면 취소로 남기고 서버에 보내지 않는다. 마감이 지났으면(이미 보냈거나 마감 처리가 아직 안 돔) 보내고 '이미 전송됨'이다.
     */
    fun cancelAnomalyAlert(context: Context, key: String, source: String, callback: ((String) -> Unit)?) {
        appContext = context.applicationContext
        handler.post {
            var result = UNKNOWN
            guarded("cancel anomaly") { result = cancelNow(key, source) }
            callback?.invoke(result)
        }
    }

    // 모르는 알림 번호(관리자 워치 '확인'이 작업자 경로로 들어온 경우 등)의 취소 결과.
    private const val UNKNOWN = "UNKNOWN"

    /**
     * 워치·폰 화면의 '도움이 필요해요'(C-11, 2026-11-26 팀 결정). 10초 마감을 기다리지 않고 바로 관리자에게 보낸다. 결과
     * (SENT·CANCELLED, 만료된 알림이면 EXPIRED, 모르는 알림이면 UNKNOWN)를 [callback]으로 준다. 보내는 방법은 마감과 같다([sendToManager]).
     */
    fun helpAnomalyAlert(context: Context, key: String, source: String, callback: ((String) -> Unit)?) {
        appContext = context.applicationContext
        handler.post {
            var result = UNKNOWN
            guarded("help anomaly") { result = helpNow(key, source) }
            callback?.invoke(result)
        }
    }

    /** '도움이 필요해요' 처리. 이 객체의 스레드에서 부른다. */
    private fun helpNow(key: String, source: String): String {
        val alert = StatusStore.alert(appContext, key) ?: return UNKNOWN
        val now = System.currentTimeMillis()
        val outcome = CancelRules.onHelp(alert.state)
        Log.i(TAG, "ALERT_HELP key=$key source=$source outcome=$outcome afterMs=${now - alert.createdAt}")
        return when (outcome) {
            CancelRules.HelpOutcome.SEND_NOW -> {
                VitalsLog.write(appContext, "anomaly alert $key help pressed ($source) after ${now - alert.createdAt}ms")
                sendToManager(alert, now)
                CancelRules.DismissResult.SENT
            }
            CancelRules.HelpOutcome.ALREADY_SENT -> {
                finishAlert(key, CancelRules.DismissResult.SENT)
                CancelRules.DismissResult.SENT
            }
            CancelRules.HelpOutcome.ALREADY_CANCELLED -> {
                finishAlert(key, CancelRules.DismissResult.CANCELLED)
                CancelRules.DismissResult.CANCELLED
            }
            CancelRules.HelpOutcome.EXPIRED -> {
                // 만료된 알림([expireAlert])은 보내지도 취소하지도 않았으므로 결과 없이 닫는다(워치는 화면만 닫음).
                // 폰 화면은 EXPIRED를 받아 보내지 못했다고 알린다(PR #191 리뷰).
                VitalsLog.write(appContext, "anomaly alert $key help pressed ($source) but already expired")
                WatchAlerts.sendDismiss(appContext, key)
                CancelNotice.close(appContext, key, CancelRules.State.EXPIRED.name)
                CancelRules.State.EXPIRED.name
            }
        }
    }

    /** 취소 처리. 이 객체의 스레드에서 부른다. */
    private fun cancelNow(key: String, source: String): String {
        val alert = StatusStore.alert(appContext, key) ?: return UNKNOWN
        val now = System.currentTimeMillis()
        val outcome = CancelRules.onCancel(alert.state, alert.deadlineAt, now)
        Log.i(TAG, "ALERT_CANCEL key=$key source=$source outcome=$outcome afterMs=${now - alert.createdAt}")
        return when (outcome) {
            CancelRules.CancelOutcome.CANCEL -> {
                handler.removeCallbacksAndMessages(key)
                StatusStore.resolveAlertOnly(
                    appContext, StatusStore.AlertResolution(key, CancelRules.State.CANCELLED_BY_WORKER, now, source),
                )
                Log.i(TAG, "ALERT_RESOLVED key=$key state=CANCELLED_BY_WORKER afterMs=${now - alert.createdAt} wall=$now")
                VitalsLog.write(appContext, "anomaly alert $key cancelled by worker ($source)")
                finishAlert(key, CancelRules.DismissResult.CANCELLED)
                CancelRules.DismissResult.CANCELLED
            }
            CancelRules.CancelOutcome.SEND_THEN_LATE -> {
                // 마감 처리가 아직 돌지 않았어도 마감은 지났다. 통보를 먼저 남기고 늦은 취소로 기록한다.
                sendToManager(alert, now)
                StatusStore.markAlert(appContext, key, "late_cancel_at", now)
                CancelRules.DismissResult.SENT
            }
            CancelRules.CancelOutcome.LATE -> {
                StatusStore.markAlert(appContext, key, "late_cancel_at", now)
                finishAlert(key, CancelRules.DismissResult.SENT)
                CancelRules.DismissResult.SENT
            }
            CancelRules.CancelOutcome.ALREADY_CANCELLED -> {
                // 워치가 닫기를 못 받아 취소를 다시 보냈다. 닫기만 다시 보낸다.
                finishAlert(key, CancelRules.DismissResult.CANCELLED)
                CancelRules.DismissResult.CANCELLED
            }
        }
    }

    /** 작업자 폰으로 온 생체 이상 대응 완료 푸시(11단계). 보고 번호 [clientEventId]가 이 폰이 보낸 알림이면 사유를 닫는다. */
    fun onVitalResolvedPush(context: Context, clientEventId: String) {
        appContext = context.applicationContext
        handler.post {
            guarded("vital push") {
                val userId = currentUserId() ?: return@guarded
                applyServerVital(userId, clientEventId, "RESOLVED", "push")
            }
        }
    }

    /**
     * 서버의 생체 이상 알림 상태 [status]를 반영한다(푸시·하트비트 공통, 11단계 PR #83 리뷰 1). 관리자가 대응 완료한 알림이 이 폰이
     * 마지막으로 보낸 알림이고 사유가 열려 있으면 VITAL_ANOMALY를 닫아 보고한다([CancelRules.closesVital]). 닫은 뒤에는 사유가 없어
     * 푸시와 하트비트가 겹쳐도 한 번만 닫는다. 이 객체의 스레드에서 부른다.
     */
    private fun applyServerVital(userId: Long, eventId: String?, status: String?, source: String) {
        if (currentUserId() != userId) return
        // 워치 '확인 필요'(C-15)를 위해 서버 상태를 기억하고, 바뀌었으면 바로 맞춘다. 켜진 동안 다시 보내기는 [heartbeatIfDue]가 한다.
        lastVitalServer = eventId to status
        syncWatchCheck(userId, refresh = false)
        val current = StatusStore.reasons(appContext, userId)
        val open = current.firstOrNull { it.reason == Reasons.VITAL_ANOMALY }
        val latest = StatusStore.latestSentAlertKey(appContext, userId)
        if (!CancelRules.closesVital(status, eventId, open != null, open?.forced == true, latest)) return
        loadPhase(userId)
        val now = System.currentTimeMillis()
        commitIfChanged(userId, current, current.filter { it.reason != Reasons.VITAL_ANOMALY }, now)
        Log.i(TAG, "VITAL_CLOSED key=$eventId source=$source wall=$now")
        VitalsLog.write(appContext, "vital anomaly closed by manager resolve ($source)")
    }

    /** 워치가 알림 [key]를 띄웠다(ack). 받은 시각을 남겨 폰 화면을 띄우지 않게 한다. */
    fun onAlertAck(context: Context, key: String) {
        appContext = context.applicationContext
        handler.post { guarded("alert ack") { StatusStore.markAlert(appContext, key, "watch_ack_at", System.currentTimeMillis()) } }
    }

    /**
     * 앱이 다시 떴을 때 대기 중인 알림을 이어 처리한다. 지금 로그인한 계정의 알림이고 근무 중일 때만 이어 처리한다(PR #83 리뷰 2):
     * 마감이 지났으면 바로 보내고, 아니면 폰 화면을 띄우고 마감을 다시 건다. 다른 계정이거나 근무 밖이면(다음 날 아침 등) 만료한다.
     */
    private fun recoverAlerts() {
        val now = System.currentTimeMillis()
        val userId = currentUserId()
        if (userId != null) loadPhase(userId)
        StatusStore.pendingAlerts(appContext).forEach { alert ->
            if (!CancelRules.recoverKeeps(alert.userId == userId, phase.onDuty)) {
                expireAlert(alert, now, "recovered off duty or other account")
            } else if (now >= alert.deadlineAt) {
                VitalsLog.write(appContext, "anomaly alert ${alert.key} recovered after deadline")
                sendToManager(alert, now)
            } else {
                // ack 확인을 바로 돌려, 워치가 띄웠다는 기록이 없으면 폰에도 띄운다.
                scheduleAlertTimers(alert.key, now, now, alert.deadlineAt)
            }
        }
    }

    /** 디버그 화면용 최근 생체 이상 알림 [limit]개(새것부터). */
    fun recentAnomalyAlerts(context: Context, limit: Int, callback: (List<Map<String, Any?>>) -> Unit) {
        appContext = context.applicationContext
        handler.post {
            val rows = try {
                val userId = currentUserId()
                if (userId == null) emptyList() else StatusStore.recentAlerts(appContext, userId, limit).map {
                    mapOf(
                        "key" to it.key,
                        "source" to it.source,
                        "createdAt" to it.createdAt,
                        "deadlineAt" to it.deadlineAt,
                        "watchSent" to it.watchSent,
                        "watchAckAt" to it.watchAckAt,
                        "phonePromptAt" to it.phonePromptAt,
                        "state" to it.state.name,
                        "resolvedAt" to it.resolvedAt,
                        "cancelSource" to it.cancelSource,
                        "lateCancelAt" to it.lateCancelAt,
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "recent alerts failed", e)
                emptyList()
            }
            callback(rows)
        }
    }

    /** 화면에 보여 줄 마지막 SOS. 없으면 null이다. 키는 lib/common/watch/watch_link.dart `SosInfo`와 같다. */
    private fun sosMap(userId: Long): Map<String, Any?>? {
        val record = StatusStore.sos(appContext, userId) ?: return null
        return mapOf(
            "clientEventId" to record.clientEventId,
            "openedAt" to record.openedAt,
            "stage" to record.stage.name,
            // 찾는 사이 앱이 죽어 '찾는 중'이 남았으면 '위치 없음'으로 보여 '위치 다시 보내기'를 누를 수 있게 한다(PR #66 리뷰 2).
            "location" to SosRules.effectiveLocation(record, System.currentTimeMillis()).name,
            "changedAt" to record.changedAt,
            // 아직 보내지 못한 SOS 보고의 실패 횟수. 0보다 크면 화면이 전송 실패를 크게 알린다.
            "sendAttempts" to if (record.stage == SosStage.SENDING) {
                StatusStore.outboxAttempts(appContext, userId, PATH_STATUS, record.clientEventId)
            } else {
                null
            },
        )
    }


    /** [userId] 계정의 근무 단계를 아직 읽지 않았으면 마지막 근무 기록에서 읽는다. */
    private fun loadPhase(userId: Long) {
        if (loadedUserId == userId) return
        val last = StatusStore.lastWorkEvent(appContext, userId)
        val wasCollecting = phase.collecting
        phase = StatusRules.phaseOf(last?.first)
        phaseSince = last?.second
        dutySince = if (phase.onDuty) last?.second ?: 0L else 0L
        lastPlannedAt = null
        loadedUserId = userId
        // 계정이나 앱이 다시 켜져 근무 중 여부가 앞 값과 다르면 워치 일정을 다시 보낸다.
        if (wasCollecting != phase.collecting) WatchVitals.resendSchedule()
    }

    /** 지금 로그인한 작업자 계정 번호. 로그인하지 않았거나 관리자면 null이다. */
    private fun currentUserId(): Long? =
        AuthSession.get(appContext).current()?.takeIf { it.role == WatchService.WORKER_ROLE }?.userId

    /** 서버로 보낼 시각(ISO-8601, UTC). */
    private fun iso(millis: Long): String = Instant.ofEpochMilli(millis).toString()

    /** 서버 호출 중 예상하지 못한 예외도 재시도로 본다. */
    private fun guardedCall(call: () -> SendReply): SendReply = try {
        call()
    } catch (e: Exception) {
        Log.w(TAG, "send failed", e)
        SendReply(SendResult.RETRY)
    }

    /** 예외 하나가 주기 작업을 멈추지 않게 기록만 하고 넘긴다. */
    private inline fun guarded(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "$name failed", e)
        }
    }
}
