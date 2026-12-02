package com.lifecare.p_safety_solution

import org.json.JSONObject

/**
 * 폰이 근무 시작 때 보내는 하루 시간표(10단계 10-6, `/psafety/samsung/set_day_plan`).
 *
 * `{"id","modes":{"oper":[steps],"cont":[steps],"idle":[steps]},"segments":[{"at","name","mode","rawPpg"}]}`
 * - modes: 측정 방식. 값은 기존 `set_schedule`의 steps 형식이다.
 * - segments: 시작 시각(epoch ms) 순서의 구간. 워치는 자기 시계로 지금 구간을 골라 그 방식의 steps를 반복하고,
 *   rawPpg가 거짓이면 원시 PPG를 폰으로 보내지 않는다(센서는 켬). 폰 연결이 끊겨도 시각에 맞춰 바꾼다.
 *   예외로 폰이 30분 이어서 받아 주지 않으면(ACK·상태 요청·일정이 없음) 시간표는 둔 채 센서를 끄고, 다시 받아 주면 지금 구간부터
 *   이어 잰다([DeviceNoticeWatcher], 2026-11-25 팀 결정, 2026-12-02 근처 폰 기준에서 바꿈).
 * - id: 같은 근무·같은 시간표면 같다. 같은 id를 다시 받으면(재연결) 이어서 돈다.
 * 폰은 근무 종료 때 센서 없는 `set_schedule`을 보내고, 워치는 그때 하루 시간표를 지운다.
 */
class WatchDayPlan private constructor(
    val id: String,
    private val modes: Map<String, String>,
    val segments: List<Segment>,
) {
    /** 구간 하나. [at]은 시작 시각(epoch ms). */
    class Segment(val at: Long, val name: String, val mode: String, val rawPpg: Boolean)

    /** [now]에 해당하는 구간 번호. 첫 구간 전이면 -1이다. */
    fun indexAt(now: Long): Int = segments.indexOfLast { it.at <= now }

    /** 구간 [segment]의 측정 방식을 `set_schedule` 형식 JSON(`{"steps":[...]}`)으로 돌려준다. */
    fun stepsJson(segment: Segment): String? =
        modes[segment.mode]?.let { JSONObject().put("steps", org.json.JSONArray(it)).toString() }

    companion object {
        // 구간 수 상한(12시간 계획은 휴식 10분 주기여도 수십 개). 잘못된 메시지로 메모리를 쓰지 않게 막는다.
        private const val MAX_SEGMENTS = 400

        /** JSON을 읽는다. 형식이 틀리거나 구간이 없으면 null이다. */
        fun parse(json: String): WatchDayPlan? = try {
            val root = JSONObject(json)
            val modesJson = root.getJSONObject("modes")
            val modes = modesJson.keys().asSequence().associateWith { modesJson.getJSONArray(it).toString() }
            val array = root.getJSONArray("segments")
            val segments = (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                Segment(o.getLong("at"), o.optString("name", "seg$i"), o.getString("mode"), o.optBoolean("rawPpg", true))
            }.sortedBy { it.at }
            val ok = segments.isNotEmpty() && segments.size <= MAX_SEGMENTS && segments.all { it.mode in modes }
            if (ok) WatchDayPlan(root.getString("id"), modes, segments) else null
        } catch (e: Exception) {
            null
        }
    }
}
