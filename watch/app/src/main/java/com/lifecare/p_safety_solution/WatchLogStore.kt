package com.lifecare.p_safety_solution

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

/**
 * On-watch log of every sensor chunk (the same JSON payloads [WatchDataRelay] sends), kept until
 * the phone acknowledges it or it ages past [RETENTION_MS]. Makes the watch the recorder: a
 * chunk produced while the phone is unreachable waits here and is sent after reconnect.
 *
 * [epoch] is a random id generated with the database; the phone dedups on (epoch, id), so ids
 * restarting after a reinstall/data wipe can't collide with ones it has already seen.
 */
class WatchLogStore(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    data class Chunk(val id: Long, val path: String, val payload: String)

    val epoch: String by lazy {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_EPOCH, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_EPOCH, it).apply()
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE chunks(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "path TEXT NOT NULL, " +
                "created_at INTEGER NOT NULL, " +
                "sent_at INTEGER NOT NULL DEFAULT 0, " +
                "payload TEXT NOT NULL)",
        )
        db.execSQL("CREATE INDEX idx_chunks_sent ON chunks(sent_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun insert(path: String, payload: String): Long =
        writableDatabase.insert(
            "chunks",
            null,
            ContentValues().apply {
                put("path", path)
                put("created_at", System.currentTimeMillis())
                put("payload", payload)
            },
        )

    /** Chunks never sent, or sent before [staleBefore] without an ack. Ones created at or after
     * [liveSince] go first so current data isn't stuck behind a backlog (hours of it after the
     * phone was off); the backlog fills the remaining room, oldest first. */
    fun due(staleBefore: Long, limit: Int, liveSince: Long): List<Chunk> {
        // ids grow with created_at, so walk back from the newest row (rowid order, cheap) to find
        // where live data starts, then range-scan by id instead of scanning every backlog row.
        val lastOldId = readableDatabase.rawQuery(
            "SELECT id FROM chunks WHERE created_at < ? ORDER BY id DESC LIMIT 1",
            arrayOf(liveSince.toString()),
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        val out = query("id > ? AND sent_at < ?", arrayOf(lastOldId.toString(), staleBefore.toString()), limit)
        if (out.size < limit) {
            out += query("id <= ? AND sent_at < ?", arrayOf(lastOldId.toString(), staleBefore.toString()), limit - out.size)
        }
        return out
    }

    private fun query(where: String, args: Array<String>, limit: Int): MutableList<Chunk> {
        val out = mutableListOf<Chunk>()
        readableDatabase.rawQuery(
            "SELECT id, path, payload FROM chunks WHERE $where ORDER BY id LIMIT $limit",
            args,
        ).use { c ->
            while (c.moveToNext()) out += Chunk(c.getLong(0), c.getString(1), c.getString(2))
        }
        return out
    }

    /** Chunks sent at or after [since] and not yet acked -- the in-flight window. */
    fun inFlight(since: Long): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM chunks WHERE sent_at >= ?", arrayOf(since.toString())).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    fun markSent(ids: List<Long>, at: Long) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("UPDATE chunks SET sent_at = ? WHERE id IN (${ids.joinToString(",")})", arrayOf(at))
    }

    fun delete(ids: List<Long>) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("DELETE FROM chunks WHERE id IN (${ids.joinToString(",")})")
    }

    fun prune() {
        writableDatabase.delete("chunks", "created_at < ?", arrayOf((System.currentTimeMillis() - RETENTION_MS).toString()))
    }

    companion object {
        private const val DB_NAME = "watch_log.db"
        private const val DB_VERSION = 1
        private const val PREFS = "watch_log"
        private const val KEY_EPOCH = "epoch"
        const val RETENTION_MS = 12 * 60 * 60 * 1000L
    }
}
