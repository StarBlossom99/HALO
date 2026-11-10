package com.safeshift.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 폰 상태 엔진(6단계). 열린 사유 목록으로 상태(NORMAL/WARNING)를 정하고, 사유가 열리거나 닫힐 때마다 서버에 보낸다.
 *
 * - 판정: [TICK_MS]마다, 그리고 워치 메시지를 받을 때마다([poke]) [StatusRules]로 규칙 사유 3개를 다시 정한다.
 * - 근무 버튼: [workAction]이 `work_events`에 시각을 남기고 근무 단계를 서버에 보낸다. 근무 시작·종료면 워치 일정을 바꾼다.
 * - 서버 전송: 바뀐 상태와 근무 단계를 먼저 `outbox`에 저장하고, 전송 스레드가 넣은 순서대로 하나씩 보낸다.
 *   실패하면 간격을 늘려 다시 보낸다. 로그인 세션이 없으면(서버가 refresh 토큰을 거절) 다시 로그인할 때까지 멈춘다.
 * - 하트비트: [HEARTBEAT_MS]마다 보낸다. outbox에 넣지 않는다(마지막 시각만 의미가 있다).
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

    private val thread = HandlerThread("status-engine").apply { start() }
    private val handler = Handler(thread.looper)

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

    // 아래는 이 객체의 스레드에서만 쓴다.
    private var running = false

    // 근무 단계를 읽어 온 계정. 다른 계정으로 로그인하면 다시 읽는다.
    private var loadedUserId: Long? = null
    private var phaseSince: Long? = null

    // 엔진을 켠 시각과 근무를 시작한 시각. 끊김(60초)은 둘 중 늦은 시각부터 센다.
    private var startedAt = 0L
    private var dutySince = 0L
    private var lastHeartbeatAt = 0L

    // 네트워크 복구 알림. 앱 프로세스가 사는 동안 한 번만 등록한다(엔진을 멈춰도 running을 보고 무시한다).
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // 디버그 화면에 보여 줄 마지막 전송 결과.
    @Volatile
    private var lastSend: String? = null

    private val tick = object : Runnable {
        override fun run() {
            // 하나가 실패해도 다음 주기가 예약되도록 먼저 예약한다(WatchService와 같은 이유).
            handler.postDelayed(this, TICK_MS)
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

    /** 판정과 전송을 멈춘다(로그아웃). 열린 사유와 outbox는 계정별로 남겨 같은 계정이 다시 로그인하면 이어 쓴다. */
    fun stop() {
        handler.post {
            running = false
            loadedUserId = null
            handler.removeCallbacks(tick)
            handler.removeCallbacks(evaluate)
        }
    }

    /** 워치 메시지를 받았을 때 바로 다시 판정하게 한다. 메시지가 몰려도 한 번만 판정한다. */
    fun poke() {
        if (!this::appContext.isInitialized) return
        handler.removeCallbacks(evaluate)
        handler.post(evaluate)
    }

    /**
     * 근무 버튼 [action]을 처리하고 결과를 [callback]으로 알려 준다. 할 수 없으면 오류 문구를, 되면 null을 준다.
     * 근무 시작은 수집 동의가 있어야 한다(2026-11-05 결정, 서버도 다시 검사한다).
     */
    fun workAction(context: Context, action: WorkAction, callback: (String?) -> Unit) {
        appContext = context.applicationContext
        handler.post {
            val error = try {
                doWorkAction(action)
            } catch (e: Exception) {
                Log.w(TAG, "work action $action failed", e)
                "기록하지 못했습니다: ${e.message ?: e.javaClass.simpleName}"
            }
            callback(error)
        }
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
                    val dayStart = System.currentTimeMillis() - 24 * 60 * 60_000L
                    mapOf(
                        "loggedIn" to true,
                        "phase" to phase.name,
                        "phaseSince" to phaseSince,
                        "consent" to WorkerSession.consentOf(appContext, userId),
                        "reasons" to StatusStore.reasons(appContext, userId).map {
                            mapOf("reason" to it.reason, "openedAt" to it.openedAt, "forced" to it.forced)
                        },
                        "outboxPending" to StatusStore.outboxCount(appContext, userId),
                        "lastSend" to lastSend,
                        "workEvents" to StatusStore.workEvents(appContext, userId, dayStart),
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "state failed", e)
                mapOf("phase" to phase.name, "reasons" to emptyList<Any>(), "error" to (e.message ?: e.javaClass.simpleName))
            }
            callback(result)
        }
    }

    /** 근무 버튼 처리. 이 객체의 스레드에서 부른다. */
    private fun doWorkAction(action: WorkAction): String? {
        val userId = currentUserId() ?: return "작업자로 로그인되어 있지 않습니다"
        loadPhase(userId)
        if (action == WorkAction.START_WORK && !WorkerSession.consentOf(appContext, userId)) {
            return "수집 동의 후 근무를 시작할 수 있습니다"
        }
        val events = StatusRules.eventsFor(phase, action) ?: return "지금은 할 수 없는 동작입니다"
        val now = System.currentTimeMillis()
        val wasCollecting = phase.collecting
        val nextPhase = events.last().phaseAfter
        val body = JSONObject()
            .put("phase", nextPhase.name)
            .put("changedAt", iso(now))
            .put("clientEventId", UUID.randomUUID().toString())
        StatusStore.addWorkEvents(appContext, userId, events, now, StatusStore.OutboxItem("PUT", PATH_PHASE, body.toString()))
        phase = nextPhase
        phaseSince = now
        if (action == WorkAction.START_WORK) dutySince = now
        VitalsLog.write(appContext, "work $action -> $nextPhase")

        // 근무 종료면 배터리·미착용·연결 끊김 사유를 닫는다. 디버그로 강제로 연 것도 닫는다. 나머지는 규칙대로 다시 정한다.
        val current = StatusStore.reasons(appContext, userId)
        val kept = if (action == WorkAction.END_WORK) current.filter { it.reason !in Reasons.CLOSED_AT_WORK_END } else current
        commitIfChanged(userId, current, applyRules(kept, now), now)

        if (wasCollecting != phase.collecting) WatchVitals.resendSchedule()
        flushOutbox()
        return null
    }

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
        )
        val ruledOpen = current.filter { it.reason in Reasons.RULED }.map { it.reason }.toSet()
        val ruledNext = StatusRules.evaluate(ruledOpen, inputs)
        val kept = current.filter { it.forced || it.reason !in Reasons.RULED || it.reason in ruledNext }
        val keptNames = kept.map { it.reason }.toSet()
        return kept + (ruledNext - keptNames).map { StatusStore.ActiveReason(it, now, false) }
    }

    /** 열린 사유 이름이 바뀌었으면 [next]를 저장하고 상태 보고를 outbox에 넣는다. */
    private fun commitIfChanged(
        userId: Long,
        current: List<StatusStore.ActiveReason>,
        next: List<StatusStore.ActiveReason>,
        now: Long,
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
            .put("clientEventId", UUID.randomUUID().toString())
        StatusStore.replaceReasons(appContext, userId, next, StatusStore.OutboxItem("PUT", PATH_STATUS, body.toString()), now)
        VitalsLog.write(appContext, "status ${body.getString("status")} reasons=$after (was $before)")
        flushOutbox()
    }

    /** 하트비트 시각이 됐으면 보낸다. 워치 연결 여부는 연결 끊김 사유와 같은 60초 기준이다. */
    private fun heartbeatIfDue() {
        if (!running) return
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatAt < HEARTBEAT_MS) return
        val userId = currentUserId() ?: return
        lastHeartbeatAt = now
        val received = WatchVitals.lastReceivedAt
        val connected = received != null && now - received < StatusRules.DISCONNECTED_AFTER_MS
        val body = JSONObject().put("watchConnected", connected).toString()
        network.execute {
            val result = guardedSend { sender.send(userId, "POST", PATH_HEARTBEAT, body) }
            if (result != SendResult.SENT) Log.d(TAG, "heartbeat $result")
        }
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
                while (true) {
                    val row = StatusStore.firstOutbox(appContext, userId) ?: break
                    val now = System.currentTimeMillis()
                    if (row.nextAttemptAt > now) break
                    val result = guardedSend { sender.send(row.userId, row.method, row.path, row.body) }
                    lastSend = "${row.path} $result"
                    when (result) {
                        SendResult.SENT -> {
                            // 재시도 끝에 보냈으면 남긴다. 통신 복구 뒤 얼마 만에 서버에 닿았는지 이 기록으로 잰다.
                            if (row.attempts > 0) VitalsLog.write(appContext, "outbox sent ${row.path} after ${row.attempts} retries")
                            StatusStore.deleteOutbox(appContext, row.id)
                        }
                        SendResult.DROPPED -> {
                            // 서버가 받지 않을 요청(400·403·404 등)이다. 기록만 남기고 버려 뒤 보고가 막히지 않게 한다.
                            VitalsLog.write(appContext, "outbox dropped ${row.path} id=${row.id}")
                            StatusStore.deleteOutbox(appContext, row.id)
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
            }
        }
    }

    /** [userId] 계정의 근무 단계를 아직 읽지 않았으면 마지막 근무 기록에서 읽는다. */
    private fun loadPhase(userId: Long) {
        if (loadedUserId == userId) return
        val last = StatusStore.lastWorkEvent(appContext, userId)
        val wasCollecting = phase.collecting
        phase = StatusRules.phaseOf(last?.first)
        phaseSince = last?.second
        dutySince = if (phase.onDuty) last?.second ?: 0L else 0L
        loadedUserId = userId
        // 앱이 켜진 직후 워치가 먼저 응답하면 읽기 전 기본값(수집)으로 일정을 보냈을 수 있다. 다르면 다시 보낸다.
        if (wasCollecting != phase.collecting) WatchVitals.resendSchedule()
    }

    /** 지금 로그인한 작업자 계정 번호. 로그인하지 않았거나 관리자면 null이다. */
    private fun currentUserId(): Long? =
        AuthSession.get(appContext).current()?.takeIf { it.role == WatchService.WORKER_ROLE }?.userId

    /** 서버로 보낼 시각(ISO-8601, UTC). */
    private fun iso(millis: Long): String = Instant.ofEpochMilli(millis).toString()

    /** 서버 호출 중 예상하지 못한 예외도 재시도로 본다. */
    private fun guardedSend(send: () -> SendResult): SendResult = try {
        send()
    } catch (e: Exception) {
        Log.w(TAG, "send failed", e)
        SendResult.RETRY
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
