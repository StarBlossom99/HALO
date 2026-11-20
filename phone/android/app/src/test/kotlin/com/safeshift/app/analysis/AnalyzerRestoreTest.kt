package com.safeshift.app.analysis

import com.safeshift.app.analysis.Fx.objs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 13단계 연결 1단계: 분석기 상태를 내부 DB(`analysis.db`)에 남겼다가 되살리면 원래 분석기와 같은지 검사한다.
 *
 * 폰 DB 대신 [FakeDb] 가 AnalysisStore 와 같은 일을 한다: 근무를 확정할 때마다 근무일·휴식 요약·1분 요약을 열 값으로 바꿔 두고
 * (SQLite 형식으로 읽어 들인 것처럼), 1분 요약은 [WorkerAnalyzer.minuteDatesToKeep] 밖의 근무일을 지운다.
 * 날마다 [WorkerAnalyzer.restore] 로 되살려 ① 상태(이력·1분 요약·학습 셈·알림 난 날)가 같고 ② 기준선(IF 트리까지)이 같고
 * ③ 다음 근무일을 분석한 결과가 같은지 본다.
 *
 * 기본 설정(학습 창 20근무일 + 첫 28일)은 합성 4일·무작위 10일로는 1분 요약을 지우지 않으므로, 학습 창을 1일로 줄인 설정으로
 * 지우기와 '마지막 학습이 실패해 앞 기준선을 계속 쓰는 경우'도 본다.
 */
class AnalyzerRestoreTest {
    private val fx: JSONObject by lazy { JSONObject(Fx.resource("/analysis/analysis_fixture.json").bufferedReader(Charsets.UTF_8).readText()) }

    /** 하루 입력. */
    private class Day(val rows: List<RawRow>, val shiftStart: Long, val shiftEnd: Long, val workMin: Int, val restMin: Int)

    private fun chainDays(): List<Day> = objs(fx.getJSONArray("chain")).map { o ->
        val name = o.getString("file")
        Day(Fx.readCsv(Fx.resource("/analysis/$name"), name.endsWith(".gz")), o.getLong("shift_start"), o.getLong("shift_end"),
            o.getInt("work_min"), o.getInt("rest_min"))
    }

    private fun randomFolders(): List<File> {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, "Analysis/reports/kotlin_parity")
            if (f.isDirectory) {
                return f.listFiles { x -> x.isDirectory && x.name.startsWith("random_s") && File(x, "random_fixture.json").exists() }
                    ?.sortedBy { it.name }.orEmpty()
            }
            dir = dir.parentFile
        }
        return emptyList()
    }

    private fun randomDays(folder: File): Pair<Int, List<Day>> {
        val o = JSONObject(File(folder, "random_fixture.json").readText(Charsets.UTF_8))
        return o.getInt("birth_year") to objs(o.getJSONArray("chain")).map { d ->
            Day(Fx.readCsv(File(folder, d.getString("file"))), d.getLong("shift_start"), d.getLong("shift_end"),
                d.getInt("work_min"), d.getInt("rest_min"))
        }
    }

    /** 학습 창을 줄여 1분 요약 지우기·앞 기준선 유지를 일으키는 설정. */
    private val smallWindow = AnalyzerConfig.of(
        recovery = RecoverySettings(learningRests = 4),
        baseline = BaselineSettings(recentDays = 1, anchorDays = 1),
    )

    // ------------------------------------------------------------ 가짜 DB (AnalysisStore 와 같은 일)

    /** SQLite 에 쓰고 읽은 것처럼 열 형식대로 바꾼다(INTEGER → Long, REAL → Double, TEXT → String). NaN 이 남으면 실패. */
    private fun sqlite(row: Map<String, Any?>, columns: List<Column>): Map<String, Any?> {
        assertEquals("열 목록", columns.map { it.name }, row.keys.toList())
        return columns.associate { c ->
            val v = row[c.name]
            if (v is Double) assertTrue("${c.name} 에 NaN", !v.isNaN())
            c.name to when {
                v == null -> null
                c.type == AnalysisRecords.INTEGER -> (v as Number).toLong()
                c.type == AnalysisRecords.REAL -> (v as Number).toDouble()
                else -> v as String
            }
        }
    }

    private class StoredDay(val workday: Map<String, Any?>, val events: List<Map<String, Any?>>, val minutes: MutableList<Map<String, Any?>>)

    private inner class FakeDb {
        val days = ArrayList<StoredDay>()
        var baselineDay: Int? = null
        var trimmed = 0

        fun commit(wa: WorkerAnalyzer, d: Day, r: DayResult, learnedBefore: Int, versionBefore: String?) {
            val learnedNew = wa.commit(r)
            val rec = WorkdayRecord.of(r, d.shiftStart, d.shiftEnd, d.workMin, d.restMin, false, learnedBefore, versionBefore)
            days.add(StoredDay(
                sqlite(AnalysisRecords.workdayRow(rec), AnalysisRecords.WORKDAY_COLUMNS),
                r.events.map { sqlite(AnalysisRecords.eventRow(it), AnalysisRecords.EVENT_COLUMNS) },
                r.minutes.map { sqlite(AnalysisRecords.minuteRow(it), AnalysisRecords.MINUTE_COLUMNS) }.toMutableList(),
            ))
            if (learnedNew) baselineDay = days.size - 1
            val keep = wa.minuteDatesToKeep()
            for (s in days) trimmed += s.minutes.size.also { s.minutes.removeAll { m -> m["date"] !in keep } } - s.minutes.size
        }

        fun restore(birthYear: Int?, cfg: AnalyzerConfig): WorkerAnalyzer = WorkerAnalyzer.restore(birthYear, cfg, days.map { s ->
            SavedDay(AnalysisRecords.workday(s.workday), s.events.map(AnalysisRecords::event), s.minutes.map(AnalysisRecords::minute))
        }, baselineDay)
    }

    // ------------------------------------------------------------ 비교

    private fun infoRow(i: WorkdayInfo) = AnalysisRecords.workdayRow(
        WorkdayRecord(0, null, "", 0, 0, i, Double.NaN, Double.NaN, false, false, 0, 0, null))

    private fun sameBaseline(d: Diff, where: String, a: PersonalBaseline?, b: PersonalBaseline?) {
        d.eq("$where 기준선 있음", a != null, b != null)
        if (a == null || b == null) return
        d.eq("$where 기준선 요약", AnalysisRecords.baselineSummary(a), AnalysisRecords.baselineSummary(b))
        d.eq("$where IF 등급", a.models.keys, b.models.keys)
        for ((g, ma) in a.models) {
            val mb = b.models[g] ?: continue
            d.eq("$where IF $g 문턱값", ma.threshold, mb.threshold)
            d.eq("$where IF $g 표본 수", ma.maxSamples, mb.maxSamples)
            d.eq("$where IF $g 트리 수", ma.trees.size, mb.trees.size)
            val same = ma.trees.zip(mb.trees).all { (x, y) ->
                x.left.contentEquals(y.left) && x.right.contentEquals(y.right) && x.feature.contentEquals(y.feature) &&
                    x.threshold.contentEquals(y.threshold) && x.nodeSamples.contentEquals(y.nodeSamples)
            }
            d.eq("$where IF $g 트리 같음", true, same)
        }
    }

    private fun sameState(d: Diff, where: String, a: WorkerAnalyzer, b: WorkerAnalyzer) {
        d.eq("$where 학습 셈", a.learned, b.learned)
        d.eq("$where 근무일", a.workDays, b.workDays)
        d.eq("$where 알림 난 날", a.alertDays.toList(), b.alertDays.toList())
        d.eq("$where 기준선 학습 날", a.baselineDay, b.baselineDay)
        d.eq("$where 근무일 정보", a.dayInfos.map(::infoRow), b.dayInfos.map(::infoRow))
        d.eq("$where 휴식 이력", a.history.map(AnalysisRecords::eventRow), b.history.map(AnalysisRecords::eventRow))
        d.eq("$where 1분 요약", a.minutes.map(AnalysisRecords::minuteRow), b.minutes.map(AnalysisRecords::minuteRow))
        sameBaseline(d, where, a.baseline, b.baseline)
    }

    private fun sameResult(d: Diff, where: String, a: DayResult, b: DayResult) {
        d.eq("$where 휴식 요약", a.events.map(AnalysisRecords::eventRow), b.events.map(AnalysisRecords::eventRow))
        d.eq("$where 1분 요약", a.minutes.map(AnalysisRecords::minuteRow), b.minutes.map(AnalysisRecords::minuteRow))
        d.eq("$where 상시 감시", a.monitor.map(AnalysisRecords::monitorRow), b.monitor.map(AnalysisRecords::monitorRow))
        d.eq("$where IF 주의", a.cautions, b.cautions)
        d.eq("$where 측정 불량", a.poor, b.poor)
        d.eq("$where 학습 셈", a.learnedAfter, b.learnedAfter)
        d.eq("$where 근무일 정보", infoRow(a.info), infoRow(b.info))
    }

    /**
     * 날마다 확정 → 가짜 DB → 되살리기. 되살린 분석기로 다음 날을 분석해 원래 분석기와 같은지 본다.
     * 돌려주는 값: (기준선이 생긴 날 수, 지운 1분 요약 수, 앞 기준선을 계속 쓴 날 수)
     */
    private fun chain(d: Diff, name: String, birthYear: Int?, cfg: AnalyzerConfig, days: List<Day>): Triple<Int, Int, Int> {
        val wa = WorkerAnalyzer(birthYear, cfg)
        val db = FakeDb()
        var withBaseline = 0
        var olderBaseline = 0
        for ((i, day) in days.withIndex()) {
            val where = "$name ${i + 1}일째"
            val restored = db.restore(birthYear, cfg)
            if (i > 0) sameState(d, "$where 앞 되살림", wa, restored)
            val r = wa.preview(day.rows, day.shiftStart, day.shiftEnd, day.workMin, day.restMin)
            sameResult(d, "$where 되살린 분석기로 분석", r, restored.preview(day.rows, day.shiftStart, day.shiftEnd, day.workMin, day.restMin))
            db.commit(wa, day, r, restored.learned, AnalysisRecords.baselineVersion(restored.baseline))
            if (wa.baseline != null) withBaseline++
            if (wa.baselineDay != null && wa.baselineDay != wa.workDays.size - 1) olderBaseline++
        }
        sameState(d, "$name 마지막 되살림", wa, db.restore(birthYear, cfg))
        return Triple(withBaseline, db.trimmed, olderBaseline)
    }

    @Test
    fun chainDaysRestoreToSameAnalyzer() {
        val d = Diff("합성 4일 되살리기")
        val days = chainDays()
        val by = fx.getInt("birth_year")
        val (bl, _, _) = chain(d, "기본 설정", by, AnalyzerConfig(), days)
        val (bl2, trimmed, older) = chain(d, "작은 학습 창", by, smallWindow, days)
        println("합성 4일: 기본 설정 기준선 있는 날 $bl · 작은 학습 창 기준선 있는 날 $bl2, 지운 1분 요약 $trimmed, 앞 기준선 유지 $older")
        d.assertNone()
        assertTrue("기본 설정에서 기준선이 생겨야 되살리기를 검사함", bl > 0)
        assertTrue("작은 학습 창에서 1분 요약을 지워야 지우기를 검사함", trimmed > 0)
    }

    @Test
    fun randomWorkdaysRestoreToSameAnalyzer() {
        val folders = randomFolders()
        assumeTrue("무작위 기준값 없음 (Analysis 에서 kotlin_fixture.py --random 으로 만듦)", folders.isNotEmpty())
        val d = Diff("무작위 근무일 되살리기")
        var older = 0
        for (f in folders) {
            val (by, days) = randomDays(f)
            val (bl, _, _) = chain(d, "${f.name} 기본", by, AnalyzerConfig(), days)
            val (bl2, trimmed, o) = chain(d, "${f.name} 작은 창", by, smallWindow, days)
            older += o
            println("${f.name}: ${days.size}일 · 기본 기준선 있는 날 $bl · 작은 창 기준선 있는 날 $bl2, 지운 1분 요약 $trimmed, 앞 기준선 유지 $o")
        }
        d.assertNone()
        println("앞 기준선을 계속 쓴 날 합계 $older")
    }

    // ------------------------------------------------------------ 열 변환

    @Test
    fun recordsRoundTripThroughColumns() {
        val d = Diff("열 변환")
        val wa = WorkerAnalyzer(fx.getInt("birth_year"))
        for (day in chainDays()) {
            val r = wa.preview(day.rows, day.shiftStart, day.shiftEnd, day.workMin, day.restMin)
            for (e in r.events) {
                val back = AnalysisRecords.event(sqlite(AnalysisRecords.eventRow(e), AnalysisRecords.EVENT_COLUMNS))
                d.eq("${r.date} 휴식 ${e.restNo}", AnalysisRecords.eventRow(e), AnalysisRecords.eventRow(back))
                d.eq("${r.date} 휴식 ${e.restNo} data class", e, back)
            }
            for (m in r.minutes) {
                val back = AnalysisRecords.minute(sqlite(AnalysisRecords.minuteRow(m), AnalysisRecords.MINUTE_COLUMNS))
                d.eq("${r.date} 1분 ${m.minute}", AnalysisRecords.minuteRow(m), AnalysisRecords.minuteRow(back))
            }
            for (e in r.monitor) {
                d.eq("${r.date} 상시 감시 ${e.start}", e, AnalysisRecords.monitor(sqlite(AnalysisRecords.monitorRow(e), AnalysisRecords.MONITOR_COLUMNS)))
            }
            val rec = WorkdayRecord.of(r, day.shiftStart, day.shiftEnd, day.workMin, day.restMin, true, wa.learned, "v")
            val back = AnalysisRecords.workday(sqlite(AnalysisRecords.workdayRow(rec), AnalysisRecords.WORKDAY_COLUMNS))
            d.eq("${r.date} 근무일", AnalysisRecords.workdayRow(rec), AnalysisRecords.workdayRow(back))
            d.eq("${r.date} 판정 수 순서", rec.info.counts.toList(), back.info.counts.toList())
            wa.commit(r)
        }
        d.assertNone()
    }

    /**
     * 저장한 기록이 빠져 기준선을 다시 학습하지 못해도 되살리기가 예외로 멈추지 않는다(기준선 없이, [WorkerAnalyzer.baselineLost]).
     * 멈추면 실행기의 상시 감시까지 멈추기 때문이다(PR #132 리뷰 1).
     */
    @Test
    fun restoreWithoutBaselineWhenRecordsAreMissing() {
        val wa = WorkerAnalyzer(fx.getInt("birth_year"))
        val days = chainDays()
        val saved = ArrayList<SavedDay>()
        for (d in days) {
            val r = wa.preview(d.rows, d.shiftStart, d.shiftEnd, d.workMin, d.restMin)
            wa.commit(r)
            // 휴식 요약을 빼고 남긴다(기록이 빠진 경우)
            saved.add(SavedDay(WorkdayRecord.of(r, d.shiftStart, d.shiftEnd, d.workMin, d.restMin, false, 0, null), emptyList(), r.minutes))
        }
        assertTrue("원래는 기준선이 생김", wa.baseline != null)
        val restored = WorkerAnalyzer.restore(fx.getInt("birth_year"), AnalyzerConfig(), saved, wa.baselineDay)
        assertEquals(null, restored.baseline)
        assertTrue(restored.baselineLost)
        assertEquals(wa.learned, restored.learned)
    }

    /** 상태 엔진이 적은 알림 여부만 덮고, 다른 휴식·값은 그대로다. */
    @Test
    fun alertMarksOverrideOnlyMarkedRests() {
        val events = listOf(
            RecoveryEvent(restNo = 1, verdict = Verdict.CANDIDATE, alerted = Verdict.ALERT_SENT),
            RecoveryEvent(restNo = 2, verdict = Verdict.NORMAL, alerted = Verdict.ALERT_NONE),
        )
        val out = AnalysisRecords.applyMarks(events, mapOf(1 to AnalysisRecords.AlertMark(Verdict.ALERT_CANCELLED, "k1", "RAISED")))
        assertEquals(listOf(Verdict.ALERT_CANCELLED, Verdict.ALERT_NONE), out.map { it.alerted })
        assertEquals(listOf(Verdict.CANDIDATE, Verdict.NORMAL), out.map { it.verdict })
        assertEquals("원본은 그대로", Verdict.ALERT_SENT, events[0].alerted)
    }

    /** Android insert 는 열 이름을 따옴표로 감싸지 않으므로 SQLite 예약어를 열 이름으로 쓰면 안 된다. 열 이름이 겹쳐도 안 된다. */
    @Test
    fun columnNamesAreSafeForSqlite() {
        val keywords = SQLITE_KEYWORDS.split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
        val tables = mapOf(
            "analysis_workdays" to AnalysisRecords.WORKDAY_COLUMNS + listOf("user_id", "start_epoch", "state", "updated_at", "committed_at").map { Column(it, "") },
            "recovery_events" to AnalysisRecords.EVENT_COLUMNS + listOf("user_id", "shift_start", "alert_key", "alert_result", "updated_at").map { Column(it, "") },
            "window_features" to AnalysisRecords.MINUTE_COLUMNS + listOf("user_id", "shift_start").map { Column(it, "") },
            "monitor_events" to AnalysisRecords.MONITOR_COLUMNS + listOf("user_id", "shift_start", "alert_key", "alert_result", "created_at").map { Column(it, "") },
        )
        for ((t, cols) in tables) {
            val names = cols.map { it.name }
            assertEquals("$t 열 이름 겹침", names.size, names.toSet().size)
            val bad = names.filter { it.uppercase() in keywords }
            assertTrue("$t 예약어 열 $bad", bad.isEmpty())
        }
    }

    companion object {
        /** https://www.sqlite.org/lang_keywords.html */
        private const val SQLITE_KEYWORDS = """
            ABORT ACTION ADD AFTER ALL ALTER ALWAYS ANALYZE AND AS ASC ATTACH AUTOINCREMENT BEFORE BEGIN BETWEEN BY CASCADE CASE
            CAST CHECK COLLATE COLUMN COMMIT CONFLICT CONSTRAINT CREATE CROSS CURRENT CURRENT_DATE CURRENT_TIME CURRENT_TIMESTAMP
            DATABASE DEFAULT DEFERRABLE DEFERRED DELETE DESC DETACH DISTINCT DO DROP EACH ELSE END ESCAPE EXCEPT EXCLUDE EXCLUSIVE
            EXISTS EXPLAIN FAIL FILTER FIRST FOLLOWING FOR FOREIGN FROM FULL GENERATED GLOB GROUP GROUPS HAVING IF IGNORE IMMEDIATE
            IN INDEX INDEXED INITIALLY INNER INSERT INSTEAD INTERSECT INTO IS ISNULL JOIN KEY LAST LEFT LIKE LIMIT MATCH MATERIALIZED
            NATURAL NO NOT NOTHING NOTNULL NULL NULLS OF OFFSET ON OR ORDER OTHERS OUTER OVER PARTITION PLAN PRAGMA PRECEDING
            PRIMARY QUERY RAISE RANGE RECURSIVE REFERENCES REGEXP REINDEX RELEASE RENAME REPLACE RESTRICT RETURNING RIGHT ROLLBACK
            ROW ROWS SAVEPOINT SELECT SET TABLE TEMP TEMPORARY THEN TIES TO TRANSACTION TRIGGER UNBOUNDED UNION UNIQUE UPDATE USING
            VACUUM VALUES VIEW VIRTUAL WHEN WHERE WINDOW WITH WITHOUT
        """
    }
}
