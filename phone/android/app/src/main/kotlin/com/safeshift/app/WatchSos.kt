package com.safeshift.app

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * 워치 SOS 경로(SOS 2차, 2026-11-23). 경로 문자열은 워치 `WatchDataRelay.kt`·`WatchSos.kt`와 같아야 하므로 함께 바꾼다.
 * 형식은 docs/guide.md "워치·폰 메시지".
 *
 * - 워치 → 폰 `/psafety/sos/request` `{"requestId"}`: 작업자가 워치 SOS 원을 눌렀다. 폰 SOS 버튼과 같은
 *   [StatusEngine.sosAction]으로 연다(이미 열려 있으면 그대로). 런타임 리스너([WatchLink])와 매니페스트 리스너
 *   ([AlertReplyListenerService]) 둘 다 받으므로 요청 번호로 한 번만 처리한다. 워치는 답이 올 때까지 2초마다 다시 보낸다.
 * - 폰 → 워치 `/psafety/sos/state` `{"eventId","stage","location","requestId"?,"error"?}`: SOS를 열거나 단계·위치가 바뀔
 *   때마다 [StatusEngine]이 [sendState]로 보낸다(폰에서 누른 SOS도). 열 수 없으면 `stage` FAILED와 폰 문구 `error`를 보낸다.
 */
object WatchSos {
    private const val TAG = "WatchSos"
    const val PATH_REQUEST = "/psafety/sos/request"
    const val PATH_STATE = "/psafety/sos/state"

    // 처리한 요청 번호(최근 것만). 두 리스너가 같은 요청을 받거나 워치가 다시 보내도 한 번만 연다.
    private const val MAX_REMEMBERED = 20
    private val handled = ArrayDeque<String>()

    /** 워치의 SOS 요청 [data]를 처리한다. 어느 스레드에서 불러도 된다. */
    fun onRequest(context: Context, data: ByteArray) {
        val app = context.applicationContext
        val requestId = try {
            JSONObject(String(data, Charsets.UTF_8)).optString("requestId")
        } catch (e: Exception) {
            Log.w(TAG, "bad sos request", e)
            return
        }
        if (requestId.isEmpty()) return
        val first = synchronized(handled) {
            if (requestId in handled) {
                false
            } else {
                handled.addLast(requestId)
                while (handled.size > MAX_REMEMBERED) handled.removeFirst()
                true
            }
        }
        Log.i(TAG, "SOS_REQUEST id=$requestId first=$first wall=${System.currentTimeMillis()}")
        if (!first) {
            // 워치가 답을 못 받아 다시 보냈다. 지금 상태를 다시 보낸다.
            StatusEngine.pushSosToWatch(app)
            return
        }
        StatusEngine.sosAction(app, true) { error ->
            if (error != null) {
                sendFailed(app, requestId, error)
            } else {
                // 이미 열려 있던 SOS면 열 때 보낸 상태가 없으므로 지금 상태를 보낸다(새로 열었으면 같은 상태를 한 번 더 보냄).
                StatusEngine.pushSosToWatch(app)
            }
        }
    }

    /** SOS 기록 [record]를 워치에 보낸다. 워치가 연결돼 있지 않으면 아무 일도 없다. */
    fun sendState(context: Context, record: SosRecord) {
        val body = JSONObject()
            .put("eventId", record.clientEventId)
            .put("stage", record.stage.name)
            .put("location", record.location.name)
            .toString()
        WatchLink.sendToNearbyWatch(context, PATH_STATE, body) { ok -> Log.i(TAG, "SOS_STATE ${record.stage} sent=$ok") }
    }

    /** SOS를 열지 못했다고 워치에 알린다([error]는 폰 문구). */
    private fun sendFailed(context: Context, requestId: String, error: String) {
        val body = JSONObject().put("stage", "FAILED").put("requestId", requestId).put("error", error).toString()
        WatchLink.sendToNearbyWatch(context, PATH_STATE, body) { ok -> Log.i(TAG, "SOS_STATE FAILED sent=$ok ($error)") }
    }
}
