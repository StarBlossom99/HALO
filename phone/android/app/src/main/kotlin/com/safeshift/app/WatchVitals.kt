package com.safeshift.app

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import com.google.android.gms.wearable.Wearable
import io.flutter.plugin.common.EventChannel
import org.json.JSONArray
import org.json.JSONObject

/**
 * 워치가 보낸 생체 신호를 받아 신호별 최신값을 메모리에 들고 있는 네이티브 담당 객체.
 *
 * - 청크 수신과 ACK: 워치는 청크를 ACK받을 때까지 다시 보낸다. [ChunkIntake]가 값을 청크 번호와 함께
 *   [VitalsStore]에 저장하고, 저장에 성공한 청크만 ACK한다. 같은 청크는 앱이 다시 켜진 뒤에도 두 번 저장하지 않는다.
 * - 측정 시각 기준: 화면이 꺼져 있으면 묶음이 늦게 오거나 순서가 섞이므로, 수신 시각이 아니라
 *   측정 시각이 가장 늦은 유효 값을 최신값으로 삼는다.
 * - 화면 갱신: 묶음이 몰려도 Flutter로는 [PUBLISH_INTERVAL_MS]에 한 번만 보낸다.
 *
 * JSON 파싱은 전용 스레드에서 한다. PPG 청크가 몰릴 때 메인 스레드가 막히면 ANR이 나기 때문이다.
 */
object WatchVitals {
    // logcat에서 이 클래스의 로그를 찾을 때 쓰는 태그.
    private const val TAG = "WatchVitals"

    // 워치와 주고받는 메시지 경로. 워치의 WatchDataRelay.kt와 문자열이 같아야 하므로 함께 바꾼다.
    private const val PATH_CHUNK = "/psafety/samsung/chunk"
    private const val PATH_ACK = "/psafety/samsung/ack"
    private const val PATH_PPG_RAW = "/psafety/samsung/ppg_raw"
    private const val PATH_ACC = "/psafety/samsung/acc"
    private const val PATH_HR_DEVICE = "/psafety/samsung/hr_device"
    private const val PATH_TEMPERATURE = "/psafety/samsung/temperature"
    // 10단계 10-5: 휴식마다 한 번 재는 SpO2(워치 SamsungHealthSensorManager.Spo2Sample).
    private const val PATH_SPO2 = "/psafety/samsung/spo2"
    private const val PATH_BATTERY = "/psafety/samsung/battery"
    private const val PATH_WEAR = "/psafety/samsung/wear"
    private const val PATH_WATCH_INFO = "/psafety/samsung/watch_info"

    // 유효한 값의 상태 코드. CLAUDE.md "수집 생체 신호" 표를 따른다. IBI는 분석 파트 기준(status 0)이다.
    // HR·온도는 '내 기록' 그래프(MainActivity)도 같은 기준으로 거르므로 앱 안에서 공개한다.
    internal const val HR_STATUS_VALID = 1
    internal const val TEMP_STATUS_VALID = 0
    private const val IBI_STATUS_VALID = 0
    // SpO2 측정 완료 상태(SDK SpO2Set.STATUS 2). 0은 계산 중, 음수는 움직임·신호 약함 등 실패다.
    private const val SPO2_STATUS_VALID = 2

    // 이 범위 밖의 IBI(ms)는 상태 코드가 유효해도 버린다. Analysis/config.yaml의 `ibi`와 같은 값이다.
    private const val IBI_MIN_MS = 300.0
    private const val IBI_MAX_MS = 2_000.0

    // 범위를 벗어난 IBI에 붙이는 상태 코드. SDK가 쓰지 않는 값이며 상태 코드 분포에서 따로 보인다.
    private const val IBI_STATUS_OUT_OF_RANGE = -100

    // 청크를 받은 뒤 이만큼 기다렸다가 ACK를 한 번에 보낸다.
    private const val ACK_DELAY_MS = 300L

    // 근무 구간 캐시를 다시 읽는 간격(ms).
    private const val DUTY_CACHE_MS = 5_000L

    // 일정 전송 하나를 기다리는 최대 시간(ms). 답이 오지 않아도 다음 일정을 보낼 수 있게 한다.
    private const val SCHEDULE_SEND_TIMEOUT_MS = 10_000L

    // Flutter로 최신값을 보내는 최소 간격.
    private const val PUBLISH_INTERVAL_MS = 1_000L

    // 유효한 값 없이 이 시간이 지나야 신호 약함으로 본다. 워치 HR은 정상 착용 중에도 유효·무효가
    // 몇 초 단위로 섞여 들어오므로, 표본 하나로 판단하면 카드가 깜빡인다.
    private const val SIGNAL_HOLD_MS = 30_000L

    /** 신호 하나의 마지막 유효 값과, 유효 여부와 상관없는 마지막 표본의 측정 시각. */
    private class Signal(val validStatus: Int) {
        var value: Double? = null
        var validAt: Long? = null
        var sampleAt: Long? = null

        /** 표본 하나를 반영한다. 늦게 도착한 오래된 표본은 최신값을 덮어쓰지 못한다. */
        fun add(sampleValue: Double, measuredAt: Long, status: Int) {
            val latestValid = validAt
            if (status == validStatus && (latestValid == null || measuredAt >= latestValid)) {
                value = sampleValue
                validAt = measuredAt
            }
            val latestSample = sampleAt
            if (latestSample == null || measuredAt >= latestSample) sampleAt = measuredAt
        }

        /** 마지막 유효 값을 아직 보여 줘도 되는지. */
        val valid: Boolean
            get() {
                val sample = sampleAt ?: return false
                val lastValid = validAt ?: return false
                return sample - lastValid <= SIGNAL_HOLD_MS
            }

        /** 화면에 보여 줄 측정 시각. 신호가 약하면 마지막 표본의 시각이다. */
        val shownAt: Long?
            get() = if (valid) validAt else sampleAt

        /** 저장해 둔 마지막 유효 값을 되살린다(앱이 다시 켜졌을 때). 이미 더 새 값이 있으면 그대로 둔다. */
        fun restore(savedValue: Double, measuredAt: Long) {
            if ((validAt ?: Long.MIN_VALUE) >= measuredAt) return
            value = savedValue
            validAt = measuredAt
            if ((sampleAt ?: Long.MIN_VALUE) < measuredAt) sampleAt = measuredAt
        }

        /** 값을 모두 지운다. */
        fun clear() {
            value = null
            validAt = null
            sampleAt = null
        }
    }

    // 파싱과 상태 변경을 모두 이 스레드에서 하므로 아래 변수에 잠금이 필요 없다.
    private val workerThread = HandlerThread("watch-vitals").apply { start() }
    private val worker = Handler(workerThread.looper)
    private val main = Handler(Looper.getMainLooper())

    private lateinit var appContext: Context

    // Flutter 쪽 수신자. 화면이 없으면 null이고, 메인 스레드에서만 쓴다.
    private var sink: EventChannel.EventSink? = null

    // 청크 저장·재전송 걸러 내기·ACK 판단. 처음 청크를 받을 때 만든다([init] 뒤라 appContext가 있다).
    private val intake by lazy { ChunkIntake(VitalsStore.chunkStore(appContext)) }

    // 워치별로 아직 보내지 않은 ACK 청크 번호.
    private val pendingAcks = mutableMapOf<String, MutableList<Long>>()

    // 디버그 빌드 ACK 시각 기록(14단계 DB 옮기기 시험): 워치별로 아직 보내지 않은 ACK 청크들의 가장 이른·늦은 도착
    // 시각(elapsedRealtime ms). 도착은 수신 스레드가 아니라 메시지를 받은 순간이라, watch-vitals 스레드가
    // 막혀 있던 시간이 대기 시간에 들어간다. 출시 빌드에서는 비어 있다.
    private val pendingAckArrivals = mutableMapOf<String, LongArray>()
    private val ackTiming by lazy {
        (appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    // 근무 종료 뒤 구간([DutyWindows]) 캐시. 청크마다 DB를 읽지 않으려고 [DUTY_CACHE_MS] 동안 쓴다. 근무 시작·종료 직후
    // 몇 초 늦게 반영돼도 DutyWindows.CLOCK_SLACK_MS(1분) 여유 안이라 결과가 같다.
    private var dutyWindows: List<DutyWindows.Window> = emptyList()
    private var dutyWindowsUserId: Long? = null
    private var dutyWindowsAt = 0L

    // 신호별 최신값.
    private val hr = Signal(HR_STATUS_VALID)
    private val temperature = Signal(TEMP_STATUS_VALID)
    private val ibi = Signal(IBI_STATUS_VALID)
    // SpO2는 실시간 신호가 아니라 마지막 성공 값과 그 시각만 보여 준다(10-5).
    private val spo2 = Signal(SPO2_STATUS_VALID)
    // 아래 넷은 상태 엔진(StatusEngine)이 자기 스레드에서 읽으므로 @Volatile이다. 쓰기는 이 객체의 스레드에서만 한다.
    @Volatile
    internal var batteryPercent: Int? = null
        private set

    @Volatile
    internal var charging: Boolean? = null
        private set

    @Volatile
    internal var worn: Boolean? = null
        private set

    // 착용 값을 마지막으로 받은 폰 시각(ms). 근무 밖에는 착용 변화가 오지 않아 옛 값일 수 있으므로 [freshWorn]이 본다.
    @Volatile
    private var wornReceivedAt: Long? = null

    // 폰이 워치 배터리 값을 마지막으로 받은 폰 시각(ms). 하트비트에 배터리 값과 함께 보낸다(7단계, watchBatteryAt).
    @Volatile
    internal var batteryReceivedAt: Long? = null
        private set

    // 워치 데이터를 마지막으로 받은 폰 시각(ms). 엔진은 이 값으로 연결 끊김(60초)을 판정한다.
    @Volatile
    internal var lastReceivedAt: Long? = null
        private set
    private var watchVersion: String? = null

    // 이름을 조회해 저장한 마지막 워치 노드 id. 워치가 바뀌면 다시 조회한다.
    private var knownNodeId: String? = null

    // 다음 기록 때까지 모은 신호별 표본 수. 3단계 완료 기준의 주기 측정에 쓴다.
    private val counts = sortedMapOf<String, Int>()

    // 다음 기록 때까지 모은 신호별 상태 코드 표본 수. 키는 "ppg:0"처럼 신호와 코드를 잇는다.
    private val statusCounts = sortedMapOf<String, Int>()

    // 화면으로 보낼 변경이 예약돼 있는지.
    private var publishScheduled = false

    // 워치 앱이 응답한 뒤 운영 일정을 보냈는지.
    private var scheduleSent = false

    // 일정을 한 번에 하나씩만 보내게 하는 문. 이 객체의 스레드에서만 쓴다.
    private val scheduleGate = WatchSchedule.Gate()

    // 워치가 하루 시간표(set_day_plan)를 아는지. watch_info의 dayPlan(0.1.14+)으로 안다(10단계).
    private var watchDayPlan = false

    private val flushAcks = Runnable { sendAcks() }
    private val publish = Runnable {
        publishScheduled = false
        val snapshot = snapshot()
        main.post { sink?.success(snapshot) }
    }

    /**
     * 앱 컨텍스트를 기억한다. [WatchLink.ensureListening]이 메시지를 받기 전에 부른다.
     * 관리자 폰에서도 불리므로 `vitals.db`를 새로 만들지 않는다(이슈 #157). 앱 버전 기록·SpO2 되살리기는 [startStore]가 한다.
     * 다만 파일이 이미 있으면 열어서, 암호화 전 빌드가 남긴 평문 파일을 역할과 상관없이 옮긴다(PR #159 리뷰).
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        worker.post { guarded("open existing vitals.db") { VitalsStore.openIfPresent(appContext) } }
        // 앱이 켜질 때 지난 0시 알람을 놓쳤어도 바로 지우고(파일이 있을 때만), 다음 0시 알람을 다시 건다(2026-12-01).
        worker.post { guarded("prune expired vitals") { VitalsStore.pruneExpiredIfPresent(appContext) } }
        RetentionAlarm.schedule(appContext)
    }

    /**
     * CSV에 넣을 폰 앱 버전을 남기고 오늘 마지막 SpO2를 되살린다. 파일이 없으면 여기서 `vitals.db`를 만든다. 파일이 이미
     * 있으면 보통 [init]이 먼저 열어 평문 DB를 옮겨 두고(300MB 약 25초, 그동안 이 스레드의 청크 저장·ACK가 기다림), 여기서는
     * 열린 연결을 쓴다. 작업자 수신 서비스([WatchService])가 켜질 때만 부른다.
     */
    fun startStore(context: Context) {
        appContext = context.applicationContext
        worker.post {
            runCatching {
                val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
                VitalsStore.logMeta(appContext, VitalsStore.KEY_APP_VERSION, "${info.versionName}+${info.longVersionCode}")
            }.onFailure { Log.w(TAG, "app version lookup failed", it) }
            // 10-5: SpO2는 휴식 때만 재므로, 앱이 다시 켜져도 오늘 마지막 성공 값을 카드에 다시 보여 준다.
            // 1인 1폰이라 폰 DB에 계정 구분이 없어 오늘 값만 읽는다.
            val todayStart = java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            VitalsStore.lastSpo2Success(appContext, todayStart)?.let { (value, at) ->
                spo2.restore(value, at)
                schedulePublish()
            }
        }
    }

    /** Flutter 수신자를 연결한다. 화면이 다시 켜지면 바로 최신값을 보여 주도록 한 번 보낸다. */
    fun attachSink(eventSink: EventChannel.EventSink) {
        sink = eventSink
        worker.post { schedulePublish() }
    }

    /** Flutter 수신자를 끊는다. 서비스는 화면과 상관없이 계속 받는다. */
    fun detachSink() {
        sink = null
    }

    /**
     * [now] 기준 [StatusRules.WATCH_READY_WITHIN_MS] 안에 받은 착용 값. 더 오래됐으면 null이다. 근무 시작 확인이 근무 밖의 옛 착용
     * 값으로 통과하지 않게 한다(2026-11-25).
     */
    internal fun freshWorn(now: Long): Boolean? {
        val at = wornReceivedAt ?: return null
        return if (now - at <= StatusRules.WATCH_READY_WITHIN_MS) worn else null
    }

    /** 로그아웃하면 이전 작업자의 값이 남지 않게 지운다. */
    fun clear() {
        worker.post {
            hr.clear()
            temperature.clear()
            ibi.clear()
            spo2.clear()
            batteryPercent = null
            charging = null
            batteryReceivedAt = null
            worn = null
            wornReceivedAt = null
            watchVersion = null
            lastReceivedAt = null
            scheduleSent = false
            watchDayPlan = false
            schedulePublish()
        }
    }

    /** 워치 메시지를 전용 스레드로 넘긴다. 잘못된 메시지 하나가 앱을 멈추면 안 되므로 버린다. */
    fun onMessage(path: String, nodeId: String, data: ByteArray) {
        val arrivedAt = android.os.SystemClock.elapsedRealtime()
        worker.post {
            // 동의하지 않았거나 등록되지 않은 워치면 저장도 ACK도 하지 않는다. 워치가 보관했다가 다시 보낸다.
            if (!WorkerSession.accepts(appContext, nodeId)) {
                Log.d(TAG, "ignoring $path from $nodeId: no consent or not the registered watch")
                if (path == PATH_WATCH_INFO) guarded("stop unconsented") { stopUnconsentedWatch(nodeId) }
                return@post
            }
            try {
                if (nodeId != knownNodeId) rememberWatch(nodeId)
                val json = String(data, Charsets.UTF_8)
                if (path == PATH_CHUNK) onChunk(json, nodeId, arrivedAt) else dispatch(path, json)
                schedulePublish()
                // 착용·배터리가 바뀌었거나 끊겼던 연결이 돌아왔을 수 있으므로 상태 엔진이 바로 다시 판정하게 한다.
                StatusEngine.poke()
            } catch (e: Exception) {
                Log.w(TAG, "dropping unparseable message on $path", e)
            }
        }
    }

    /** 지금까지 모은 표본 수를 기록 파일에 쓰고 비운다. [WatchService]가 주기적으로 부른다. */
    fun writeSummary() {
        worker.post {
            VitalsLog.write(
                appContext,
                "summary samples=$counts status=$statusCounts battery=$batteryPercent worn=$worn " +
                    "lastReceivedAt=$lastReceivedAt",
            )
            counts.clear()
            statusCounts.clear()
        }
    }

    /**
     * CSV의 `device_id`로 쓸 워치 이름을 조회해 남긴다. 분석 스크립트가 괄호 안 노드 id로 참가자를 찾으므로
     * `이름 (노드 id)` 형식이다. 이름을 못 찾으면 노드 id만 남긴다.
     */
    private fun rememberWatch(nodeId: String) {
        knownNodeId = nodeId
        Wearable.getNodeClient(appContext).connectedNodes
            .addOnSuccessListener { nodes ->
                val name = nodes.firstOrNull { it.id == nodeId }?.displayName
                worker.post {
                    VitalsStore.logMeta(appContext, VitalsStore.KEY_WATCH_NODE, if (name != null) "$name ($nodeId)" else nodeId)
                }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "watch name lookup failed", e)
                worker.post { VitalsStore.logMeta(appContext, VitalsStore.KEY_WATCH_NODE, nodeId) }
            }
    }

    /**
     * 청크 하나를 처리한다. 이미 저장한 청크(재전송)면 값은 건너뛰고 ACK만 다시 보낸다. 저장에 실패하면 ACK하지
     * 않아 워치가 다시 보내게 한다. 내용이 잘못된 청크는 값 없이 번호만 남기고 ACK한다. 안 그러면 워치가
     * 영원히 다시 보낸다.
     */
    private fun onChunk(json: String, nodeId: String, arrivedAt: Long) {
        val chunk = JSONObject(json)
        val id = chunk.getLong("id")
        val key = chunk.getString("e") + ":" + id
        val stored = intake.receive(
            key,
            parse = { rows -> dispatch(chunk.getString("path"), chunk.get("data").toString(), rows) },
            onParseError = { e -> Log.w(TAG, "dropping unparseable chunk $key", e) },
        )
        if (!stored) {
            VitalsLog.write(appContext, "chunk $key not stored, not acking")
            return
        }
        pendingAcks.getOrPut(nodeId) { mutableListOf() } += id
        if (ackTiming) {
            val span = pendingAckArrivals.getOrPut(nodeId) { longArrayOf(arrivedAt, arrivedAt) }
            span[0] = minOf(span[0], arrivedAt)
            span[1] = maxOf(span[1], arrivedAt)
        }
        worker.removeCallbacks(flushAcks)
        worker.postDelayed(flushAcks, ACK_DELAY_MS)
    }

    /** 모아 둔 ACK를 워치별로 보낸다. 전송에 실패하면 워치가 재전송하므로 다시 시도하지 않는다. */
    private fun sendAcks() {
        val acks = pendingAcks.toMap()
        pendingAcks.clear()
        val arrivals = pendingAckArrivals.toMap()
        pendingAckArrivals.clear()
        acks.forEach { (nodeId, ids) ->
            val sentAt = android.os.SystemClock.elapsedRealtime()
            val task = Wearable.getMessageClient(appContext)
                .sendMessage(nodeId, PATH_ACK, JSONArray(ids).toString().toByteArray())
                .addOnFailureListener { e -> Log.w(TAG, "ack send failed", e) }
            val span = arrivals[nodeId] ?: return@forEach
            // 도착 → ACK 보냄 대기(가장 이른 청크 기준이 최대 대기)와, 보냄 → 전송 완료(Data Layer)를 나눠 적는다.
            // 옮기기 시간은 logcat `PhoneDb ... encrypted in N ms` 줄과 시각으로 맞춘다.
            val line = "ACK_TIMING node=$nodeId n=${ids.size} ids=${ids.min()}..${ids.max()} " +
                "maxWaitMs=${sentAt - span[0]} minWaitMs=${sentAt - span[1]} wall=${System.currentTimeMillis()}"
            task.addOnCompleteListener { t ->
                Log.i(TAG, "$line sendMs=${android.os.SystemClock.elapsedRealtime() - sentAt} ok=${t.isSuccessful}")
            }
        }
    }

    /**
     * 경로에 따라 신호별 처리로 나누고 화면용 최신값을 갱신한다. 저장할 행은 [rows]가 있으면 거기에 모으고
     * (청크: [ChunkIntake]가 청크 번호와 함께 저장), 없으면 바로 저장한다(배터리·착용처럼 청크가 아닌 메시지).
     * 쓰지 않는 경로는 무시한다.
     */
    private fun dispatch(path: String, json: String, rows: MutableList<VitalsStore.Row>? = null) {
        val now = System.currentTimeMillis()
        lastReceivedAt = now
        when (path) {
            PATH_HR_DEVICE -> {
                val samples = JSONArray(json)
                collect(hr, samples, "hr") { it.getDouble("bpm") }
                collectIbi(samples)
                store(samples, rows) { s ->
                    val t = s.getLong("t")
                    listOf(VitalsStore.Row(t, "hr_device", v1 = s.getDouble("bpm"), status = s.getInt("status"))) + ibiRows(s, t)
                }
            }
            PATH_TEMPERATURE -> {
                val samples = JSONArray(json)
                collect(temperature, samples, "temperature") { it.getDouble("objectTemp") }
                store(samples, rows) { s ->
                    listOf(
                        VitalsStore.Row(
                            s.getLong("t"), "temperature",
                            v1 = s.getDouble("objectTemp"), v2 = s.optDouble("ambientTemp").takeUnless { it.isNaN() },
                            status = s.getInt("status"),
                        ),
                    )
                }
            }
            PATH_SPO2 -> {
                val samples = JSONArray(json)
                // 측정 완료(상태 2)이고 값이 있는 것만 성공으로 본다. 실패 표본도 상태와 함께 저장한다.
                for (index in 0 until samples.length()) {
                    val s = samples.getJSONObject(index)
                    val value = s.getInt("spo2")
                    val status = if (value > 0) s.getInt("status") else Int.MIN_VALUE
                    spo2.add(value.toDouble(), s.getLong("t"), status)
                    countStatus("spo2", s.getInt("status"))
                }
                logBatch("spo2", samples)
                store(samples, rows) { s ->
                    listOf(
                        VitalsStore.Row(
                            s.getLong("t"), "spo2",
                            v1 = s.getDouble("spo2"), v2 = s.getDouble("hr"), status = s.getInt("status"),
                        ),
                    )
                }
            }
            PATH_PPG_RAW -> {
                val samples = JSONArray(json)
                countPpg(samples)
                store(samples, rows) { s ->
                    listOf(
                        VitalsStore.Row(
                            s.getLong("t"), "ppg_green",
                            v1 = s.getDouble("green"), status = if (s.has("greenStatus")) s.getInt("greenStatus") else null,
                        ),
                    )
                }
            }
            PATH_ACC -> {
                val samples = JSONArray(json)
                logBatch("acc", samples)
                store(samples, rows) { s ->
                    listOf(VitalsStore.Row(s.getLong("t"), "acc", v1 = s.getDouble("x"), v2 = s.getDouble("y"), v3 = s.getDouble("z")))
                }
            }
            PATH_BATTERY -> {
                val status = JSONObject(json)
                batteryPercent = status.getInt("percent")
                charging = status.optBoolean("charging")
                batteryReceivedAt = now
                val row = VitalsStore.Row(
                    status.optLong("t", now), "battery",
                    v1 = status.getInt("percent").toDouble(), v2 = if (status.optBoolean("charging")) 1.0 else 0.0,
                )
                save(rows, listOf(row))
            }
            PATH_WEAR -> {
                val status = JSONObject(json)
                worn = status.getBoolean("worn")
                wornReceivedAt = now
                val row = VitalsStore.Row(status.optLong("t", now), "wear", v1 = if (status.getBoolean("worn")) 1.0 else 0.0)
                save(rows, listOf(row))
            }
            PATH_WATCH_INFO -> onWatchInfo(JSONObject(json))
            else -> Log.d(TAG, "ignoring $path")
        }
    }

    /** 표본 묶음 [samples]를 [toRows]로 행으로 바꿔 [save]한다. */
    private fun store(samples: JSONArray, rows: MutableList<VitalsStore.Row>?, toRows: (JSONObject) -> List<VitalsStore.Row>) {
        val all = ArrayList<VitalsStore.Row>(samples.length())
        for (index in 0 until samples.length()) all += toRows(samples.getJSONObject(index))
        save(rows, all)
    }

    /**
     * [collected]를 [rows]에 모으거나, [rows]가 없으면(청크가 아닌 메시지) 바로 저장한다.
     * 근무 종료 뒤(OFF_WORK)에 잰 생체 신호는 저장하지 않는다([DutyWindows], 2026-11-18). 근무 전(BEFORE_WORK) 수집은
     * 그대로 저장한다. 동의를 철회하기 전에 잰 값도 저장하지 않는다([ConsentWithdraw.keepAfter], 14단계).
     * 청크는 그래도 ACK되어 워치가 지운다.
     */
    private fun save(rows: MutableList<VitalsStore.Row>?, collected: List<VitalsStore.Row>) {
        val agreed = ConsentWithdraw.keepAfter(collected, ConsentWithdraw.withdrawnAt(appContext, System.currentTimeMillis()))
        if (agreed.size < collected.size) {
            counts["withdrawn_dropped"] = (counts["withdrawn_dropped"] ?: 0) + (collected.size - agreed.size)
        }
        val (kept, dropped) = DutyWindows.keep(agreed, currentDutyWindows())
        if (dropped > 0) counts["off_duty_dropped"] = (counts["off_duty_dropped"] ?: 0) + dropped
        if (rows != null) rows += kept else if (kept.isNotEmpty()) VitalsStore.insert(appContext, kept)
    }

    /**
     * 지금 로그인한 작업자의 근무 종료 뒤 구간. [DUTY_CACHE_MS] 동안은 캐시를 쓴다. 세션을 못 읽으면 빈 목록(거르지 않음)이지만,
     * 그때는 [WorkerSession.accepts]가 먼저 메시지를 받지 않으므로 여기까지 오지 않는다.
     */
    private fun currentDutyWindows(): List<DutyWindows.Window> {
        val userId = AuthSession.get(appContext).current()?.userId ?: return emptyList()
        val now = System.currentTimeMillis()
        if (userId != dutyWindowsUserId || now - dutyWindowsAt > DUTY_CACHE_MS) {
            dutyWindows = DutyWindows.offWindows(StatusStore.recentWorkEvents(appContext, userId))
            dutyWindowsUserId = userId
            dutyWindowsAt = now
        }
        return dutyWindows
    }

    /** HR 표본 [sample]의 IBI를 박동마다 한 행으로 바꾼다. 상태 코드는 워치가 보낸 값 그대로 둔다. */
    private fun ibiRows(sample: JSONObject, measuredAt: Long): List<VitalsStore.Row> {
        val intervals = sample.optJSONArray("ibi") ?: return emptyList()
        val statuses = sample.optJSONArray("ibiStatus")
        return (0 until intervals.length()).map { beat ->
            VitalsStore.Row(
                measuredAt, "ibi",
                v1 = intervals.getDouble(beat), v2 = beat.toDouble(),
                status = statuses?.takeIf { beat < it.length() }?.getInt(beat),
            )
        }
    }

    /** 표본 묶음 [samples]를 측정 시각 기준으로 [signal]에 반영하고 상태 코드 분포를 센다. */
    private fun collect(signal: Signal, samples: JSONArray, name: String, value: (JSONObject) -> Double) {
        for (index in 0 until samples.length()) {
            val sample = samples.getJSONObject(index)
            val status = sample.getInt("status")
            signal.add(value(sample), sample.getLong("t"), status)
            countStatus(name, status)
        }
        logBatch(name, samples)
    }

    /**
     * HR 묶음 [samples]에 담긴 박동 간격(IBI)을 [ibi]에 반영한다. 표본마다 `ibi`와 `ibiStatus`가 같은
     * 순서의 목록이고, 화면이 꺼져 있으면 묶음 전체의 목록이 첫 표본에만 담긴다. 같은 표본의 간격은
     * 측정 시각이 같으므로 목록의 마지막 유효 간격이 최신값이 된다.
     */
    private fun collectIbi(samples: JSONArray) {
        for (index in 0 until samples.length()) {
            val sample = samples.getJSONObject(index)
            val intervals = sample.optJSONArray("ibi") ?: continue
            val statuses = sample.optJSONArray("ibiStatus")
            val measuredAt = sample.getLong("t")
            for (beat in 0 until intervals.length()) {
                val intervalMs = intervals.getDouble(beat)
                // 상태 코드 목록이 짧으면 그 간격은 유효한지 알 수 없으므로 범위 밖과 같이 버린다.
                val sdkStatus = statuses?.optInt(beat, IBI_STATUS_OUT_OF_RANGE) ?: IBI_STATUS_OUT_OF_RANGE
                val status = if (sdkStatus == IBI_STATUS_VALID && intervalMs !in IBI_MIN_MS..IBI_MAX_MS) {
                    IBI_STATUS_OUT_OF_RANGE
                } else {
                    sdkStatus
                }
                ibi.add(intervalMs, measuredAt, status)
                countStatus("ibi", status)
            }
            counts["ibi"] = (counts["ibi"] ?: 0) + intervals.length()
        }
    }

    /** 신호 [name]의 상태 코드 [status] 표본을 하나 센다. */
    private fun countStatus(name: String, status: Int) {
        val key = "$name:$status"
        statusCounts[key] = (statusCounts[key] ?: 0) + 1
    }

    /** 묶음의 표본 수와 측정 시각 범위를 기록한다. 주기와 공백을 이 기록으로 잰다. 값은 적지 않는다. */
    private fun logBatch(name: String, samples: JSONArray) {
        val size = samples.length()
        counts[name] = (counts[name] ?: 0) + size
        if (size == 0) return
        val first = samples.getJSONObject(0).getLong("t")
        val last = samples.getJSONObject(size - 1).getLong("t")
        VitalsLog.write(appContext, "$name size=$size first=$first last=$last")
    }

    /** PPG 표본 수와 Green 상태 코드 분포를 센다. 값은 3단계에서 쓰지 않는다. */
    private fun countPpg(samples: JSONArray) {
        logBatch("ppg", samples)
        for (index in 0 until samples.length()) {
            countStatus("ppg", samples.getJSONObject(index).optInt("greenStatus", Int.MIN_VALUE))
        }
    }

    /** 워치 앱 정보를 기억한다. 이 메시지는 측정 서비스가 돌 때만 오므로, 아직 못 보낸 일정이 있으면 이때 보낸다. */
    private fun onWatchInfo(info: JSONObject) {
        watchVersion = info.optString("version")
        val knewDayPlan = watchDayPlan
        watchDayPlan = info.optInt("dayPlan", 0) >= 1
        VitalsLog.write(appContext, "watchInfo version=$watchVersion")
        watchVersion?.takeIf { it.isNotEmpty() }?.let { VitalsStore.logMeta(appContext, VitalsStore.KEY_WATCH_APP_VERSION, it) }
        // 10단계: 근무 중에 옛 운영 일정을 보낸 뒤에야 워치가 하루 시간표를 안다는 것을 알았으면(앱이 막 켜진 직후 근무 시작)
        // 하루 시간표로 다시 보낸다. 그러지 않으면 그 근무 내내 휴식 창 측정이 빠진다.
        if (scheduleSent && !(watchDayPlan && !knewDayPlan && StatusEngine.phaseNow(appContext)?.collecting == true)) return
        sendSchedule()
    }

    /**
     * 동의가 없는데 내 워치가 측정 서비스를 돌리고 있으면 센서 없는 일정을 한 번 보낸다(14단계). 워치가 끊긴 채 근무를 끝내고 철회하면
     * 센서 없는 일정을 못 받는데, 동의가 없으면 `watch_info`를 처리하지 않아 다시 연결돼도 보내지 못했다(2026-11-24 실기기에서 철회
     * 뒤에도 워치가 잰 것을 확인). 내용은 저장하지 않고 일정만 보낸다.
     */
    private fun stopUnconsentedWatch(nodeId: String) {
        if (scheduleSent || StatusEngine.phaseNow(appContext)?.collecting == true || !WorkerSession.ownWatch(appContext, nodeId)) return
        sendSchedule()
    }

    /**
     * 근무 단계에 맞는 일정을 보낸다. 근무 중이 아니면 센서 없는 일정, 근무 중이면 하루 시간표나 운영 일정이다([WatchSchedule]).
     * 실패하면 근무 중에는 다음 `watch_info`(1분마다 물어봄), 근무 밖에는 [tick](1분마다) 때 다시 보낸다.
     * 앞 전송이 끝나지 않았으면 기다렸다가 그때의 근무 단계로 다시 고른다([WatchSchedule.Gate]). [reminder]는 근무 밖에 되풀이하는
     * 전송이라 기록을 남기지 않는다. 이 객체의 스레드에서 부른다.
     */
    private fun sendSchedule(reminder: Boolean = false) {
        if (scheduleGate.busy) {
            // 되풀이 전송은 다음 1분에 또 하므로 줄 세우지 않는다.
            if (!reminder) scheduleGate.queue()
            return
        }
        // 작업자로 로그인하지 않았으면 근무 여부를 알 수 없으므로 보내지 않는다.
        val phase = StatusEngine.phaseNow(appContext)
        if (phase == null) {
            scheduleSent = false
            return
        }
        val collecting = phase.collecting
        val active = if (collecting) ShiftSchedule.active(appContext) else null
        val choice = WatchSchedule.choose(collecting, active != null, watchVersion != null, watchDayPlan)
        if (choice == WatchSchedule.Choice.WAIT_FOR_INFO) {
            // 워치 정보가 오면 onWatchInfo가 다시 부른다.
            scheduleSent = false
            VitalsLog.write(appContext, "schedule waits for watchInfo")
            WatchLink.requestWatchState(appContext)
            return
        }
        scheduleSent = true
        val plan = if (choice == WatchSchedule.Choice.DAY_PLAN) active else null
        // 무엇을 보내는지. 늦은 답이 왔을 때 그 뒤에 보낸 것과 같은지 비교한다.
        val what = when {
            plan != null -> "plan ${DayPlan.id(plan.startMs, plan.params)}"
            collecting -> "operating"
            else -> "idle"
        }
        val id = scheduleGate.begin(what)
        // 보내기에 성공한 일정을 CSV 첫 줄에 남긴다. 되풀이한 같은 일정이면 이미 남아 있다.
        val logSummary = {
            if (!reminder) {
                val summary = when {
                    plan != null -> DayPlan.summary(plan.params)
                    collecting -> WatchLink.scheduleSummary()
                    else -> WatchLink.IDLE_SCHEDULE_SUMMARY
                }
                VitalsStore.logMeta(appContext, VitalsStore.KEY_SCHEDULE, summary)
            }
        }
        // 시간 제한 안에 온 답을 처리한다. 제한을 넘긴 뒤 온 답이면 [lateSchedule]로 넘긴다.
        val done: (Boolean) -> Unit = { sent ->
            worker.post {
                val again = scheduleGate.end(id)
                if (again == null) {
                    guarded("schedule late") { lateSchedule(id, what, sent, logSummary) }
                } else {
                    if (!reminder || !sent) VitalsLog.write(appContext, "schedule sent=$sent collecting=$collecting")
                    if (!sent) scheduleSent = false
                    // 기록을 남기다 실패해도 줄 서 있던 일정은 보낸다.
                    if (sent) guarded("schedule done") { logSummary() }
                    if (again) guarded("schedule again") { sendSchedule() }
                }
            }
        }
        // 시간 제한: 보냈는지 모르므로 실패(false)와 다르게 남기고, 못 보낸 것으로 보아 다음 기회에 다시 보낸다.
        worker.postDelayed({
            val again = scheduleGate.timeout(id)
            if (again != null) {
                VitalsLog.write(appContext, "schedule sent=unknown(timeout) $what")
                scheduleSent = false
                if (again) guarded("schedule again") { sendSchedule() }
            }
        }, SCHEDULE_SEND_TIMEOUT_MS)
        when {
            plan != null -> WatchLink.sendDayPlan(appContext, DayPlan.json(plan.startMs, plan.params), done)
            collecting -> WatchLink.sendOperatingSchedule(appContext, done)
            else -> WatchLink.sendIdleSchedule(appContext, done)
        }
    }

    /**
     * 시간 제한으로 끝낸 전송 [id]의 답이 늦게 왔다(PR #155 리뷰). 성공이면 그때 워치에 닿은 것이므로, 그 뒤에 다른 일정을 보냈으면 지금
     * 일정을 다시 보내 마지막에 도착하는 것이 지금 일정이 되게 한다. 다른 일정을 보내지 않았으면 CSV 첫 줄 요약만 남긴다([logSummary]).
     * [scheduleSent]는 그대로 두어 다음 기회에 한 번 더 보낸다(같은 일정이면 워치가 이어서 돈다).
     */
    private fun lateSchedule(id: Int, what: String, sent: Boolean, logSummary: () -> Unit) {
        val late = if (sent) scheduleGate.late(id) else WatchSchedule.Late.NONE
        VitalsLog.write(appContext, "schedule sent=$sent(late) $what $late")
        when (late) {
            WatchSchedule.Late.STALE -> sendSchedule()
            WatchSchedule.Late.SAME -> logSummary()
            WatchSchedule.Late.NONE -> Unit
        }
    }

    /**
     * 1분마다 [WatchService]가 부른다(2026-11-25). 근무 중이면 워치에 상태(배터리·착용·앱 정보)를 묻고, 아니면 묻지 않고 센서 없는
     * 일정만 다시 보낸다. 근무 단계를 DB에서 읽을 수 있어 메인 스레드가 아닌 이 객체의 스레드에서 한다(PR #155 리뷰 2).
     *
     * 근무 밖에는 워치에 상태를 묻지 않아 `watch_info`로 재시도할 수 없다. 종료 때 끊겨 있었거나, 워치 서비스가 죽어 있다가 옛 하루
     * 시간표를 이어 돌거나, 워치가 재부팅해도 다시 연결되면 1분 안에 멈추게 한다. 같은 내용이면 워치는 아무것도 하지 않고 답도 하지 않는다.
     */
    fun tick() {
        worker.post {
            guarded("tick") {
                val phase = StatusEngine.phaseNow(appContext) ?: return@guarded
                if (phase.onDuty) {
                    WatchLink.requestWatchState(appContext)
                } else {
                    // 아직 한 번도 못 보냈으면 성공 여부를 기록하며 보내고, 보낸 뒤에는 기록 없이 되풀이한다.
                    sendSchedule(reminder = scheduleSent)
                }
            }
        }
    }

    /** [block]의 예외를 삼키고 기록한다. 근무 단계를 읽다 DB 오류가 나도 앱이 죽지 않게 한다. */
    private inline fun guarded(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "$name failed", e)
        }
    }

    /** 근무 시작·종료로 일정이 바뀌었을 때 [StatusEngine]이 부른다. 바로 보내고, 실패하면 [sendSchedule] 설명대로 다시 보낸다. */
    fun resendSchedule() {
        worker.post { guarded("resend schedule") { sendSchedule() } }
    }

    /** 변경을 묶어 [PUBLISH_INTERVAL_MS]마다 한 번만 Flutter로 보내도록 예약한다. */
    private fun schedulePublish() {
        if (publishScheduled) return
        publishScheduled = true
        worker.postDelayed(publish, PUBLISH_INTERVAL_MS)
    }

    /** Flutter로 보낼 최신값 묶음. 키는 `worker_vitals_controller.dart`와 같아야 한다. */
    private fun snapshot(): Map<String, Any?> = mapOf(
        "hr" to hr.value,
        "hrAt" to hr.shownAt,
        "hrValid" to hr.valid,
        "temperature" to temperature.value,
        "temperatureAt" to temperature.shownAt,
        "temperatureValid" to temperature.valid,
        "ibi" to ibi.value,
        "ibiAt" to ibi.shownAt,
        "ibiValid" to ibi.valid,
        // SpO2는 마지막 성공 값과 그 측정 시각(없으면 null). 오래돼도 지우지 않는다.
        "spo2" to spo2.value,
        "spo2At" to spo2.validAt,
        "battery" to batteryPercent,
        "charging" to charging,
        "worn" to worn,
        "lastReceivedAt" to lastReceivedAt,
    )
}
