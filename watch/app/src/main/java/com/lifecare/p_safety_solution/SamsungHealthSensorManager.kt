package com.lifecare.p_safety_solution

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.samsung.android.service.health.tracking.ConnectionListener
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.HealthTracker.TrackerError
import com.samsung.android.service.health.tracking.HealthTracker.TrackerEventListener
import com.samsung.android.service.health.tracking.HealthTrackerException
import com.samsung.android.service.health.tracking.HealthTrackingService
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.HealthTrackerType
import com.samsung.android.service.health.tracking.data.PpgType
import com.samsung.android.service.health.tracking.data.ValueKey
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max
import kotlin.math.min

/**
 * Wraps Samsung Health Sensor SDK's on-watch HealthTrackingService -- connects to the Health
 * Sensor Service, then opens raw PPG(green/red/ir)/accelerometer/HR/EDA/temperature/SpO2 trackers
 * and forwards every batch to every registered [Listener]. Field names/types below are confirmed
 * against the real samsung-health-sensor-api-1.4.1.aar via javap
 * (com.samsung.android.service.health.tracking.*), not just the SDK's prose docs.
 *
 * Singleton (like the phone app's CorsanoManager) so both [SamsungTrackingService] (which owns
 * the connection's lifecycle -- calls [init]/[connect]/[disconnect]) and MainActivity (which only
 * ever calls [addListener] to reflect status on screen) share the one real SDK connection --
 * Samsung Health Sensor Service only allows one HealthTrackingService connection per app process
 * at a time.
 *
 * PPG tracker is opened GREEN-only (see [openPpg]) -- the only channel the HR algorithm, S3
 * upload and the analysis team use; RED/IR were dropped 2026-10-15 to save battery.
 *
 * Measurement strategies, one per real-hardware finding:
 *  - Accelerometer / EDA / raw PPG: continuous, always on (PPG paused only while the
 *    temperature -> SpO2 chain below holds the optical sensor).
 *  - HR: continuous, always on, but PASSIVE -- confirmed on real hardware that Samsung Health's
 *    own native "Auto HR" background feature holds HEART_RATE_CONTINUOUS as a higher-priority
 *    consumer no matter how we scheduled our own tracker, so [openHr] just keeps a listener
 *    registered and relays whatever the *native* feature produces, whenever it fires.
 *  - Temperature / SpO2: run strictly SEQUENTIALLY (temperature -> SpO2), never overlapping each
 *    other or PPG -- see [requestMeasurement]'s doc.
 *
 * Two ways the trackers get driven (0.1.6+):
 *  - Schedule mode: SamsungTrackingService runs the phone's step list and calls [applySensors]
 *    with each step's sensor set -- exactly those trackers are open, nothing else (an empty set is
 *    a rest step: nothing of ours measures). The watchdog then only supervises that set.
 *  - Legacy mode (no schedule received yet, i.e. a phone app older than 0.1.53): the fixed
 *    temperature -> SpO2 chain below, PPG/ACC/HR/EDA always on otherwise.
 *
 * SELF-HEALING (added after a real overnight incident: measurement silently stopped for hours,
 * the phone still showed "connected", and the watch UI said "수신 중" with a "연동 시작" button).
 * Everything here used to assume the SDK connection and every tracker simply stay alive forever;
 * nothing handled the Health Sensor Service connection ending, a tracker erroring (e.g. Samsung
 * Health taking the optical sensor for sleep tracking) or silently going quiet, or an exception
 * escaping an SDK call (which, on the main thread, kills the whole process). Now:
 *  - A lost/failed SDK connection is retried with backoff ([scheduleReconnect]) for as long as
 *    [connect] is in force, via a fresh HealthTrackingService per attempt (old callbacks ignored by
 *    generation).
 *  - [checkHealth] (driven by SamsungTrackingService every ~15s) re-opens any continuous tracker
 *    that errored or is missing, restarts one that stopped delivering data, and escalates to a
 *    full SDK reconnect if PPG won't come back -- all with exponential backoff so a sensor that is
 *    legitimately unavailable (Samsung sleep tracking) isn't hammered.
 *  - Every SDK call is wrapped, and the measurement chain has a hard timeout, so one failure can't
 *    leave PPG paused forever or take the process down.
 *  - All state is touched on the main thread only; SDK callback threads just update volatile
 *    timestamps and forward data.
 */
object SamsungHealthSensorManager {

    interface Listener {
        fun onConnected() {}
        fun onDisconnected() {}
        fun onConnectionFailed(message: String) {}
        fun onPpgGreenBatch(samples: List<PpgGreenSample>) {}
        fun onPpgRawBatch(samples: List<PpgRawSample>) {}
        fun onAccBatch(samples: List<AccSample>) {}
        fun onHrDeviceBatch(samples: List<HrDeviceSample>) {}
        fun onSkinTemperatureBatch(samples: List<SkinTemperatureSample>) {}
        fun onSpo2Batch(samples: List<Spo2Sample>) {}
        fun onEdaBatch(samples: List<EdaSample>) {}
        fun onTrackerError(tracker: String, error: String) {}
        /** The temperature -> SpO2 chain finished or was aborted; PPG is running again. */
        fun onMeasurementEnd() {}
    }

    data class PpgGreenSample(val timestamp: Long, val green: Int, val status: Int)

    /** Same underlying tracker/DataPoint as [PpgGreenSample] (see [openPpg]), plus RED/IR slots
     * (null while the tracker is GREEN-only) -- kept as a fully separate sample/listener so nothing already consuming [PpgGreenSample]
     * (the phone's own HR algorithm, S3 raw-PPG upload) changes shape. Exists purely for the
     * CSV "study the algorithm on real data" export -- see the phone app's SamsungFullLocalDb. */
    data class PpgRawSample(
        val timestamp: Long,
        val green: Int,
        val greenStatus: Int,
        // Null while the tracker is opened without RED/IR (GREEN-only since 2026-10-15).
        val red: Int?,
        val redStatus: Int?,
        val ir: Int?,
        val irStatus: Int?,
    )

    data class AccSample(val timestamp: Long, val x: Int, val y: Int, val z: Int)

    /** Samsung Health's own native "Auto HR" reading -- distinct from the phone app's separate
     * from-scratch algorithm over [PpgGreenSample] batches (see the phone app's
     * SamsungPpgHrEstimator.kt). Kept as two independent values end-to-end, never merged. Every
     * DataPoint is forwarded, invalid status included (the phone filters for display, the CSV keeps
     * the status so a gap can be told apart from a bad reading). [ibiList]/[ibiStatusList] are the
     * SDK's beat intervals (ms) and per-beat status, recorded raw for the CSV -- the phone's own HRV
     * still comes from raw PPG, since these arrive on Auto HR's schedule, not ours. */
    data class HrDeviceSample(
        val timestamp: Long,
        val bpm: Int,
        val status: Int,
        val ibiList: List<Int>,
        val ibiStatusList: List<Int>,
    )

    data class SkinTemperatureSample(
        val timestamp: Long,
        val objectTemperature: Float,
        val ambientTemperature: Float,
        val status: Int,
    )

    data class Spo2Sample(val timestamp: Long, val spo2: Int, val heartRate: Int, val accuracyFlag: Int, val status: Int)

    /** 피부 전도도(EDA/GSR) -- SDK's `EDA_CONTINUOUS` tracker, confirmed present in this exact
     * watch's `supportedTrackerTypes` on real hardware (2026-09-18 logcat). Continuous like ACC,
     * always-on rather than part of the temperature/SpO2 chain. `status`'s meaning is undocumented
     * in the SDK (no javadoc on `ValueKey.EdaSet`, unlike HR/temperature which are confirmed via
     * Samsung's own API reference) -- forwarded raw, unfiltered. */
    data class EdaSample(val timestamp: Long, val skinConductance: Float, val status: Int)

    /** Snapshot for the on-watch status screen and the service heartbeat log. Ages are seconds
     * since the last batch of that stream, null if none has arrived since the process started. */
    data class Status(
        val sdkConnected: Boolean,
        val reconnectAttempt: Int,
        /** True while raw PPG is paused: the temperature -> SpO2 chain (legacy) or a schedule step without PPG. */
        val measuring: Boolean,
        val ppgAgeSec: Long?,
        val accAgeSec: Long?,
        val hrAgeSec: Long?,
        /** Most recent tracker/SDK failure within the last [ERROR_DISPLAY_MS], e.g. "ppg: PERMISSION_ERROR". */
        val lastError: String?,
    )

    // Copy-on-write: MainActivity adds/removes itself on every screen on/off while SDK callback
    // threads iterate this -- a plain list threw ConcurrentModificationException on the SDK thread
    // (uncaught there = process death) whenever the two overlapped.
    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(listener: Listener) = listeners.addIfAbsent(listener)

    fun removeListener(listener: Listener) = listeners.remove(listener)

    /** One tracker's bookkeeping. [lastDataAt]/[restartCount] are written from SDK callback
     * threads, everything else on the main thread only. */
    private class Slot(val name: String) {
        var tracker: HealthTracker? = null
        var startedAt = 0L
        var lastRestartAt = 0L

        @Volatile
        var lastDataAt = 0L

        @Volatile
        var restartCount = 0
    }

    private enum class Stage { IDLE, TEMPERATURE, SPO2 }

    private lateinit var appContext: Context
    private var healthTrackingService: HealthTrackingService? = null
    private val handler = Handler(Looper.getMainLooper())

    private val ppg = Slot("ppg")
    private val acc = Slot("acc")
    private val hr = Slot("hr")
    private val eda = Slot("eda")
    private val temperature = Slot("temperature")
    private val temperatureContinuous = Slot("temp_c")
    private val spo2 = Slot("spo2")

    @Volatile
    private var stage = Stage.IDLE

    /** Schedule mode's current sensor set (see [applySensors]); null = legacy mode. */
    @Volatile
    private var desired: Set<String>? = null

    @Volatile
    private var wantConnected = false

    @Volatile
    private var sdkConnected = false

    @Volatile
    private var reconnectAttempt = 0

    // Bumped whenever a connection is dropped/replaced so a late callback from an old
    // HealthTrackingService instance (e.g. the onConnectionEnded that our own disconnectService()
    // triggers) can't be mistaken for the current one's.
    private var connectionGeneration = 0
    private var lastConnectStartedAt = 0L
    private var lastEscalationAt = 0L

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var lastErrorAt = 0L

    private val reconnectRunnable = Runnable { doConnect("retry") }
    private val temperatureStopRunnable = Runnable { onTemperatureWindowEnd() }
    private val spo2StopRunnable = Runnable { onSpo2WindowEnd() }
    private val chainTimeoutRunnable = Runnable {
        log("CHAIN_TIMEOUT stage=$stage -> aborting chain, resuming PPG")
        abortChain(resumePpg = true)
    }

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Starts (and from now on keeps) the SDK connection, retrying on its own if it drops --
     * until [disconnect]. Safe to call again. */
    fun connect() {
        wantConnected = true
        handler.post {
            reconnectAttempt = 0
            doConnect("connect()")
        }
    }

    /** Stops everything and stays stopped (no further reconnect attempts). */
    fun disconnect() {
        wantConnected = false
        handler.removeCallbacks(reconnectRunnable)
        teardownSdk()
    }

    fun status(): Status {
        val now = SystemClock.elapsedRealtime()
        fun age(slot: Slot): Long? = slot.lastDataAt.takeIf { it > 0 }?.let { (now - it) / 1000 }
        val error = lastError?.takeIf { lastErrorAt > 0 && now - lastErrorAt < ERROR_DISPLAY_MS }
        val measuring = desired?.let { "ppg" !in it } ?: (stage != Stage.IDLE)
        return Status(sdkConnected, reconnectAttempt, measuring, age(ppg), age(acc), age(hr), error)
    }

    private fun log(message: String) {
        if (::appContext.isInitialized) WatchLifecycleLog.log(appContext, "SDK $message") else Log.i(TAG, message)
    }

    private fun noteError(what: String) {
        lastError = what
        lastErrorAt = SystemClock.elapsedRealtime()
    }

    // ---- SDK connection --------------------------------------------------------------------

    private fun doConnect(reason: String) {
        if (!wantConnected) return
        handler.removeCallbacks(reconnectRunnable)
        teardownSdk()
        val generation = ++connectionGeneration
        lastConnectStartedAt = SystemClock.elapsedRealtime()
        log("CONNECT attempt=$reconnectAttempt reason=$reason")
        try {
            val service = HealthTrackingService(newConnectionListener(generation), appContext)
            healthTrackingService = service
            service.connectService()
        } catch (e: Exception) {
            Log.w(TAG, "connectService threw", e)
            noteError("connect: ${e.javaClass.simpleName}")
            scheduleReconnect("connectService threw ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Drops the current service object and every tracker on it. Callbacks from the dropped
     * connection are invalidated first so they can't schedule a reconnect behind our back. */
    private fun teardownSdk() {
        connectionGeneration++
        abortChain(resumePpg = false)
        allSlots().forEach { releaseSlot(it) }
        sdkConnected = false
        val old = healthTrackingService
        healthTrackingService = null
        try {
            old?.disconnectService()
        } catch (e: Exception) {
            Log.w(TAG, "disconnectService threw", e)
        }
    }

    private fun newConnectionListener(generation: Int) = object : ConnectionListener {
        override fun onConnectionSuccess() {
            handler.post { if (generation == connectionGeneration) onSdkConnected() }
        }

        override fun onConnectionEnded() {
            handler.post { if (generation == connectionGeneration) onSdkEnded() }
        }

        override fun onConnectionFailed(e: HealthTrackerException) {
            // Per the SDK's own sample pattern: PACKAGE_NOT_INSTALLED / OLD_PLATFORM_VERSION
            // errors have a system resolution dialog (Health Sensor Service install/update
            // prompt) -- callers' listeners decide whether/how to surface that.
            val message = e.message ?: "errorCode=${e.errorCode}"
            handler.post { if (generation == connectionGeneration) onSdkFailed(message) }
        }
    }

    /** 이 워치가 EDA 트래커를 지원하는지. SDK에 연결되기 전이거나 목록을 읽지 못했으면 null이다. */
    @Volatile
    var edaSupported: Boolean? = null
        private set

    /** SDK의 지원 트래커 목록을 읽어 EDA 지원 여부를 기록한다. 폰 화면이 미지원 기기를 구분하는 근거다. */
    private fun readTrackerCapability() {
        edaSupported = try {
            val types = healthTrackingService?.trackingCapability?.supportHealthTrackerTypes
            log("SUPPORTED_TRACKERS ${types?.joinToString(",")}")
            types?.contains(HealthTrackerType.EDA_CONTINUOUS)
        } catch (e: Exception) {
            Log.w(TAG, "tracker capability read failed", e)
            null
        }
    }

    private fun onSdkConnected() {
        log("CONNECTED")
        sdkConnected = true
        reconnectAttempt = 0
        readTrackerCapability()
        listeners.forEach { it.onConnected() }
        startContinuousTrackers()
    }

    private fun onSdkEnded() {
        log("ENDED (Health Sensor Service connection lost)")
        sdkConnected = false
        noteError("SDK 연결 끊김")
        abortChain(resumePpg = false)
        allSlots().forEach { releaseSlot(it) }
        listeners.forEach { it.onDisconnected() }
        scheduleReconnect("connection ended")
    }

    private fun onSdkFailed(message: String) {
        log("CONNECT_FAILED $message")
        sdkConnected = false
        noteError("SDK 연결 실패: $message")
        listeners.forEach { it.onConnectionFailed(message) }
        scheduleReconnect("connect failed")
    }

    private fun scheduleReconnect(reason: String) {
        if (!wantConnected) return
        reconnectAttempt++
        val delayMs = min(RECONNECT_BASE_MS shl min(reconnectAttempt - 1, 5), RECONNECT_MAX_MS)
        log("RECONNECT_SCHEDULED attempt=$reconnectAttempt in=${delayMs}ms reason=$reason")
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delayMs)
    }

    // ---- Tracker plumbing ------------------------------------------------------------------

    /** Opens [type] on [service] into [slot], wiring data (stamping [Slot.lastDataAt] so the
     * watchdog can tell a live stream from a dead one) and errors. Never throws: a tracker the
     * SDK refuses (unsupported type, missing permission, service gone) just stays unopened for the
     * watchdog to retry, instead of aborting whatever was starting next to it. */
    private fun openTracker(
        slot: Slot,
        service: HealthTrackingService,
        type: HealthTrackerType,
        ppgTypes: Set<PpgType>? = null,
        onData: (MutableList<DataPoint>) -> Unit,
    ): Boolean {
        if (slot.tracker != null) return true
        return try {
            val tracker = if (ppgTypes != null) service.getHealthTracker(type, ppgTypes) else service.getHealthTracker(type)
            tracker.setEventListener(object : TrackerEventListener {
                override fun onDataReceived(dataPoints: MutableList<DataPoint>) {
                    slot.lastDataAt = SystemClock.elapsedRealtime()
                    slot.restartCount = 0
                    // This runs on an SDK thread: an exception escaping here is uncaught there and
                    // kills the process.
                    try {
                        onData(dataPoints)
                    } catch (e: Exception) {
                        Log.w(TAG, "${slot.name} data handling failed", e)
                    }
                }

                override fun onFlushCompleted() = Unit

                override fun onError(error: TrackerError) {
                    onTrackerError(slot, tracker, error)
                }
            })
            slot.tracker = tracker
            slot.startedAt = SystemClock.elapsedRealtime()
            true
        } catch (e: Exception) {
            Log.w(TAG, "${slot.name} open failed", e)
            noteError("${slot.name}: ${e.javaClass.simpleName}")
            log("TRACKER_OPEN_FAILED name=${slot.name} ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun releaseSlot(slot: Slot) {
        val tracker = slot.tracker ?: return
        slot.tracker = null
        try {
            tracker.unsetEventListener()
        } catch (e: Exception) {
            Log.w(TAG, "${slot.name} unsetEventListener failed", e)
        }
    }

    /** SDK reported a tracker error (permission, policy, a higher-priority measurement such as
     * Samsung's own sleep tracking taking the sensor...). The tracker is dropped so [checkHealth]
     * re-opens it with backoff -- previously this was only logged and the tracker stayed dead for
     * good. */
    private fun onTrackerError(slot: Slot, tracker: HealthTracker, error: TrackerError) {
        Log.w(TAG, "${slot.name} tracker error: $error")
        listeners.forEach { it.onTrackerError(slot.name, error.name) }
        handler.post {
            noteError("${slot.name}: ${error.name}")
            if (slot.tracker === tracker) {
                log("TRACKER_ERROR name=${slot.name} error=${error.name} -> released, watchdog will re-open")
                releaseSlot(slot)
            }
        }
    }

    private fun startContinuousTrackers() {
        val service = healthTrackingService ?: return
        desired?.let {
            syncSensors(service, it)
            return
        }
        openAcc(service)
        openHr(service)
        openEda(service)
        // Raw PPG normally runs from here on; mid-chain it's resumed when the chain ends.
        if (stage == Stage.IDLE) openPpg(service)
    }

    private fun openAcc(service: HealthTrackingService) = openTracker(acc, service, HealthTrackerType.ACCELEROMETER_CONTINUOUS) { dataPoints ->
        val samples = dataPoints.map {
            AccSample(
                timestamp = it.timestamp,
                x = it.getValue(ValueKey.AccelerometerSet.ACCELEROMETER_X),
                y = it.getValue(ValueKey.AccelerometerSet.ACCELEROMETER_Y),
                z = it.getValue(ValueKey.AccelerometerSet.ACCELEROMETER_Z),
            )
        }
        Log.d(TAG, "acc onDataReceived: ${samples.size} sample(s)")
        listeners.forEach { it.onAccBatch(samples) }
    }

    private fun openHr(service: HealthTrackingService) = openTracker(hr, service, HealthTrackerType.HEART_RATE_CONTINUOUS) { dataPoints ->
        // HEART_RATE_STATUS == 1 is the ONLY "success" value (confirmed via Samsung's own API
        // reference for ValueKey.HeartRateSet) -- everything else is not a real reading (0 often
        // means Auto HR itself is still mid-measurement). Forwarded anyway, status attached: the
        // phone filters for display and records everything.
        val samples = dataPoints.map {
            HrDeviceSample(
                timestamp = it.timestamp,
                bpm = it.getValue(ValueKey.HeartRateSet.HEART_RATE),
                status = it.getValue(ValueKey.HeartRateSet.HEART_RATE_STATUS),
                ibiList = it.getValue(ValueKey.HeartRateSet.IBI_LIST).orEmpty(),
                ibiStatusList = it.getValue(ValueKey.HeartRateSet.IBI_STATUS_LIST).orEmpty(),
            )
        }
        if (samples.isNotEmpty()) {
            Log.d(TAG, "hr onDataReceived: ${samples.size} sample(s), valid=${samples.count { it.status == HR_STATUS_SUCCESS }} (native Auto HR)")
            listeners.forEach { it.onHrDeviceBatch(samples) }
        }
    }

    private fun openEda(service: HealthTrackingService) = openTracker(eda, service, HealthTrackerType.EDA_CONTINUOUS) { dataPoints ->
        val samples = dataPoints.map {
            EdaSample(
                timestamp = it.timestamp,
                skinConductance = it.getValue(ValueKey.EdaSet.SKIN_CONDUCTANCE),
                status = it.getValue(ValueKey.EdaSet.STATUS),
            )
        }
        Log.d(TAG, "eda onDataReceived: ${samples.size} sample(s)")
        listeners.forEach { it.onEdaBatch(samples) }
    }

    /** Continuous raw PPG (25Hz), GREEN only: the analysis team needs only green between
     * measurements, and RED/IR LEDs cost battery (2026-10-15 feedback). SpO2's own red/IR stay
     * inside the SDK's SpO2 tracker either way. Streamed to the phone every flush tick by
     * SamsungTrackingService; [PpgRawSample] keeps its shape with RED/IR null. */
    private fun openPpg(service: HealthTrackingService) = openTracker(
        ppg, service, HealthTrackerType.PPG_CONTINUOUS, setOf(PpgType.GREEN),
    ) { dataPoints ->
        // ValueKey.PpgGreenSet is deprecated in this SDK version (confirmed via javap) in favor of
        // the unified PpgSet holder below, even when the tracker was opened GREEN-only.
        val samples = dataPoints.map {
            PpgGreenSample(
                timestamp = it.timestamp,
                green = it.getValue(ValueKey.PpgSet.PPG_GREEN),
                status = it.getValue(ValueKey.PpgSet.GREEN_STATUS),
            )
        }
        Log.d(TAG, "ppg onDataReceived: ${samples.size} sample(s)")
        listeners.forEach { it.onPpgGreenBatch(samples) }

        val rawSamples = dataPoints.map {
            PpgRawSample(
                timestamp = it.timestamp,
                green = it.getValue(ValueKey.PpgSet.PPG_GREEN),
                greenStatus = it.getValue(ValueKey.PpgSet.GREEN_STATUS),
                red = null,
                redStatus = null,
                ir = null,
                irStatus = null,
            )
        }
        listeners.forEach { it.onPpgRawBatch(rawSamples) }
    }

    /** Asks the SDK to hand over what every continuous tracker holds now. PPG otherwise comes every
     * ~8-12s; HR/EDA with the screen off only every ~10 min (seen on real data, 2026-10-13), with
     * the whole batch's IBI list on its first DataPoint -- flushing them too keeps each IBI list
     * anchored to a timestamp at most one flush interval old. ACC is flushed so the measurement
     * gate's stillness check (SamsungTrackingService.isStill) sees recent samples. */
    fun flushContinuous() {
        // temp_c too (0.1.12): CONTINUOUS skin temperature may only hand data over when flushed.
        listOf(ppg, hr, eda, acc, temperatureContinuous).forEach { slot ->
            try {
                slot.tracker?.flush()
            } catch (e: Exception) {
                Log.w(TAG, "${slot.name} flush failed", e)
            }
        }
    }

    /** Skin-temperature window of the measurement chain, phone-set for testing how short it can be
     * (PATH_SET_TEMP_WINDOW). Takes effect from the next chain. */
    @Volatile
    var temperatureWindowMs = DEFAULT_TEMPERATURE_WINDOW_MS
        private set

    fun setTemperatureWindowMs(ms: Long): Boolean {
        if (ms !in MIN_WINDOW_MS..MAX_WINDOW_MS) return false
        temperatureWindowMs = ms
        return true
    }

    /** SpO2 window of the measurement chain, phone-set (PATH_SET_MEASURE_TIMES). Takes effect from
     * the next chain. */
    @Volatile
    var spo2WindowMs = DEFAULT_SPO2_WINDOW_MS
        private set

    fun setSpo2WindowMs(ms: Long): Boolean {
        if (ms !in MIN_WINDOW_MS..MAX_WINDOW_MS) return false
        spo2WindowMs = ms
        return true
    }

    // ---- Temperature -> SpO2 chain ---------------------------------------------------------

    /** Temperature then SpO2 reading, run on the watch's own schedule (see
     * SamsungTrackingService.measureRunnable). Running two optical trackers at once corrupts both
     * (confirmed on real hardware; Samsung's data-specifications guide warns the same), so the
     * continuous PPG is paused for the chain and resumed when it ends. Ignored while a chain is
     * running, and while the SDK isn't connected -- PPG is deliberately NOT paused in that case,
     * since nothing would ever resume it (that stranded PPG permanently).
     *
     * Every stage is exception-safe and the whole chain has a deadline (both windows + [CHAIN_SLACK_MS]), so a
     * failing SDK call or a lost stop-callback can never leave PPG paused forever or wedge the
     * "chain already running" guard. */
    fun requestMeasurement() {
        handler.post {
            // Schedule mode owns the sensors -- a legacy trigger (e.g. 0.1.53's runner for
            // 0.1.5 watches) must not start the old chain on top of it.
            if (desired != null) {
                Log.d(TAG, "requestMeasurement ignored: schedule mode")
                return@post
            }
            startChain()
        }
    }

    private fun startChain() {
        if (stage != Stage.IDLE) {
            Log.d(TAG, "requestMeasurement ignored: chain already running (stage=$stage)")
            return
        }
        val service = healthTrackingService
        if (!wantConnected || !sdkConnected || service == null) {
            log("MEASURE_SKIPPED sdkConnected=$sdkConnected")
            return
        }
        stage = Stage.TEMPERATURE
        releaseSlot(ppg)
        handler.postDelayed(chainTimeoutRunnable, temperatureWindowMs + spo2WindowMs + CHAIN_SLACK_MS)
        if (openTemperature(service)) {
            handler.postDelayed(temperatureStopRunnable, temperatureWindowMs)
        } else {
            advanceToSpo2()
        }
    }

    /** ON_DEMAND, not CONTINUOUS -- confirmed on real hardware that CONTINUOUS produced zero valid
     * readings across many isolated windows even with the sensor otherwise completely free (unlike
     * HR, this isn't explained by a native background feature -- Samsung's own skin-temperature
     * auto-measurement only runs during sleep). On-demand types don't necessarily stop themselves,
     * hence the explicit [onTemperatureWindowEnd] after [temperatureWindowMs]. */
    private fun openTemperature(service: HealthTrackingService) =
        openTracker(temperature, service, HealthTrackerType.SKIN_TEMPERATURE_ON_DEMAND) { relayTemperature(it) }

    /** "temp_c" (0.1.10+, 2026-10-22 test): SKIN_TEMPERATURE_CONTINUOUS left running beside PPG for
     * a whole measure step -- the old finding that CONTINUOUS gave no valid readings came from short
     * isolated windows, so this checks it again over long runs. Not treated as optical (the skin
     * temperature sensor isn't an LED/PPG sensor), so it doesn't pause PPG the way "temp" does. */
    private fun openTemperatureContinuous(service: HealthTrackingService) =
        openTracker(temperatureContinuous, service, HealthTrackerType.SKIN_TEMPERATURE_CONTINUOUS) { relayTemperature(it) }

    private fun relayTemperature(dataPoints: MutableList<DataPoint>) {
        // STATUS == 0 is "normal" (confirmed via Samsung's own API reference for
        // ValueKey.SkinTemperatureSet); -1 is an error reading. Forwarded anyway with its status,
        // like HR: the phone filters for display and records everything.
        val samples = dataPoints.map {
            SkinTemperatureSample(
                timestamp = it.timestamp,
                objectTemperature = it.getValue(ValueKey.SkinTemperatureSet.OBJECT_TEMPERATURE),
                ambientTemperature = it.getValue(ValueKey.SkinTemperatureSet.AMBIENT_TEMPERATURE),
                status = it.getValue(ValueKey.SkinTemperatureSet.STATUS),
            )
        }
        if (samples.isNotEmpty()) {
            Log.d(TAG, "temperature onDataReceived: ${samples.size} sample(s), valid=${samples.count { it.status == TEMPERATURE_STATUS_SUCCESS }}")
            listeners.forEach { it.onSkinTemperatureBatch(samples) }
        }
    }

    private fun onTemperatureWindowEnd() {
        releaseSlot(temperature)
        advanceToSpo2()
    }

    private fun advanceToSpo2() {
        stage = Stage.SPO2
        val service = healthTrackingService
        if (service != null && sdkConnected && openSpo2(service)) {
            handler.postDelayed(spo2StopRunnable, spo2WindowMs)
        } else {
            finishChain()
        }
    }

    /** SPO2_ON_DEMAND (there's no SPO2_CONTINUOUS in this SDK version -- confirmed via javap's
     * deprecation list) turned out on real hardware to keep streaming indefinitely once started --
     * it does NOT stop itself after one measurement the way its name suggests. Explicitly released
     * after [spo2WindowMs] (default matches Samsung's own manual SpO2 measurement's ~30s
     * duration) by [onSpo2WindowEnd]. */
    private fun openSpo2(service: HealthTrackingService) = openTracker(spo2, service, HealthTrackerType.SPO2_ON_DEMAND) { dataPoints ->
        val samples = dataPoints.map {
            Spo2Sample(
                timestamp = it.timestamp,
                spo2 = it.getValue(ValueKey.SpO2Set.SPO2),
                heartRate = it.getValue(ValueKey.SpO2Set.HEART_RATE),
                accuracyFlag = it.getValue(ValueKey.SpO2Set.ACCURACY_FLAG),
                status = it.getValue(ValueKey.SpO2Set.STATUS),
            )
        }
        Log.d(TAG, "spo2 onDataReceived: ${samples.size} sample(s)")
        listeners.forEach { it.onSpo2Batch(samples) }
    }

    private fun onSpo2WindowEnd() {
        releaseSlot(spo2)
        finishChain()
    }

    /** Chain complete -- give the optical sensor back to the continuous PPG. */
    private fun finishChain() {
        clearChainTimers()
        stage = Stage.IDLE
        resumePpg()
        listeners.forEach { it.onMeasurementEnd() }
    }

    /** Tears down a chain in progress (timeout, SDK loss, manual restart). */
    private fun abortChain(resumePpg: Boolean) {
        clearChainTimers()
        releaseSlot(temperature)
        releaseSlot(spo2)
        val wasRunning = stage != Stage.IDLE
        stage = Stage.IDLE
        if (resumePpg) resumePpg()
        if (wasRunning) listeners.forEach { it.onMeasurementEnd() }
    }

    private fun clearChainTimers() {
        handler.removeCallbacks(chainTimeoutRunnable)
        handler.removeCallbacks(temperatureStopRunnable)
        handler.removeCallbacks(spo2StopRunnable)
    }

    private fun resumePpg() {
        val service = healthTrackingService
        if (sdkConnected && service != null) openPpg(service)
    }

    // ---- Watchdog --------------------------------------------------------------------------

    /** Driven periodically by SamsungTrackingService (~every 15s). Cheap: just timestamp checks,
     * restarts only when something is actually wrong, and each tracker's restarts back off
     * exponentially so a sensor that's legitimately unavailable isn't hammered. */
    fun checkHealth() {
        handler.post {
            try {
                runHealthCheck()
            } catch (e: Exception) {
                Log.w(TAG, "health check failed", e)
            }
        }
    }

    private fun allSlots() = listOf(ppg, acc, hr, eda, temperature, temperatureContinuous, spo2)

    // ---- Schedule mode ---------------------------------------------------------------------

    /** Schedule mode: from now on exactly [sensors] are open ("ppg", "acc", "hr", "eda", "temp",
     * "spo2"); everything else is released. One optical measurement at a time -- running two
     * corrupts both (see [requestMeasurement]) -- so "spo2" beats "temp" beats "ppg" when a set
     * holds more than one. Leaves legacy mode for good (until the process restarts). */
    fun applySensors(sensors: Set<String>) {
        handler.post {
            try {
                if (desired == null) abortChain(resumePpg = false)
                val optical = listOf("spo2", "temp", "ppg").firstOrNull { it in sensors }
                val set = sensors.filter { it !in OPTICAL || it == optical }.toSet()
                desired = set
                val service = healthTrackingService
                if (sdkConnected && service != null) syncSensors(service, set)
            } catch (e: Exception) {
                Log.w(TAG, "applySensors failed", e)
            }
        }
    }

    private fun syncSensors(service: HealthTrackingService, set: Set<String>) {
        val active = activeSet(set)
        for ((name, slot) in namedSlots()) if (name !in active) releaseSlot(slot)
        for (name in active) openNamed(service, name)
    }

    /** [set] minus EDA while its duty cycle is in the off phase. */
    private fun activeSet(set: Set<String>): Set<String> =
        if (edaDutyActive() && !edaPhaseOn) set - "eda" else set

    // ---- EDA duty cycle (0.1.9+) -----------------------------------------------------------
    //
    // EDA on for [edaOnMs] out of every [edaPeriodMs] (phone-set in the schedule, 2026-10-20: 5s
    // per 30s) instead of continuously, whenever the current step has EDA at all. Runs on its own
    // clock, independent of the steps; 0 = continuous as before.

    @Volatile
    private var edaOnMs = 0L

    @Volatile
    private var edaPeriodMs = 0L

    @Volatile
    private var edaPhaseOn = true

    private fun edaDutyActive() = edaOnMs in 1 until edaPeriodMs

    private val edaDutyRunnable = object : Runnable {
        override fun run() {
            try {
                if (!edaDutyActive()) return
                edaPhaseOn = !edaPhaseOn
                val service = healthTrackingService
                val set = desired
                if (set != null && "eda" in set && sdkConnected && service != null) {
                    if (edaPhaseOn) {
                        handler.removeCallbacks(edaReleaseRunnable)
                        openEda(service)
                    } else {
                        // Hand over what the SDK still holds for this window first -- releasing
                        // straight away dropped the window's last samples (0.1.11).
                        try {
                            eda.tracker?.flush()
                        } catch (e: Exception) {
                            Log.w(TAG, "eda flush failed", e)
                        }
                        handler.postDelayed(edaReleaseRunnable, EDA_FLUSH_GRACE_MS)
                    }
                }
                handler.postDelayed(this, if (edaPhaseOn) edaOnMs else edaPeriodMs - edaOnMs)
            } catch (e: Exception) {
                Log.w(TAG, "eda duty tick failed", e)
            }
        }
    }

    private val edaReleaseRunnable = Runnable { if (!edaPhaseOn) releaseSlot(eda) }

    /** Sets the EDA duty cycle (0 / 0 = continuous) and restarts it in its on phase. */
    fun setEdaDuty(onMs: Long, periodMs: Long) {
        handler.post {
            handler.removeCallbacks(edaDutyRunnable)
            handler.removeCallbacks(edaReleaseRunnable)
            edaOnMs = onMs
            edaPeriodMs = periodMs
            edaPhaseOn = true
            val service = healthTrackingService
            val set = desired
            if (set != null && "eda" in set && sdkConnected && service != null) openEda(service)
            if (edaDutyActive()) handler.postDelayed(edaDutyRunnable, edaOnMs)
        }
    }

    private fun namedSlots() = listOf(
        "ppg" to ppg, "acc" to acc, "hr" to hr, "eda" to eda, "temp" to temperature, "temp_c" to temperatureContinuous,
        "spo2" to spo2,
    )

    private fun openNamed(service: HealthTrackingService, name: String) {
        when (name) {
            "ppg" -> openPpg(service)
            "acc" -> openAcc(service)
            "hr" -> openHr(service)
            "eda" -> openEda(service)
            "temp" -> openTemperature(service)
            "temp_c" -> openTemperatureContinuous(service)
            "spo2" -> openSpo2(service)
        }
    }

    private fun runHealthCheck() {
        if (!wantConnected) return
        val now = SystemClock.elapsedRealtime()
        if (!sdkConnected) {
            // A retry is normally already pending. If not, and the last attempt never produced
            // any callback at all, start over rather than waiting on it forever.
            if (!handler.hasCallbacks(reconnectRunnable) && now - lastConnectStartedAt > CONNECT_TIMEOUT_MS) {
                scheduleReconnect("watchdog: no connection and no retry pending")
            }
            return
        }
        val service = healthTrackingService ?: return
        desired?.let { set ->
            val active = activeSet(set)
            for ((name, slot) in namedSlots()) {
                if (name !in active) continue
                val stallMs = when (name) {
                    "ppg" -> PPG_STALL_MS
                    "acc" -> ACC_STALL_MS
                    else -> null
                }
                supervise(slot, now, stallMs) { openNamed(service, name) }
            }
            return
        }
        supervise(acc, now, ACC_STALL_MS) { openAcc(service) }
        // HR is the native Auto HR's schedule, EDA's cadence is undocumented: only re-open when
        // missing (after an error), never judge them by silence.
        supervise(hr, now, null) { openHr(service) }
        supervise(eda, now, null) { openEda(service) }
        // PPG is deliberately absent mid-chain.
        if (stage == Stage.IDLE) supervise(ppg, now, PPG_STALL_MS) { openPpg(service) }

        if (ppg.restartCount >= ESCALATE_AFTER_RESTARTS && now - lastEscalationAt >= ESCALATE_MIN_INTERVAL_MS) {
            lastEscalationAt = now
            log("ESCALATE ppg still silent after ${ppg.restartCount} restarts -> full SDK reconnect")
            ppg.restartCount = 0
            doConnect("escalation: PPG not recovering")
        }
    }

    private fun supervise(slot: Slot, now: Long, stallMs: Long?, reopen: () -> Unit) {
        val backoffMs = min(RESTART_BACKOFF_BASE_MS shl min(slot.restartCount, 5), RESTART_BACKOFF_MAX_MS)
        val due = now - slot.lastRestartAt >= backoffMs
        if (slot.tracker == null) {
            if (due) {
                slot.lastRestartAt = now
                slot.restartCount++
                log("TRACKER_REOPEN name=${slot.name} (missing) attempt=${slot.restartCount}")
                reopen()
            }
            return
        }
        if (stallMs == null) return
        val silentMs = now - max(slot.lastDataAt, slot.startedAt)
        if (silentMs > stallMs && due) {
            slot.lastRestartAt = now
            slot.restartCount++
            log("TRACKER_STALL name=${slot.name} silentSec=${silentMs / 1000} -> restart attempt=${slot.restartCount}")
            releaseSlot(slot)
            reopen()
        }
    }

    /** Explicit "get sensors going again" -- asked for by the phone when it sees the watch app
     * answering pings but no sensor data arriving (see the phone's SamsungManager). Re-opens every
     * continuous tracker; reconnects the SDK first if it isn't connected. */
    fun restartSensors(reason: String) {
        handler.post {
            try {
                log("RESTART_SENSORS reason=$reason")
                if (!wantConnected) return@post
                if (!sdkConnected) {
                    doConnect("restartSensors($reason)")
                    return@post
                }
                abortChain(resumePpg = false)
                allSlots().forEach {
                    releaseSlot(it)
                    it.restartCount = 0
                    it.lastRestartAt = 0L
                }
                startContinuousTrackers()
            } catch (e: Exception) {
                Log.w(TAG, "restartSensors failed", e)
            }
        }
    }

    private const val TAG = "SamsungHealthSensor"
    private val OPTICAL = setOf("ppg", "temp", "spo2")
    private const val EDA_FLUSH_GRACE_MS = 1_000L
    // Defaults only -- see [spo2WindowMs] / [temperatureWindowMs].
    const val DEFAULT_SPO2_WINDOW_MS = 30_000L

    // 30s -- confirmed on real hardware that a shorter (15s) window produced almost no valid
    // (status == success) temperature readings, while SpO2's own 30s window reliably produces
    // plenty. Matching that duration gives the underlying algorithm more time to converge.
    // Default only -- see [temperatureWindowMs].
    const val DEFAULT_TEMPERATURE_WINDOW_MS = 30_000L
    private const val MIN_WINDOW_MS = 5_000L
    private const val MAX_WINDOW_MS = 120_000L

    // Chain deadline past its two windows; anything past it means a stage's stop callback was lost.
    private const val CHAIN_SLACK_MS = 2 * 60_000L

    private const val HR_STATUS_SUCCESS = 1
    private const val TEMPERATURE_STATUS_SUCCESS = 0

    private const val RECONNECT_BASE_MS = 3_000L
    private const val RECONNECT_MAX_MS = 60_000L
    private const val CONNECT_TIMEOUT_MS = 20_000L

    // PPG arrives in ~8-12s SDK batches (flushed every ~2s by the service), ACC in ~12s batches.
    private const val PPG_STALL_MS = 45_000L
    private const val ACC_STALL_MS = 90_000L
    private const val RESTART_BACKOFF_BASE_MS = 15_000L
    private const val RESTART_BACKOFF_MAX_MS = 5 * 60_000L
    private const val ESCALATE_AFTER_RESTARTS = 4
    private const val ESCALATE_MIN_INTERVAL_MS = 10 * 60_000L
    private const val ERROR_DISPLAY_MS = 10 * 60_000L
}
