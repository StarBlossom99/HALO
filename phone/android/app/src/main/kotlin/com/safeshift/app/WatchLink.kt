package com.safeshift.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable

/**
 * 폰에서 워치와 메시지를 주고받는 네이티브 담당 객체.
 *
 * - 연결 확인: PING을 보내고 PONG을 기다려 워치 상태를 판정한다.
 * - 왕복 시간 측정: 테스트 메시지를 보내고 회신까지 걸린 시간을 잰다.
 * - 측정 일정 전송: 워치에 측정·휴식 일정을 보낸다.
 * - 생체 신호 메시지는 [WatchVitals]로 넘긴다.
 *
 * 메시지 수신은 매니페스트에 등록한 WearableListenerService가 아니라 실행 중에 붙이는
 * [MessageClient] 리스너로 받는다. 기존 앱이 폰에서 매니페스트 방식을 썼을 때 Play 서비스가
 * 앱을 안정적으로 깨우지 못했기 때문이다.
 */
object WatchLink {
    /**
     * 연결 확인 결과.
     *
     * - NOT_PAIRED: 블루투스로 직접 연결된 워치가 없다. 페어링한 적이 없는 경우와 페어링은
     *   됐지만 지금 닿지 않는 경우를 구분할 수 없어 함께 쓴다.
     * - NOT_RESPONDING: 워치는 연결돼 있지만 PONG이 오지 않았다(워치 측정 꺼짐 등).
     * - REACHABLE: PONG을 받았다. 워치 앱의 측정 서비스가 돌고 있다.
     */
    enum class Reachability { NOT_PAIRED, NOT_RESPONDING, REACHABLE }

    // logcat에서 이 클래스의 로그를 찾을 때 쓰는 태그.
    private const val TAG = "WatchLink"

    // 워치와 주고받는 메시지 경로. 워치의 WatchDataRelay.kt와 문자열이 같아야 하므로 함께 바꾼다.
    private const val PATH_PING = "/psafety/samsung/ping"
    private const val PATH_PONG = "/psafety/samsung/pong"
    private const val PATH_TEST = "/psafety/test"
    private const val PATH_TEST_REPLY = "/psafety/test_reply"
    private const val PATH_SET_SCHEDULE = "/psafety/samsung/set_schedule"
    private const val PATH_SET_INTERVAL = "/psafety/samsung/set_interval"
    // 10단계 하루 시간표(DayPlan.json). 워치 0.1.14부터 받는다(watch_info의 dayPlan).
    private const val PATH_SET_DAY_PLAN = "/psafety/samsung/set_day_plan"

    // 워치에 보내는 측정 일정의 길이. 설계 기본값인 측정 105초 + 휴식 15초다.
    private const val SCHEDULE_MEASURE_MS = 105_000L
    private const val SCHEDULE_REST_MS = 15_000L

    // PONG을 기다리는 최대 시간. 넘기면 NOT_RESPONDING이다.
    private const val PING_TIMEOUT_MS = 5_000L

    // 워치 측정이 켜져 있으면 측정 서비스와 매니페스트 리스너 두 곳이 회신한다.
    // 아무 회신도 없으면 TEST_TIMEOUT_MS에 한 회를 끝내고, 하나가 먼저 오면 나머지 하나를
    // SECOND_REPLY_GRACE_MS만 더 기다린다.
    private const val TEST_TIMEOUT_MS = 10_000L
    private const val SECOND_REPLY_GRACE_MS = 2_000L

    // 테스트 회신을 보낸 쪽 이름. tracking은 측정 서비스, listener는 매니페스트 리스너다.
    private const val RECEIVER_TRACKING = "tracking"
    private const val RECEIVER_LISTENER = "listener"

    /** 왕복 시간 측정 1회의 진행 상태. 보낸 시각과 받은 쪽별 왕복 시간을 모은다. */
    private class TestRound(
        val seq: Int,
        val sentAtMs: Long,
        val callback: (Map<String, Any?>) -> Unit,
    ) {
        // 받은 쪽 이름 → 왕복 시간(ms).
        val roundTripMs = mutableMapOf<String, Long>()

        /** Flutter로 돌려줄 결과. 회신이 없던 쪽의 값은 null이다. */
        fun result(): Map<String, Any?> = mapOf(
            "seq" to seq,
            RECEIVER_TRACKING to roundTripMs[RECEIVER_TRACKING],
            RECEIVER_LISTENER to roundTripMs[RECEIVER_LISTENER],
        )
    }

    // 타임아웃을 메인 스레드에서 처리한다. 메시지 콜백도 메인 스레드라 상태 변수가 꼬이지 않는다.
    private val handler = Handler(Looper.getMainLooper())

    // 리스너를 한 번만 등록하기 위한 표시.
    private var listening = false

    // 리스너에서 알림 회신을 처리할 때 쓰는 앱 컨텍스트. ensureListening에서 넣는다.
    private var appContext: Context? = null

    // 결과를 기다리는 연결 확인의 콜백. 없으면 null이다.
    private var pendingCheck: ((Reachability) -> Unit)? = null

    // 다음 테스트 메시지의 일련번호. 회신이 어느 회의 것인지 구분한다.
    private var nextTestSeq = 1

    // 지금 진행 중인 왕복 측정. 없으면 null이다.
    private var pendingTest: TestRound? = null

    // 시간 안에 응답이 없을 때 실행되는 타임아웃 작업.
    private val pongTimeout = Runnable { finishCheck(Reachability.NOT_RESPONDING) }
    private val testTimeout = Runnable { finishTest() }

    /** 워치에서 온 메시지를 경로에 따라 나눈다. 이번 단계에서 쓰지 않는 경로는 무시한다. */
    private val messageListener = MessageClient.OnMessageReceivedListener { event ->
        Log.d(TAG, "onMessageReceived: path=${event.path} bytes=${event.data.size}")
        when (event.path) {
            PATH_PONG -> finishCheck(Reachability.REACHABLE)
            PATH_TEST_REPLY -> onTestReply(String(event.data, Charsets.UTF_8))
            // SOS 2차: 워치 SOS 요청. 매니페스트 리스너도 받으므로 WatchSos가 한 번만 처리한다.
            WatchSos.PATH_REQUEST -> appContext?.let { WatchSos.onRequest(it, event.data) }
            else -> {
                // 10단계 알림 회신(ack·cancel)은 WatchAlerts가, 나머지는 생체 신호로 넘긴다.
                val context = appContext
                if (context == null || !WatchAlerts.onMessage(context, event.path, event.data)) {
                    WatchVitals.onMessage(event.path, event.sourceNodeId, event.data)
                }
            }
        }
    }

    /** 메시지 리스너를 등록한다. 여러 번 불러도 한 번만 등록한다. */
    fun ensureListening(context: Context) {
        if (listening) return
        listening = true
        appContext = context.applicationContext
        WatchVitals.init(context)
        Wearable.getMessageClient(context.applicationContext).addListener(messageListener)
        Log.i(TAG, "MessageClient listener registered")
    }

    /**
     * 워치 연결 상태를 확인해 [callback]으로 알려 준다.
     *
     * 1. 직접 연결된 기기가 없거나 모든 기기에 PING 전송이 실패하면 NOT_PAIRED다.
     * 2. PING을 보냈으면 [PING_TIMEOUT_MS]까지 PONG을 기다린다. 오면 REACHABLE이고, 안 오면
     *    NOT_RESPONDING이다. 워치는 측정 서비스가 돌 때만 답하므로 측정을 끄면 NOT_RESPONDING이다.
     */
    fun checkReachability(context: Context, callback: (Reachability) -> Unit) {
        val appContext = context.applicationContext
        Wearable.getNodeClient(appContext).connectedNodes
            .addOnSuccessListener { allNodes ->
                // 폰 블루투스를 꺼도 Wi-Fi에 있는 워치는 클라우드 경유로 목록에 남는다. 이때 PING은
                // 접수되지만 블루투스가 돌아와야 답이 오므로, 직접 연결된 기기(isNearby)만 센다.
                val nodes = allNodes.filter { it.isNearby }
                Log.d(TAG, "connected nodes: ${allNodes.map { "${it.id} nearby=${it.isNearby}" }}")
                if (nodes.isEmpty()) {
                    callback(Reachability.NOT_PAIRED)
                    return@addOnSuccessListener
                }
                // 확인은 한 번에 하나만 한다. 이전 확인을 끝내 Flutter 호출이 멈추지 않게 한다.
                finishCheck(Reachability.NOT_RESPONDING)
                pendingCheck = callback
                handler.postDelayed(pongTimeout, PING_TIMEOUT_MS)
                var failedSends = 0
                nodes.forEach { node ->
                    Wearable.getMessageClient(appContext)
                        .sendMessage(node.id, PATH_PING, ByteArray(0))
                        .addOnFailureListener { e ->
                            Log.w(TAG, "ping to ${node.id} failed", e)
                            // 블루투스를 끈 직후에는 기기가 목록에 남아 있어도 전송이 바로
                            // 실패한다(TARGET_NODE_NOT_CONNECTED). PONG이 올 수 없으므로 끝낸다.
                            failedSends++
                            if (failedSends == nodes.size && pendingCheck === callback) {
                                finishCheck(Reachability.NOT_PAIRED)
                            }
                        }
                }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "getConnectedNodes failed", e)
                callback(Reachability.NOT_PAIRED)
            }
    }

    /**
     * 블루투스로 직접 연결된 워치의 노드 id와 이름을 [callback]으로 알려 준다. 없으면 null이다.
     * 워치 등록과 '등록되지 않은 워치' 경고에 쓴다(5단계). 1인 1워치라 여러 대면 첫 번째를 쓴다.
     */
    fun connectedWatch(context: Context, callback: (Map<String, String>?) -> Unit) {
        Wearable.getNodeClient(context.applicationContext).connectedNodes
            .addOnSuccessListener { nodes ->
                val node = nodes.firstOrNull { it.isNearby }
                callback(node?.let { mapOf("nodeId" to it.id, "name" to it.displayName) })
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "getConnectedNodes failed", e)
                callback(null)
            }
    }

    /** 진행 중인 연결 확인을 [result]로 끝내고 타임아웃을 지운다. 진행 중이 아니면 아무 일도 없다. */
    private fun finishCheck(result: Reachability) {
        handler.removeCallbacks(pongTimeout)
        pendingCheck?.invoke(result)
        pendingCheck = null
    }

    /**
     * 테스트 메시지 1개를 보내 받은 쪽별 왕복 시간(ms)을 [callback]으로 알려 준다.
     * 회신이 없던 쪽은 null이다. 폰 시계로만 재므로 폰과 워치의 시각 차이를 보정할 필요가 없다.
     */
    fun sendTest(context: Context, callback: (Map<String, Any?>) -> Unit) {
        val appContext = context.applicationContext
        Wearable.getNodeClient(appContext).connectedNodes
            .addOnSuccessListener { allNodes ->
                // 연결 확인과 같이 직접 연결된 기기(isNearby)에만 보낸다. Wi-Fi 클라우드 경유로 남은 워치까지
                // 보내면 블루투스가 꺼졌을 때 클라우드 경로의 왕복 시간이 섞인다.
                val nodes = allNodes.filter { it.isNearby }
                // 이전 측정이 남아 있으면 끝내고 새 측정을 시작한다.
                finishTest()
                val round = TestRound(nextTestSeq++, SystemClock.elapsedRealtime(), callback)
                pendingTest = round
                // 보낼 기기가 없으면 기다리지 않고 바로 끝낸다.
                handler.postDelayed(testTimeout, if (nodes.isEmpty()) 0L else TEST_TIMEOUT_MS)
                nodes.forEach { node ->
                    Wearable.getMessageClient(appContext)
                        .sendMessage(node.id, PATH_TEST, round.seq.toString().toByteArray(Charsets.UTF_8))
                        .addOnFailureListener { e -> Log.w(TAG, "test message to ${node.id} failed", e) }
                }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "getConnectedNodes failed", e)
                callback(TestRound(nextTestSeq++, 0L, callback).result())
            }
    }

    /**
     * 테스트 회신을 처리해 왕복 시간을 기록한다. 내용은 "<일련번호>,<받은 쪽>"이다.
     * 진행 중인 회의 것이 아니거나 형식이 틀린 회신은 버린다.
     */
    private fun onTestReply(payload: String) {
        val round = pendingTest ?: return
        val parts = payload.split(',')
        val receiver = parts.getOrNull(1) ?: return
        if (parts[0].toIntOrNull() != round.seq) return
        if (receiver != RECEIVER_TRACKING && receiver != RECEIVER_LISTENER) return
        val roundTripMs = SystemClock.elapsedRealtime() - round.sentAtMs
        round.roundTripMs[receiver] = roundTripMs
        Log.i(TAG, "test ${round.seq} $receiver round trip ${roundTripMs}ms")
        handler.removeCallbacks(testTimeout)
        // 두 쪽이 다 왔으면 끝내고, 한 쪽만 왔으면 나머지를 조금 더 기다린다.
        if (round.roundTripMs.size == 2) finishTest() else handler.postDelayed(testTimeout, SECOND_REPLY_GRACE_MS)
    }

    /**
     * 측정 단계 이름이 [measureName]인 운영 일정(측정 105초 + 휴식 15초) JSON을 만든다.
     * EDA는 범위에서 뺐으므로(2026-11-09) 센서 목록에 넣지 않는다. 워치는 목록에 없는 트래커를 열지 않는다.
     */
    private fun scheduleJson(measureName: String): String =
        """{"steps":[""" +
            """{"name":"$measureName","ms":$SCHEDULE_MEASURE_MS,""" +
            """"sensors":["ppg","temp_c","acc","hr"]},""" +
            """{"name":"rest","ms":$SCHEDULE_REST_MS,"sensors":[]}]}"""

    /** CSV 첫 줄에 넣을 운영 일정 요약. 예: `measure 105s / rest 15s` */
    fun scheduleSummary(): String = "measure ${SCHEDULE_MEASURE_MS / 1000}s / rest ${SCHEDULE_REST_MS / 1000}s"

    /**
     * 1단계 측정용. 휴식 단계의 왕복 시간을 재려고 워치에 105초 측정 + 15초 휴식 일정을 보낸다.
     * 워치는 지금과 같은 일정이면 무시하므로, 이름에 시각을 넣어 매번 측정 단계부터 다시 시작시킨다.
     * 전송 성공 여부를 [callback]으로 알려 준다.
     */
    fun sendRestSchedule(context: Context, callback: (Boolean) -> Unit) {
        sendToNearbyWatch(context, PATH_SET_SCHEDULE, scheduleJson("measure-${SystemClock.elapsedRealtime()}"), callback)
    }

    /** 근무 중 하루 시간표 [json]([DayPlan.json])을 워치에 보낸다(10단계 10-6). 같은 근무면 워치가 이어서 돈다. */
    fun sendDayPlan(context: Context, json: String, callback: (Boolean) -> Unit) {
        sendToNearbyWatch(context, PATH_SET_DAY_PLAN, json, callback)
    }

    /**
     * 운영 일정을 워치에 보낸다. 내용이 항상 같아 다시 보내도 워치가 돌던 주기를 처음부터 시작하지 않는다.
     * 전송 성공 여부를 [callback]으로 알려 준다.
     */
    fun sendOperatingSchedule(context: Context, callback: (Boolean) -> Unit) {
        sendToNearbyWatch(context, PATH_SET_SCHEDULE, scheduleJson("measure"), callback)
    }

    /**
     * 근무 종료 뒤 일정. 센서를 하나도 켜지 않는 1분 단계 하나다(2026-11-05 결정, 워치에 측정을 끄는 메시지가 없음).
     * 측정 서비스는 살아 있어 연결 확인·착용 감지·메시지 수신은 이어진다. `sleep`은 근무 시작 일정이 바로 도착하는지
     * 실기기로 재 보기 전까지 켜지 않는다. 전송 성공 여부를 [callback]으로 알려 준다.
     */
    fun sendIdleSchedule(context: Context, callback: (Boolean) -> Unit) {
        sendToNearbyWatch(context, PATH_SET_SCHEDULE, IDLE_SCHEDULE_JSON, callback)
    }

    // 근무 종료 뒤 일정의 JSON과 CSV 첫 줄 요약.
    private const val IDLE_SCHEDULE_JSON = """{"steps":[{"name":"idle","ms":60000,"sensors":[]}]}"""
    const val IDLE_SCHEDULE_SUMMARY = "idle (no sensors, off work)"

    /**
     * 워치에 지금 상태(배터리, 착용, 앱 정보)를 다시 보내 달라고 요청한다. 내용은 워치가 쓰지 않는다.
     * 워치는 이 값들을 바뀔 때만 보내므로, 폰이 켜지거나 다시 연결되면 먼저 물어봐야 한다.
     */
    fun requestWatchState(context: Context) {
        sendToNearbyWatch(context, PATH_SET_INTERVAL, (SCHEDULE_MEASURE_MS + SCHEDULE_REST_MS).toString()) {}
    }

    /** 직접 연결된 워치 하나에 메시지를 보내고 전송 성공 여부를 [callback]으로 알려 준다. */
    fun sendToNearbyWatch(context: Context, path: String, payload: String, callback: (Boolean) -> Unit) {
        val appContext = context.applicationContext
        Wearable.getNodeClient(appContext).connectedNodes
            .addOnSuccessListener { nodes ->
                val node = nodes.firstOrNull { it.isNearby }
                if (node == null) {
                    callback(false)
                    return@addOnSuccessListener
                }
                Wearable.getMessageClient(appContext)
                    .sendMessage(node.id, path, payload.toByteArray(Charsets.UTF_8))
                    .addOnCompleteListener { callback(it.isSuccessful) }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "getConnectedNodes failed", e)
                callback(false)
            }
    }

    /** 진행 중인 왕복 측정을 끝내고 지금까지 받은 결과를 돌려준다. 진행 중이 아니면 아무 일도 없다. */
    private fun finishTest() {
        handler.removeCallbacks(testTimeout)
        val round = pendingTest ?: return
        pendingTest = null
        round.callback(round.result())
    }
}
