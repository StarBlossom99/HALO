package com.safeshift.app

import android.util.Log
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File

/**
 * 동의 철회로 행을 지운 뒤 DB 파일에서도 지운 내용이 남지 않게 정리한다(14단계).
 *
 * 행만 지우면 내용이 빈 쪽에 남고, WAL을 쓰는 DB(vitals.db·analysis.db)는 VACUUM 결과도 -wal 파일에만 쓰여 본 파일에
 * 지운 행이 그대로 남는다. SQLite는 -wal이 1000쪽을 넘어야 스스로 합치므로 작은 analysis.db는 오래 남는다
 * (2026-11-24 실기기에서 철회 뒤 본 파일에 1분 요약 251행이 남은 것을 확인). 그래서 VACUUM 뒤 바로 본 파일에 합치고 -wal을 비운다.
 *
 * DB는 SQLCipher로 암호화돼 있지만([PhoneDb]) 키가 폰에 남아 있으므로, 지운 행이 파일에 남으면 앱이 다시 읽을 수 있다. 그래서 암호화와
 * 상관없이 정리한다.
 */
internal object DbCompact {
    /**
     * 파일을 정리하고 [tables]에 남은 행 수와 -wal 크기를 로그에 남긴다. 파일이 암호화돼 있어 PC에서 열어 볼 수 없으므로 이 기록으로
     * 확인한다(값은 적지 않음). 정리가 실패해도(다른 읽기가 겹침 등) 행은 이미 지웠으므로 철회를 멈추지 않고 경고만 남긴다.
     */
    fun afterWipe(database: SQLiteDatabase, tag: String, tables: List<String>) {
        runCatching { database.execSQL("VACUUM") }.onFailure { Log.w(tag, "vacuum failed", it) }
        // 결과 행을 돌려주는 PRAGMA라 execSQL이 아니라 rawQuery로 부른다. 첫 열이 1이면 다른 연결이 쓰고 있어 다 합치지 못한 것이다.
        // WAL을 쓰지 않는 DB에서는 아무 일도 하지 않는다.
        runCatching {
            database.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null as Array<String>?).use { cursor ->
                if (cursor.moveToFirst() && cursor.getInt(0) != 0) Log.w(tag, "wal checkpoint busy")
            }
        }.onFailure { Log.w(tag, "wal checkpoint failed", it) }
        runCatching {
            val left = tables.joinToString { table ->
                val rows = database.rawQuery("SELECT COUNT(*) FROM $table", null as Array<String>?).use { if (it.moveToFirst()) it.getLong(0) else -1L }
                "$table=$rows"
            }
            Log.i(tag, "wiped: $left, wal=${File(database.path + "-wal").length()}B")
        }.onFailure { Log.w(tag, "wipe check failed", it) }
    }
}
