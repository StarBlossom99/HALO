package com.lifecare.p_safety_solution

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * Foreground service owning [SamsungHealthSensorManager]'s connection for as long as the user is
 * wearing the watch -- an Activity-only connection (the previous approach) dies the moment the
 * watch screen turns off or the user leaves the app, which isn't acceptable for continuous
 * monitoring (matches the phone app's own WatchConnectionService, which keeps G08's BLE
 * connection alive the same way).
 *
 * Started (not just bound) from MainActivity once BODY_SENSORS is granted; MainActivity also
 * binds separately (see [LocalBinder]) purely to read whether tracking is currently running, for
 * its own status text -- the service's lifecycle doesn't depend on that binding.
 *
 * Staying alive / coming back (added after an overnight incident where the process was killed,
 * the service stayed dead for hours -- Android delays a background app's START_STICKY restart
 * until the app is next in the foreground -- and only came back when the watch screen was woken):
 *  - [TrackingPrefs] remembers the user wants tracking on, so a recovery path can restart a
 *    dead service via [startIfEnabled]. 10단계(10-4)에서 연결했다: 화면의 '연동 시작'·'연동 해제'와
 *    서비스 시작이 값을 쓰고, 앱 열기([MainActivity]), 재부팅·업데이트([BootReceiver]), 폰의
 *    ping·set_interval([PhoneMessageListenerService])이 되살린다. OS의 START_STICKY 재시작도 그대로 있다.
 *  - Every timer loop below is exception-proof and always re-posts itself: one failing call used
 *    to either kill the process (uncaught on the main thread) or silently end that loop forever.
 *  - [watchdogRunnable] drives [SamsungHealthSensorManager.checkHealth] (SDK reconnect, tracker
 *    restart) and writes a periodic HEARTBEAT to [WatchLifecycleLog]; each start also logs the OS's
 *    recorded reason the previous process died, so the next incident has an actual answer.
 */
class SamsungTrackingService : Service(), SamsungHealthSensorManager.Listener {

    private val relay by lazy { WatchDataRelay(this) }
    private val binder = LocalBinder()

    inner class LocalBinder : android.os.Binder() {
        val isTracking: Boolean get() = this@SamsungTrackingService.isTracking
    }

    @Volatile
    private var isTracking = false

    // PPG/temperature buffer here and flush together in one Bluetooth message rather than each on
    // its own schedule -- far fewer radio wake-ups than relaying per-batch (PPG's own natural
    // ~8-12s/200-300 sample cadence). HR is NOT buffered -- see onHrDeviceBatch's doc.
    //
    // Flushing is a plain free-running timer, independent of exactly when requests arrive -- a
    // self-perpetuating no-op when the buffers happen to be empty (guarded below), so there's no
    // real cost to it running on its own schedule. (Tying flush to request arrival was tried and
    // reverted: it either never fired or fired every other request, which flapped the phone's
    // "connected" state -- confirmed on real hardware.)
    private val handler = Handler(Looper.getMainLooper())
    private val ppgRawBuffer = mutableListOf<SamsungHealthSensorManager.PpgRawSample>()
    private val accBuffer = mutableListOf<SamsungHealthSensorManager.AccSample>()
    private val edaBuffer = mutableListOf<SamsungHealthSensorManager.EdaSample>()
    private val temperatureBuffer = mutableListOf<SamsungHealthSensorManager.SkinTemperatureSample>()
    private val spo2Buffer = mutableListOf<SamsungHealthSensorManager.Spo2Sample>()

    // The buffers are filled from SDK callback threads and drained on the main thread. Unlocked,
    // a drain landing mid-add could lose or corrupt samples (a null element reaching the JSON
    // builder is a NullPointerException on the main thread = process death).
    private val bufferLock = Any()

    private fun <T> drain(list: MutableList<T>): List<T> = synchronized(bufferLock) {
        if (list.isEmpty()) emptyList() else ArrayList(list).also { list.clear() }
    }

    private fun <T> buffer(list: MutableList<T>, samples: List<T>) {
        synchronized(bufferLock) { list.addAll(samples) }
    }

    private val lastErrorLoggedAt = ConcurrentHashMap<String, Long>()

    /** Runs [block] so that nothing it throws can escape: this is called from timer loops and
     * message callbacks on the main thread, where an uncaught exception ends the whole process
     * (and the service with it). Failures are logged (rate-limited per [name]) instead. */
    private fun guarded(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "$name failed", e)
            val now = SystemClock.elapsedRealtime()
            if (now - (lastErrorLoggedAt[name] ?: 0L) >= ERROR_LOG_MIN_INTERVAL_MS) {
                lastErrorLoggedAt[name] = now
                WatchLifecycleLog.log(applicationContext, "ERROR $name ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    // Raw PPG streams to the phone every [ppgFlushIntervalMs] (phone-set, PATH_SET_PPG_INTERVAL). The SDK
    // itself only hands PPG over every ~8-12s, so each tick first asks it to flush what it holds;
    // that data lands in the buffers asynchronously and goes out on the next tick. HR/EDA/ACC are
    // flushed on the same tick (see SamsungHealthSensorManager.flushContinuous) -- HR then reaches
    // [onHrDeviceBatch] every tick instead of in ~10-minute screen-off batches.
    private val ppgFlushRunnable = object : Runnable {
        override fun run() {
            guarded("ppgFlush") {
                SamsungHealthSensorManager.flushContinuous()
                // Only the 3-channel batch is sent -- it already contains GREEN, which the phone
                // derives from it (a separate GREEN batch doubled the traffic).
                val batch = drain(ppgRawBuffer)
                if (batch.isNotEmpty()) relay.sendPpgRawBatch(batch)
                // ACC rides the same tick (0.1.8+): it's flushed out of the SDK here anyway.
                val acc = drain(accBuffer)
                if (acc.isNotEmpty()) relay.sendAccBatch(acc)
                // EDA too (0.1.11): it used to wait for the 60s flush, ~55s late at the phone.
                val eda = drain(edaBuffer)
                if (eda.isNotEmpty()) relay.sendEdaBatch(eda)
            }
            handler.postDelayed(this, nextInterval { ppgFlushIntervalMs() }.coerceAtLeast(MIN_PPG_FLUSH_INTERVAL_MS))
        }
    }

    private fun ppgFlushIntervalMs(): Long =
        getSharedPreferences(PREFS, MODE_PRIVATE).getLong(KEY_PPG_FLUSH_INTERVAL_MS, DEFAULT_PPG_FLUSH_INTERVAL_MS)

    private fun setPpgFlushInterval(intervalMs: Long?) {
        if (intervalMs == null || intervalMs !in MIN_PPG_FLUSH_INTERVAL_MS..MAX_PPG_FLUSH_INTERVAL_MS) return
        if (intervalMs == ppgFlushIntervalMs()) return
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putLong(KEY_PPG_FLUSH_INTERVAL_MS, intervalMs).apply()
        handler.removeCallbacks(ppgFlushRunnable)
        handler.postDelayed(ppgFlushRunnable, intervalMs)
    }

    /** Reading an interval must never be the thing that ends a timer loop. */
    private fun nextInterval(read: () -> Long): Long = try {
        read()
    } catch (e: Exception) {
        Log.w(TAG, "interval read failed", e)
        DEFAULT_PPG_FLUSH_INTERVAL_MS
    }

    private val flushRunnable = object : Runnable {
        override fun run() {
            guarded("flush") {
                val temperature = drain(temperatureBuffer)
                if (temperature.isNotEmpty()) relay.sendSkinTemperatureBatch(temperature)
                val spo2 = drain(spo2Buffer)
                if (spo2.isNotEmpty()) relay.sendSpo2Batch(spo2)
            }
            handler.postDelayed(this, FLUSH_INTERVAL_MS)
        }
    }

    // Watch battery -- plain Android BatteryManager, nothing to do with the Health Sensor SDK
    // (the watch is just an Android device reporting its own battery like any other). Registering
    // for the sticky ACTION_BATTERY_CHANGED broadcast delivers the current level immediately, then
    // again on every real change (level or charging-state) -- no polling needed.
    // ACTION_BATTERY_CHANGED fires far more often than the percent actually changes (voltage/
    // temperature micro-fluctuations also trigger it, confirmed on real hardware: 4 deliveries in
    // 25s with the percent identical every time) -- only relay when the computed percent actually
    // differs from the last one sent, or every send here is a wasted Bluetooth wake for no new
    // information. Charging state rides on the same message ([relayBattery]) and counts as a change
    // of its own -- plugging the charger in at an unchanged percent used to send nothing, so the
    // phone could never learn the watch was charging.
    private var lastSentBatteryPercent: Int? = null
    private var lastSentCharging: Boolean? = null
    private var batteryReceiverRegistered = false

    // HALO 시안 기기 안내(배터리 부족·폰 연결 끊김). 근무 중일 때만 띄운다.
    private var noticeWatcher: DeviceNoticeWatcher? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            guarded("battery") { relayBattery(intent, force = false) }
        }
    }

    /** "On a charger" = a power source is attached (EXTRA_PLUGGED: AC, USB or the wireless pad),
     * deliberately NOT also requiring BATTERY_STATUS_CHARGING: a watch sitting on its dock can
     * report FULL or NOT_CHARGING (e.g. a battery-protection charge limit), and it's still on the
     * charger -- which is what the phone's display is about (the watch isn't being worn). */
    private fun isCharging(intent: Intent): Boolean =
        intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0

    /** Sends the battery level + charging state if either changed since the last send -- or
     * regardless when [force]. The phone asks for a [force]d resend whenever it (re)connects (see
     * the SET_INTERVAL handling below): battery is only sent on change, so a phone app that
     * restarted while the watch sat on the charger would otherwise never learn either value until
     * the next change. */
    private fun relayBattery(intent: Intent, force: Boolean) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return
        val percent = (level * 100) / scale
        val charging = isCharging(intent)
        guarded("battery notice") { noticeWatcher?.onBattery(percent, charging) }
        // 근무 중이 아니면 저절로 보내지 않는다. 폰이 물었을 때와 근무가 시작될 때(force)만 보낸다(0.1.20).
        if (!force && !scheduleCollecting) return
        if (!force && percent == lastSentBatteryPercent && charging == lastSentCharging) return
        lastSentBatteryPercent = percent
        lastSentCharging = charging
        relay.sendBattery(percent, charging)
    }

    // On-wrist state (OffBodyMonitor): sent when the debounced state changes, and again whenever
    // the phone (re)connects -- same "status is only sent on change" caveat as the battery.
    private var offBody: OffBodyMonitor? = null

    private fun resendWear() {
        offBody?.worn?.let { relay.sendWear(it) }
    }

    /** 배터리·착용·앱 정보를 지금 값으로 한 번 보낸다. 폰이 물었을 때와 근무 중으로 바뀔 때 쓴다. */
    private fun sendState() {
        resendBattery()
        resendWear()
        relay.sendWatchInfo(appVersionName(), SamsungHealthSensorManager.edaSupported)
    }

    /** Re-reads the sticky battery broadcast and sends it unconditionally. */
    private fun resendBattery() {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        relayBattery(intent, force = true)
    }

    // Phone -> watch. The watch schedules its own temperature -> SpO2 measurements (see
    // [measureRunnable]) and streams PPG on its own, so the phone's messages are configuration
    // (SET_INTERVAL / SET_PPG_INTERVAL), acknowledgements of logged chunks (ACK), and liveness /
    // recovery: PING (answered with PONG so the phone knows this app is alive), RESTART_SENSORS
    // (the phone sees the watch app answering but no sensor data arriving). REQUEST_MEASURE is the
    // older on-demand trigger, still honoured. HR isn't triggered by any of this -- it's a passive,
    // continuously-registered relay of Samsung's own native Auto HR feature (see
    // SamsungHealthSensorManager's class doc).
    //
    // The mirror image of SamsungManager.kt's own ensureListening -- a runtime MessageClient
    // listener, not a manifest-declared service, for the same reason documented there. 서비스가
    // 죽어 있을 때 되살리는 일은 매니페스트 등록 [PhoneMessageListenerService]가 맡는다(10단계 10-4).
    private val incomingMessageListener = com.google.android.gms.wearable.MessageClient.OnMessageReceivedListener { event: MessageEvent ->
        guarded("incoming ${event.path}") {
            relay.rememberPhone(event.sourceNodeId)
            when (event.path) {
                WatchDataRelay.PATH_REQUEST_MEASURE -> SamsungHealthSensorManager.requestMeasurement()
                WatchDataRelay.PATH_PING -> relay.sendPong(event.sourceNodeId)
                WatchDataRelay.PATH_TIME_REQUEST -> relay.sendTimeReply(event.sourceNodeId, event.data)
                WatchDataRelay.PATH_ACK -> relay.onAck(event.data)
                WatchDataRelay.PATH_SET_INTERVAL -> {
                    // 폰은 근무 중에 1분마다, 근무 밖에는 근무 시작을 누를 때만 이 요청을 보낸다(2026-11-25).
                    // 물어보면 근무 여부와 상관없이 답한다.
                    sendState()
                }
                WatchDataRelay.PATH_SET_SCHEDULE -> setSchedule(String(event.data, Charsets.UTF_8))
                // 10단계 10-6: 근무 하루 시간표.
                WatchDataRelay.PATH_SET_DAY_PLAN -> setDayPlan(String(event.data, Charsets.UTF_8))
                WatchDataRelay.PATH_SET_PPG_INTERVAL -> setPpgFlushInterval(String(event.data, Charsets.UTF_8).toLongOrNull())
                WatchDataRelay.PATH_SET_MEASURE_TIMES -> setMeasureTimes(String(event.data, Charsets.UTF_8))
                WatchDataRelay.PATH_RESTART_SENSORS -> SamsungHealthSensorManager.restartSensors("phone request")
                // 1단계 왕복 시간 측정: 측정 서비스가 받았음을 tracking으로 회신한다.
                WatchDataRelay.PATH_TEST -> WatchDataRelay.sendTestReply(
                    this, event.sourceNodeId, event.data, WatchDataRelay.RECEIVER_TRACKING,
                )
                else -> Unit
            }
        }
    }

    // The watch schedules its own temperature -> SpO2 measurements, so it keeps recording with
    // no phone around. The phone only sets the on/off times (PATH_SET_MEASURE_TIMES): the next
    // measurement falls due [measureOffMs] after the previous one ends ([onMeasurementEnd]).
    //
    // A due measurement waits (analysis-team request 2026-10-14): never during the first
    // [BASELINE_SKIP_MS] after tracking starts (their baseline window, which needs unbroken PPG/IBI),
    // and otherwise until the wrist is still ([isStill]) -- SpO2 succeeds more often at rest and its
    // IBI gap then falls where little happens anyway. If the wrist never settles, it runs regardless
    // once it has waited another off time, so SpO2 is still collected.
    private var serviceStartedAt = 0L
    private var measureDueAt = 0L
    private val measureRunnable = object : Runnable {
        override fun run() {
            // Schedule mode runs its own steps (scheduleRunnable); this loop stays idle.
            if (schedule != null) return
            var delay = MEASURE_RETRY_MS
            guarded("measure") {
                val now = SystemClock.elapsedRealtime()
                if (measureDueAt == 0L) measureDueAt = now
                val off = measureOffMs()
                val pastBaseline = now - serviceStartedAt >= BASELINE_SKIP_MS
                val waited = now - measureDueAt
                if (pastBaseline && (isStill() || waited >= off)) {
                    if (waited > 0) WatchLifecycleLog.log(applicationContext, "MEASURE_RUN after ${waited / 1000}s wait still=${isStill()}")
                    SamsungHealthSensorManager.requestMeasurement()
                    measureDueAt = 0L
                    // Normally replaced by onMeasurementEnd's reschedule; this only covers a chain
                    // that never started (SDK not connected).
                    delay = SamsungHealthSensorManager.temperatureWindowMs + SamsungHealthSensorManager.spo2WindowMs + off
                }
            }
            handler.postDelayed(this, delay)
        }
    }

    // Recent wrist-motion window for [isStill]: (sample time, |acc|) from ACC batches.
    private val motion = ArrayDeque<Pair<Long, Double>>()

    private fun noteMotion(samples: List<SamsungHealthSensorManager.AccSample>) = synchronized(motion) {
        samples.forEach { motion.addLast(it.timestamp to sqrt(it.x.toDouble() * it.x + it.y.toDouble() * it.y + it.z.toDouble() * it.z)) }
        val newest = motion.lastOrNull()?.first ?: return@synchronized
        while (motion.isNotEmpty() && motion.first().first < newest - STILL_WINDOW_MS) motion.removeFirst()
    }

    /** True when the last [STILL_WINDOW_MS] of accelerometer data is recent and barely moves: the
     * spread of |acc| stays under [STILL_STD_RAW] (raw units, ~4000 = 1g; a resting wrist measured
     * ~11-37 on 2026-10-13 data, walking is well over a few hundred). Unknown (no recent ACC) = not still. */
    private fun isStill(): Boolean = synchronized(motion) {
        val newest = motion.lastOrNull()?.first ?: return false
        if (System.currentTimeMillis() - newest > STILL_MAX_AGE_MS || motion.size < STILL_MIN_SAMPLES) return false
        val mean = motion.sumOf { it.second } / motion.size
        val variance = motion.sumOf { (it.second - mean) * (it.second - mean) } / motion.size
        sqrt(variance) < STILL_STD_RAW
    }

    override fun onMeasurementEnd() {
        handler.post {
            handler.removeCallbacks(measureRunnable)
            if (schedule == null) handler.postDelayed(measureRunnable, measureOffMs())
        }
    }

    // ---- Schedule mode (0.1.6+) ----------------------------------------------------------------
    //
    // The phone sends a list of steps (PATH_SET_SCHEDULE): each one a duration and the exact
    // sensors to have open meanwhile. They run in order, starting from the first, and repeat --
    // on the watch's own clock, so measuring carries on with no phone around. The step list is
    // persisted, so it survives restarts. Once a schedule exists the legacy temperature -> SpO2
    // chain (measureRunnable / SET_MEASURE_TIMES / REQUEST_MEASURE) is off.

    /** [sleep]: a rest step (no sensors) during which the watch may sleep -- see [startRestSleep]. */
    private class Step(val name: String, val ms: Long, val sensors: Set<String>, val sleep: Boolean)

    private var schedule: List<Step>? = null
    private var scheduleJson: String? = null
    private var stepIndex = 0

    private val scheduleRunnable = object : Runnable {
        override fun run() {
            var delay = SCHEDULE_RETRY_MS
            var sleep = false
            guarded("schedule") {
                wakeUp()
                val steps = schedule ?: return@guarded
                val step = steps[stepIndex % steps.size]
                stepIndex = (stepIndex + 1) % steps.size
                SamsungHealthSensorManager.applySensors(step.sensors)
                WatchLifecycleLog.log(applicationContext, "STEP ${step.name} ${step.ms / 1000}s sensors=${step.sensors.sorted().joinToString("+").ifEmpty { "none" }}${if (step.sleep) " sleep" else ""}")
                delay = step.ms
                sleep = step.sleep && step.sensors.isEmpty()
            }
            if (schedule == null) return
            // Uptime-based, so it stalls while the watch sleeps -- the alarm below ends a sleeping rest.
            handler.postDelayed(this, delay)
            if (sleep) guarded("rest sleep") { startRestSleep(delay) }
        }
    }

    // ---- Rest-step sleep (0.1.7+) --------------------------------------------------------------
    //
    // During a rest step nothing of ours measures, so the wake lock (held otherwise because Handler
    // timers stop while the CPU sleeps) is let go and the watch can actually sleep -- the point of
    // resting, battery-wise. What's buffered is sent first. An exact alarm wakes the watch when the
    // rest ends and the cycle carries on; until then nothing is sent (only on-change status like
    // wear/battery may still wake it briefly).

    private val restAlarmIntent by lazy {
        PendingIntent.getBroadcast(
            this, 0, Intent(ACTION_REST_END).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private val restEndReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            guarded("rest end") {
                wakeUp()
                WatchLifecycleLog.log(applicationContext, "REST_WAKE")
                handler.removeCallbacks(scheduleRunnable)
                handler.post(scheduleRunnable)
            }
        }
    }

    private var restReceiverRegistered = false

    private val releaseWakeLockRunnable = Runnable {
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    private fun startRestSleep(ms: Long) {
        sendBufferedNow()
        val alarms = getSystemService(AlarmManager::class.java) ?: return
        val at = SystemClock.elapsedRealtime() + ms
        val exact = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()
        if (exact) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, restAlarmIntent)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, restAlarmIntent)
        }
        WatchLifecycleLog.log(applicationContext, "REST_SLEEP ${ms / 1000}s exact=$exact")
        // A moment for what was just sent to leave before the CPU may stop.
        handler.postDelayed(releaseWakeLockRunnable, REST_RELEASE_DELAY_MS)
    }

    /** Back to normal running: wake lock held, no pending rest alarm. Safe to call any time. */
    private fun wakeUp() {
        handler.removeCallbacks(releaseWakeLockRunnable)
        getSystemService(AlarmManager::class.java)?.cancel(restAlarmIntent)
        wakeLock?.let { if (!it.isHeld) it.acquire() }
    }

    /** What the timers would send next, sent right away (before a rest sleep). */
    private fun sendBufferedNow() {
        val ppg = drain(ppgRawBuffer)
        if (ppg.isNotEmpty()) relay.sendPpgRawBatch(ppg)
        val acc = drain(accBuffer)
        if (acc.isNotEmpty()) relay.sendAccBatch(acc)
        val eda = drain(edaBuffer)
        if (eda.isNotEmpty()) relay.sendEdaBatch(eda)
        val temperature = drain(temperatureBuffer)
        if (temperature.isNotEmpty()) relay.sendSkinTemperatureBatch(temperature)
        val spo2 = drain(spo2Buffer)
        if (spo2.isNotEmpty()) relay.sendSpo2Batch(spo2)
    }

    /** Parses and validates a PATH_SET_SCHEDULE payload; null if unusable. Zero-length steps are
     * dropped (e.g. a rest time of 0). */
    private fun parseSchedule(json: String): List<Step>? = try {
        val array = JSONObject(json).getJSONArray("steps")
        val steps = (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            val sensors = o.optJSONArray("sensors")
            Step(
                name = o.optString("name", "step$i"),
                ms = o.getLong("ms"),
                sensors = (0 until (sensors?.length() ?: 0)).map { sensors!!.getString(it) }.filter { it in KNOWN_SENSORS }.toSet(),
                sleep = o.optBoolean("sleep", false),
            )
        }.filter { it.ms > 0 }
        steps.takeIf { s -> s.isNotEmpty() && s.size <= MAX_STEPS && s.all { it.ms <= MAX_STEP_MS } }
    } catch (e: Exception) {
        Log.w(TAG, "bad schedule: $json", e)
        null
    }

    /** A new schedule restarts from its first step; the same one again (re-sent on every phone
     * reconnect) leaves the running cycle alone. */
    private fun setSchedule(json: String) {
        // 폰은 근무 종료 때 센서 없는 일정을 이 경로로 보낸다. 하루 시간표가 돌고 있으면 끝낸다(10단계).
        noticeWatcher?.onPhoneContact()
        clearDayPlan("set_schedule")
        // 센서 없는 일정(근무 종료)이면 '내 몸의 신호'에 지난 근무 값이 남지 않게 비운다(PR #114 리뷰).
        parseSchedule(json)?.let { steps -> if (steps.none { it.sensors.isNotEmpty() }) WatchSignals.clear() }
        if (json == scheduleJson) return
        val steps = parseSchedule(json) ?: return
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_SCHEDULE, json).apply()
        WatchLifecycleLog.log(applicationContext, "SCHEDULE_SET ${steps.joinToString(" -> ") { "${it.name} ${it.ms / 1000}s" }}")
        startSchedule(json, steps)
    }

    private fun startSchedule(json: String, steps: List<Step>) {
        scheduleJson = json
        schedule = steps
        // 홈 '근무 전' 판단용: 센서를 켜는 단계가 있으면 근무 중 일정이다(근무 종료 때 오는 일정은 센서 없음).
        val wasCollecting = scheduleCollecting
        scheduleCollecting = steps.any { it.sensors.isNotEmpty() }
        // 근무 중으로 바뀌면 근무 밖에서 보내지 않은 배터리·착용·앱 정보를 한 번 보낸다(0.1.20).
        if (!wasCollecting && scheduleCollecting) handler.post { guarded("duty state") { sendState() } }
        stepIndex = 0
        // Optional {"edaDuty": {"onMs", "periodMs"}} (0.1.9+); absent = EDA continuous.
        val duty = runCatching { JSONObject(json).optJSONObject("edaDuty") }.getOrNull()
        val onMs = duty?.optLong("onMs", 0L) ?: 0L
        val periodMs = duty?.optLong("periodMs", 0L) ?: 0L
        SamsungHealthSensorManager.setEdaDuty(onMs, periodMs)
        if (onMs > 0) WatchLifecycleLog.log(applicationContext, "EDA_DUTY ${onMs / 1000}s per ${periodMs / 1000}s")
        handler.removeCallbacks(measureRunnable)
        handler.removeCallbacks(scheduleRunnable)
        handler.post(scheduleRunnable)
    }

    // ---- 하루 시간표(10단계 10-6) ----------------------------------------------------------------
    //
    // 폰이 근무 시작 때 보낸 하루 시간표를 워치 시계로 돌린다. 구간이 바뀌는 시각마다 그 구간의 측정 방식(steps)으로
    // startSchedule을 다시 부르고, 원시 PPG 전송 여부를 바꾼다. 계획은 저장해 서비스가 다시 떠도 이어서 돈다.
    // 휴식 단계에서 워치를 재우지 않으므로(sleep 없음) wake lock이 잡혀 있어 Handler 타이머가 멈추지 않는다.

    private var dayPlan: WatchDayPlan? = null
        set(value) {
            field = value
            // 홈('근무 전' 알약)이 읽을 수 있게 같은 값을 둔다.
            activeDayPlan = value
        }
    private var segmentIndex = -1

    // 원시 PPG를 폰으로 보낼지. 하루 시간표의 기준선·휴식 창에서만 참이다. 하루 시간표가 없으면 예전처럼 늘 보낸다.
    @Volatile
    private var rawPpgEnabled = true

    // 근처 폰이 오래 안 보여 하루 시간표 측정을 멈췄는지([DeviceNoticeWatcher], 2026-11-25 팀 결정). 시간표는 지우지 않고
    // 센서 없는 일정을 돌리며, 폰이 다시 보이거나 일정을 보내면 지금 구간부터 이어 잰다. 근무가 끝났으면 폰이 센서 없는
    // 일정을 보내 시간표를 지운다(근무 밖 1분마다).
    private var phoneAwayPaused = false

    /** 폰 멀어짐 측정 멈춤을 켜거나 끈다. 바뀌면 지금 구간을 다시 적용한다. */
    private fun setPhoneAwayPaused(paused: Boolean) {
        if (paused == phoneAwayPaused) return
        phoneAwayPaused = paused
        if (dayPlan == null) return
        WatchLifecycleLog.log(applicationContext, if (paused) "DAY_PLAN_PAUSED phone_away" else "DAY_PLAN_UNPAUSED")
        segmentIndex = -1
        handler.removeCallbacks(segmentRunnable)
        handler.post(segmentRunnable)
    }

    private val segmentRunnable = object : Runnable {
        override fun run() {
            var delay = SCHEDULE_RETRY_MS
            guarded("day plan") { delay = applySegment() }
            if (dayPlan != null) handler.postDelayed(this, delay)
        }
    }

    /** 지금 시각의 구간을 적용하고, 다음 구간까지 기다릴 ms를 돌려준다. */
    private fun applySegment(): Long {
        val plan = dayPlan ?: return SCHEDULE_RETRY_MS
        val now = System.currentTimeMillis()
        val index = plan.indexAt(now)
        if (index < 0) return (plan.segments.first().at - now).coerceAtLeast(MIN_SEGMENT_WAIT_MS)
        if (index != segmentIndex) {
            val segment = plan.segments[index]
            finishSpo2Attempt()
            // 폰 멀어짐으로 멈췄으면 구간과 상관없이 센서를 끈다.
            var json = if (phoneAwayPaused) IDLE_STEPS else plan.stepsJson(segment)
            // 10-5: SpO2는 손목이 정지해 있을 때만 잰다. 움직이면 이번 휴식은 건너뛰고 다시 시도하지 않는다
            // (2026-11-13 결정). 건너뛴 구간은 SpO2 대신 연속 측정(원시 PPG는 보내지 않음)이다.
            if (!phoneAwayPaused && segment.mode == MODE_SPO2) {
                if (isStill()) {
                    spo2Attempt = Spo2Attempt()
                    WatchLifecycleLog.log(applicationContext, "SPO2_START")
                } else {
                    json = SPO2_SKIP_STEPS
                    WatchLifecycleLog.log(applicationContext, "SPO2_SKIPPED moving")
                }
            }
            val steps = json?.let { parseSchedule(it) }
            if (json != null && steps != null) {
                segmentIndex = index
                rawPpgEnabled = segment.rawPpg && !phoneAwayPaused
                val pausedNote = if (phoneAwayPaused) " paused=phone_away" else ""
                WatchLifecycleLog.log(applicationContext, "SEGMENT ${segment.name} mode=${segment.mode} rawPpg=${segment.rawPpg}$pausedNote ($index/${plan.segments.size})")
                startSchedule(json, steps)
            }
        }
        val next = plan.segments.getOrNull(index + 1) ?: return HOURLY_CHECK_MS
        return (next.at - now).coerceAtLeast(MIN_SEGMENT_WAIT_MS)
    }

    /** SpO2 한 번의 결과. 값은 남기지 않고 표본 수·마지막 상태·성공 여부만 센다(성공률 기록용). */
    private class Spo2Attempt {
        var samples = 0
        var lastStatus: Int? = null
        var success = false
        // 성공해서 SpO2 센서를 일찍 껐는지. 한 번만 끈다.
        var stopped = false
    }

    // 지금 재고 있는 SpO2. SpO2 구간이 끝나 다음 구간으로 넘어갈 때 결과를 남기고 비운다.
    @Volatile
    private var spo2Attempt: Spo2Attempt? = null

    /** SpO2 구간이 끝났으면 결과를 남긴다. 성공은 측정 완료(상태 2)이고 값이 있는 표본이 하나라도 있는 것이다. */
    private fun finishSpo2Attempt() {
        val attempt = spo2Attempt ?: return
        spo2Attempt = null
        WatchLifecycleLog.log(applicationContext, "SPO2_RESULT success=${attempt.success} samples=${attempt.samples} lastStatus=${attempt.lastStatus}")
    }

    /** 폰이 보낸 하루 시간표. 같은 id면(재연결 때 다시 보냄) 이어서 돌고, 다르면 저장하고 지금 구간부터 시작한다. */
    private fun setDayPlan(json: String) {
        val plan = WatchDayPlan.parse(json)
        if (plan == null) {
            WatchLifecycleLog.log(applicationContext, "DAY_PLAN_BAD")
            return
        }
        // 폰이 보낸 시간표이므로 기기 안내가 믿어도 된다(재부팅 뒤 이어 돌던 시간표를 폰이 다시 보낸 경우 포함).
        noticeWatcher?.onPlanFromPhone()
        // 폰과 닿았으므로 폰 멀어짐 멈춤을 푼다. 같은 시간표면 아래에서 바로 돌아가므로 여기서 지금 구간을 다시 적용한다.
        setPhoneAwayPaused(false)
        if (plan.id == dayPlan?.id) {
            WatchLifecycleLog.log(applicationContext, "DAY_PLAN_SAME ${plan.id}")
            return
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_DAY_PLAN, json).apply()
        WatchLifecycleLog.log(applicationContext, "DAY_PLAN_SET ${plan.id} segments=${plan.segments.size}")
        startDayPlan(plan)
    }

    private fun startDayPlan(plan: WatchDayPlan) {
        dayPlan = plan
        segmentIndex = -1
        handler.removeCallbacks(segmentRunnable)
        handler.post(segmentRunnable)
    }

    /** 하루 시간표를 끝낸다(근무 종료의 set_schedule). 원시 PPG는 예전처럼 늘 보낸다. */
    private fun clearDayPlan(reason: String) {
        if (dayPlan == null) return
        finishSpo2Attempt()
        WatchLifecycleLog.log(applicationContext, "DAY_PLAN_CLEARED ${dayPlan?.id} reason=$reason")
        dayPlan = null
        segmentIndex = -1
        rawPpgEnabled = true
        phoneAwayPaused = false
        handler.removeCallbacks(segmentRunnable)
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_DAY_PLAN).apply()
    }

    private fun appVersionName(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"

    private fun measureOffMs(): Long =
        getSharedPreferences(PREFS, MODE_PRIVATE).getLong(KEY_MEASURE_OFF_MS, DEFAULT_MEASURE_OFF_MS)

    /** "temp,spo2,off" in ms (PATH_SET_MEASURE_TIMES). Windows apply from the next chain; a new off
     * time restarts the wait unless a chain is running (its end reschedules anyway). Legacy mode
     * only -- ignored once a schedule is running. */
    private fun setMeasureTimes(payload: String) {
        if (schedule != null) return
        val (temp, spo2, off) = payload.split(",").mapNotNull { it.trim().toLongOrNull() }.takeIf { it.size == 3 } ?: return
        if (off !in MIN_MEASURE_OFF_MS..MAX_MEASURE_OFF_MS) return
        if (!SamsungHealthSensorManager.setTemperatureWindowMs(temp) || !SamsungHealthSensorManager.setSpo2WindowMs(spo2)) return
        val offChanged = off != measureOffMs()
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putLong(KEY_TEMP_WINDOW_MS, temp)
            .putLong(KEY_SPO2_WINDOW_MS, spo2)
            .putLong(KEY_MEASURE_OFF_MS, off)
            .apply()
        if (offChanged && !SamsungHealthSensorManager.status().measuring) {
            handler.removeCallbacks(measureRunnable)
            measureDueAt = 0L
            handler.postDelayed(measureRunnable, off)
        }
    }

    // Retries unacked/unsent chunks (e.g. after reconnect) and drops ones past 12h.
    private val maintenanceRunnable = object : Runnable {
        private var ticks = 0
        override fun run() {
            guarded("maintenance") {
                relay.pump()
                if (ticks++ % 120 == 0) relay.prune()
            }
            handler.postDelayed(this, MAINTENANCE_INTERVAL_MS)
        }
    }

    // Drives the SDK-level self-healing (reconnect / tracker restart, see
    // SamsungHealthSensorManager.checkHealth) and leaves a periodic HEARTBEAT in the lifecycle log
    // so a future stall can be dated and its stream-by-stream state read off afterwards.
    private var lastHeartbeatAt = 0L
    private val watchdogRunnable = object : Runnable {
        override fun run() {
            guarded("watchdog") {
                SamsungHealthSensorManager.checkHealth()
                val now = SystemClock.elapsedRealtime()
                if (now - lastHeartbeatAt >= HEARTBEAT_INTERVAL_MS) {
                    lastHeartbeatAt = now
                    WatchLifecycleLog.log(applicationContext, heartbeatText())
                }
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    private fun heartbeatText(): String {
        val s = SamsungHealthSensorManager.status()
        fun age(sec: Long?) = sec?.let { "${it}s" } ?: "-"
        return "HEARTBEAT sdk=${s.sdkConnected} reconnectAttempt=${s.reconnectAttempt} measuring=${s.measuring} " +
            "ppgAge=${age(s.ppgAgeSec)} accAge=${age(s.accAgeSec)} hrAge=${age(s.hrAgeSec)} error=${s.lastError ?: "-"}"
    }

    // Handler timers run on uptime, which stops while the watch sleeps -- without this the 1s PPG
    // stream (and the 60s flush) stall whenever the screen is off.
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val app = applicationContext
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            // Rejected (BODY_SENSORS missing / the OS refusing a background FGS start). Letting
            // this escape crashed the process on every attempt -- stop quietly and say why.
            WatchLifecycleLog.log(app, "SERVICE_FOREGROUND_REJECTED ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return
        }
        isRunning = true
        // 10-4: 서비스가 떴다는 것은 사용자가 측정을 켰거나(화면) 켜 둔 것을 되살린 것이다. 0.1.13 이하에서
        // 업데이트한 워치는 이 값이 비어 있으므로, 여기서도 남겨 다음 재부팅부터 자동 재시작이 되게 한다.
        TrackingPrefs.setEnabled(app, true)
        WatchLifecycleLog.log(app, "SERVICE_ONCREATE bodySensorsBackground=${hasBackgroundSensorsPermission(app)}")
        WatchLifecycleLog.logPreviousExitReasons(app)
        wakeLock = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "psafety:watchTracking")
            ?.apply { setReferenceCounted(false); acquire() }
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        ContextCompat.registerReceiver(this, restEndReceiver, IntentFilter(ACTION_REST_END), ContextCompat.RECEIVER_NOT_EXPORTED)
        restReceiverRegistered = true
        batteryReceiverRegistered = true
        Wearable.getMessageClient(this).addListener(incomingMessageListener)
        guarded("offBody start") {
            offBody = OffBodyMonitor(app) { worn ->
                WatchLifecycleLog.log(app, "OFFBODY worn=$worn")
                // 근무 중에만 저절로 보낸다. 근무 밖에는 폰이 근무 시작 때 물어볼 때만 답한다(0.1.20).
                if (scheduleCollecting) guarded("wear relay") { relay.sendWear(worn) }
            }.also { monitor ->
                if (!monitor.start()) WatchLifecycleLog.log(app, "OFFBODY unavailable (no off-body sensor on this watch)")
            }
        }
        SamsungHealthSensorManager.init(app)
        getSharedPreferences(PREFS, MODE_PRIVATE).let { prefs ->
            SamsungHealthSensorManager.setTemperatureWindowMs(prefs.getLong(KEY_TEMP_WINDOW_MS, SamsungHealthSensorManager.DEFAULT_TEMPERATURE_WINDOW_MS))
            SamsungHealthSensorManager.setSpo2WindowMs(prefs.getLong(KEY_SPO2_WINDOW_MS, SamsungHealthSensorManager.DEFAULT_SPO2_WINDOW_MS))
        }
        serviceStartedAt = SystemClock.elapsedRealtime()
        SamsungHealthSensorManager.addListener(this)
        SamsungHealthSensorManager.connect()
        handler.postDelayed(flushRunnable, FLUSH_INTERVAL_MS)
        handler.postDelayed(ppgFlushRunnable, nextInterval { ppgFlushIntervalMs() })
        // 같은 프로세스에서 서비스가 다시 떴을 때 앞 서비스의 값이 남지 않게 한다.
        scheduleCollecting = false
        val savedSchedule = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_SCHEDULE, null)
        val savedSteps = savedSchedule?.let { parseSchedule(it) }
        if (savedSchedule != null && savedSteps != null) {
            startSchedule(savedSchedule, savedSteps)
        } else {
            // 받은 일정이 없으면(새로 설치) 센서를 켜지 않고 폰의 근무 시작을 기다린다(0.1.20). 그 전에는 옛 연속 측정으로 시작했다.
            parseSchedule(IDLE_STEPS)?.let { startSchedule(IDLE_STEPS, it) }
        }
        // 10단계: 저장된 하루 시간표가 있으면 지금 구간부터 이어서 돈다(재부팅·서비스 재시작).
        // 이어 도는 시간표는 기기 안내가 폰 확인 전까지 믿지 않는다(아래 noticeWatcher, PR #102 리뷰 2번).
        val resumedPlan = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_DAY_PLAN, null)
            ?.let { WatchDayPlan.parse(it) }
            ?.let {
                WatchLifecycleLog.log(app, "DAY_PLAN_RESUME ${it.id}")
                startDayPlan(it)
            } != null
        handler.post(maintenanceRunnable)
        handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
        noticeWatcher = DeviceNoticeWatcher(app, handler, { dayPlan }) { paused -> setPhoneAwayPaused(paused) }.also {
            if (resumedPlan) it.onPlanResumed()
            it.start()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent means Android restarted this START_STICKY service on its own after killing
        // the process -- the strongest direct evidence of a kill this log can capture.
        WatchLifecycleLog.log(
            applicationContext,
            "SERVICE_ONSTARTCOMMAND intent=${if (intent == null) "null (restarted by system after kill)" else "normal"}",
        )
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Deliberately not stopping -- tracking must outlive the app being dismissed from Recents.
        WatchLifecycleLog.log(applicationContext, "SERVICE_ONTASKREMOVED (not stopping)")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // Only fires for a clean stop (the toggle, or the OS stopping the service while the
        // process lives) -- a hard process kill skips this entirely, see WatchLifecycleLog.
        WatchLifecycleLog.log(applicationContext, "SERVICE_ONDESTROY")
        isRunning = false
        handler.removeCallbacks(flushRunnable)
        handler.removeCallbacks(ppgFlushRunnable)
        handler.removeCallbacks(measureRunnable)
        handler.removeCallbacks(scheduleRunnable)
        handler.removeCallbacks(segmentRunnable)
        handler.removeCallbacks(releaseWakeLockRunnable)
        getSystemService(AlarmManager::class.java)?.cancel(restAlarmIntent)
        if (restReceiverRegistered) {
            try {
                unregisterReceiver(restEndReceiver)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "rest receiver was not registered", e)
            }
            restReceiverRegistered = false
        }
        handler.removeCallbacks(maintenanceRunnable)
        handler.removeCallbacks(watchdogRunnable)
        noticeWatcher?.stop()
        noticeWatcher = null
        if (batteryReceiverRegistered) {
            try {
                unregisterReceiver(batteryReceiver)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "battery receiver was not registered", e)
            }
            batteryReceiverRegistered = false
        }
        Wearable.getMessageClient(this).removeListener(incomingMessageListener)
        offBody?.stop()
        offBody = null
        SamsungHealthSensorManager.removeListener(this)
        SamsungHealthSensorManager.disconnect()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onConnected() {
        isTracking = true
        // 폰의 요청이 SDK 연결보다 먼저 오면 EDA 지원 여부가 빠지므로, 알게 된 뒤 다시 보낸다. 근무 중에만 보낸다(0.1.20).
        if (scheduleCollecting) relay.sendWatchInfo(appVersionName(), SamsungHealthSensorManager.edaSupported)
    }

    override fun onDisconnected() {
        isTracking = false
    }

    override fun onConnectionFailed(message: String) {
        isTracking = false
    }

    override fun onPpgGreenBatch(samples: List<SamsungHealthSensorManager.PpgGreenSample>) = Unit

    override fun onPpgRawBatch(samples: List<SamsungHealthSensorManager.PpgRawSample>) {
        // 10단계: 하루 시간표의 작업·점심 구간에서는 원시 PPG를 보내지 않는다(센서는 켬, 배터리·전송량 절약).
        if (!rawPpgEnabled) return
        buffer(ppgRawBuffer, samples)
    }

    override fun onAccBatch(samples: List<SamsungHealthSensorManager.AccSample>) {
        // RELAY_ACC_TO_PHONE = true (flipped on 2026-09-21, was off): phone-side IMU panel now
        // uses the watch's own accelerometer instead of the phone's, per explicit user request
        // ("imu 센서 워치데이터로 변경") -- see vital_signs_screen.dart's _accelFromSamsung.
        if (RELAY_ACC_TO_PHONE) buffer(accBuffer, samples)
        noteMotion(samples)
    }

    override fun onEdaBatch(samples: List<SamsungHealthSensorManager.EdaSample>) {
        buffer(edaBuffer, samples)
    }

    /** Sent immediately, not buffered into the FLUSH_INTERVAL_MS cycle -- the phone would rather
     * see it as soon as it exists. Arrives once per PPG flush tick now that HR is flushed with PPG
     * (see [ppgFlushRunnable]), so this is one message per tick. Runs on an SDK callback thread,
     * hence [guarded]. */
    override fun onHrDeviceBatch(samples: List<SamsungHealthSensorManager.HrDeviceSample>) {
        // 워치 '내 몸의 신호' 화면용 최신값(폰으로 보내는 것과 별개).
        guarded("hr signals") { WatchSignals.onHr(samples) }
        guarded("hr relay") { relay.sendHrDeviceBatch(samples) }
    }

    override fun onSkinTemperatureBatch(samples: List<SamsungHealthSensorManager.SkinTemperatureSample>) {
        guarded("temperature signals") { WatchSignals.onSkinTemperature(samples) }
        buffer(temperatureBuffer, samples)
    }

    /** Buffered like PPG/ACC/EDA/temperature (NOT sent immediately) -- SPO2_ON_DEMAND's
     * onDataReceived (see SamsungHealthSensorManager.openSpo2's doc) fires tens of times
     * per second for its whole 30s window rather than once, so relaying each callback as its own
     * message flooded the phone with ~35 messages/sec: confirmed on real hardware to pile up
     * hundreds of synchronous parse+DB-write+UI-notify cycles on the phone's main isolate and
     * trigger a 10s ANR ("Input dispatching timed out"). Buffering collapses the whole burst into
     * one message per [FLUSH_INTERVAL_MS], same as the other high-frequency streams. */
    override fun onSpo2Batch(samples: List<SamsungHealthSensorManager.Spo2Sample>) {
        guarded("spo2 signals") { WatchSignals.onSpo2(samples) }
        // 10-5: 하루 시간표의 SpO2 시도 결과를 센다(값은 남기지 않음).
        spo2Attempt?.let { attempt ->
            attempt.samples += samples.size
            samples.lastOrNull()?.let { attempt.lastStatus = it.status }
            if (samples.any { it.status == SPO2_STATUS_COMPLETED && it.spo2 > 0 }) attempt.success = true
            // 측정이 끝났으면 남은 구간 동안 SpO2를 켜 두지 않는다(2026-11-16 실기기: 끝난 뒤에도 초당 약 77개 표본이
            // 계속 나와 폰 저장량·배터리를 썼다). 남은 시간은 SpO2를 뺀 연속 측정이다.
            if (attempt.success && !attempt.stopped) {
                attempt.stopped = true
                handler.post {
                    guarded("spo2 done") {
                        if (spo2Attempt === attempt) {
                            parseSchedule(SPO2_SKIP_STEPS)?.let { startSchedule(SPO2_SKIP_STEPS, it) }
                            WatchLifecycleLog.log(applicationContext, "SPO2_DONE samples=${attempt.samples}")
                        }
                    }
                }
            }
        }
        buffer(spo2Buffer, samples)
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "P-Safety 측정", NotificationManager.IMPORTANCE_LOW),
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("P-Safety Watch")
            .setContentText("측정 중")
            // 작은 아이콘은 알파만 쓰이므로 흰 단색 HALO 아이콘을 쓴다(이슈 #108).
            .setSmallIcon(R.drawable.ic_stat_halo)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "SamsungTrackingService"
        private const val CHANNEL_ID = "samsung_tracking"
        private const val NOTIFICATION_ID = 1

        /** Lifecycle flag for the on-watch toggle UI ([MainActivity]) to re-sync against when it
         *  (re)opens -- true between [onCreate] and [onDestroy]. Not a substitute for the bound
         *  [LocalBinder.isTracking] (which reflects the SDK connection specifically). */
        @Volatile
        @JvmStatic
        var isRunning = false
            private set

        /** 지금 돌고 있는 하루 시간표(없으면 null). 홈이 '근무 전'인지 볼 때 쓴다. 서비스가 끝나면 null. */
        @Volatile
        @JvmStatic
        var activeDayPlan: WatchDayPlan? = null
            private set

        /** 지금 도는 반복 일정에 센서를 켜는 단계가 있는지(근무 중 운영 일정이면 참, 근무 종료 뒤 센서 없는 일정·일정 없음이면 거짓). */
        @Volatile
        @JvmStatic
        var scheduleCollecting = false
            private set

        /**
         * 기기 안내([DeviceNoticeWatcher])가 지금 하루 시간표를 믿는지. 재부팅 뒤 이어 도는 옛 시간표는 폰 확인 전까지 거짓이다.
         * 홈 '근무 전'도 같은 기준을 쓴다(PR #114 리뷰 3번).
         */
        @Volatile
        @JvmStatic
        var dayPlanTrusted = true
            internal set

        /**
         * 홈의 '근무 전' 알약을 띄울 때인지. 측정 서비스가 돌고 있을 때만 참이 될 수 있다.
         * - 하루 시간표가 없으면 반복 일정으로 본다. 센서가 켜진 운영 일정(105초/15초)이면 근무 중이다. 폰은 워치가 하루 시간표를
         *   아는지 확인하기 전(근무 시작 직후 약 1분)이나 하루 시간표 전송이 실패하면 운영 일정을 보내기 때문이다(PR #114 리뷰 1번).
         *   센서 없는 일정(근무 종료)이나 일정이 없으면 근무 전이다.
         * - 하루 시간표가 있어도 기기 안내가 아직 믿지 않는 옛 시간표면(재부팅 뒤 폰 확인 전, #89) 근무 전으로 본다.
         * - 그 밖에는 첫 구간 전이거나 '끝' 구간이면 근무 전. 점심은 근무 중으로 본다.
         */
        fun isOffDuty(now: Long = System.currentTimeMillis()): Boolean {
            if (!isRunning) return false
            val plan = activeDayPlan ?: return !scheduleCollecting
            if (!dayPlanTrusted) return true
            val index = plan.indexAt(now)
            return index < 0 || plan.segments[index].name == "end"
        }

        /** Brings the service back if the user wants tracking on ([TrackingPrefs]) but it isn't
         * running -- the one entry point for every recovery path (Activity open, boot, phone
         * message). Never throws: a refused start (no BODY_SENSORS, or the OS not allowing a
         * background foreground-service start) is logged and reported as false. */
        @JvmStatic
        fun startIfEnabled(context: Context, reason: String): Boolean {
            val app = context.applicationContext
            if (isRunning || !TrackingPrefs.isEnabled(app)) return false
            // 10-3: 관리자 워치는 측정하지 않는다(알림만 받음).
            if (WatchRole.isManager(app)) {
                WatchLifecycleLog.log(app, "SERVICE_START_SKIPPED reason=$reason (manager watch)")
                return false
            }
            if (app.checkSelfPermission(Manifest.permission.BODY_SENSORS) != PackageManager.PERMISSION_GRANTED) {
                WatchLifecycleLog.log(app, "SERVICE_START_SKIPPED reason=$reason (BODY_SENSORS not granted)")
                return false
            }
            return try {
                ContextCompat.startForegroundService(app, Intent(app, SamsungTrackingService::class.java))
                WatchLifecycleLog.log(app, "SERVICE_START_REQUESTED reason=$reason")
                true
            } catch (e: Exception) {
                WatchLifecycleLog.log(app, "SERVICE_START_REJECTED reason=$reason ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }

        /** BODY_SENSORS_BACKGROUND is what lets the health foreground service keep reading sensors
         * (and be restarted) while the app isn't on screen. Without it, tracking works only as long
         * as the screen is on -- the on-watch status line warns about this. API 33+ only. */
        @JvmStatic
        fun hasBackgroundSensorsPermission(context: Context): Boolean =
            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU ||
                context.checkSelfPermission("android.permission.BODY_SENSORS_BACKGROUND") == PackageManager.PERMISSION_GRANTED

        // Must stay comfortably under SamsungManager.kt's CONNECTION_TIMEOUT_MS (90s) so the
        // phone never goes a full timeout window without hearing from us.
        private const val FLUSH_INTERVAL_MS = 60_000L
        private const val KEY_PPG_FLUSH_INTERVAL_MS = "ppg_flush_interval_ms"
        private const val DEFAULT_PPG_FLUSH_INTERVAL_MS = 2_000L
        private const val MIN_PPG_FLUSH_INTERVAL_MS = 1_000L
        private const val MAX_PPG_FLUSH_INTERVAL_MS = 60_000L
        private const val MAINTENANCE_INTERVAL_MS = 5_000L
        private const val WATCHDOG_INTERVAL_MS = 15_000L
        private const val HEARTBEAT_INTERVAL_MS = 5 * 60_000L
        private const val ERROR_LOG_MIN_INTERVAL_MS = 60_000L
        private const val PREFS = "tracking"
        private const val KEY_TEMP_WINDOW_MS = "temp_window_ms"
        private const val KEY_SPO2_WINDOW_MS = "spo2_window_ms"
        private const val KEY_MEASURE_OFF_MS = "measure_off_ms"
        // 540s off + 30s + 30s on = a 10-min cycle (analysis team, student watches).
        private const val DEFAULT_MEASURE_OFF_MS = 540_000L
        private const val MIN_MEASURE_OFF_MS = 10_000L
        private const val MAX_MEASURE_OFF_MS = 60 * 60_000L
        private const val BASELINE_SKIP_MS = 5 * 60_000L
        private const val MEASURE_RETRY_MS = 10_000L
        private const val STILL_WINDOW_MS = 10_000L
        private const val STILL_MAX_AGE_MS = 20_000L
        private const val STILL_MIN_SAMPLES = 100
        private const val STILL_STD_RAW = 100.0
        private const val RELAY_ACC_TO_PHONE = true
        private const val KEY_SCHEDULE = "schedule_json"
        // 10단계 하루 시간표 저장 키와 구간 대기 시간.
        private const val KEY_DAY_PLAN = "day_plan_json"

        // 받은 일정이 없을 때 쓰는 센서 없는 일정. 폰 WatchLink.IDLE_SCHEDULE_JSON과 같은 뜻이다.
        private const val IDLE_STEPS = """{"steps":[{"name":"idle","ms":60000,"sensors":[]}]}"""
        private const val MIN_SEGMENT_WAIT_MS = 1_000L
        // 10-5 SpO2 구간 이름과, 움직여서 건너뛸 때 대신 쓰는 연속 측정. 측정 완료 상태는 SDK SpO2Set.STATUS 2다.
        private const val MODE_SPO2 = "spo2"
        private const val SPO2_STATUS_COMPLETED = 2
        private const val SPO2_SKIP_STEPS =
            "{\"steps\":[{\"name\":\"spo2_skip\",\"ms\":45000,\"sensors\":[\"ppg\",\"temp_c\",\"acc\",\"hr\"]}]}"
        private const val HOURLY_CHECK_MS = 60 * 60_000L
        private const val ACTION_REST_END = "com.lifecare.p_safety_solution.REST_END"
        private const val REST_RELEASE_DELAY_MS = 3_000L
        private const val SCHEDULE_RETRY_MS = 10_000L
        private const val MAX_STEPS = 10
        private const val MAX_STEP_MS = 60 * 60_000L
        private val KNOWN_SENSORS = setOf("ppg", "acc", "hr", "eda", "temp", "temp_c", "spo2")
    }
}
