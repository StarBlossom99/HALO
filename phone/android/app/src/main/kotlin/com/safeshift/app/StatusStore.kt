package com.safeshift.app

import android.content.ContentValues
import android.content.Context
import net.zetetic.database.sqlcipher.SQLiteDatabase

/**
 * 상태 엔진의 폰 내부 DB(`status.db`, 6단계). 측정값(`vitals.db`)과 따로 두어 보관 기간 삭제와 상관없이 남는다.
 *
 * - `active_reasons`: 지금 열린 사유와 연 시각. 디버그로 강제로 연 사유는 `forced`가 1이고 규칙이 닫지 않는다.
 * - `work_events`: 근무 버튼을 누른 시각과 시간표대로 자동으로 남긴 휴식·점심 시각(ms, 화면과 분석기는 초 단위로 쓴다). 지금 근무 단계는 마지막 기록으로 정한다.
 * - `outbox`: 서버에 아직 보내지 못한 상태·근무 단계 보고. 보낸 순서를 지키도록 id 순서로 하나씩 보낸다.
 * - `daily_surveys`(7단계): 근무 시작 설문 응답. 근무 시작 1건에 1건이며 `work_event_id`로 `work_events`의 WORK_START를 가리킨다.
 *   서버로 보내지 않는다(구역만 근무 시작 보고에 실어 보냄). 관리자는 보지 않는다.
 * - `pvt_results`(7단계): 반응 검사(PVT-B) 결과. 서버로 보내지 않고 판정·분석에 쓰지 않는다.
 * - `sos_state`(9단계): 계정마다 마지막 SOS 하나([SosRecord]). SOS를 연 보고 번호로 서버 푸시·하트비트와 맞춰 보고,
 *   작업자 화면의 진행 단계(보내는 중 → 서버 접수 → 관리자 확인)를 보여 준다.
 *
 * - `local_alerts`(11단계): 생체 이상 후보와 10초 취소 결과(대기 → 작업자 취소 또는 관리자에게 보냄). 취소한 알림은 서버로
 *   보내지 않는다. 워치 전달·ack·폰 화면·늦은 취소 시각을 남겨 오알림률과 전달 지연을 본다.
 *
 * 새 테이블은 `CREATE TABLE IF NOT EXISTS`로 만들어 기존 설치 폰에도 그대로 생긴다(DB 버전 올림 없음, guide.md "근무 시작 설문").
 *
 * 행마다 계정 번호(`user_id`)를 둔다. 한 폰을 다른 계정으로 다시 로그인하면 앞 계정의 근무 단계를 이어 쓰거나
 * 앞 계정의 보고를 새 계정 토큰으로 보내지 않게 하기 위해서다. [StatusEngine]의 스레드에서만 부른다.
 */
object StatusStore {
    private const val DB_NAME = "status.db"

    /** 열린 사유 하나. */
    data class ActiveReason(val reason: String, val openedAt: Long, val forced: Boolean)

    /** outbox에 넣을 보고. [path]는 `/api/worker/status`처럼 서버 경로, [body]는 JSON이다. */
    data class OutboxItem(val method: String, val path: String, val body: String)

    /**
     * 근무 시작 설문 응답(7단계, docs/guide.md "근무 시작 설문"). [zoneId]·[zoneName]은 고른 구역과 그때 이름이며 구역 목록이
     * 없을 때(서버·캐시 모두 없음)는 null이다. [sleepMinutes]는 수면 구간의 대표값(분), [fatigue]·[stress]는 1~3이다.
     * [symptomsJson]은 증상 코드 JSON 배열(없으면 `[]`), [symptomNote]는 기타 내용이다.
     */
    data class StartSurvey(
        val zoneId: Long?,
        val zoneName: String?,
        val sleepMinutes: Int,
        val fatigue: Int,
        val stress: Int,
        val symptomsJson: String,
        val symptomNote: String?,
    )

    /** outbox 한 행. */
    data class OutboxRow(
        val id: Long,
        val userId: Long,
        val method: String,
        val path: String,
        val body: String,
        val attempts: Int,
        val nextAttemptAt: Long,
    )

    private var db: SQLiteDatabase? = null

    /** DB 연결을 연다. 처음 열 때 테이블을 만든다. */
    @Synchronized
    private fun database(context: Context): SQLiteDatabase {
        db?.let { return it }
        val opened = PhoneDb.open(context, DB_NAME, wal = false)
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS active_reasons(
              user_id INTEGER NOT NULL,
              reason TEXT NOT NULL,
              opened_at INTEGER NOT NULL,
              forced INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY(user_id, reason)
            )
            """.trimIndent(),
        )
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS work_events(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              user_id INTEGER NOT NULL,
              type TEXT NOT NULL,
              at_millis INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_work_events_user ON work_events(user_id, id)")
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS outbox(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              user_id INTEGER NOT NULL,
              method TEXT NOT NULL,
              path TEXT NOT NULL,
              body TEXT NOT NULL,
              created_at INTEGER NOT NULL,
              attempts INTEGER NOT NULL DEFAULT 0,
              next_attempt_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS daily_surveys(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              user_id INTEGER NOT NULL,
              work_event_id INTEGER NOT NULL UNIQUE,
              answered_at INTEGER NOT NULL,
              zone_id INTEGER,
              zone_name TEXT,
              sleep_minutes INTEGER NOT NULL,
              fatigue_level INTEGER NOT NULL,
              stress_level INTEGER NOT NULL,
              symptoms TEXT NOT NULL,
              symptom_note TEXT
            )
            """.trimIndent(),
        )
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pvt_results(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              user_id INTEGER NOT NULL,
              taken_at INTEGER NOT NULL,
              reaction_ms TEXT NOT NULL,
              mean_ms INTEGER NOT NULL,
              work_event_id INTEGER
            )
            """.trimIndent(),
        )
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sos_state(
              user_id INTEGER PRIMARY KEY,
              client_event_id TEXT NOT NULL,
              opened_at INTEGER NOT NULL,
              stage TEXT NOT NULL,
              location TEXT NOT NULL,
              changed_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        // 11단계: 생체 이상 후보 1건 = 1행. 취소한 알림은 서버로 보내지 않고 여기에만 남는다(오알림률·기준선 보정용).
        // 보낸 알림은 `alert_key`가 상태 보고의 clientEventId와 같아 outbox·서버 기록과 이어 볼 수 있다.
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS local_alerts(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              user_id INTEGER NOT NULL,
              alert_key TEXT NOT NULL UNIQUE,
              reason TEXT NOT NULL,
              source TEXT NOT NULL,
              evidence TEXT,
              baseline_version TEXT,
              created_at INTEGER NOT NULL,
              deadline_at INTEGER NOT NULL,
              watch_sent INTEGER NOT NULL DEFAULT 0,
              watch_ack_at INTEGER,
              phone_prompt_at INTEGER,
              state TEXT NOT NULL,
              resolved_at INTEGER,
              cancel_source TEXT,
              late_cancel_at INTEGER
            )
            """.trimIndent(),
        )
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_local_alerts_user ON local_alerts(user_id, id)")
        db = opened
        return opened
    }

    /** 폰 내부 DB `local_alerts` 한 행(11단계). 시각은 모두 폰 ms다. */
    data class LocalAlert(
        val userId: Long,
        val key: String,
        val reason: String,
        val source: String,
        val createdAt: Long,
        val deadlineAt: Long,
        val watchSent: Boolean,
        val watchAckAt: Long?,
        val phonePromptAt: Long?,
        val state: CancelRules.State,
        val resolvedAt: Long?,
        val cancelSource: String?,
        val lateCancelAt: Long?,
    )

    /** 상태 보고와 같은 트랜잭션으로 바꿀 알림 상태(11단계). 대기 중인 행만 바꾸고, 아니면 트랜잭션 전체를 되돌린다. */
    data class AlertResolution(val key: String, val state: CancelRules.State, val at: Long, val cancelSource: String?)

    private const val ALERT_COLUMNS = "user_id, alert_key, reason, source, created_at, deadline_at, watch_sent, " +
        "watch_ack_at, phone_prompt_at, state, resolved_at, cancel_source, late_cancel_at"

    /** 커서의 지금 행을 [LocalAlert]로 읽는다([ALERT_COLUMNS] 순서). 모르는 상태 값이면 null이다. */
    private fun readAlert(cursor: android.database.Cursor): LocalAlert? {
        fun longOrNull(i: Int) = if (cursor.isNull(i)) null else cursor.getLong(i)
        val state = runCatching { CancelRules.State.valueOf(cursor.getString(9)) }.getOrNull() ?: return null
        return LocalAlert(
            userId = cursor.getLong(0),
            key = cursor.getString(1),
            reason = cursor.getString(2),
            source = cursor.getString(3),
            createdAt = cursor.getLong(4),
            deadlineAt = cursor.getLong(5),
            watchSent = cursor.getInt(6) == 1,
            watchAckAt = longOrNull(7),
            phonePromptAt = longOrNull(8),
            state = state,
            resolvedAt = longOrNull(10),
            cancelSource = if (cursor.isNull(11)) null else cursor.getString(11),
            lateCancelAt = longOrNull(12),
        )
    }

    /** 새 후보를 대기(PENDING)로 남긴다. [evidence]는 판정 근거 JSON, 디버그 후보면 null이다. */
    fun addAlert(
        context: Context,
        userId: Long,
        key: String,
        reason: String,
        source: String,
        evidence: String?,
        baselineVersion: String?,
        createdAt: Long,
        deadlineAt: Long,
    ) {
        database(context).insertOrThrow("local_alerts", null, ContentValues().apply {
            put("user_id", userId)
            put("alert_key", key)
            put("reason", reason)
            put("source", source)
            put("evidence", evidence)
            put("baseline_version", baselineVersion)
            put("created_at", createdAt)
            put("deadline_at", deadlineAt)
            put("state", CancelRules.State.PENDING.name)
        })
    }

    /** 알림 번호 [key]의 행. 없으면 null이다. */
    fun alert(context: Context, key: String): LocalAlert? =
        database(context).rawQuery("SELECT $ALERT_COLUMNS FROM local_alerts WHERE alert_key = ?", arrayOf(key)).use { cursor ->
            if (cursor.moveToFirst()) readAlert(cursor) else null
        }

    /** 모든 계정의 대기 중인 알림. 앱이 다시 떴을 때 타이머를 다시 거는 데 쓴다. */
    fun pendingAlerts(context: Context): List<LocalAlert> =
        database(context).rawQuery(
            "SELECT $ALERT_COLUMNS FROM local_alerts WHERE state = ? ORDER BY id",
            arrayOf(CancelRules.State.PENDING.name),
        ).use { cursor -> buildList { while (cursor.moveToNext()) readAlert(cursor)?.let(::add) } }

    /** [userId] 계정의 최근 알림 [limit]개(새것부터). 디버그 화면용. */
    fun recentAlerts(context: Context, userId: Long, limit: Int): List<LocalAlert> =
        database(context).rawQuery(
            "SELECT $ALERT_COLUMNS FROM local_alerts WHERE user_id = ? ORDER BY id DESC LIMIT ?",
            arrayOf(userId.toString(), limit.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) readAlert(cursor)?.let(::add) } }

    /** [userId] 계정이 관리자에게 마지막으로 보낸(SENT) 알림 번호. 없으면 null이다(11단계, 대응 완료 맞춰 보기). */
    fun latestSentAlertKey(context: Context, userId: Long): String? =
        database(context).rawQuery(
            "SELECT alert_key FROM local_alerts WHERE user_id = ? AND state = ? ORDER BY resolved_at DESC, id DESC LIMIT 1",
            arrayOf(userId.toString(), CancelRules.State.SENT.name),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    /** [userId] 계정이 [reason] 알림을 마지막으로 취소한 시각. 없으면 null이다(쿨다운 계산). */
    fun lastCancelledAt(context: Context, userId: Long, reason: String): Long? =
        database(context).rawQuery(
            "SELECT MAX(resolved_at) FROM local_alerts WHERE user_id = ? AND reason = ? AND state = ?",
            arrayOf(userId.toString(), reason, CancelRules.State.CANCELLED_BY_WORKER.name),
        ).use { cursor -> if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null }

    /** 알림 [key]의 한 칸을 고친다(워치 전송·ack·폰 화면·늦은 취소 시각). 처음 값만 남긴다. */
    fun markAlert(context: Context, key: String, column: String, value: Long) {
        require(column in setOf("watch_sent", "watch_ack_at", "phone_prompt_at", "late_cancel_at"))
        database(context).execSQL(
            "UPDATE local_alerts SET $column = ? WHERE alert_key = ? AND ($column IS NULL OR $column = 0)",
            arrayOf<Any>(value, key),
        )
    }

    /**
     * 대기 중인 알림을 [resolution]으로 바꾸기만 한다. 작업자 취소(서버에 보낼 것이 없음)와, 사유가 이미 열려 있어 새 보고가
     * 없는 전송에 쓴다. 사유·outbox는 건드리지 않는다. 대기 중이 아니면(이미 바뀜) false다.
     */
    fun resolveAlertOnly(context: Context, resolution: AlertResolution): Boolean =
        resolveAlert(database(context), resolution)

    /** 대기 중인 행만 [resolution]으로 바꾼다. 바꾼 행이 없으면 false다. */
    private fun resolveAlert(database: SQLiteDatabase, resolution: AlertResolution): Boolean {
        val changed = database.compileStatement(
            "UPDATE local_alerts SET state = ?, resolved_at = ?, cancel_source = ? WHERE alert_key = ? AND state = ?",
        ).use { statement ->
            statement.bindString(1, resolution.state.name)
            statement.bindLong(2, resolution.at)
            if (resolution.cancelSource == null) statement.bindNull(3) else statement.bindString(3, resolution.cancelSource)
            statement.bindString(4, resolution.key)
            statement.bindString(5, CancelRules.State.PENDING.name)
            statement.executeUpdateDelete()
        }
        return changed == 1
    }

    /** [userId] 계정의 열린 사유. */
    fun reasons(context: Context, userId: Long): List<ActiveReason> =
        database(context).rawQuery(
            "SELECT reason, opened_at, forced FROM active_reasons WHERE user_id = ? ORDER BY opened_at, reason",
            arrayOf(userId.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(ActiveReason(cursor.getString(0), cursor.getLong(1), cursor.getInt(2) == 1))
            }
        }

    /**
     * 열린 사유를 [next]로 바꾸고 [report]를 outbox에 넣는다. 둘을 한 트랜잭션으로 써서 보고가 빠지지 않게 한다.
     * 서버에 보낼 변화가 없으면 [report]가 null이다.
     */
    fun replaceReasons(
        context: Context,
        userId: Long,
        next: List<ActiveReason>,
        report: OutboxItem?,
        now: Long,
        sos: SosRecord? = null,
        alert: AlertResolution? = null,
    ) {
        val database = database(context)
        database.beginTransaction()
        try {
            // SOS를 열거나 닫는 보고는 SOS 기록도 같은 트랜잭션으로 바꾼다(9단계). 사유만 바뀌고 기록이 빠지면 해제 푸시를 맞춰 볼 수 없다.
            if (sos != null) writeSos(database, userId, sos)
            // 생체 이상 알림을 보낼 때(11단계)는 알림 상태도 같은 트랜잭션으로 바꾼다. 이미 대기 중이 아니면(취소됨) 사유도 열지 않는다.
            if (alert != null && !resolveAlert(database, alert)) {
                throw IllegalStateException("alert ${alert.key} is no longer pending")
            }
            database.delete("active_reasons", "user_id = ?", arrayOf(userId.toString()))
            next.forEach { reason ->
                database.insert("active_reasons", null, ContentValues().apply {
                    put("user_id", userId)
                    put("reason", reason.reason)
                    put("opened_at", reason.openedAt)
                    put("forced", if (reason.forced) 1 else 0)
                })
            }
            if (report != null) insertOutbox(database, userId, report, now)
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    /** 근무 기록 [types]를 [at] 시각으로 남기고 [report]를 outbox에 넣는다. 서버로 보내지 않는 기록이면 [report]가 null이다. */
    fun addWorkEvents(context: Context, userId: Long, types: List<WorkEventType>, at: Long, report: OutboxItem?) {
        val database = database(context)
        database.beginTransaction()
        try {
            types.forEach { type ->
                database.insert("work_events", null, ContentValues().apply {
                    put("user_id", userId)
                    put("type", type.name)
                    put("at_millis", at)
                })
            }
            if (report != null) insertOutbox(database, userId, report, at)
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    /**
     * 근무 시작을 설문과 함께 남긴다(7단계). 한 트랜잭션에서 `work_events`에 WORK_START를 넣고, 받은 id로 `daily_surveys`를 넣고,
     * 근무 시작 보고 [report]를 outbox에 넣는다. 설문만 남거나 근무만 시작되는 일이 없게 하기 위해서다. 넣은 근무 기록 id를 돌려준다.
     */
    fun addWorkStartWithSurvey(context: Context, userId: Long, at: Long, survey: StartSurvey, report: OutboxItem): Long {
        val database = database(context)
        database.beginTransaction()
        try {
            val eventId = database.insertOrThrow("work_events", null, ContentValues().apply {
                put("user_id", userId)
                put("type", WorkEventType.WORK_START.name)
                put("at_millis", at)
            })
            database.insertOrThrow("daily_surveys", null, ContentValues().apply {
                put("user_id", userId)
                put("work_event_id", eventId)
                put("answered_at", at)
                if (survey.zoneId != null) put("zone_id", survey.zoneId) else putNull("zone_id")
                put("zone_name", survey.zoneName)
                put("sleep_minutes", survey.sleepMinutes)
                put("fatigue_level", survey.fatigue)
                put("stress_level", survey.stress)
                put("symptoms", survey.symptomsJson)
                put("symptom_note", survey.symptomNote)
            })
            insertOutbox(database, userId, report, at)
            database.setTransactionSuccessful()
            return eventId
        } finally {
            database.endTransaction()
        }
    }

    /**
     * 반응 검사 결과 하나를 남긴다(7단계). [reactionMsJson]은 회차별 반응 시간(ms) JSON 배열, [meanMs]는 평균이다.
     * [workEventId]는 이어진 근무 시작 기록(없으면 null)이다. 서버로 보내지 않는다. 넣은 행 id를 돌려준다.
     */
    fun addPvtResult(context: Context, userId: Long, takenAt: Long, reactionMsJson: String, meanMs: Int, workEventId: Long?): Long =
        database(context).insertOrThrow("pvt_results", null, ContentValues().apply {
            put("user_id", userId)
            put("taken_at", takenAt)
            put("reaction_ms", reactionMsJson)
            put("mean_ms", meanMs)
            if (workEventId != null) put("work_event_id", workEventId) else putNull("work_event_id")
        })

    /** [userId] 계정의 마지막 근무 시작(WORK_START) 시각. 없으면 null이다. 거절된 근무 시작이 지금 근무인지 볼 때 쓴다. */
    fun lastWorkStartAt(context: Context, userId: Long): Long? =
        database(context).rawQuery(
            "SELECT at_millis FROM work_events WHERE user_id = ? AND type = ? ORDER BY id DESC LIMIT 1",
            arrayOf(userId.toString(), WorkEventType.WORK_START.name),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

    /** [userId] 계정의 마지막 근무 기록과 시각. 없으면 null이다. */
    fun lastWorkEvent(context: Context, userId: Long): Pair<WorkEventType, Long>? =
        database(context).rawQuery(
            "SELECT type, at_millis FROM work_events WHERE user_id = ? ORDER BY id DESC LIMIT 1",
            arrayOf(userId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val type = runCatching { WorkEventType.valueOf(cursor.getString(0)) }.getOrNull() ?: return null
            type to cursor.getLong(1)
        }

    /**
     * [userId] 계정의 최근 근무 기록 [limit]개를 기록 순서(오래된 것부터)로 (종류, 시각) 목록으로 돌려준다.
     * 워치에서 늦게 온 측정값이 근무 중에 잰 것인지 볼 때 쓴다([DutyWindows], 2026-11-18). 워치는 못 보낸 값을
     * 12시간 보관하므로 하루치면 충분하고, 근무 기록은 하루 수십 개라 100개면 넉넉하다. 모르는 종류는 건너뛴다.
     */
    fun recentWorkEvents(context: Context, userId: Long, limit: Int = 100): List<Pair<WorkEventType, Long>> =
        database(context).rawQuery(
            "SELECT type, at_millis FROM work_events WHERE user_id = ? ORDER BY id DESC LIMIT ?",
            arrayOf(userId.toString(), limit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val type = runCatching { WorkEventType.valueOf(cursor.getString(0)) }.getOrNull() ?: continue
                    add(type to cursor.getLong(1))
                }
            }.asReversed()
        }

    /**
     * '내 기록' 지난 근무용: [userId] 계정의 근무 시작·종료·거절 기록을 기록 순서(id 순)로 돌려준다(휴식 기록은 뺀다).
     * 근무 기록은 하루 몇 개라 다 읽어도 작다. 모르는 종류는 건너뛴다.
     */
    fun shiftEvents(context: Context, userId: Long): List<WorkHistory.Event> =
        database(context).rawQuery(
            "SELECT id, type, at_millis FROM work_events WHERE user_id = ? AND type IN (?, ?, ?) ORDER BY id",
            arrayOf(
                userId.toString(),
                WorkEventType.WORK_START.name,
                WorkEventType.WORK_END.name,
                WorkEventType.WORK_START_REJECTED.name,
            ),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val type = runCatching { WorkEventType.valueOf(cursor.getString(1)) }.getOrNull() ?: continue
                    add(WorkHistory.Event(cursor.getLong(0), type, cursor.getLong(2)))
                }
            }
        }

    /**
     * '내 기록' 지난 근무용: 근무 시작 기록 [eventIds]마다 근무 시작 체크인(`daily_surveys`)과 그 근무 시작에 이은 반응 검사
     * 평균(`pvt_results`, 여러 번이면 마지막). 체크인 없이 시작한 근무(디버그 경로)는 빠진다.
     */
    fun checkins(context: Context, userId: Long, eventIds: List<Long>): Map<Long, WorkHistory.Checkin> {
        if (eventIds.isEmpty()) return emptyMap()
        val marks = eventIds.joinToString(",") { "?" }
        return database(context).rawQuery(
            "SELECT s.work_event_id, s.zone_name, s.sleep_minutes, s.fatigue_level, s.stress_level, s.symptoms, s.symptom_note, " +
                "(SELECT p.mean_ms FROM pvt_results p WHERE p.user_id = s.user_id AND p.work_event_id = s.work_event_id " +
                "ORDER BY p.taken_at DESC LIMIT 1) " +
                "FROM daily_surveys s WHERE s.user_id = ? AND s.work_event_id IN ($marks)",
            (listOf(userId.toString()) + eventIds.map { it.toString() }).toTypedArray(),
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    put(
                        cursor.getLong(0),
                        WorkHistory.Checkin(
                            zoneName = if (cursor.isNull(1)) null else cursor.getString(1),
                            sleepMinutes = cursor.getInt(2),
                            fatigue = cursor.getInt(3),
                            stress = cursor.getInt(4),
                            symptomsJson = cursor.getString(5),
                            symptomNote = if (cursor.isNull(6)) null else cursor.getString(6),
                            pvtMeanMs = if (cursor.isNull(7)) null else cursor.getInt(7),
                        ),
                    )
                }
            }
        }
    }

    /** '내 기록' 반응 속도 검사: [userId] 계정의 최근 반응 검사 [limit]개를 새것부터 (잰 시각, 평균 ms)로 돌려준다. */
    fun recentPvt(context: Context, userId: Long, limit: Int): List<Pair<Long, Int>> =
        database(context).rawQuery(
            "SELECT taken_at, mean_ms FROM pvt_results WHERE user_id = ? ORDER BY taken_at DESC LIMIT ?",
            arrayOf(userId.toString(), limit.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getInt(1)) } }

    /** [since] 이후의 근무 기록을 오래된 것부터 {type, at} 목록으로 돌려준다. 디버그 화면용이다. */
    fun workEvents(context: Context, userId: Long, since: Long): List<Map<String, Any>> =
        database(context).rawQuery(
            "SELECT type, at_millis FROM work_events WHERE user_id = ? AND at_millis >= ? ORDER BY id",
            arrayOf(userId.toString(), since.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(mapOf("type" to cursor.getString(0), "at" to cursor.getLong(1)))
            }
        }

    /**
     * [userId] 계정의 outbox 행 중 가장 먼저 넣은 것. 없으면 null이다. 다른 계정의 행은 지우지 않고 그 계정이 다시
     * 로그인할 때까지 남겨 둔다(PR #37 리뷰). 계정마다 넣은 순서는 지킨다.
     */
    fun firstOutbox(context: Context, userId: Long): OutboxRow? =
        database(context).rawQuery(
            "SELECT id, user_id, method, path, body, attempts, next_attempt_at FROM outbox WHERE user_id = ? ORDER BY id LIMIT 1",
            arrayOf(userId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            OutboxRow(
                cursor.getLong(0), cursor.getLong(1), cursor.getString(2), cursor.getString(3),
                cursor.getString(4), cursor.getInt(5), cursor.getLong(6),
            )
        }

    /** [userId] 계정의 outbox에서 [afterId]보다 뒤에 넣은 [path] 행을 넣은 순서대로 `id to body`로 준다. */
    fun outboxAfter(context: Context, userId: Long, path: String, afterId: Long): List<Pair<Long, String>> =
        database(context).rawQuery(
            "SELECT id, body FROM outbox WHERE user_id = ? AND path = ? AND id > ? ORDER BY id",
            arrayOf(userId.toString(), path, afterId.toString()),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getString(1)) } }

    /** outbox 행 [ids]를 지운다. 거절된 근무 시작에 속한 휴게·종료 보고를 버릴 때 쓴다(PR #51 리뷰 2). */
    fun deleteOutboxIds(context: Context, ids: List<Long>) {
        if (ids.isEmpty()) return
        val database = database(context)
        database.beginTransaction()
        try {
            ids.forEach { database.delete("outbox", "id = ?", arrayOf(it.toString())) }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    /** 보냈거나 버린 outbox 행을 지운다. */
    fun deleteOutbox(context: Context, id: Long) {
        database(context).delete("outbox", "id = ?", arrayOf(id.toString()))
    }

    /** 보내지 못한 outbox 행의 실패 횟수와 다음 시도 시각을 남긴다. */
    fun deferOutbox(context: Context, id: Long, attempts: Int, nextAttemptAt: Long) {
        database(context).update(
            "outbox",
            ContentValues().apply {
                put("attempts", attempts)
                put("next_attempt_at", nextAttemptAt)
            },
            "id = ?", arrayOf(id.toString()),
        )
    }

    /** 다음 시도를 지금으로 당긴다. 다시 로그인하거나 디버그 메뉴에서 바로 보내게 할 때 쓴다. */
    fun retryOutboxNow(context: Context) {
        database(context).execSQL("UPDATE outbox SET next_attempt_at = 0")
    }

    /**
     * 동의 철회(14단계): [userId] 계정의 생체 관련 기록(`local_alerts`, `work_events`, `daily_surveys`, `pvt_results`)을 지운다.
     * 열린 사유(`active_reasons`)·마지막 SOS(`sos_state`)·보낼 보고(`outbox`)는 생체값이 아니고, 지우면 서버 상태와 어긋나므로 남긴다.
     *
     * 근무 기록을 지운 뒤 [at] 시각의 근무 종료(WORK_END) 하나를 서버로 보내지 않고 남긴다. 근무 기록이 비면 근무 단계가
     * '근무 전'이 되어 [DutyWindows]가 철회 뒤의 값을 거르지 못하기 때문이다(2026-11-25부터 근무 전에도 워치는 센서를 켜지 않는다).
     * 다시 동의한 뒤 근무를 시작하면 평소처럼 근무 종료 → 근무 시작이 된다. 지운 행이 파일에 남지 않게 정리(VACUUM)한다.
     */
    fun wipeWorkerData(context: Context, userId: Long, at: Long) {
        val database = database(context)
        val args = arrayOf(userId.toString())
        database.beginTransaction()
        try {
            listOf("local_alerts", "work_events", "daily_surveys", "pvt_results").forEach { database.delete(it, "user_id = ?", args) }
            database.insert("work_events", null, ContentValues().apply {
                put("user_id", userId)
                put("type", WorkEventType.WORK_END.name)
                put("at_millis", at)
            })
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        // 지운 내용이 DB 파일에 남지 않게 정리한다.
        DbCompact.afterWipe(database, "StatusStore", listOf("local_alerts", "work_events", "daily_surveys", "pvt_results"))
    }

    /** [userId] 계정의 outbox에 남은 행 수. */
    fun outboxCount(context: Context, userId: Long): Int =
        database(context).rawQuery("SELECT COUNT(*) FROM outbox WHERE user_id = ?", arrayOf(userId.toString())).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    /** [userId] 계정의 마지막 SOS. 한 번도 누르지 않았으면 null이다(9단계). */
    fun sos(context: Context, userId: Long): SosRecord? =
        database(context).rawQuery(
            "SELECT client_event_id, opened_at, stage, location, changed_at FROM sos_state WHERE user_id = ?",
            arrayOf(userId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val stage = runCatching { SosStage.valueOf(cursor.getString(2)) }.getOrNull() ?: return null
            val location = runCatching { SosLocation.valueOf(cursor.getString(3)) }.getOrDefault(SosLocation.UNAVAILABLE)
            SosRecord(cursor.getString(0), cursor.getLong(1), stage, location, cursor.getLong(4))
        }

    /** SOS 기록만 바꾼다(서버 접수·관리자 확인 표시, 위치 상태). 사유를 바꾸는 일은 [replaceReasons]의 [sos]로 한다. */
    fun saveSos(context: Context, userId: Long, record: SosRecord) {
        writeSos(database(context), userId, record)
    }

    /** SOS 위치 상태를 [location]으로 바꾸고, 위치 보고 [report]가 있으면 outbox에 넣는다. 둘을 한 트랜잭션으로 쓴다. */
    fun saveSosLocation(context: Context, userId: Long, record: SosRecord, report: OutboxItem?, now: Long) {
        val database = database(context)
        database.beginTransaction()
        try {
            writeSos(database, userId, record)
            if (report != null) insertOutbox(database, userId, report, now)
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    /**
     * [userId] 계정의 outbox에 남은 [path] 보고 중 본문의 보고 번호가 [clientEventId]인 행의 실패 횟수. 없으면(이미 보냄) null이다.
     * 작업자 SOS 화면이 "전송 실패 · 다시 시도 중"을 크게 보여 줄 때 쓴다(step-plan 9단계 "전송 실패").
     */
    fun outboxAttempts(context: Context, userId: Long, path: String, clientEventId: String): Int? =
        database(context).rawQuery(
            "SELECT attempts, body FROM outbox WHERE user_id = ? AND path = ? ORDER BY id",
            arrayOf(userId.toString(), path),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                if (SosRules.eventIdOf(cursor.getString(1)) == clientEventId) return cursor.getInt(0)
            }
            null
        }

    private fun writeSos(database: SQLiteDatabase, userId: Long, record: SosRecord) {
        database.insertWithOnConflict("sos_state", null, ContentValues().apply {
            put("user_id", userId)
            put("client_event_id", record.clientEventId)
            put("opened_at", record.openedAt)
            put("stage", record.stage.name)
            put("location", record.location.name)
            put("changed_at", record.changedAt)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun insertOutbox(database: SQLiteDatabase, userId: Long, item: OutboxItem, now: Long) {
        database.insert("outbox", null, ContentValues().apply {
            put("user_id", userId)
            put("method", item.method)
            put("path", item.path)
            put("body", item.body)
            put("created_at", now)
        })
    }
}
