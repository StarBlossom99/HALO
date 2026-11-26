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
 *   때마다 [StatusEngine]이 [sendState]로 보낸다(폰에서 누른 SOS도). 열 수 없으면 `stage` FAILED와 폰 문구 `error`를 보내고,
 *   근무 밖이라 거절했으면 `code` OFF_DUTY를 더한다(2026-11-26).
 */
object WatchSos {
    private const val TAG = "WatchSos"
    const val PATH_REQUEST = "/psafety/sos/request"
    const val PATH_STATE = "/psafety/sos/state"

    // 처리한 요청 번호(최근 것만)와 그 결과. 두 리스너가 같은 요청을 받거나 워치가 다시 보내도 한 번만 열고,
    // 다시 온 요청에는 그 요청의 결과를 보낸다(PR #139 리뷰: 실패한 요청에 끝난 지난 SOS 상태를 보내지 않게).
    private const val MAX_REMEMBERED = 20
    private val handled = ArrayDeque<String>()
    private val results = HashMap<String, RequestResult>()

    /** 요청 하나의 결과. 처리 중(null 결과), 연 SOS 번호, 또는 실패 문구다. */
    private sealed class RequestResult {
        object Pending : RequestResult()
        data class Opened(val eventId: String?) : RequestResult()
        data class Failed(val refusal: SosRefusal) : RequestResult()
    }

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
        val previous = synchronized(handled) {
            results[requestId] ?: run {
                handled.addLast(requestId)
                results[requestId] = RequestResult.Pending
                while (handled.size > MAX_REMEMBERED) results.remove(handled.removeFirst())
                null
            }
        }
        Log.i(TAG, "SOS_REQUEST id=$requestId first=${previous == null} wall=${System.currentTimeMillis()}")
        if (previous != null) {
            // 워치가 답을 못 받아 다시 보냈다. 이 요청의 결과를 다시 보낸다. 처리 중이면 결과가 나올 때 보내므로 기다린다.
            when (previous) {
                is RequestResult.Pending -> Unit
                is RequestResult.Failed -> sendFailed(app, requestId, previous.refusal)
                is RequestResult.Opened -> StatusEngine.pushSosToWatch(app, previous.eventId)
            }
            return
        }
        StatusEngine.sosAction(app, true) { refusal ->
            if (refusal != null) {
                remember(requestId, RequestResult.Failed(refusal))
                sendFailed(app, requestId, refusal)
            } else {
                // 이 요청으로 열었거나 이미 열려 있던 SOS 번호를 기억해, 다시 온 요청에 다른(지난) SOS를 보내지 않는다.
                remember(requestId, RequestResult.Opened(StatusEngine.currentSosEventId(app)))
                // 이미 열려 있던 SOS면 열 때 보낸 상태가 없으므로 지금 상태를 보낸다(새로 열었으면 같은 상태를 한 번 더 보냄).
                StatusEngine.pushSosToWatch(app)
            }
        }
    }

    /** 요청 [requestId]의 결과를 기억한다(이미 목록에서 밀려났으면 아무 일도 없다). */
    private fun remember(requestId: String, result: RequestResult) {
        synchronized(handled) { if (requestId in results) results[requestId] = result }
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

    /**
     * SOS를 열지 못했다고 워치에 알린다([refusal]의 폰 문구와, 있으면 코드). 근무 밖이라 거절했으면 `code` OFF_DUTY가 붙는다
     * (2026-11-26). 워치는 이때 '폰에서 SOS를 눌러 주세요'를 붙이지 않는다(폰에서도 막히므로). `code`를 모르는 옛 워치는 무시한다.
     */
    private fun sendFailed(context: Context, requestId: String, refusal: SosRefusal) {
        val json = JSONObject().put("stage", "FAILED").put("requestId", requestId).put("error", refusal.text)
        refusal.code?.let { json.put("code", it) }
        val body = json.toString()
        WatchLink.sendToNearbyWatch(context, PATH_STATE, body) { ok -> Log.i(TAG, "SOS_STATE FAILED sent=$ok (${refusal.text})") }
    }
}
