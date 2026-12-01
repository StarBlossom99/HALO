package com.safeshift.app

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import net.zetetic.database.sqlcipher.SQLiteDatabase
import com.safeshift.app.analysis.AnalysisRecords
import com.safeshift.app.analysis.AnalysisRecords.AlertMark
import com.safeshift.app.analysis.AnalyzerConfig
import com.safeshift.app.analysis.Column
import com.safeshift.app.analysis.DbRow
import com.safeshift.app.analysis.LiveMonitor
import com.safeshift.app.analysis.MeasurementPoor
import com.safeshift.app.analysis.MonitorEvent
import com.safeshift.app.analysis.MinuteRow
import com.safeshift.app.analysis.PersonalBaseline
import com.safeshift.app.analysis.PoorEvent
import com.safeshift.app.analysis.RecoveryEvent
import com.safeshift.app.analysis.SavedDay
import com.safeshift.app.analysis.Verdict
import com.safeshift.app.analysis.WorkdayRecord
import com.safeshift.app.analysis.WorkerAnalyzer

/**
 * 13단계 분석기의 폰 내부 DB(`analysis.db`). 원시 측정값(`vitals.db`, 3일 보관)·상태 엔진(`status.db`)과 따로 두어
 * 동의 철회 때 파일 하나로 지울 수 있게 한다(docs/guide.md "작업자 폰 내부 DB").
 *
 * - `analysis_workdays`: 근무 1회 = 1행. 근무를 시작하면 빈 행을 `OPEN`으로 만들고([startDay]), 근무 중에는 휴식 창이 끝날
 *   때마다 그날을 다시 분석한 미리보기로 덮어쓰고, 근무 종료 뒤 `COMMITTED`(학습 기간 셈·기준선 학습에 들어감)로 확정한다.
 *   근무일 정보·대체 기준선·학습 기간 셈과, `status.db` `work_events`와 맞춰 볼 근무 시작 epoch ms(`start_epoch`)를 둔다.
 * - `recovery_events`: 휴식 1회 = 1행. 하루를 다시 분석하면 같은 (근무, 휴식 번호) 행을 덮어쓰되, 폰이 후보를 알린 결과인
 *   알림 여부(`alerted`)·알림 번호(`alert_key`, `status.db` `local_alerts.alert_key`)·알림 처리 결과(`alert_result`)는 남긴다.
 * - `window_features`: 1분 = 1행. 확정할 때 쓰고, 개인 기준선 학습 창 밖의 근무일은 지운다([WorkerAnalyzer.minuteDatesToKeep]).
 * - `monitor_events`: 상시 감시(최소 안전선·맥박 신호 소실) 사건 1건 = 1행. 근무 중 1분마다 찾은 것과 하루 전체로 다시 분석한
 *   것을 [LiveMonitor.merge] 규칙으로 합쳐, 사건 하나는 처음 찾은 (종류, 시작 시각) 행 하나로 남고 끝 시각만 고쳐진다.
 * - `poor_events`: 측정 불량 사건(착용 안내 `GUIDE`·열림 `OPEN`·닫힘 `CLOSE`) 1건 = 1행(6단계). (근무, 시각, 동작)으로 한 번만 남기고,
 *   새로 남긴 것만 처리한다(착용 안내 알림, `MEASUREMENT_POOR` 사유 열기·닫기).
 * - `baselines`: 개인 기준선을 학습할 때마다 1행. 요약 JSON 만 두고, 앱이 다시 뜨면 [load] 가 저장한 기록으로 다시 학습한다.
 *
 * 열 이름은 Python 출력과 같다([AnalysisRecords]). 행마다 계정 번호(`user_id`)를 둔다(`status.db`와 같은 이유).
 * 시각 열은 모두 분석기 시각(현지 벽시계를 UTC로 본 ms, [com.safeshift.app.analysis.WallClock.fromEpoch])이다. 폰 epoch ms가 아니다.
 * 새 파일이고 `CREATE TABLE IF NOT EXISTS`로 만들어 DB 버전을 올리지 않는다. 분석기 스레드에서 부른다.
 */
object AnalysisStore {
    private const val DB_NAME = "analysis.db"

    const val STATE_OPEN = "OPEN"
    const val STATE_COMMITTED = "COMMITTED"

    /** 확정을 여러 번 시도해도 실패한 근무. 확정하지 않고 되살리기에도 넣지 않는다(PR #132 리뷰 1). */
    const val STATE_FAILED = "FAILED"

    private const val WORKDAYS = "analysis_workdays"
    private const val EVENTS = "recovery_events"
    private const val MINUTES = "window_features"
    private const val MONITOR = "monitor_events"
    private const val BASELINES = "baselines"
    private const val POOR = "poor_events"

    private var db: SQLiteDatabase? = null

    /** 열 정의. 열 이름에 SQL 예약어를 쓰지 않는다(Android insert 가 열 이름을 따옴표로 감싸지 않음). */
    private fun defs(columns: List<Column>) = columns.joinToString(",\n") { "  ${it.name} ${it.type}" }

    @Synchronized
    private fun database(context: Context): SQLiteDatabase {
        db?.let { return it }
        val opened = PhoneDb.open(context, DB_NAME, wal = true)
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $WORKDAYS(
              user_id INTEGER NOT NULL,
            ${defs(AnalysisRecords.WORKDAY_COLUMNS)},
              start_epoch INTEGER NOT NULL,
              state TEXT NOT NULL,
              updated_at INTEGER NOT NULL,
              committed_at INTEGER,
              PRIMARY KEY(user_id, shift_start)
            )
            """.trimIndent(),
        )
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $EVENTS(
              user_id INTEGER NOT NULL,
              shift_start INTEGER NOT NULL,
            ${defs(AnalysisRecords.EVENT_COLUMNS)},
              alert_key TEXT,
              alert_result TEXT,
              updated_at INTEGER NOT NULL,
              PRIMARY KEY(user_id, shift_start, rest_no)
            )
            """.trimIndent(),
        )
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $MINUTES(
              user_id INTEGER NOT NULL,
              shift_start INTEGER NOT NULL,
            ${defs(AnalysisRecords.MINUTE_COLUMNS)},
              PRIMARY KEY(user_id, minute)
            )
            """.trimIndent(),
        )
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_window_features_date ON $MINUTES(user_id, date)")
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $MONITOR(
              user_id INTEGER NOT NULL,
              shift_start INTEGER NOT NULL,
            ${defs(AnalysisRecords.MONITOR_COLUMNS)},
              alert_key TEXT,
              alert_result TEXT,
              created_at INTEGER NOT NULL,
              PRIMARY KEY(user_id, kind, start)
            )
            """.trimIndent(),
        )
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $POOR(
              user_id INTEGER NOT NULL,
              shift_start INTEGER NOT NULL,
            ${defs(AnalysisRecords.POOR_COLUMNS)},
              source TEXT NOT NULL,
              created_at INTEGER NOT NULL,
              PRIMARY KEY(user_id, shift_start, at, action)
            )
            """.trimIndent(),
        )
        // 5단계에서 더한 열. 4단계까지의 시험 빌드로 만든 DB에도 있게 한다.
        addColumnIfMissing(opened, EVENTS, "alert_result", "TEXT")
        addColumnIfMissing(opened, MONITOR, "alert_result", "TEXT")
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $BASELINES(
              user_id INTEGER NOT NULL,
              shift_start INTEGER NOT NULL,
              version TEXT NOT NULL,
              learned_through TEXT NOT NULL,
              n_rests INTEGER NOT NULL,
              summary TEXT NOT NULL,
              created_at INTEGER NOT NULL,
              PRIMARY KEY(user_id, shift_start)
            )
            """.trimIndent(),
        )
        db = opened
        return opened
    }

    private fun addColumnIfMissing(d: SQLiteDatabase, table: String, column: String, type: String) {
        val has = d.rawQuery("PRAGMA table_info($table)", null as Array<String>?).use { c ->
            val name = c.getColumnIndexOrThrow("name")
            generateSequence { if (c.moveToNext()) c.getString(name) else null }.any { it == column }
        }
        if (!has) d.execSQL("ALTER TABLE $table ADD COLUMN $column $type")
    }

    // ------------------------------------------------------------ 행 변환

    private fun values(userId: Long, row: DbRow, extra: Map<String, Any?> = emptyMap()) = ContentValues().apply {
        put("user_id", userId)
        for ((k, v) in row + extra) {
            when (v) {
                null -> putNull(k)
                is Long -> put(k, v)
                is Int -> put(k, v.toLong())
                is Double -> put(k, v)
                is String -> put(k, v)
                else -> error("$k: 저장할 수 없는 형식 ${v.javaClass.simpleName}")
            }
        }
    }

    /** 커서 지금 행에서 [columns]를 열 형식대로 읽는다. */
    private fun read(cursor: Cursor, columns: List<Column>): DbRow {
        val out = LinkedHashMap<String, Any?>()
        for (c in columns) {
            val i = cursor.getColumnIndexOrThrow(c.name)
            out[c.name] = when {
                cursor.isNull(i) -> null
                c.type == AnalysisRecords.INTEGER -> cursor.getLong(i)
                c.type == AnalysisRecords.REAL -> cursor.getDouble(i)
                else -> cursor.getString(i)
            }
        }
        return out
    }

    /**
     * 동의 철회(14단계): [userId] 계정의 분석 기록(근무일·휴식 판정·1분 요약·상시 감시·측정 불량·개인 기준선)을 모두 지우고 파일을
     * 정리(VACUUM)한다. 메모리의 분석기는 [AnalysisRunner.forget]이 함께 버린다(파일만 지우면 메모리의 학습 이력이 다음 확정 때
     * 다시 저장됨). 분석기 스레드에서 부른다.
     */
    fun wipe(context: Context, userId: Long) {
        val d = database(context)
        val args = arrayOf(userId.toString())
        d.tx { listOf(WORKDAYS, EVENTS, MINUTES, MONITOR, POOR, BASELINES).forEach { delete(it, "user_id = ?", args) } }
        // 지운 내용이 DB 파일에 남지 않게 정리한다.
        DbCompact.afterWipe(d, "AnalysisStore", listOf(WORKDAYS, EVENTS, MINUTES, MONITOR, POOR, BASELINES))
    }

    private fun <T> SQLiteDatabase.tx(block: SQLiteDatabase.() -> T): T {
        beginTransaction()
        try {
            val out = block()
            setTransactionSuccessful()
            return out
        } finally {
            endTransaction()
        }
    }

    // ------------------------------------------------------------ 근무 중 미리보기와 확정

    /** 근무 [shiftStart]의 휴식 번호 → 폰이 후보를 알린 결과(알림 여부·번호·처리 결과). */
    fun alertMarks(context: Context, userId: Long, shiftStart: Long): Map<Int, AlertMark> =
        marks(database(context), userId, shiftStart)

    private fun marks(d: SQLiteDatabase, userId: Long, shiftStart: Long): Map<Int, AlertMark> =
        d.rawQuery(
            "SELECT rest_no, alerted, alert_key, alert_result FROM $EVENTS " +
                "WHERE user_id = ? AND shift_start = ? AND (alert_key IS NOT NULL OR alert_result IS NOT NULL)",
            arrayOf(userId.toString(), shiftStart.toString()),
        ).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    put(c.getInt(0), AlertMark(c.getString(1) ?: "", if (c.isNull(2)) null else c.getString(2), if (c.isNull(3)) null else c.getString(3)))
                }
            }
        }

    /** 휴식 [restNo]의 후보를 알린 결과를 적는다. 다시 분석해도 이 값은 남는다. */
    fun markEventAlert(context: Context, userId: Long, shiftStart: Long, restNo: Int, alerted: String, alertKey: String?, result: String, now: Long) {
        database(context).update(
            EVENTS,
            ContentValues().apply { put("alerted", alerted); put("alert_key", alertKey); put("alert_result", result); put("updated_at", now) },
            "user_id = ? AND shift_start = ? AND rest_no = ?",
            arrayOf(userId.toString(), shiftStart.toString(), restNo.toString()),
        )
    }

    /** 아직 알리지 않은(처리 결과가 없는) 회복 판정 후보(휴식 번호 순). */
    fun unhandledCandidates(context: Context, userId: Long, shiftStart: Long): List<RecoveryEvent> =
        database(context).rawQuery(
            "SELECT * FROM $EVENTS WHERE user_id = ? AND shift_start = ? AND verdict = ? AND alert_result IS NULL ORDER BY rest_no",
            arrayOf(userId.toString(), shiftStart.toString(), Verdict.CANDIDATE),
        ).use { c -> buildList { while (c.moveToNext()) add(AnalysisRecords.event(read(c, AnalysisRecords.EVENT_COLUMNS))) } }

    /**
     * '내 기록' 지난 근무용: 근무 시작 epoch ms [startEpochs]마다 휴식별 판정(휴식 번호 순). 확정 전(근무 중) 미리보기도 넣는다.
     * 분석 기록이 없는 근무는 빠진다. 화면 스레드가 아닌 곳에서 부른다(읽기만 함).
     */
    fun restViews(context: Context, userId: Long, startEpochs: List<Long>): Map<Long, List<WorkHistory.Rest>> {
        if (startEpochs.isEmpty()) return emptyMap()
        val marks = startEpochs.joinToString(",") { "?" }
        return database(context).rawQuery(
            "SELECT w.start_epoch, e.rest_no, e.rest_time, e.verdict, e.hold_reason, e.frac_3min, e.alerted, e.alert_result, e.alert_key " +
                "FROM $WORKDAYS w JOIN $EVENTS e ON e.user_id = w.user_id AND e.shift_start = w.shift_start " +
                "WHERE w.user_id = ? AND w.start_epoch IN ($marks) ORDER BY w.start_epoch, e.rest_no",
            (listOf(userId.toString()) + startEpochs.map { it.toString() }).toTypedArray(),
        ).use { c ->
            fun text(i: Int) = if (c.isNull(i)) null else c.getString(i)
            val out = LinkedHashMap<Long, MutableList<WorkHistory.Rest>>()
            while (c.moveToNext()) {
                val frac = if (c.isNull(5)) null else c.getDouble(5).takeUnless { it.isNaN() }
                out.getOrPut(c.getLong(0)) { mutableListOf() }.add(
                    WorkHistory.Rest(
                        restNo = c.getInt(1),
                        restTime = if (c.isNull(2)) null else c.getLong(2),
                        verdict = text(3) ?: "",
                        holdReason = text(4),
                        frac3min = frac,
                        alerted = text(6),
                        alertResult = text(7),
                        alertKey = text(8),
                    ),
                )
            }
            out
        }
    }

    /** 확정 전 근무 하나와 그 근무 시작의 폰 epoch ms(`work_events.at_millis`). */
    data class OpenDay(val record: WorkdayRecord, val startEpoch: Long)

    /**
     * 근무를 시작했다: 아직 분석하지 않은 빈 근무 행을 `OPEN`으로 만든다. 첫 휴식 전에 앱이 죽어도 근무 종료 뒤 확정할 수 있게
     * 근무 시작·시간표를 먼저 남기는 것이다. 이미 있으면 그대로 둔다.
     */
    fun startDay(context: Context, userId: Long, record: WorkdayRecord, startEpoch: Long, now: Long) {
        database(context).tx {
            if (state(this, userId, record.shiftStart) == null) putWorkday(this, userId, record, startEpoch, STATE_OPEN, now, null)
        }
    }

    /**
     * 근무 중 미리보기 결과를 쓴다(`OPEN`). 이미 확정한 근무면 아무것도 하지 않고 null 이다.
     * 돌려주는 휴식 요약은 저장한 알림 여부를 덮은 것이다.
     */
    fun saveOpenDay(context: Context, userId: Long, record: WorkdayRecord, startEpoch: Long, events: List<RecoveryEvent>, now: Long): List<RecoveryEvent>? =
        database(context).tx {
            if (state(this, userId, record.shiftStart) == STATE_COMMITTED) return@tx null
            putWorkday(this, userId, record, startEpoch, STATE_OPEN, now, null)
            putEvents(this, userId, record.shiftStart, events, now)
        }

    /** 확정을 여러 번 실패한 근무를 `FAILED`로 표시한다. 다시 확정하지 않는다. */
    fun markFailed(context: Context, userId: Long, shiftStart: Long, now: Long) {
        database(context).update(WORKDAYS, ContentValues().apply { put("state", STATE_FAILED); put("updated_at", now) },
            "user_id = ? AND shift_start = ? AND state = ?", arrayOf(userId.toString(), shiftStart.toString(), STATE_OPEN))
    }

    /**
     * 근무 중 SOS를 눌렀다고 근무 행에 남긴다(`extra_alert_day`, 학습에서 뺌). 계정마다 마지막 SOS 하나만 남으므로(`sos_state`)
     * 근무 중에 바로 적어 두어, 확정 전에 다른 근무에서 SOS를 또 눌러도 잃지 않게 한다(PR #132 리뷰).
     */
    fun markSosDay(context: Context, userId: Long, shiftStart: Long, now: Long) {
        database(context).update(WORKDAYS, ContentValues().apply { put("extra_alert_day", 1L); put("updated_at", now) },
            "user_id = ? AND shift_start = ? AND state = ? AND extra_alert_day = 0",
            arrayOf(userId.toString(), shiftStart.toString(), STATE_OPEN))
    }

    /** 서버가 근무 시작을 거절해(`WORK_START_REJECTED`) 근무가 아니었던 [shiftStart]의 미리보기를 지운다. 확정한 근무는 두지 않는다. */
    fun discardDay(context: Context, userId: Long, shiftStart: Long) {
        database(context).tx {
            if (state(this, userId, shiftStart) != STATE_OPEN) return@tx
            val args = arrayOf(userId.toString(), shiftStart.toString())
            delete(EVENTS, "user_id = ? AND shift_start = ?", args)
            delete(MONITOR, "user_id = ? AND shift_start = ?", args)
            delete(POOR, "user_id = ? AND shift_start = ?", args)
            delete(WORKDAYS, "user_id = ? AND shift_start = ?", args)
        }
    }

    /**
     * 근무 종료 뒤 확정한다(`COMMITTED`): 근무일·휴식 요약·1분 요약을 쓰고, [learned] 가 있으면 기준선 행을 남기고,
     * [keepDates] 밖 근무일의 1분 요약을 지운다. [events] 는 [alertMarks] 를 덮어 [WorkerAnalyzer.commit] 에 넘긴 것.
     */
    fun commitDay(
        context: Context,
        userId: Long,
        record: WorkdayRecord,
        startEpoch: Long,
        events: List<RecoveryEvent>,
        minutes: List<MinuteRow>,
        learned: PersonalBaseline?,
        keepDates: Set<String>,
        now: Long,
    ) {
        database(context).tx {
            putWorkday(this, userId, record, startEpoch, STATE_COMMITTED, now, now)
            putEvents(this, userId, record.shiftStart, events, now, final = true)
            delete(MINUTES, "user_id = ? AND shift_start = ?", arrayOf(userId.toString(), record.shiftStart.toString()))
            for (m in minutes) {
                insertOrThrow(MINUTES, null, values(userId, AnalysisRecords.minuteRow(m), mapOf("shift_start" to record.shiftStart)))
            }
            if (learned != null) putBaseline(this, userId, record.shiftStart, learned, now)
            val keep = keepDates.toList()
            val marks = keep.joinToString(",") { "?" }
            val where = if (keep.isEmpty()) "user_id = ?" else "user_id = ? AND date NOT IN ($marks)"
            delete(MINUTES, where, (listOf(userId.toString()) + keep).toTypedArray())
        }
    }

    private fun putBaseline(d: SQLiteDatabase, userId: Long, shiftStart: Long, learned: PersonalBaseline, now: Long) {
        d.insertWithOnConflict(BASELINES, null, ContentValues().apply {
            put("user_id", userId)
            put("shift_start", shiftStart)
            put("version", AnalysisRecords.baselineVersion(learned))
            put("learned_through", learned.learnedThrough)
            put("n_rests", learned.nRests)
            put("summary", AnalysisRecords.baselineSummary(learned))
            put("created_at", now)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun state(d: SQLiteDatabase, userId: Long, shiftStart: Long): String? =
        d.rawQuery("SELECT state FROM $WORKDAYS WHERE user_id = ? AND shift_start = ?", arrayOf(userId.toString(), shiftStart.toString()))
            .use { c -> if (c.moveToFirst()) c.getString(0) else null }

    private fun putWorkday(d: SQLiteDatabase, userId: Long, record: WorkdayRecord, startEpoch: Long, state: String, now: Long, committedAt: Long?) {
        val extra = mapOf("start_epoch" to startEpoch, "state" to state, "updated_at" to now, "committed_at" to committedAt)
        d.insertWithOnConflict(
            WORKDAYS, null,
            values(userId, AnalysisRecords.workdayRow(record), extra),
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    /**
     * 휴식 요약을 쓴다. 폰이 후보를 알린 결과(알림 여부·번호·처리 결과)는 남기고, 다시 분석해 사라진 휴식 행은 알림 표시가 없으면
     * 지운다. 확정할 때([final])는 알림 표시가 있어도 지운다. 되살리기는 남은 행을 모두 읽으므로, 최종 결과에 없는 휴식이 섞이면
     * 기준선이 메모리 값과 달라지기 때문이다(PR #132 리뷰).
     */
    private fun putEvents(d: SQLiteDatabase, userId: Long, shiftStart: Long, events: List<RecoveryEvent>, now: Long,
                          final: Boolean = false): List<RecoveryEvent> {
        val marks = marks(d, userId, shiftStart)
        val out = AnalysisRecords.applyMarks(events, marks)
        val keep = out.map { it.restNo.toString() }
        val notIn = if (keep.isEmpty()) "" else " AND rest_no NOT IN (${keep.joinToString(",") { "?" }})"
        val unmarked = if (final) "" else " AND alert_key IS NULL AND alert_result IS NULL"
        d.delete(EVENTS, "user_id = ? AND shift_start = ?$unmarked$notIn",
            (listOf(userId.toString(), shiftStart.toString()) + keep).toTypedArray())
        for (e in out) {
            val m = marks[e.restNo]
            val extra = mapOf("shift_start" to shiftStart, "alert_key" to m?.alertKey, "alert_result" to m?.result, "updated_at" to now)
            d.insertWithOnConflict(EVENTS, null, values(userId, AnalysisRecords.eventRow(e), extra), SQLiteDatabase.CONFLICT_REPLACE)
        }
        return out
    }

    // ------------------------------------------------------------ 상시 감시

    /** 근무 [shiftStart]의 상시 감시 기록(시작 순). */
    fun monitorEvents(context: Context, userId: Long, shiftStart: Long): List<MonitorEvent> =
        database(context).rawQuery(
            "SELECT * FROM $MONITOR WHERE user_id = ? AND shift_start = ? ORDER BY start",
            arrayOf(userId.toString(), shiftStart.toString()),
        ).use { c -> buildList { while (c.moveToNext()) add(AnalysisRecords.monitor(read(c, AnalysisRecords.MONITOR_COLUMNS))) } }

    /** 디버그 기록용: 근무 [shiftStart]의 상시 감시 사건과 알림 결과(`alert_result`, 없으면 null). */
    fun monitorWithResults(context: Context, userId: Long, shiftStart: Long): List<Pair<MonitorEvent, String?>> =
        database(context).rawQuery(
            "SELECT * FROM $MONITOR WHERE user_id = ? AND shift_start = ? ORDER BY start",
            arrayOf(userId.toString(), shiftStart.toString()),
        ).use { c ->
            val result = c.getColumnIndexOrThrow("alert_result")
            buildList {
                while (c.moveToNext()) {
                    add(AnalysisRecords.monitor(read(c, AnalysisRecords.MONITOR_COLUMNS)) to (if (c.isNull(result)) null else c.getString(result)))
                }
            }
        }

    /** 근무 [shiftStart]의 상시 감시 사건마다 알림 번호(`alert_key`)와 알림 결과(`alert_result`). 없으면 null. */
    fun monitorAlerts(context: Context, userId: Long, shiftStart: Long): List<Triple<MonitorEvent, String?, String?>> =
        database(context).rawQuery(
            "SELECT * FROM $MONITOR WHERE user_id = ? AND shift_start = ? ORDER BY start",
            arrayOf(userId.toString(), shiftStart.toString()),
        ).use { c ->
            val key = c.getColumnIndexOrThrow("alert_key")
            val result = c.getColumnIndexOrThrow("alert_result")
            buildList {
                while (c.moveToNext()) {
                    add(Triple(
                        AnalysisRecords.monitor(read(c, AnalysisRecords.MONITOR_COLUMNS)),
                        if (c.isNull(key)) null else c.getString(key),
                        if (c.isNull(result)) null else c.getString(result),
                    ))
                }
            }
        }

    /** [merge] 결과를 쓴다: 새 사건은 더하고, 같은 사건은 끝 시각만 고친다. */
    fun saveMonitor(context: Context, userId: Long, shiftStart: Long, merge: LiveMonitor.Merge, now: Long) {
        if (merge.added.isEmpty() && merge.updated.isEmpty()) return
        database(context).tx {
            for (e in merge.added) {
                insertWithOnConflict(MONITOR, null,
                    values(userId, AnalysisRecords.monitorRow(e), mapOf("shift_start" to shiftStart, "created_at" to now)),
                    SQLiteDatabase.CONFLICT_IGNORE)
            }
            for ((old, next) in merge.updated) {
                update(MONITOR, ContentValues().apply { if (next.end == null) putNull("end_at") else put("end_at", next.end) },
                    "user_id = ? AND kind = ? AND start = ?", arrayOf(userId.toString(), old.kind, old.start.toString()))
            }
        }
    }

    /** 아직 알리지 않은(처리 결과가 없는) 상시 감시 사건(발생 시각 순). */
    fun unhandledMonitor(context: Context, userId: Long, shiftStart: Long): List<MonitorEvent> =
        database(context).rawQuery(
            "SELECT * FROM $MONITOR WHERE user_id = ? AND shift_start = ? AND alert_result IS NULL ORDER BY fired_at",
            arrayOf(userId.toString(), shiftStart.toString()),
        ).use { c -> buildList { while (c.moveToNext()) add(AnalysisRecords.monitor(read(c, AnalysisRecords.MONITOR_COLUMNS))) } }

    /** 상시 감시 사건([kind], [start])을 알린 결과를 적는다. */
    fun markMonitorAlert(context: Context, userId: Long, kind: String, start: Long, alertKey: String?, result: String) {
        database(context).update(
            MONITOR,
            ContentValues().apply { put("alert_key", alertKey); put("alert_result", result) },
            "user_id = ? AND kind = ? AND start = ?",
            arrayOf(userId.toString(), kind, start.toString()),
        )
    }

    // ------------------------------------------------------------ 측정 불량

    /** 측정 불량 사건을 남기고, 새로 남긴 것만 시각 순으로 돌려준다([source]: preview·commit·live). */
    fun savePoor(context: Context, userId: Long, shiftStart: Long, events: List<PoorEvent>, source: String, now: Long): List<PoorEvent> {
        if (events.isEmpty()) return emptyList()
        return database(context).tx {
            events.sortedBy { it.at }.filter { e ->
                insertWithOnConflict(POOR, null,
                    values(userId, AnalysisRecords.poorRow(e), mapOf("shift_start" to shiftStart, "source" to source, "created_at" to now)),
                    SQLiteDatabase.CONFLICT_IGNORE) != -1L
            }
        }
    }

    /** 근무 [shiftStart]에서 측정 불량이 지금 열려 있으면 연 시각(마지막 열림·닫힘 사건이 열림), 아니면 null. */
    fun poorOpenSince(context: Context, userId: Long, shiftStart: Long): Long? =
        database(context).rawQuery(
            "SELECT at, action FROM $POOR WHERE user_id = ? AND shift_start = ? AND action IN (?, ?) ORDER BY at DESC, action DESC LIMIT 1",
            arrayOf(userId.toString(), shiftStart.toString(), MeasurementPoor.OPEN, MeasurementPoor.CLOSE),
        ).use { c -> if (c.moveToFirst() && c.getString(1) == MeasurementPoor.OPEN) c.getLong(0) else null }

    // ------------------------------------------------------------ 읽기

    /** 아직 확정하지 않은(`OPEN`) 근무(근무 시작 순). 진행 중인 근무와, 근무 종료 뒤 아직 확정하지 못한 근무다. */
    fun openDays(context: Context, userId: Long): List<OpenDay> =
        database(context).rawQuery(
            "SELECT * FROM $WORKDAYS WHERE user_id = ? AND state = ? ORDER BY shift_start",
            arrayOf(userId.toString(), STATE_OPEN),
        ).use { c ->
            val epoch = c.getColumnIndexOrThrow("start_epoch")
            buildList {
                while (c.moveToNext()) add(OpenDay(AnalysisRecords.workday(read(c, AnalysisRecords.WORKDAY_COLUMNS)), c.getLong(epoch)))
            }
        }

    /** 확정한 근무일 전부(근무 시작 순)와 지금 기준선을 학습한 날의 순번. [WorkerAnalyzer.restore] 의 입력. */
    fun savedDays(context: Context, userId: Long): Pair<List<SavedDay>, Int?> {
        val d = database(context)
        val uid = userId.toString()
        val records = d.rawQuery(
            "SELECT * FROM $WORKDAYS WHERE user_id = ? AND state = ? ORDER BY shift_start",
            arrayOf(uid, STATE_COMMITTED),
        ).use { c -> buildList { while (c.moveToNext()) add(AnalysisRecords.workday(read(c, AnalysisRecords.WORKDAY_COLUMNS))) } }
        val events = HashMap<Long, MutableList<RecoveryEvent>>()
        d.rawQuery("SELECT * FROM $EVENTS WHERE user_id = ? ORDER BY shift_start, rest_no", arrayOf(uid)).use { c ->
            val shift = c.getColumnIndexOrThrow("shift_start")
            while (c.moveToNext()) {
                events.getOrPut(c.getLong(shift)) { ArrayList() }.add(AnalysisRecords.event(read(c, AnalysisRecords.EVENT_COLUMNS)))
            }
        }
        val minutes = HashMap<Long, MutableList<MinuteRow>>()
        d.rawQuery("SELECT * FROM $MINUTES WHERE user_id = ? ORDER BY minute", arrayOf(uid)).use { c ->
            val shift = c.getColumnIndexOrThrow("shift_start")
            while (c.moveToNext()) {
                minutes.getOrPut(c.getLong(shift)) { ArrayList() }.add(AnalysisRecords.minute(read(c, AnalysisRecords.MINUTE_COLUMNS)))
            }
        }
        val baselineShift = d.rawQuery(
            "SELECT shift_start FROM $BASELINES WHERE user_id = ? ORDER BY shift_start DESC LIMIT 1", arrayOf(uid),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
        val days = records.map { SavedDay(it, events[it.shiftStart].orEmpty(), minutes[it.shiftStart].orEmpty()) }
        return days to days.indexOfFirst { it.record.shiftStart == baselineShift }.takeIf { it >= 0 }
    }

    /** 저장한 기록으로 [userId] 작업자의 분석기를 되살린다. 확정한 근무가 없으면 빈 분석기다. */
    fun load(context: Context, userId: Long, birthYear: Int?, cfg: AnalyzerConfig = AnalyzerConfig()): WorkerAnalyzer {
        val (days, baselineDay) = savedDays(context, userId)
        val wa = WorkerAnalyzer.restore(birthYear, cfg, days, baselineDay)
        saveRestoredBaseline(wa, save = { bl ->
            putBaseline(database(context), userId, days.last().record.shiftStart, bl, System.currentTimeMillis())
        }, onFail = { e ->
            android.util.Log.w("AnalysisStore", "baseline save on load failed", e)
            VitalsLog.write(context, "analysis baseline save on load failed (kept in memory): ${e.javaClass.simpleName}: ${e.message}")
        })
        return wa
    }

    /**
     * 되살리며 새로 만든 기준선([WorkerAnalyzer.learnedOnRestore])을 [save] 로 마지막 근무에 남겨, 다음 되살리기도 그날에서
     * 학습하게 한다(근무 확정 때와 같은 행). 저장이 실패해도(디스크 가득 참·암호화 DB 오류 등) 예외를 올리지 않고 [onFail] 만
     * 부른다: 올리면 되살린 분석기까지 버려져 1분마다 되살리기·학습·저장 실패를 되풀이하며 회복 판정이 멈춘다. 저장은 다음
     * 되살리기를 위한 것이고, 같은 기록이면 다음에도 같은 기준선을 다시 학습하므로 이번에는 메모리 기준선으로 판정한다
     * (PR #199 리뷰). 저장했으면 true.
     */
    internal fun saveRestoredBaseline(wa: WorkerAnalyzer, save: (PersonalBaseline) -> Unit, onFail: (Exception) -> Unit): Boolean {
        val learned = wa.baseline ?: return false
        if (!wa.learnedOnRestore) return false
        return try {
            save(learned)
            true
        } catch (e: Exception) {
            onFail(e)
            false
        }
    }
}
