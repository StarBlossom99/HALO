package com.safeshift.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * 근무 하루 시간표(10단계 10-6). 근무 시작 때 폰이 만들어 워치에 `/psafety/samsung/set_day_plan`으로 보내고,
 * 워치는 자기 시계로 구간을 바꾼다(연결이 끊겨도 휴식 창을 놓치지 않게). Android API를 쓰지 않아 JVM 단위 테스트로 검사한다.
 *
 * 구간(근무 시작 S 기준, 분):
 * - 기준선: S ~ S+2, 연속 측정 + 원시 PPG
 * - 작업: 측정 105초 / 쉼 15초 반복, 원시 PPG 보내지 않음(센서는 켬)
 * - 휴식 창: 휴식 예정 시각 T(= 주기 시작 + n)의 T−2 ~ T+7, 연속 측정 + 원시 PPG
 * - SpO2: T+7부터 45초, SpO2 온디맨드 한 번(10-5, 워치가 손목이 정지해 있을 때만 재고 실패해도 다시 재지 않음)
 * - 휴식 후반: T+7:45 ~ T+m, 작업과 같은 측정
 * - 점심: S+240부터 60분, 작업과 같은 측정(차고 있으면 최소 안전선 감시). 점심 뒤 n 주기를 새로 시작한다.
 *   휴식 창 끝(T+7)이 점심 시작을 넘는 휴식은 건너뛴다.
 * - 끝: S+12시간부터 센서 없음. 근무 종료를 누르면 폰이 센서 없는 set_schedule을 보내 그 전에 멈춘다.
 *
 * 규칙은 docs/guide.md "서버 DB"의 근무 시간표와 CLAUDE.md "근무 시간표는 관리자가 날짜마다 입력한다"를 따른다.
 */
object DayPlan {
    private const val MINUTE = 60_000L

    // 측정 주기(서버 설정값 105초/15초와 같음).
    private const val MEASURE_MS = 105_000L
    private const val REST_MS = 15_000L

    // 기준선 2분, 휴식 창 T−2 ~ T+7, 계획 길이 12시간.
    const val BASELINE_MIN = 2
    const val WINDOW_BEFORE_MIN = 2
    const val WINDOW_AFTER_MIN = 7
    const val HORIZON_MIN = 12 * 60

    // SpO2 구간 길이(초). SDK 온디맨드 측정은 약 30초 걸린다(CLAUDE.md "Sensor SDK 참고 사항").
    const val SPO2_SECONDS = 45

    // 워치가 켜는 센서 목록. 워치 SamsungTrackingService.KNOWN_SENSORS 안의 이름이다.
    private val SENSORS = listOf("ppg", "temp_c", "acc", "hr")

    /** 구간 하나. [at]은 시작 시각(epoch ms), [mode]는 [modesJson]의 이름이다. */
    data class Segment(val at: Long, val name: String, val mode: String, val rawPpg: Boolean)

    // 점심 끝 유예(분). 점심이 끝나고 이만큼 지나도 벗고 있거나 끊겨 있거나 배터리가 낮으면 그때 사유를 연다(2026-11-13).
    // 워치 DeviceNotices.LUNCH_GRACE_MS와 같은 값이어야 한다.
    const val LUNCH_GRACE_MIN = 5

    /** 시간표의 휴식이나 점심([lunch]) 하나. [startMs] 이상 [endMs] 미만이다(epoch ms). */
    data class Break(val startMs: Long, val endMs: Long, val lunch: Boolean)

    // 점심 기본값(분). 서버 ScheduleService의 고정값과 같다.
    private const val DEFAULT_LUNCH_START_MIN = 240
    private const val DEFAULT_LUNCH_MIN = 60

    /** 근무 시간표 값. 서버 `GET /api/worker/schedule` 응답에서 온다. */
    data class Params(
        val workMinutes: Int,
        val breakMinutes: Int,
        val lunchStartMinutes: Int = DEFAULT_LUNCH_START_MIN,
        val lunchMinutes: Int = DEFAULT_LUNCH_MIN,
    )

    /**
     * 근무 시작 [startMs]와 [params]로 하루 구간 목록을 만든다. 시각 순서이고 겹치지 않는다.
     * [minuteMs]는 1분의 길이다. 실제로는 1분이고, debug 빌드의 압축 시험에서만 줄인다(예: 5초).
     */
    fun segments(startMs: Long, params: Params, minuteMs: Long = MINUTE): List<Segment> {
        val n = params.workMinutes
        val m = params.breakMinutes
        val lunchStart = params.lunchStartMinutes
        val lunchEnd = lunchStart + params.lunchMinutes
        val out = mutableListOf<Pair<Int, Segment>>()
        // [seconds]는 그 분에서 더 지난 실제 초다(SpO2 45초 뒤 휴식 후반). SpO2 측정 시간은 줄일 수 없어 압축 시험에서도
        // 줄이지 않는다(실제 시간표에서는 같은 값).
        fun add(minute: Int, name: String, mode: String, raw: Boolean, seconds: Int = 0) {
            out += minute to Segment(startMs + minute * minuteMs + seconds * 1000L, name, mode, raw)
        }
        add(0, "baseline", "cont", true)
        add(BASELINE_MIN, "work", "oper", false)
        var cycleStart = 0
        var lunchDone = false
        while (true) {
            val t = cycleStart + n
            // 휴식 창이 점심 시작을 넘으면 그 휴식은 건너뛰고 점심으로 간다.
            if (!lunchDone && t + WINDOW_AFTER_MIN > lunchStart) {
                add(lunchStart, "lunch", "oper", false)
                add(lunchEnd, "work", "oper", false)
                cycleStart = lunchEnd
                lunchDone = true
                continue
            }
            if (t - WINDOW_BEFORE_MIN >= HORIZON_MIN) break
            add(t - WINDOW_BEFORE_MIN, "restWindow", "cont", true)
            add(t + WINDOW_AFTER_MIN, "spo2", "spo2", false)
            add(t + WINDOW_AFTER_MIN, "restLate", "oper", false, SPO2_SECONDS)
            val next = t + m
            // 휴식이 점심 시작 무렵에 끝나면 다음 작업 대신 점심이 온다.
            if (!lunchDone && next >= lunchStart) {
                add(lunchStart, "lunch", "oper", false)
                add(lunchEnd, "work", "oper", false)
                cycleStart = lunchEnd
                lunchDone = true
                continue
            }
            add(next, "work", "oper", false)
            cycleStart = next
        }
        // 계획 끝 뒤의 구간은 버리고 끝 구간(센서 없음)을 붙인다.
        val kept = out.filter { it.first < HORIZON_MIN }.map { it.second }.sortedBy { it.at }
        return kept + Segment(startMs + HORIZON_MIN * minuteMs, "end", "idle", false)
    }

    /**
     * 시간표의 휴식·점심 목록(시각 순서). 폰이 휴식·점심의 시작과 끝을 자동으로 남길 때 쓴다([StatusRules.plannedEvents]).
     * 워치가 실제로 도는 [segments]에서 뽑아, 워치가 건너뛴 휴식(휴식 창이 점심을 넘음)은 여기에도 없다. 휴식은 휴식 창 시작 + 2분(T)부터
     * 다음 작업·점심·끝까지다. 휴식 바로 뒤가 점심이면 앞 휴식의 끝과 점심의 시작이 같은 시각이다.
     */
    fun breaks(startMs: Long, params: Params, minuteMs: Long = MINUTE): List<Break> {
        val segs = segments(startMs, params, minuteMs)
        return segs.mapIndexedNotNull { i, s ->
            val lunch = s.name == "lunch"
            if (!lunch && s.name != "restWindow") return@mapIndexedNotNull null
            val from = if (lunch) s.at else s.at + WINDOW_BEFORE_MIN * minuteMs
            val to = segs.drop(i + 1).firstOrNull { it.name == "work" || it.name == "lunch" || it.name == "end" }?.at
            if (to == null || to <= from) null else Break(from, to, lunch)
        }
    }

    /**
     * 지금([now])이 점심이거나 점심 끝 [LUNCH_GRACE_MIN]분 안이면 참. 이때는 미착용·연결 끊김·배터리 사유를 새로 열지 않는다
     * ([StatusRules.evaluate]).
     */
    fun inLunchGrace(startMs: Long, params: Params, now: Long, minuteMs: Long = MINUTE): Boolean {
        val from = startMs + params.lunchStartMinutes * minuteMs
        val to = from + (params.lunchMinutes + LUNCH_GRACE_MIN) * minuteMs
        return now in from until to
    }

    /**
     * 같은 근무·같은 시간표면 같은 값. 워치는 같은 id를 다시 받으면 이어서 돈다(재연결·재부팅 때 폰이 다시 보냄).
     * 점심이 기본값이 아니면 점심도 넣는다. 점심만 바뀌었을 때 워치가 옛 시간표를 계속 쓰지 않게 한다(PR #171 리뷰). 기본값이면 예전과
     * 같은 값이라 진행 중인 근무에서 앱을 업데이트해도 워치가 시간표를 다시 시작하지 않는다.
     */
    fun id(startMs: Long, params: Params): String {
        val lunch = if (params.lunchStartMinutes == DEFAULT_LUNCH_START_MIN && params.lunchMinutes == DEFAULT_LUNCH_MIN) ""
        else "-l${params.lunchStartMinutes}-${params.lunchMinutes}"
        return "$startMs-${params.workMinutes}-${params.breakMinutes}$lunch"
    }

    /** 워치에 보낼 `set_day_plan` JSON. 측정 방식(modes)은 한 번만 적고 구간은 이름으로 가리킨다. */
    fun json(startMs: Long, params: Params, minuteMs: Long = MINUTE): String {
        val segments = JSONArray()
        segments(startMs, params, minuteMs).forEach { s ->
            segments.put(JSONObject().put("at", s.at).put("name", s.name).put("mode", s.mode).put("rawPpg", s.rawPpg))
        }
        return JSONObject()
            .put("id", id(startMs, params) + if (minuteMs == MINUTE) "" else "-x$minuteMs")
            .put("modes", modesJson())
            .put("segments", segments)
            .toString()
    }

    /** 측정 방식 세 가지. 각 값은 워치 기존 `set_schedule`의 steps 형식이다. */
    private fun modesJson(): JSONObject {
        fun step(name: String, ms: Long, sensors: List<String>) =
            JSONObject().put("name", name).put("ms", ms).put("sensors", JSONArray(sensors))
        return JSONObject()
            .put("oper", JSONArray().put(step("measure", MEASURE_MS, SENSORS)).put(step("rest", REST_MS, emptyList())))
            .put("cont", JSONArray().put(step("window", MINUTE, SENSORS)))
            .put("idle", JSONArray().put(step("idle", MINUTE, emptyList())))
            // SpO2: 광학 센서끼리 간섭하므로 PPG는 끄고 가속도·HR만 함께 켠다.
            .put("spo2", JSONArray().put(step("spo2", SPO2_SECONDS * 1000L, listOf("spo2", "acc", "hr"))))
    }

    /** CSV 첫 줄 등에 남길 요약. 예: `day plan 50/10` */
    fun summary(params: Params): String = "day plan ${params.workMinutes}/${params.breakMinutes}"
}
