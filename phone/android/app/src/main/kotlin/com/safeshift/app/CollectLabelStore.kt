package com.safeshift.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase

/**
 * 디버그 메뉴 '수집 기록' 화면의 라벨을 폰에 저장하는 네이티브 담당 객체(4단계).
 *
 * - 라벨 종류: 활동 블록(시작·끝), 메모, 착용 손목. 실험 중 버튼을 누른 시각을 초 단위로 남겨 13단계 데이터 라벨링에 쓴다.
 * - 저장: 기존 앱 `CollectLabelStore.kt`처럼 측정값(`vitals.db`)과 따로 `collect_label.db`에 둔다. 측정값 보관 기간
 *   삭제와 상관없이 남고, 수신 서비스가 꺼져 있어도 기록할 수 있다.
 * - 쓰임: [CsvExport]가 [snapshot]으로 읽어 CSV의 `label_block`, `label_posture`, `memo`, `wrist` 열로 합친다.
 * - 기존 앱에서 뺀 것: 서버 업로드(uuid·삭제 표시), 워치 시계 기록, 설문·반응검사, 참여자 id. 새 앱은 라벨을 서버에
 *   올리지 않고, 시험 폰은 한 사람이 자기 계정으로만 쓴다(3단계 점검 메모).
 */
object CollectLabelStore {
    private const val DB_NAME = "collect_label.db"
    private const val TABLE = "labels"

    /** 라벨 종류: 활동 블록. `kind`에 블록 이름, `posture`에 자세를 둔다. 진행 중이면 `end_millis`가 null이다. */
    const val TYPE_BLOCK = "block"

    /** 라벨 종류: 메모. `note`에 내용을 두고 `start_millis`가 기록 시각이다. */
    const val TYPE_MEMO = "memo"

    /** 라벨 종류: 착용 손목. `kind`에 "왼쪽"/"오른쪽"을 두고, 바뀔 때만 한 줄 쌓는다. */
    const val TYPE_WRIST = "wrist"

    private var db: SQLiteDatabase? = null

    /**
     * 동의 철회(14단계): 수집 기록 라벨을 모두 지우고 파일을 정리(VACUUM)한다. 계정 번호가 없으므로 폰에 있는 라벨 전부다(1인 1폰).
     * 측정 블록·자세·메모·착용 손목은 측정값과 함께 개인 기록이 되므로 측정값과 같이 지운다.
     */
    @Synchronized
    fun wipe(context: Context) {
        val database = database(context)
        database.delete(TABLE, null, null)
        // 지운 내용이 DB 파일에 남지 않게 정리한다.
        DbCompact.afterWipe(database, "CollectLabelStore")
    }

    /** DB 연결을 연다. 처음 열 때 테이블을 만든다. */
    @Synchronized
    private fun database(context: Context): SQLiteDatabase {
        db?.let { return it }
        val file = context.applicationContext.getDatabasePath(DB_NAME)
        file.parentFile?.mkdirs()
        val opened = SQLiteDatabase.openOrCreateDatabase(file, null)
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              type TEXT NOT NULL,
              kind TEXT,
              posture TEXT,
              note TEXT,
              start_millis INTEGER NOT NULL,
              end_millis INTEGER
            )
            """.trimIndent(),
        )
        // 화면 목록과 CSV 병합 모두 시작 시각 범위로 찾는다.
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_labels_start ON $TABLE(start_millis)")
        db = opened
        return opened
    }

    /**
     * [kind] 블록을 [at] 시각(기본은 지금)에 시작한다. 진행 중이던 블록은 같은 시각에 끝낸다. 시작 시각을 돌려준다.
     *
     * '기타'는 메모를 받은 뒤에 시작하므로, 화면이 버튼을 누른 시각을 [at]으로 넘긴다.
     */
    @Synchronized
    fun startBlock(context: Context, kind: String, posture: String?, at: Long = System.currentTimeMillis()): Long {
        val database = database(context)
        database.beginTransaction()
        try {
            endRunning(database, at)
            database.insert(TABLE, null, ContentValues().apply {
                put("type", TYPE_BLOCK)
                put("kind", kind)
                put("posture", posture)
                put("start_millis", at)
            })
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        return at
    }

    /** 진행 중인 블록을 지금 끝낸다. 끝낸 시각을, 진행 중인 블록이 없으면 null을 돌려준다. */
    @Synchronized
    fun endBlock(context: Context): Long? {
        val now = System.currentTimeMillis()
        return if (endRunning(database(context), now) > 0) now else null
    }

    /** 진행 중인 블록의 끝 시각을 [at]으로 채운다. 바꾼 행 수를 돌려준다. */
    private fun endRunning(database: SQLiteDatabase, at: Long): Int =
        database.update(
            TABLE,
            ContentValues().apply { put("end_millis", at) },
            "type = ? AND end_millis IS NULL",
            arrayOf(TYPE_BLOCK),
        )

    /** [at] 시각(기본은 지금)으로 메모를 남긴다. */
    @Synchronized
    fun addMemo(context: Context, note: String, at: Long = System.currentTimeMillis()) {
        database(context).insert(TABLE, null, ContentValues().apply {
            put("type", TYPE_MEMO)
            put("note", note)
            put("start_millis", at)
        })
    }

    /** 착용 손목을 [wrist]로 남긴다. 마지막 값과 같으면 쓰지 않아, CSV에 손목이 바뀐 때만 나온다. */
    @Synchronized
    fun setWrist(context: Context, wrist: String) {
        if (wrist(context) == wrist) return
        database(context).insert(TABLE, null, ContentValues().apply {
            put("type", TYPE_WRIST)
            put("kind", wrist)
            put("start_millis", System.currentTimeMillis())
        })
    }

    /** 마지막으로 남긴 착용 손목. 없으면 null이다. */
    @Synchronized
    fun wrist(context: Context): String? = database(context).rawQuery(
        "SELECT kind FROM $TABLE WHERE type = ? ORDER BY start_millis DESC, id DESC LIMIT 1",
        arrayOf(TYPE_WRIST),
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    /** 잘못 누른 블록이나 메모를 지운다. 서버에 올리지 않으므로 행을 바로 지운다. */
    @Synchronized
    fun delete(context: Context, id: Long) {
        database(context).delete(TABLE, "id = ?", arrayOf(id.toString()))
    }

    /**
     * [sinceMillis] 이후에 시작한 블록과 메모, 그리고 그 전에 시작해 아직 진행 중인 블록. 화면 목록용이라 최근 것부터 돌려준다.
     *
     * 진행 중인 블록은 시작 시각과 상관없이 넣는다. 자정을 넘긴 블록이 빠지면 화면에서 끝낼 수 없고, CSV가 다음 날
     * 모든 줄에 그 블록 라벨을 붙인다.
     */
    @Synchronized
    fun list(context: Context, sinceMillis: Long): List<Map<String, Any?>> = database(context).rawQuery(
        "SELECT id, type, kind, posture, note, start_millis, end_millis FROM $TABLE " +
            "WHERE type IN (?, ?) AND (start_millis >= ? OR (type = ? AND end_millis IS NULL)) " +
            "ORDER BY start_millis DESC, id DESC",
        arrayOf(TYPE_BLOCK, TYPE_MEMO, sinceMillis.toString(), TYPE_BLOCK),
    ).use { c ->
        val out = ArrayList<Map<String, Any?>>()
        while (c.moveToNext()) {
            out += mapOf(
                "id" to c.getLong(0),
                "type" to c.getString(1),
                "kind" to c.getString(2),
                "posture" to c.getString(3),
                "note" to c.getString(4),
                "start" to c.getLong(5),
                "end" to if (c.isNull(6)) null else c.getLong(6),
            )
        }
        out
    }

    /** CSV 병합용 블록 하나. 진행 중이면 [end]가 null이다. */
    data class Block(val kind: String, val posture: String?, val start: Long, val end: Long?)

    /** CSV 병합용 메모 하나. */
    data class Memo(val at: Long, val note: String)

    /**
     * CSV 한 구간에 합칠 라벨. 모두 시각 순이다.
     * - [blocks]: 구간과 겹치는 블록
     * - [memos]: 구간 안에 남긴 메모
     * - [wrists]: 구간 시작 때의 손목과 구간 안에서 바꾼 손목(CSV `#` 줄용)
     * - [wristChanges]: 구간 안에서 손목을 바꾼 시각과 값(CSV `wrist` 열용)
     */
    class Snapshot(
        val blocks: List<Block>,
        val memos: List<Memo>,
        val wrists: List<String>,
        val wristChanges: List<Pair<Long, String>>,
    )

    /** [startMs]부터 [endMs] 전까지의 라벨을 읽는다. */
    @Synchronized
    fun snapshot(context: Context, startMs: Long, endMs: Long): Snapshot {
        val database = database(context)
        val blocks = database.rawQuery(
            "SELECT kind, posture, start_millis, end_millis FROM $TABLE WHERE type = ? AND start_millis < ? " +
                "AND (end_millis IS NULL OR end_millis > ?) ORDER BY start_millis, id",
            arrayOf(TYPE_BLOCK, endMs.toString(), startMs.toString()),
        ).use { c ->
            generateSequence {
                if (c.moveToNext()) Block(c.getString(0), c.getString(1), c.getLong(2), if (c.isNull(3)) null else c.getLong(3)) else null
            }.toList()
        }
        val memos = database.rawQuery(
            "SELECT start_millis, note FROM $TABLE WHERE type = ? AND start_millis >= ? AND start_millis < ? ORDER BY start_millis, id",
            arrayOf(TYPE_MEMO, startMs.toString(), endMs.toString()),
        ).use { c -> generateSequence { if (c.moveToNext()) Memo(c.getLong(0), c.getString(1)) else null }.toList() }
        // 구간 시작 때 적용 중이던 손목과 구간 안의 변경을 함께 읽는다.
        val allWrists = database.rawQuery(
            "SELECT start_millis, kind FROM $TABLE WHERE type = ? AND start_millis < ? ORDER BY start_millis, id",
            arrayOf(TYPE_WRIST, endMs.toString()),
        ).use { c -> generateSequence { if (c.moveToNext()) c.getLong(0) to c.getString(1) else null }.toList() }
        val changes = allWrists.filter { it.first >= startMs }
        val wrists = (listOfNotNull(allWrists.lastOrNull { it.first < startMs }) + changes).map { it.second }.distinct()
        return Snapshot(blocks, memos, wrists, changes)
    }
}
