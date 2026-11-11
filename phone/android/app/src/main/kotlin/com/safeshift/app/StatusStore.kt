package com.safeshift.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase

/**
 * 상태 엔진의 폰 내부 DB(`status.db`, 6단계). 측정값(`vitals.db`)과 따로 두어 보관 기간 삭제와 상관없이 남는다.
 *
 * - `active_reasons`: 지금 열린 사유와 연 시각. 디버그로 강제로 연 사유는 `forced`가 1이고 규칙이 닫지 않는다.
 * - `work_events`: 근무·휴게 버튼을 누른 시각(ms, 화면과 분석기는 초 단위로 쓴다). 지금 근무 단계는 마지막 기록으로 정한다.
 * - `outbox`: 서버에 아직 보내지 못한 상태·근무 단계 보고. 보낸 순서를 지키도록 id 순서로 하나씩 보낸다.
 * - `daily_surveys`(7단계): 근무 시작 설문 응답. 근무 시작 1건에 1건이며 `work_event_id`로 `work_events`의 WORK_START를 가리킨다.
 *   서버로 보내지 않는다(구역만 근무 시작 보고에 실어 보냄). 관리자는 보지 않는다.
 * - `pvt_results`(7단계): 반응 검사(PVT-B) 결과. 서버로 보내지 않고 판정·분석에 쓰지 않는다.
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
        val file = context.applicationContext.getDatabasePath(DB_NAME)
        file.parentFile?.mkdirs()
        val opened = SQLiteDatabase.openOrCreateDatabase(file, null)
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
        db = opened
        return opened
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
    fun replaceReasons(context: Context, userId: Long, next: List<ActiveReason>, report: OutboxItem?, now: Long) {
        val database = database(context)
        database.beginTransaction()
        try {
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

    /** [userId] 계정의 근무 시작 설문을 최근 것부터 [limit]개 돌려준다. 디버그 화면과 실기기 확인용이다. */
    fun recentSurveys(context: Context, userId: Long, limit: Int): List<Map<String, Any?>> =
        database(context).rawQuery(
            "SELECT work_event_id, answered_at, zone_id, zone_name, sleep_minutes, fatigue_level, stress_level, symptoms, symptom_note " +
                "FROM daily_surveys WHERE user_id = ? ORDER BY id DESC LIMIT ?",
            arrayOf(userId.toString(), limit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        mapOf(
                            "workEventId" to cursor.getLong(0),
                            "answeredAt" to cursor.getLong(1),
                            "zoneId" to if (cursor.isNull(2)) null else cursor.getLong(2),
                            "zoneName" to cursor.getString(3),
                            "sleepMinutes" to cursor.getInt(4),
                            "fatigue" to cursor.getInt(5),
                            "stress" to cursor.getInt(6),
                            "symptoms" to cursor.getString(7),
                            "symptomNote" to cursor.getString(8),
                        ),
                    )
                }
            }
        }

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

    /**
     * [userId] 계정의 outbox에서 [path]로 가는 행을 모두 지우고 지운 수를 돌려준다. 근무 시작이 동의 없음으로 거절되면
     * 그 근무를 전제로 넣어 둔 휴게·종료 보고도 버린다(7단계, 서버는 근무 전이므로).
     */
    fun deleteOutboxPath(context: Context, userId: Long, path: String): Int =
        database(context).delete("outbox", "user_id = ? AND path = ?", arrayOf(userId.toString(), path))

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

    /** [userId] 계정의 outbox에 남은 행 수. */
    fun outboxCount(context: Context, userId: Long): Int =
        database(context).rawQuery("SELECT COUNT(*) FROM outbox WHERE user_id = ?", arrayOf(userId.toString())).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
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
