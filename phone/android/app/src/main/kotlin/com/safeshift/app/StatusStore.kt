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

    /** 근무 기록 [types]를 [at] 시각으로 남기고 [report]를 outbox에 넣는다. */
    fun addWorkEvents(context: Context, userId: Long, types: List<WorkEventType>, at: Long, report: OutboxItem) {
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
            insertOutbox(database, userId, report, at)
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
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
