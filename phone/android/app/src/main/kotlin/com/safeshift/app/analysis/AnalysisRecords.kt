package com.safeshift.app.analysis

import org.json.JSONArray
import org.json.JSONObject

/*
 * 분석 기록 ↔ 내부 DB(`analysis.db`) 열 값 (13단계 연결 1단계). Android API 를 쓰지 않아 JVM 단위 테스트로 검사한다.
 * 실제 SQLite 읽기·쓰기는 com.safeshift.app.AnalysisStore 가 이 열 목록과 변환으로 한다.
 *
 * 열 이름은 Python 출력(Analysis/anomaly/recovery.py COLUMNS·DAY_COLUMNS, features.py COLUMNS, monitor.py COLUMNS)과 같게 둔다.
 * 폰에서 꺼낸 값을 Python 결과와 바로 견주기 위해서다. 값은 SQLite 형식으로만 바꾼다:
 * Double → REAL(NaN 은 NULL), Boolean → INTEGER 0/1, Int·Long → INTEGER, String → TEXT. 읽을 때 NULL 은 NaN·""·null 로 돌린다.
 * 열 값은 [DbRow](열 이름 → Long·Double·String·null)로 주고받는다.
 */

/** 내부 DB 한 행: 열 이름 → 값(Long·Double·String·null). */
typealias DbRow = Map<String, Any?>

/** 내부 DB 열 하나. [type] 은 SQLite 형식(INTEGER·REAL·TEXT). */
data class Column(val name: String, val type: String)

/**
 * 근무 1회의 분석 결과 중 기준선 복원에 필요한 것 (`analysis_workdays` 한 행). [info] 는 근무일 정보(근무 시작 기준선·점심·판정 수).
 * [fallbackHr]·[fallbackRmssd] 는 그날 쓴 대체 기준선(없으면 NaN), [extraAlertDay] 는 SOS 처럼 분석기 밖 상시 감시 알림이 난 날,
 * [learnedBefore]·[learnedAfter] 는 그날 앞뒤 학습 기간 셈, [baselineVersion] 은 그날 판정에 쓴 기준선(없으면 null).
 */
data class WorkdayRecord(
    val shiftStart: Long,
    val shiftEnd: Long?,
    val date: String,
    val workMin: Int,
    val restMin: Int,
    val info: WorkdayInfo,
    val fallbackHr: Double,
    val fallbackRmssd: Double,
    val alertDay: Boolean,
    val extraAlertDay: Boolean,
    val learnedBefore: Int,
    val learnedAfter: Int,
    val baselineVersion: String?,
) {
    companion object {
        /** [WorkerAnalyzer.preview] 결과 [r] 로 만든다. [learnedBefore]·[baselineVersion] 은 preview 를 부를 때의 분석기 상태. */
        fun of(r: DayResult, shiftStart: Long, shiftEnd: Long?, workMin: Int, restMin: Int, extraAlertDay: Boolean,
               learnedBefore: Int, baselineVersion: String?) = WorkdayRecord(
            shiftStart, shiftEnd, r.date, workMin, restMin, r.info, r.fallback?.first ?: Double.NaN, r.fallback?.second ?: Double.NaN,
            r.alertDay, extraAlertDay, learnedBefore, r.learnedAfter, baselineVersion,
        )

        /** 근무를 막 시작해 아직 분석하지 않은 근무(분석기 시각 [shiftStart]). 근무일 정보는 비어 있고 학습 셈은 그대로다. */
        fun started(shiftStart: Long, workMin: Int, restMin: Int, learnedBefore: Int, baselineVersion: String?) = WorkdayRecord(
            shiftStart, null, WallClock.date(shiftStart), workMin, restMin, WorkdayInfo(null, Double.NaN, Double.NaN, null, 0),
            Double.NaN, Double.NaN, false, false, learnedBefore, learnedBefore, baselineVersion,
        )
    }
}

/** 내부 DB 에서 읽은 확정 근무일 하나. [WorkerAnalyzer.restore] 의 입력. */
class SavedDay(val record: WorkdayRecord, val events: List<RecoveryEvent>, val minutes: List<MinuteRow>)

object AnalysisRecords {
    const val INTEGER = "INTEGER"
    const val REAL = "REAL"
    const val TEXT = "TEXT"

    /** 지금 기준선의 이름 (`local_alerts.baseline_version`, `analysis_workdays.baseline_version`). 학습 날짜와 학습 휴식 수. */
    fun baselineVersion(bl: PersonalBaseline?): String? = bl?.let { "${it.learnedThrough}/n${it.nRests}" }

    // ------------------------------------------------------------ 열 정의 도구

    private class Field<T>(val column: Column, val read: (T) -> Any?, val write: (T, Any?) -> Unit)

    private class Fields<T> {
        fun real(name: String, get: (T) -> Double, set: (T, Double) -> Unit) =
            Field<T>(Column(name, REAL), { o -> dbl(get(o)) }, { o, v -> set(o, toDouble(v)) })
        fun text(name: String, get: (T) -> String, set: (T, String) -> Unit) =
            Field<T>(Column(name, TEXT), get, { o, v -> set(o, v as String? ?: "") })
        fun int(name: String, get: (T) -> Int, set: (T, Int) -> Unit) =
            Field<T>(Column(name, INTEGER), { o -> get(o).toLong() }, { o, v -> set(o, (v as Number?)?.toInt() ?: 0) })
        fun intOrNull(name: String, get: (T) -> Int?, set: (T, Int?) -> Unit) =
            Field<T>(Column(name, INTEGER), { o -> get(o)?.toLong() }, { o, v -> set(o, (v as Number?)?.toInt()) })
        fun long(name: String, get: (T) -> Long, set: (T, Long) -> Unit) =
            Field<T>(Column(name, INTEGER), get, { o, v -> set(o, (v as Number?)?.toLong() ?: 0L) })
        fun longOrNull(name: String, get: (T) -> Long?, set: (T, Long?) -> Unit) =
            Field<T>(Column(name, INTEGER), get, { o, v -> set(o, (v as Number?)?.toLong()) })
        fun bool(name: String, get: (T) -> Boolean, set: (T, Boolean) -> Unit) =
            Field<T>(Column(name, INTEGER), { o -> if (get(o)) 1L else 0L }, { o, v -> set(o, (v as Number?)?.toLong() == 1L) })
    }

    private fun dbl(x: Double): Double? = if (x.isNaN()) null else x
    private fun toDouble(v: Any?): Double = (v as Number?)?.toDouble() ?: Double.NaN

    private fun <T> rowOf(fields: List<Field<T>>, o: T): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (f in fields) out[f.column.name] = f.read(o)
        return out
    }

    private fun <T> fill(fields: List<Field<T>>, o: T, row: DbRow): T {
        for (f in fields) f.write(o, row[f.column.name])
        return o
    }

    // ------------------------------------------------------------ 휴식 요약 (recovery_events)

    private val EVENT_FIELDS: List<Field<RecoveryEvent>> = Fields<RecoveryEvent>().run {
        listOf(
            int("rest_no", { it.restNo }) { e, v -> e.restNo = v },
            text("slot", { it.slot }) { e, v -> e.slot = v },
            long("rest_time", { it.restTime }) { e, v -> e.restTime = v },
            longOrNull("recovery_start", { it.recoveryStart }) { e, v -> e.recoveryStart = v },
            real("start_offset_s", { it.startOffsetS }) { e, v -> e.startOffsetS = v },
            real("scored_s", { it.scoredS }) { e, v -> e.scoredS = v },
            bool("partial", { it.partial }) { e, v -> e.partial = v },
            text("baseline_source", { it.baselineSource }) { e, v -> e.baselineSource = v },
            real("baseline_hr", { it.baselineHr }) { e, v -> e.baselineHr = v },
            real("baseline_rmssd", { it.baselineRmssd }) { e, v -> e.baselineRmssd = v },
            real("departure_hr", { it.departureHr }) { e, v -> e.departureHr = v },
            text("departure_source", { it.departureSource }) { e, v -> e.departureSource = v },
            real("departure_hrr_pct", { it.departureHrrPct }) { e, v -> e.departureHrrPct = v },
            real("hr_1min", { it.hr1min }) { e, v -> e.hr1min = v },
            real("hr_3min", { it.hr3min }) { e, v -> e.hr3min = v },
            real("hrr60", { it.hrr60 }) { e, v -> e.hrr60 = v },
            real("frac_1min", { it.frac1min }) { e, v -> e.frac1min = v },
            real("frac_3min", { it.frac3min }) { e, v -> e.frac3min = v },
            real("drop_1_3", { it.drop13 }) { e, v -> e.drop13 = v },
            real("recovery_ibi_valid_ratio", { it.recoveryIbiValidRatio }) { e, v -> e.recoveryIbiValidRatio = v },
            real("recovery_ibi_range_ratio", { it.recoveryIbiRangeRatio }) { e, v -> e.recoveryIbiRangeRatio = v },
            real("recovery_rmssd", { it.recoveryRmssd }) { e, v -> e.recoveryRmssd = v },
            real("rmssd_ratio", { it.rmssdRatio }) { e, v -> e.rmssdRatio = v },
            real("half_recovery_s", { it.halfRecoveryS }) { e, v -> e.halfRecoveryS = v },
            real("half_recovery_over_s", { it.halfRecoveryOverS }) { e, v -> e.halfRecoveryOverS = v },
            real("rest_end_hr", { it.restEndHr }) { e, v -> e.restEndHr = v },
            real("spo2", { it.spo2 }) { e, v -> e.spo2 = v },
            real("score_acc_sd_median", { it.scoreAccSdMedian }) { e, v -> e.scoreAccSdMedian = v },
            real("rest_acc_sd_median", { it.restAccSdMedian }) { e, v -> e.restAccSdMedian = v },
            real("rest_active_ratio", { it.restActiveRatio }) { e, v -> e.restActiveRatio = v },
            text("hold_reason", { it.holdReason }) { e, v -> e.holdReason = v },
            text("verdict", { it.verdict }) { e, v -> e.verdict = v },
            text("alerted", { it.alerted }) { e, v -> e.alerted = v },
            text("test_set", { it.testSet }) { e, v -> e.testSet = v },
            bool("after_work", { it.afterWork }) { e, v -> e.afterWork = v },
            bool("judgeable", { it.judgeable }) { e, v -> e.judgeable = v },
            intOrNull("learning_count", { it.learningCount }) { e, v -> e.learningCount = v },
            text("notes", { it.notes }) { e, v -> e.notes = v },
            text("date", { it.date }) { e, v -> e.date = v },
            real("mahal_d2", { it.mahalD2 }) { e, v -> e.mahalD2 = v },
            text("triggers", { it.triggers }) { e, v -> e.triggers = v },
            text("if_caution", { it.ifCaution }) { e, v -> e.ifCaution = v },
        )
    }

    val EVENT_COLUMNS: List<Column> = EVENT_FIELDS.map { it.column }

    fun eventRow(e: RecoveryEvent): LinkedHashMap<String, Any?> = rowOf(EVENT_FIELDS, e)

    fun event(row: DbRow): RecoveryEvent = fill(EVENT_FIELDS, RecoveryEvent(), row)

    /**
     * 휴식 번호 → (알림 여부, 알림 번호, 알림 처리 결과). 폰이 회복 판정 후보를 알린 결과로, 하루를 다시 분석해도 덮어쓰지 않는다
     * (분석기는 후보를 늘 '알림'으로 적지만 폰에서는 워치에서 취소되거나 상태 엔진이 막을 수 있음).
     * [alertKey] 는 알렸을 때만 있고(`local_alerts.alert_key`), [result] 는 `RAISED`·`BLOCKED: 이유`·`STALE`(com.safeshift.app.AnalysisRules).
     */
    data class AlertMark(val alerted: String, val alertKey: String?, val result: String?)

    /** [marks] 가 있는 휴식만 알림 여부를 바꾼 복사본. */
    fun applyMarks(events: List<RecoveryEvent>, marks: Map<Int, AlertMark>): List<RecoveryEvent> =
        events.map { e -> marks[e.restNo]?.let { m -> e.copy(alerted = m.alerted) } ?: e }

    // ------------------------------------------------------------ 1분 요약 (window_features)

    private val MINUTE_FIELDS: List<Field<MinuteRow>> = Fields<MinuteRow>().run {
        listOf(
            long("minute", { it.minute }) { _, _ -> },   // 생성자 값 (minute() 에서 먼저 읽음)
            text("segment", { it.segment }) { m, v -> m.segment = v },
            text("slot", { it.slot }) { m, v -> m.slot = v },
            real("hr_mean", { it.hrMean }) { m, v -> m.hrMean = v },
            int("hr_n", { it.hrN }) { m, v -> m.hrN = v },
            real("hr_rest", { it.hrRest }) { m, v -> m.hrRest = v },
            real("hr_max", { it.hrMax }) { m, v -> m.hrMax = v },
            real("hrr_pct", { it.hrrPct }) { m, v -> m.hrrPct = v },
            real("rmssd", { it.rmssd }) { m, v -> m.rmssd = v },
            int("ibi_n", { it.ibiN }) { m, v -> m.ibiN = v },
            real("ibi_valid_ratio", { it.ibiValidRatio }) { m, v -> m.ibiValidRatio = v },
            real("acc_sd", { it.accSd }) { m, v -> m.accSd = v },
            int("acc_bins", { it.accBins }) { m, v -> m.accBins = v },
            real("acc_log", { it.accLog }) { m, v -> m.accLog = v },
            int("grade", { it.grade }) { m, v -> m.grade = v },
            text("feature_set", { it.featureSet }) { m, v -> m.featureSet = v },
            real("temp_mean", { it.tempMean }) { m, v -> m.tempMean = v },
            int("temp_n", { it.tempN }) { m, v -> m.tempN = v },
            int("measured_s", { it.measuredS }) { m, v -> m.measuredS = v },
            text("label", { it.label }) { m, v -> m.label = v },
            text("reason", { it.reason }) { m, v -> m.reason = v },
            text("date", { it.date }) { m, v -> m.date = v },
            real("day_baseline_hr", { it.dayBaselineHr }) { m, v -> m.dayBaselineHr = v },
            bool("day_baseline_fallback", { it.dayBaselineFallback }) { m, v -> m.dayBaselineFallback = v },
            bool("test_set_minute", { it.testSetMinute }) { m, v -> m.testSetMinute = v },
        )
    }

    val MINUTE_COLUMNS: List<Column> = MINUTE_FIELDS.map { it.column }

    fun minuteRow(m: MinuteRow): LinkedHashMap<String, Any?> = rowOf(MINUTE_FIELDS, m)

    fun minute(row: DbRow): MinuteRow = fill(MINUTE_FIELDS, MinuteRow((row["minute"] as Number).toLong()), row)

    // ------------------------------------------------------------ 근무일 (analysis_workdays)

    /** 근무일 열. 판정별 휴식 수(info.counts)는 JSON 하나(`counts`)에 둔다. */
    val WORKDAY_COLUMNS: List<Column> = listOf(
        Column("shift_start", INTEGER), Column("shift_end", INTEGER), Column("date", TEXT),
        Column("work_min", INTEGER), Column("rest_min", INTEGER),
        Column("baseline_start", INTEGER), Column("baseline_hr", REAL), Column("baseline_rmssd", REAL),
        Column("lunch_start", INTEGER), Column("rests", INTEGER), Column("counts", TEXT), Column("if_caution_dropped", TEXT),
        Column("fallback_hr", REAL), Column("fallback_rmssd", REAL),
        Column("alert_day", INTEGER), Column("extra_alert_day", INTEGER),
        Column("learned_before", INTEGER), Column("learned_after", INTEGER), Column("baseline_version", TEXT),
    )

    fun workdayRow(r: WorkdayRecord): LinkedHashMap<String, Any?> {
        val counts = JSONObject()
        for ((k, v) in r.info.counts) counts.put(k, v)
        return linkedMapOf(
            "shift_start" to r.shiftStart, "shift_end" to r.shiftEnd, "date" to r.date,
            "work_min" to r.workMin.toLong(), "rest_min" to r.restMin.toLong(),
            "baseline_start" to r.info.shiftStart, "baseline_hr" to dbl(r.info.baselineHr), "baseline_rmssd" to dbl(r.info.baselineRmssd),
            "lunch_start" to r.info.lunchStart, "rests" to r.info.rests.toLong(), "counts" to counts.toString(),
            "if_caution_dropped" to r.info.ifCautionDropped,
            "fallback_hr" to dbl(r.fallbackHr), "fallback_rmssd" to dbl(r.fallbackRmssd),
            "alert_day" to if (r.alertDay) 1L else 0L, "extra_alert_day" to if (r.extraAlertDay) 1L else 0L,
            "learned_before" to r.learnedBefore.toLong(), "learned_after" to r.learnedAfter.toLong(),
            "baseline_version" to r.baselineVersion,
        )
    }

    fun workday(row: DbRow): WorkdayRecord {
        fun l(k: String) = (row[k] as Number?)?.toLong()
        fun i(k: String) = (row[k] as Number?)?.toInt() ?: 0
        // 판정 이름 순서는 분석기와 같게(Verdict.ALL), 모르는 이름은 뒤에
        val json = (row["counts"] as String?)?.takeIf { it.isNotEmpty() }?.let { JSONObject(it) }
        val counts = linkedMapOf<String, Int>()
        if (json != null) {
            for (v in Verdict.ALL) if (json.has(v)) counts[v] = json.getInt(v)
            for (k in json.keys()) if (k !in counts) counts[k] = json.getInt(k)
        }
        val info = WorkdayInfo(
            l("baseline_start"), toDouble(row["baseline_hr"]), toDouble(row["baseline_rmssd"]), l("lunch_start"), i("rests"),
            counts, row["if_caution_dropped"] as String? ?: "",
        )
        return WorkdayRecord(
            l("shift_start")!!, l("shift_end"), row["date"] as String, i("work_min"), i("rest_min"), info,
            toDouble(row["fallback_hr"]), toDouble(row["fallback_rmssd"]), l("alert_day") == 1L, l("extra_alert_day") == 1L,
            i("learned_before"), i("learned_after"), row["baseline_version"] as String?,
        )
    }

    // ------------------------------------------------------------ 상시 감시 (monitor_events)

    /** Python monitor.COLUMNS 와 같고, end 만 SQL 예약어라 end_at 이다(Android insert 는 열 이름을 따옴표로 감싸지 않음). */
    val MONITOR_COLUMNS: List<Column> = listOf(
        Column("kind", TEXT), Column("rule", TEXT), Column("start", INTEGER), Column("fired_at", INTEGER), Column("end_at", INTEGER),
        Column("segment", TEXT), Column("threshold", REAL), Column("hr_peak", REAL), Column("measured_s", REAL),
        Column("wall_s", REAL), Column("acc_sd", REAL),
    )

    fun monitorRow(e: MonitorEvent): LinkedHashMap<String, Any?> = linkedMapOf(
        "kind" to e.kind, "rule" to e.rule, "start" to e.start, "fired_at" to e.firedAt, "end_at" to e.end, "segment" to e.segment,
        "threshold" to dbl(e.threshold), "hr_peak" to dbl(e.hrPeak), "measured_s" to dbl(e.measuredS), "wall_s" to dbl(e.wallS),
        "acc_sd" to dbl(e.accSd),
    )

    fun monitor(row: DbRow): MonitorEvent = MonitorEvent(
        row["kind"] as String, row["rule"] as String, (row["start"] as Number).toLong(), (row["fired_at"] as Number).toLong(),
        (row["end_at"] as Number?)?.toLong(), row["segment"] as String? ?: "", toDouble(row["threshold"]), toDouble(row["hr_peak"]),
        toDouble(row["measured_s"]), toDouble(row["wall_s"]), toDouble(row["acc_sd"]),
    )

    // ------------------------------------------------------------ 측정 불량 (poor_events)

    /** Python measurement_poor.COLUMNS 와 같다. */
    val POOR_COLUMNS: List<Column> = listOf(
        Column("at", INTEGER), Column("action", TEXT), Column("rest_no", INTEGER), Column("streak", INTEGER), Column("why", TEXT),
    )

    fun poorRow(e: PoorEvent): LinkedHashMap<String, Any?> = linkedMapOf(
        "at" to e.at, "action" to e.action, "rest_no" to e.restNo?.toLong(), "streak" to e.streak.toLong(), "why" to e.why,
    )

    fun poor(row: DbRow): PoorEvent = PoorEvent(
        (row["at"] as Number).toLong(), row["action"] as String, (row["rest_no"] as Number?)?.toInt(),
        (row["streak"] as Number?)?.toInt() ?: 0, row["why"] as String? ?: "",
    )

    // ------------------------------------------------------------ 개인 기준선 요약 (baselines)

    /**
     * 학습한 기준선을 사람이 볼 JSON 으로. Isolation Forest 는 트리 수·문턱값만 남긴다. 복원은 이 JSON 이 아니라
     * [WorkerAnalyzer.restore] 의 다시 학습으로 한다(같은 입력이면 같은 숲). NaN 은 null.
     */
    fun baselineSummary(bl: PersonalBaseline): String {
        fun num(x: Double): Any = if (x.isNaN() || x.isInfinite()) JSONObject.NULL else x
        fun obj(m: Map<*, Double>) = JSONObject().also { o -> for ((k, v) in m) o.put(k.toString(), num(v)) }
        val o = JSONObject()
            .put("learned_through", bl.learnedThrough)
            .put("n_rests", bl.nRests)
            .put("days", JSONArray(bl.days))
            .put("usual", obj(bl.usual))
            .put("delta", JSONObject().also { d -> for ((s, m) in bl.delta) d.put(s, obj(m)) })
            .put("slot_n", JSONObject(bl.slotN))
            .put("load_mean", num(bl.loadMean))
            .put("beta", obj(bl.beta))
            .put("delta_hr", obj(bl.deltaHr))
            .put("cov", bl.cov?.let { c -> JSONArray(c.map { r -> JSONArray(r.map { num(it) }) }) } ?: JSONObject.NULL)
            .put("mahal_n", bl.mahalN)
            .put("mahal_threshold", num(bl.mahalThreshold))
            .put("if_minutes", JSONObject().also { d -> for ((g, n) in bl.ifMinutes) d.put(g.toString(), n) })
            .put("if_hr_median", obj(bl.ifHrMedian))
            .put("if_hr_max", obj(bl.ifHrMax))
            .put("if_models", JSONObject().also { d ->
                for ((g, m) in bl.models) d.put(g.toString(), JSONObject().put("trees", m.trees.size).put("threshold", num(m.threshold)))
            })
            .put("excluded", JSONObject(bl.excluded))
            .put("beta_off", obj(bl.betaOff))
        return o.toString()
    }
}
