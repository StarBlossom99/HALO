package com.safeshift.app

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * 근무 시간표 받기와 진행 중인 근무의 하루 시간표(10단계 10-6).
 *
 * - 근무 시작 때 [fetch]가 서버 `GET /api/worker/schedule?zoneId=`로 오늘 시간표를 받는다. 통신이 안 되면 근무 시작을
 *   오래 막지 않게 짧게 기다리고, 마지막으로 받은 값, 그것도 없으면 기본값(50분 / 10분)을 쓴다.
 * - [start]가 근무 시작 시각과 시간표 값을 저장한다. 워치에 보내는 [DayPlan]은 이 값으로 만든다(재연결·재부팅 때도 같은 계획).
 * - 근무 종료 때 [clear]로 지운다.
 *
 * 생체 값은 다루지 않는다. 저장은 앱 전용 SharedPreferences다.
 */
object ShiftSchedule {
    private const val TAG = "ShiftSchedule"
    private const val PREFS = "shift_schedule"
    private const val KEY_LAST = "last_schedule"
    private const val KEY_ACTIVE = "active_plan"

    // 근무 시작을 오래 막지 않도록 서버를 기다리는 최대 시간.
    private const val FETCH_TIMEOUT_MS = 3_000

    // 한 번도 받지 못했을 때의 기본값. 서버 ScheduleService.DEFAULT_*와 같다(2026-11-16).
    private const val DEFAULT_WORK_MINUTES = 50
    private const val DEFAULT_BREAK_MINUTES = 10

    /** 받은 시간표. [scheduleId]는 근무 시작 보고에 넣어 서버 work_shifts.schedule_id로 남긴다(기본값이면 null). */
    data class Fetched(val scheduleId: Long?, val params: DayPlan.Params, val source: String)

    /** 진행 중인 근무의 시간표. */
    data class Active(val startMs: Long, val params: DayPlan.Params, val scheduleId: Long?)

    /**
     * 오늘 시간표를 받는다. [zoneId]는 근무 시작 설문의 구역이다. 실패하면 마지막 값(없으면 기본값)을 돌려준다.
     * 서버 호출을 기다리므로 메인 스레드에서 부르지 않는다.
     */
    fun fetch(context: Context, userId: Long, zoneId: Long?): Fetched {
        val app = context.applicationContext
        val path = "/api/worker/schedule" + (zoneId?.let { "?zoneId=$it" } ?: "")
        val reply = try {
            ApiSender(AuthSession.get(app), UrlConnectionTransport(FETCH_TIMEOUT_MS)).call(userId, "GET", path, null)
        } catch (e: Exception) {
            Log.w(TAG, "schedule fetch failed", e)
            null
        }
        val data = reply?.takeIf { it.result == SendResult.SENT }?.data()
        if (data != null) {
            val fetched = parse(data)
            prefs(app).edit().putString(KEY_LAST, data.toString()).apply()
            Log.i(TAG, "schedule fetched ${fetched.params.workMinutes}/${fetched.params.breakMinutes} ${fetched.source} id=${fetched.scheduleId}")
            return fetched
        }
        val last = prefs(app).getString(KEY_LAST, null)?.let { runCatching { parse(JSONObject(it)) }.getOrNull() }
        Log.i(TAG, "schedule fetch ${reply?.result} ${reply?.status}; using ${if (last != null) "last" else "default"}")
        return last?.copy(source = "LAST") ?: Fetched(null, DayPlan.Params(DEFAULT_WORK_MINUTES, DEFAULT_BREAK_MINUTES), "DEFAULT")
    }

    /** 서버 응답 data를 읽는다. 키는 서버 ScheduleService.WorkerScheduleView와 같다. */
    private fun parse(data: JSONObject): Fetched = Fetched(
        scheduleId = if (data.isNull("scheduleId")) null else data.getLong("scheduleId"),
        params = DayPlan.Params(
            workMinutes = data.getInt("workMinutes"),
            breakMinutes = data.getInt("breakMinutes"),
            lunchStartMinutes = data.optInt("lunchStartMinutes", 240),
            lunchMinutes = data.optInt("lunchMinutes", 60),
        ),
        source = data.optString("source", "SET"),
    )

    /** 근무를 시작했다. 근무 시작 시각과 시간표를 저장한다. */
    fun start(context: Context, startMs: Long, fetched: Fetched) {
        val json = JSONObject()
            .put("startMs", startMs)
            .put("workMinutes", fetched.params.workMinutes)
            .put("breakMinutes", fetched.params.breakMinutes)
            .put("lunchStartMinutes", fetched.params.lunchStartMinutes)
            .put("lunchMinutes", fetched.params.lunchMinutes)
        if (fetched.scheduleId != null) json.put("scheduleId", fetched.scheduleId)
        prefs(context).edit().putString(KEY_ACTIVE, json.toString()).apply()
    }

    /** 진행 중인 근무의 시간표. 근무 중이 아니거나 이 기능 전에 시작한 근무면 null이다. */
    fun active(context: Context): Active? {
        val text = prefs(context).getString(KEY_ACTIVE, null) ?: return null
        return runCatching {
            val o = JSONObject(text)
            Active(
                startMs = o.getLong("startMs"),
                params = DayPlan.Params(o.getInt("workMinutes"), o.getInt("breakMinutes"),
                    o.optInt("lunchStartMinutes", 240), o.optInt("lunchMinutes", 60)),
                scheduleId = if (o.has("scheduleId")) o.getLong("scheduleId") else null,
            )
        }.getOrNull()
    }

    /**
     * [userId] 계정이 지금 진행 중인 근무의 시간표. [active]는 계정을 가리지 않고 로그아웃해도 남으므로, 근무 중이고 이 계정의
     * 마지막 근무 시작과 맞을 때만 돌려준다. 분석 실행기와 '내 기록'이 같은 근무를 '근무 중'으로 보게 한 곳에 둔다(PR #230 리뷰).
     * 근무 단계는 [StatusEngine.phaseNow]로 본다. '내 기록'은 앱이 켜진 직후 상태 엔진이 단계를 읽기 전에도 부를 수 있어,
     * 기본값(근무 전)을 쓰면 진행 중인 근무가 끝 시각 모르는 지난 근무로 보이기 때문이다(PR #230 리뷰 2차).
     */
    fun activeFor(context: Context, userId: Long): Active? = active(context)?.takeIf {
        StatusEngine.phaseNow(context)?.onDuty == true && StatusStore.lastWorkStartAt(context, userId) == it.startMs
    }

    /**
     * 화면에 보일 시간표(2026-11-17 시안 v8 홈의 회복 리듬 바). 근무 중이면 그 근무의 시작 시각과 값을, 아니면 마지막으로 받은
     * 값(없으면 기본값)을 돌려준다. 근무 전에는 시작 시각이 없다(null). 서버를 부르지 않고 저장된 값만 읽는다.
     */
    fun viewMap(context: Context): Map<String, Any?> {
        val active = active(context)
        val params = active?.params
            ?: prefs(context).getString(KEY_LAST, null)?.let { runCatching { parse(JSONObject(it)).params }.getOrNull() }
            ?: DayPlan.Params(DEFAULT_WORK_MINUTES, DEFAULT_BREAK_MINUTES)
        return mapOf(
            "startMs" to active?.startMs,
            "workMinutes" to params.workMinutes,
            "breakMinutes" to params.breakMinutes,
            "lunchStartMinutes" to params.lunchStartMinutes,
            "lunchMinutes" to params.lunchMinutes,
        )
    }

    /**
     * 디버그 시험용: 진행 중인 근무의 시간표 값만 [params]로 바꾼다(근무 시작 시각·번호는 그대로). 점심까지 4시간을 기다리지 않고
     * 점심 유예와 휴식 자동 기록을 보려는 것이다. 근무 중이 아니면 거짓이다. [WatchAlerts]의 디버그 방송만 부른다.
     */
    fun overrideForDebug(context: Context, params: DayPlan.Params): Boolean {
        val active = active(context) ?: return false
        start(context, active.startMs, Fetched(active.scheduleId, params, "DEBUG"))
        return true
    }

    /** 근무가 끝났다. */
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_ACTIVE).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
