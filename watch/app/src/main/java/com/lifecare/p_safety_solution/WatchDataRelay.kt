package com.lifecare.p_safety_solution

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Wearable
import org.json.JSONArray
import org.json.JSONObject

/**
 * Relays [SamsungHealthSensorManager] batches to the phone app over the standard Wear OS Data
 * Layer API (MessageClient) -- not a Samsung-specific API, just the normal watch-to-phone
 * channel every Wear OS app uses. The phone side listens via a runtime MessageClient listener in
 * the p_safety_solution app's `com.lifecare.p_safety_solution.samsung` package (see
 * SamsungManager.kt's class doc).
 *
 * Back to the plain [Wearable.getNodeClient] connected-nodes list (not CapabilityClient) -- now
 * that this app shares the phone app's applicationId (see build.gradle.kts's doc for why that
 * match was the actual fix), Play Services' implicit package-name-based AppKey resolution has
 * something to match again. CapabilityClient-based discovery was tried first (matches Google's
 * docs for cross-package-name apps) but consistently returned 0 nodes on real hardware, on Wear
 * OS Powered by Samsung, across two different phones -- so this reverts to the simpler approach
 * Samsung's own official companion-app guide uses.
 */
class WatchDataRelay(private val context: Context) {

    private val store = WatchLogStore(context)
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Data goes only to the phone -- its node id is remembered from the phone's own messages
     * (ping/request/ack/config). Until one arrives, falls back to every connected node. */
    fun rememberPhone(nodeId: String) {
        if (prefs.getString(KEY_PHONE_NODE, null) != nodeId) prefs.edit().putString(KEY_PHONE_NODE, nodeId).apply()
    }

    /** Phone acknowledged these chunk ids (JSON array) -- they're safe on the phone, drop them. */
    fun onAck(payload: ByteArray) {
        val array = JSONArray(String(payload, Charsets.UTF_8))
        store.delete((0 until array.length()).map { array.getLong(it) })
        pump()
    }

    fun prune() = store.prune()

    /** Sends due chunks (never sent, or unacked for [RESEND_MS]) to the phone, keeping at most
     * [WINDOW] in flight. Called on every new chunk, every ack, and periodically by the service. */
    fun pump() {
        Wearable.getNodeClient(context).connectedNodes
            .addOnSuccessListener { nodes ->
                val saved = prefs.getString(KEY_PHONE_NODE, null)
                val targets = if (saved != null) nodes.filter { it.id == saved } else nodes
                if (targets.isEmpty()) return@addOnSuccessListener
                val now = System.currentTimeMillis()
                val room = WINDOW - store.inFlight(now - RESEND_MS)
                if (room <= 0) return@addOnSuccessListener
                val chunks = store.due(now - RESEND_MS, room, now - LIVE_MS)
                if (chunks.isEmpty()) return@addOnSuccessListener
                store.markSent(chunks.map { it.id }, now)
                val client = Wearable.getMessageClient(context)
                chunks.forEach { chunk ->
                    // payload is already JSON -- embedded as-is rather than re-escaped.
                    val message = "{\"e\":\"${store.epoch}\",\"id\":${chunk.id},\"path\":\"${chunk.path}\",\"data\":${chunk.payload}}"
                    targets.forEach { node ->
                        client.sendMessage(node.id, PATH_CHUNK, message.toByteArray(Charsets.UTF_8))
                            .addOnFailureListener { e ->
                                Log.w(TAG, "chunk ${chunk.id} send failed", e)
                                store.markSent(listOf(chunk.id), 0)
                            }
                    }
                }
            }
            .addOnFailureListener { e -> Log.w(TAG, "getConnectedNodes failed", e) }
    }

    fun sendPpgGreenBatch(samples: List<SamsungHealthSensorManager.PpgGreenSample>) {
        if (samples.isEmpty()) return
        val array = JSONArray()
        samples.forEach { s ->
            array.put(
                JSONObject()
                    .put("t", s.timestamp)
                    .put("green", s.green)
                    .put("status", s.status),
            )
        }
        send(PATH_PPG_GREEN, array.toString())
    }

    /** RED/IR alongside GREEN -- see [SamsungHealthSensorManager.PpgRawSample]'s doc. Separate
     * path from [sendPpgGreenBatch] rather than folding into it so the phone's existing
     * GREEN-only parsing (HR algorithm, S3 upload) stays untouched. */
    fun sendPpgRawBatch(samples: List<SamsungHealthSensorManager.PpgRawSample>) {
        if (samples.isEmpty()) return
        val array = JSONArray()
        samples.forEach { s ->
            array.put(
                JSONObject()
                    .put("t", s.timestamp)
                    .put("green", s.green)
                    .put("greenStatus", s.greenStatus)
                    // null leaves the key out (GREEN-only tracker); the phone reads them optionally.
                    .put("red", s.red)
                    .put("redStatus", s.redStatus)
                    .put("ir", s.ir)
                    .put("irStatus", s.irStatus),
            )
        }
        send(PATH_PPG_RAW, array.toString())
    }

    fun sendAccBatch(samples: List<SamsungHealthSensorManager.AccSample>) {
        if (samples.isEmpty()) return
        val array = JSONArray()
        samples.forEach { s ->
            array.put(
                JSONObject()
                    .put("t", s.timestamp)
                    .put("x", s.x)
                    .put("y", s.y)
                    .put("z", s.z),
            )
        }
        send(PATH_ACC, array.toString())
    }

    /** Samsung Health's own native Auto HR reading, kept end-to-end separate from the phone's own
     * raw-PPG algorithm output -- see SamsungHealthSensorManager.HrDeviceSample's doc. Sent
     * immediately whenever it fires, not buffered -- see SamsungTrackingService.kt's
     * onHrDeviceBatch doc. */
    fun sendHrDeviceBatch(samples: List<SamsungHealthSensorManager.HrDeviceSample>) {
        if (samples.isEmpty()) return
        val array = JSONArray()
        samples.forEach { s ->
            array.put(
                JSONObject()
                    .put("t", s.timestamp)
                    .put("bpm", s.bpm)
                    .put("status", s.status)
                    .put("ibi", JSONArray(s.ibiList))
                    .put("ibiStatus", JSONArray(s.ibiStatusList)),
            )
        }
        send(PATH_HR_DEVICE, array.toString())
    }

    fun sendSkinTemperatureBatch(samples: List<SamsungHealthSensorManager.SkinTemperatureSample>) {
        if (samples.isEmpty()) return
        val array = JSONArray()
        samples.forEach { s ->
            array.put(
                JSONObject()
                    .put("t", s.timestamp)
                    .put("objectTemp", s.objectTemperature)
                    .put("ambientTemp", s.ambientTemperature)
                    .put("status", s.status),
            )
        }
        send(PATH_TEMPERATURE, array.toString())
    }

    fun sendEdaBatch(samples: List<SamsungHealthSensorManager.EdaSample>) {
        if (samples.isEmpty()) return
        val array = JSONArray()
        samples.forEach { s ->
            array.put(
                JSONObject()
                    .put("t", s.timestamp)
                    .put("skinConductance", s.skinConductance)
                    .put("status", s.status),
            )
        }
        send(PATH_EDA, array.toString())
    }

    fun sendSpo2Batch(samples: List<SamsungHealthSensorManager.Spo2Sample>) {
        if (samples.isEmpty()) return
        val array = JSONArray()
        samples.forEach { s ->
            array.put(
                JSONObject()
                    .put("t", s.timestamp)
                    .put("spo2", s.spo2)
                    .put("hr", s.heartRate)
                    .put("accuracyFlag", s.accuracyFlag)
                    .put("status", s.status),
            )
        }
        send(PATH_SPO2, array.toString())
    }

    /** Plain Android battery percent (0-100) + whether the watch is on a charger, not Health
     * Sensor SDK data -- see SamsungTrackingService.kt's relayBattery doc. One scalar reading per
     * event, not a batch. Older phone builds ignore the extra "charging" field. */
    fun sendBattery(percent: Int, charging: Boolean) {
        sendDirect(
            PATH_BATTERY,
            JSONObject().put("percent", percent).put("charging", charging).put("t", System.currentTimeMillis()).toString(),
        )
    }

    /** Whether the watch is on the wrist (see OffBodyMonitor). Live status like the battery: only
     * sent on a (debounced) change and again on phone reconnect, not logged on the watch. */
    fun sendWear(worn: Boolean) {
        sendDirect(PATH_WEAR, JSONObject().put("worn", worn).put("t", System.currentTimeMillis()).toString())
    }

    /** Replies directly to whichever node just sent a [PATH_PING] -- see
     * SamsungTrackingService.kt's incomingMessageListener doc. Skips the connectedNodes lookup
     * [send] does since we already know exactly which node to answer (the ping's own sender). */
    fun sendPong(nodeId: String) {
        Wearable.getMessageClient(context)
            .sendMessage(nodeId, PATH_PONG, ByteArray(0))
            .addOnFailureListener { e -> Log.w(TAG, "sendPong failed", e) }
    }

    /** Answers [PATH_TIME_REQUEST] with "<request id>,<this watch's clock in epoch ms>" so the
     * phone can stamp a button press with the watch time of the same moment. */
    fun sendTimeReply(nodeId: String, requestId: ByteArray) {
        val payload = "${String(requestId, Charsets.UTF_8)},${System.currentTimeMillis()}"
        Wearable.getMessageClient(context)
            .sendMessage(nodeId, PATH_TIME_REPLY, payload.toByteArray())
            .addOnFailureListener { e -> Log.w(TAG, "sendTimeReply failed", e) }
    }

    /** Sensor data: logged on the watch first, then sent by [pump]. */
    private fun send(path: String, json: String) {
        store.insert(path, json)
        pump()
    }

    /** This app's version + what it understands, so the phone can tell a 0.1.6+ watch (runs
     * [PATH_SET_SCHEDULE]) from an older one (legacy measure times only). Sent on every phone
     * (re)connect, like the battery. [edaSupported]가 null이면 아직 모르는 것이므로 "eda" 키를 뺀다. */
    fun sendWatchInfo(versionName: String, edaSupported: Boolean?) {
        // dayPlan: 하루 시간표(set_day_plan)를 안다(0.1.14+, 10단계). 폰은 이 값이 있을 때만 하루 시간표를 보낸다.
        val info = JSONObject().put("version", versionName).put("schedule", 1).put("dayPlan", 1)
        if (edaSupported != null) info.put("eda", edaSupported)
        sendDirect(PATH_WATCH_INFO, info.toString())
    }

    /** Non-sensor status (battery): live only, not logged. */
    private fun sendDirect(path: String, json: String) {
        Wearable.getNodeClient(context).connectedNodes
            .addOnSuccessListener { nodes ->
                val saved = prefs.getString(KEY_PHONE_NODE, null)
                val targets = if (saved != null) nodes.filter { it.id == saved } else nodes
                targets.forEach { node ->
                    Wearable.getMessageClient(context)
                        .sendMessage(node.id, path, json.toByteArray(Charsets.UTF_8))
                        .addOnFailureListener { e -> Log.w(TAG, "sendMessage($path) failed", e) }
                }
            }
            .addOnFailureListener { e -> Log.w(TAG, "getConnectedNodes failed", e) }
    }

    companion object {
        private const val TAG = "WatchDataRelay"
        const val PATH_PPG_GREEN = "/psafety/samsung/ppg_green"
        const val PATH_PPG_RAW = "/psafety/samsung/ppg_raw"
        const val PATH_ACC = "/psafety/samsung/acc"
        const val PATH_HR_DEVICE = "/psafety/samsung/hr_device"
        const val PATH_TEMPERATURE = "/psafety/samsung/temperature"
        const val PATH_SPO2 = "/psafety/samsung/spo2"
        const val PATH_EDA = "/psafety/samsung/eda"
        const val PATH_BATTERY = "/psafety/samsung/battery"
        const val PATH_WEAR = "/psafety/samsung/wear"

        // Inbound (phone -> watch), not sent from here -- see SamsungTrackingService.kt's
        // incomingMessageListener. Kept here anyway since every other path constant lives here.
        // Triggers the temperature -> raw-PPG -> SpO2 chain (see
        // SamsungHealthSensorManager.requestMeasurement's doc) -- HR isn't part of this, it's a
        // passive relay of Samsung's own native Auto HR feature instead.
        const val PATH_REQUEST_MEASURE = "/psafety/samsung/request_measure"

        // Liveness check: phone -> watch PING, watch -> phone PONG (via [sendPong]) -- lets the
        // phone confirm "the watch app is actually running" in ~1-2s at connect time, instead of
        // the minute-plus it'd take waiting for a real measurement to come back. Empty payload,
        // no sensor/buffer involvement either direction.
        const val PATH_PING = "/psafety/samsung/ping"
        const val PATH_PONG = "/psafety/samsung/pong"

        // 1단계 왕복 시간 측정용 경로. 폰이 PATH_TEST로 일련번호를 보내면 워치가
        // PATH_TEST_REPLY로 "<일련번호>,<받은 쪽>"을 돌려준다. 폰의 WatchLink.kt와 문자열이 같아야 한다.
        const val PATH_TEST = "/psafety/test"
        const val PATH_TEST_REPLY = "/psafety/test_reply"

        // 회신에 담는 받은 쪽 이름. tracking은 측정 서비스, listener는 매니페스트 리스너다.
        const val RECEIVER_TRACKING = "tracking"
        const val RECEIVER_LISTENER = "listener"

        // Phone -> watch: "what time is it on your clock" (payload: request id); answered on
        // PATH_TIME_REPLY. Must match the phone's SamsungManager.PATH_TIME_*.
        const val PATH_TIME_REQUEST = "/psafety/samsung/time_request"
        const val PATH_TIME_REPLY = "/psafety/samsung/time_reply"

        // Logged sensor chunk (watch -> phone): {"e": epoch, "id": n, "path": original path,
        // "data": original payload}. The phone replies on PATH_ACK with a JSON array of ids.
        const val PATH_CHUNK = "/psafety/samsung/chunk"
        const val PATH_ACK = "/psafety/samsung/ack"

        // Phone -> watch, sent on every (re)connect: the watch answers with its battery/wear
        // state. Its payload (the old start-to-start measurement interval) is ignored since
        // PATH_SET_MEASURE_TIMES.
        const val PATH_SET_INTERVAL = "/psafety/samsung/set_interval"

        // Phone -> watch: raw PPG send interval in ms (decimal string, 1000-60000).
        const val PATH_SET_PPG_INTERVAL = "/psafety/samsung/set_ppg_interval"

        // Phone -> watch: "you answer my pings but no sensor data has arrived for minutes" --
        // re-open every continuous tracker (reconnecting the Health Sensor SDK if needed). Empty
        // payload. Must match the phone's SamsungManager.PATH_RESTART_SENSORS.
        const val PATH_RESTART_SENSORS = "/psafety/samsung/restart_sensors"

        // Phone -> watch: measurement on/off times in ms, "temp,spo2,off" (decimal strings):
        // skin temperature then SpO2 measured for temp/spo2 ms (PPG paused), then off ms of PPG.
        const val PATH_SET_MEASURE_TIMES = "/psafety/samsung/set_measure_times"

        // Phone -> watch (0.1.6+): the measurement schedule, JSON
        // {"steps":[{"name":"ppg","ms":540000,"sensors":["ppg","acc","hr","eda"]}, ...]}, run in
        // order and repeated. Replaces SET_MEASURE_TIMES' fixed chain once received. Must match
        // the phone's SamsungManager.PATH_SET_SCHEDULE.
        const val PATH_SET_SCHEDULE = "/psafety/samsung/set_schedule"

        // 10단계 하루 시간표(WatchDayPlan). 폰 WatchLink.kt와 같아야 한다. watch_info의 dayPlan으로 지원을 알린다.
        const val PATH_SET_DAY_PLAN = "/psafety/samsung/set_day_plan"

        // 10단계 알림 경로. 폰 WatchAlerts.kt와 문자열이 같아야 하므로 함께 바꾼다. 내용은 AlertPresenter 주석.
        // show·dismiss는 폰 → 워치, ack·cancel·help는 워치 → 폰이다.
        const val PATH_ALERT_SHOW = "/psafety/alert/show"
        const val PATH_ALERT_ACK = "/psafety/alert/ack"
        const val PATH_ALERT_CANCEL = "/psafety/alert/cancel"

        // 작업자 '도움이 필요해요'(C-11, 2026-11-26) {"alertId"}. 폰이 10초 마감을 기다리지 않고 바로 관리자에게 보낸다.
        const val PATH_ALERT_HELP = "/psafety/alert/help"
        const val PATH_ALERT_DISMISS = "/psafety/alert/dismiss"

        // 폰 → 워치 SOS 원 안 '관리자 확인 대기'(C-15, 2026-11-26) {"pending"}. 내용은 WatchCheckState 주석.
        const val PATH_ALERT_CHECK = "/psafety/alert/check"

        // 10-3: 폰 → 워치 로그인 역할 {"role":"WORKER"|"MANAGER"|"NONE"}. 폰 ManagerWatchRelay.kt와 같아야 한다.
        const val PATH_ROLE = "/psafety/role"

        // SOS 2차(2026-11-23): 워치 → 폰 SOS 요청, 폰 → 워치 SOS 진행 상태. 폰 WatchSos.kt와 같아야 한다. 내용은 WatchSos 주석.
        const val PATH_SOS_REQUEST = "/psafety/sos/request"
        const val PATH_SOS_STATE = "/psafety/sos/state"

        // Watch -> phone: {"version": "0.1.6", "schedule": 1}, see sendWatchInfo.
        const val PATH_WATCH_INFO = "/psafety/samsung/watch_info"

        private const val PREFS = "watch_relay"
        private const val KEY_PHONE_NODE = "phone_node_id"
        private const val WINDOW = 60
        private const val RESEND_MS = 20_000L

        // Chunks newer than this jump the backlog queue -- see WatchLogStore.due.
        private const val LIVE_MS = 60_000L

        /**
         * 테스트 메시지를 받았다고 logcat에 남기고 보낸 폰([nodeId])으로 회신한다.
         * [TestMessageListenerService]는 측정 서비스의 relay 없이도 회신해야 하므로 companion에 둔다.
         */
        fun sendTestReply(context: Context, nodeId: String, seq: ByteArray, receiver: String) {
            val seqText = String(seq, Charsets.UTF_8)
            Log.i(TAG, "test message $seqText received by $receiver")
            Wearable.getMessageClient(context)
                .sendMessage(nodeId, PATH_TEST_REPLY, "$seqText,$receiver".toByteArray(Charsets.UTF_8))
                .addOnFailureListener { e -> Log.w(TAG, "sendTestReply failed", e) }
        }
    }
}
