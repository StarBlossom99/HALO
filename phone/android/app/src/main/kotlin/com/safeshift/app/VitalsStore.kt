package com.safeshift.app

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import net.zetetic.database.DatabaseUtils
import net.zetetic.database.sqlcipher.SQLiteDatabase
import android.util.Log
import com.safeshift.app.analysis.RawRow
import com.safeshift.app.analysis.RawRowBuilder
import java.util.TimeZone

/**
 * 워치 측정값을 폰 SQLite(`vitals.db`)에 저장하는 네이티브 담당 객체.
 *
 * - 형식: 기존 앱 `SamsungFullNativeWriter.kt`처럼 모든 신호를 한 테이블(`raw_samples`)에 행 하나씩 쓴다.
 *   유효하지 않은 상태 코드의 값도 그대로 남긴다. 분석에서 공백과 나쁜 값을 구분해야 하기 때문이다.
 * - 쓰기: [WatchVitals]의 전용 스레드에서 청크마다 트랜잭션 하나로, 청크 번호와 함께 쓴다([insertChunk]). 저장에 성공한
 *   청크만 ACK하므로 ACK한 청크는 저장돼 있고, 같은 청크는 두 번 저장되지 않는다.
 * - 읽기: [CsvExport], '내 기록' 그래프([bucketAverages]), 13단계 분석기([analysisRows])가 다른 스레드에서 같은 연결을 쓴다. WAL을 켜서 쓰는 중에도 읽을 수 있다.
 * - 암호화: SQLCipher로 연다([PhoneDb], 14단계). 암호화 전 빌드가 남긴 평문 파일은 처음 열 때 암호화 파일로 옮긴다.
 */
object VitalsStore {
    // logcat에서 이 클래스의 로그를 찾을 때 쓰는 태그.
    private const val TAG = "VitalsStore"

    private const val DB_NAME = "vitals.db"

    /** 측정값 테이블. 신호 종류(`type`)마다 v1~v3의 뜻이 다르며 [Row]에 정리했다. */
    const val TABLE = "raw_samples"

    /** 워치 이름, 앱 버전처럼 CSV 첫 줄에 넣을 식별 정보. 값이 바뀔 때만 한 줄씩 쌓는다. */
    const val META_TABLE = "meta_log"

    /**
     * 저장한 워치 청크 번호(`<epoch>:<id>`). 측정값과 같은 트랜잭션으로 써서, 앱이 다시 켜진 뒤 온 재전송도
     * 두 번 저장하지 않는다([ChunkIntake]). 워치는 ACK받지 못한 청크를 최대 12시간 들고 있으므로
     * [CHUNK_RETENTION_MS] 동안 남긴다.
     */
    private const val CHUNK_TABLE = "received_chunks"

    /** 메타 키: 워치 이름과 노드 id. 예: `Galaxy Watch7 (ABCD) (4ad4965f)` */
    const val KEY_WATCH_NODE = "watch_node"

    /** 메타 키: 폰 앱 버전. */
    const val KEY_APP_VERSION = "app_version"

    /** 메타 키: 워치 앱 버전. */
    const val KEY_WATCH_APP_VERSION = "watch_app_version"

    /** 메타 키: 워치에 보낸 측정·휴식 일정. */
    const val KEY_SCHEDULE = "schedule"

    // 보관 기간 3일(2026-11-13 팀 결정, 2026-11-10 7일에서 줄임). 동의서(assets/consent/collection_consent.txt)에 같은 기간을 적었으므로 바꾸면 함께 고친다.
    // 2026-12-01부터는 측정한 날짜(폰 시간대) + 3일의 0시에 지운다. 12월 1일 근무 값은 12월 4일 0시에 지운다([retentionCutoff]).
    // 자정을 넘는 근무는 다루지 않으므로(근무 날짜 = 근무 시작 날짜) 측정한 날짜가 곧 근무를 끝낸 날짜다.
    // 동의서의 "측정한 때부터 3일이 지나면"보다 일찍 지우는 쪽이라 동의서 문구는 그대로 둔다(문구를 바꾸면 다시 동의를 받아야 함).
    internal const val RETENTION_DAYS = 3

    // 청크 번호를 남기는 기간. 워치 보관 기간(12시간)보다 넉넉하게 둔다.
    private const val CHUNK_RETENTION_MS = 2L * 24 * 60 * 60 * 1000

    // 오래된 행 삭제를 이 간격보다 자주 하지 않는다.
    private const val PRUNE_INTERVAL_MS = 60L * 60 * 1000

    /**
     * 저장할 행 하나. [type]별 값의 뜻:
     * - `ppg_green`: v1 Green 원시값, status Green 상태 코드
     * - `acc`: v1~v3 x, y, z
     * - `hr_device`: v1 bpm, status HR 상태 코드
     * - `ibi`: v1 간격(ms), v2 HR 표본 안의 순서, status 박동 상태 코드
     * - `temperature`: v1 피부 온도, v2 주변 온도, status 상태 코드
     * - `battery`: v1 %, v2 충전 중이면 1
     * - `wear`: v1 착용이면 1
     */
    class Row(
        val measuredAt: Long,
        val type: String,
        val v1: Double? = null,
        val v2: Double? = null,
        val v3: Double? = null,
        val status: Int? = null,
    )

    private var db: SQLiteDatabase? = null
    private var lastPruneAt = 0L

    /**
     * 파일이 이미 있을 때만 연다(PR #159 리뷰). 암호화 전 빌드에서 업데이트한 관리자·로그아웃 폰에서도 남은 평문 파일을 여기서 옮긴다.
     * 파일이 없으면 만들지 않는다(관리자 폰에 측정값 DB를 만들지 않음, 이슈 #157).
     */
    fun openIfPresent(context: Context) {
        if (PhoneDb.exists(context, DB_NAME)) database(context)
    }

    /** DB 연결을 연다. 처음 열 때 테이블과 인덱스를 만든다. */
    @Synchronized
    fun database(context: Context): SQLiteDatabase {
        db?.let { return it }
        val opened = PhoneDb.open(context, DB_NAME, wal = true)
        opened.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              measured_at INTEGER NOT NULL,
              type TEXT NOT NULL,
              v1 REAL,
              v2 REAL,
              v3 REAL,
              status INTEGER,
              received_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        // CSV 내보내기와 보관 기간 삭제는 시각으로, '내 기록' 그래프는 신호 종류와 시각으로 찾는다.
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_raw_samples_time ON $TABLE(measured_at)")
        opened.execSQL("CREATE INDEX IF NOT EXISTS idx_raw_samples_type_time ON $TABLE(type, measured_at)")
        opened.execSQL("CREATE TABLE IF NOT EXISTS $META_TABLE(at INTEGER NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL)")
        opened.execSQL("CREATE TABLE IF NOT EXISTS $CHUNK_TABLE(chunk_key TEXT PRIMARY KEY, received_at INTEGER NOT NULL)")
        db = opened
        return opened
    }

    /** [rows]를 트랜잭션 하나로 쓴다. 저장이 실패해도 수신 서비스가 멈추면 안 되므로 로그만 남긴다. */
    fun insert(context: Context, rows: List<Row>) {
        if (rows.isEmpty()) return
        try {
            val database = database(context)
            val receivedAt = System.currentTimeMillis()
            database.beginTransaction()
            try {
                rows.forEach { database.insert(TABLE, null, values(it, receivedAt)) }
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            pruneIfDue(database)
        } catch (e: Exception) {
            Log.w(TAG, "insert failed (${rows.size} rows)", e)
        }
    }

    /**
     * 동의 철회(14단계): 원시 측정값(`raw_samples`)과 CSV 첫 줄용 정보(`meta_log`)를 모두 지우고 파일을 정리(VACUUM)한다.
     * 이 파일에는 계정 번호가 없으므로 폰에 있는 측정값 전부다(1인 1폰).
     *
     * 받은 청크 번호(`received_chunks`)는 남긴다. 생체값이 아닌 번호뿐이고, 남겨 두어야 서버 응답(ACK)을 잃어 워치가 다시 보낸
     * 철회 전 청크를 다시 동의한 뒤에 저장하지 않는다. 2일 보관 기간대로 지워진다. 동의가 이미 거짓이라 새로 쓰는 값은 없다.
     */
    fun wipe(context: Context) {
        val database = database(context)
        database.beginTransaction()
        try {
            database.delete(TABLE, null, null)
            database.delete(META_TABLE, null, null)
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        // 지운 내용이 DB 파일에 남지 않게 정리한다.
        DbCompact.afterWipe(database, TAG, listOf(TABLE, META_TABLE))
        Log.i(TAG, "wiped raw samples (consent withdrawn)")
    }

    /** [ChunkIntake]가 쓰는 청크 저장소. */
    fun chunkStore(context: Context): ChunkStore = object : ChunkStore {
        override fun has(key: String): Boolean = try {
            DatabaseUtils.longForQuery(database(context), "SELECT COUNT(*) FROM $CHUNK_TABLE WHERE chunk_key = ?", arrayOf(key)) > 0
        } catch (e: Exception) {
            Log.w(TAG, "chunk lookup failed", e)
            false
        }

        override fun insert(key: String, rows: List<Row>): Boolean = insertChunk(context, key, rows)
    }

    /**
     * 청크 번호 [key]와 [rows]를 트랜잭션 하나로 쓴다. 이미 저장한 청크면 값을 다시 쓰지 않고 true를 돌려준다.
     * 실패하면 아무것도 남기지 않고 false를 돌려준다. 이때 ACK하지 않아야 워치가 다시 보낸다.
     */
    fun insertChunk(context: Context, key: String, rows: List<Row>): Boolean {
        return try {
            val database = database(context)
            val receivedAt = System.currentTimeMillis()
            database.beginTransaction()
            try {
                val marked = database.insertWithOnConflict(
                    CHUNK_TABLE, null,
                    ContentValues().apply {
                        put("chunk_key", key)
                        put("received_at", receivedAt)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
                // -1이면 이미 있는 번호다. 값은 처음 받았을 때 저장됐다.
                if (marked != -1L) {
                    rows.forEach { if (database.insert(TABLE, null, values(it, receivedAt)) == -1L) error("row insert failed") }
                }
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            // 저장은 끝났으므로 오래된 행 정리가 실패해도 ACK는 보낸다.
            runCatching { pruneIfDue(database) }.onFailure { Log.w(TAG, "prune failed", it) }
            true
        } catch (e: Exception) {
            Log.w(TAG, "chunk insert failed ($key, ${rows.size} rows)", e)
            false
        }
    }

    /**
     * [sinceMs] 이후 마지막으로 측정이 끝난(상태 2, 값 > 0) SpO2의 (값, 측정 시각). 없으면 null(10단계 10-5).
     * 앱이 다시 켜져도 '내 상태' SpO2 카드가 다음 휴식까지 비지 않게 한다. 실패하면 null이다.
     */
    fun lastSpo2Success(context: Context, sinceMs: Long): Pair<Double, Long>? = try {
        database(context).rawQuery(
            "SELECT v1, measured_at FROM $TABLE WHERE type = 'spo2' AND status = 2 AND v1 > 0 AND measured_at >= ? " +
                "ORDER BY measured_at DESC LIMIT 1",
            arrayOf(sinceMs.toString()),
        ).use { c -> if (c.moveToFirst()) c.getDouble(0) to c.getLong(1) else null }
    } catch (e: Exception) {
        Log.w(TAG, "last spo2 read failed", e)
        null
    }

    /**
     * 13단계 분석기 입력: 측정 시각 [startMs] 이상 [endMs] 미만(폰 epoch ms)의 행을 CSV 내보내기와 같은 순서·규칙으로
     * 분석기 원시 줄로 바꾼다([RawRowBuilder], 시각은 분석기 시각). 오래 걸리므로 메인 스레드에서 부르지 않는다.
     */
    fun analysisRows(context: Context, startMs: Long, endMs: Long, zone: TimeZone = TimeZone.getDefault()): List<RawRow> {
        val builder = RawRowBuilder(zone)
        forEachRow(database(context), "measured_at, type, v1, v2, v3, status", startMs, endMs) { c ->
            fun d(i: Int) = if (c.isNull(i)) null else c.getDouble(i)
            builder.add(c.getLong(0), c.getString(1), d(2), d(3), d(4), if (c.isNull(5)) null else c.getInt(5))
        }
        return builder.build()
    }

    /**
     * 원시값을 한 번에 읽는 측정 시각 길이. 2분이면 하루 중 가장 촘촘한 때(PPG·가속도 25Hz에 SpO2 표본까지)도 약 1만 줄로,
     * 커서 창(기본 2MB, 이 열 구성이면 1만 줄 남짓으로 어림) 하나에 들어가게 잡았다. 창이 넘쳐도 다시 읽는 양은 이 구간 안이다.
     */
    internal const val READ_SLICE_MS = 2 * 60_000L

    /** [startMs] 이상 [endMs] 미만을 [stepMs]씩 자른 (시작, 끝) 목록. 빈틈·겹침 없이 이어지고 마지막 끝은 [endMs]다. */
    internal fun readSlices(startMs: Long, endMs: Long, stepMs: Long = READ_SLICE_MS): List<Pair<Long, Long>> {
        require(stepMs > 0) { "stepMs must be positive" }
        val slices = ArrayList<Pair<Long, Long>>()
        var from = startMs
        while (from < endMs) {
            val to = if (endMs - from > stepMs) from + stepMs else endMs
            slices += from to to
            from = to
        }
        return slices
    }

    /**
     * 측정 시각 [startMs] 이상 [endMs] 미만의 `raw_samples` 행을 측정 시각·id 순으로 [block]에 하나씩 넘긴다. [columns]는 SELECT 열이다.
     *
     * 한 쿼리로 하루치를 읽지 않고 [READ_SLICE_MS]씩 잘라 읽는다. Android 커서(SQLCipher도 같음)는 결과를 약 2MB 창에 나눠 담고,
     * 창을 다시 채울 때마다 쿼리를 처음부터 다시 실행해 앞 줄을 건너뛴다. 그래서 한 쿼리로 읽으면 줄 수의 제곱으로 느려진다
     * (2026-11-25 SM-F711N 암호화 DB: 75만 줄 읽기 576초, 3.5만 줄 0.7초. `docs/troubleshooting.md` 14단계).
     * 구간은 측정 시각으로 나누므로 이어 붙여도 순서가 같고, 같은 측정 시각의 행이 두 구간에 갈라지지 않는다.
     */
    internal fun forEachRow(db: SQLiteDatabase, columns: String, startMs: Long, endMs: Long, block: (Cursor) -> Unit) {
        val sql = "SELECT $columns FROM $TABLE WHERE measured_at >= ? AND measured_at < ? ORDER BY measured_at, id"
        for ((from, to) in readSlices(startMs, endMs)) {
            db.rawQuery(sql, arrayOf(from.toString(), to.toString())).use { c ->
                while (c.moveToNext()) block(c)
            }
        }
    }

    /** 메타 정보 [key]를 [value]로 남긴다. 마지막 값과 같으면 쓰지 않는다. */
    fun logMeta(context: Context, key: String, value: String) {
        try {
            val database = database(context)
            val last = database.rawQuery(
                "SELECT value FROM $META_TABLE WHERE key = ? ORDER BY at DESC LIMIT 1",
                arrayOf(key),
            ).use { if (it.moveToFirst()) it.getString(0) else null }
            if (last == value) return
            database.insert(META_TABLE, null, ContentValues().apply {
                put("at", System.currentTimeMillis())
                put("key", key)
                put("value", value)
            })
        } catch (e: Exception) {
            Log.w(TAG, "meta insert failed ($key)", e)
        }
    }

    /**
     * '내 기록' 그래프용. [type] 신호 중 상태 코드가 [validStatus]인 값만 [startMs]부터 [endMs] 전까지
     * [bucketMs] 간격으로 평균 내어 `[구간 시작 시각, 평균]` 목록으로 돌려준다. 하루 HR은 수만 행이라 화면에
     * 그대로 넘기지 않고 DB에서 줄인다. (신호 종류, 측정 시각) 인덱스를 탄다.
     *
     * [wornOnly]가 true면 측정 시각 직전의 마지막 `wear` 행이 미착용(0)인 값을 뺀다. 피부 온도는 워치를 벗어도
     * 상태 코드 0으로 주변 온도를 보내기 때문이다(2026-11-10 실기기, 밤새 15~21°C). 워치는 착용 상태가 바뀔 때와
     * 착용 중 약 1분마다 `wear`를 보낸다. `wear` 기록이 아직 없으면 착용으로 본다. 원시값은 지우지 않으므로 CSV에는 그대로 나온다.
     */
    fun bucketAverages(
        context: Context,
        type: String,
        validStatus: Int,
        startMs: Long,
        endMs: Long,
        bucketMs: Long,
        wornOnly: Boolean = false,
    ): List<List<Number>> {
        // 측정 시각 이전 마지막 착용 상태가 0이 아닌 행만 남긴다. 온도처럼 하루 수백 행인 신호에만 쓴다.
        val wornFilter = if (wornOnly) {
            " AND COALESCE((SELECT w.v1 FROM $TABLE w WHERE w.type = 'wear' AND w.measured_at <= r.measured_at " +
                "ORDER BY w.measured_at DESC LIMIT 1), 1) != 0"
        } else {
            ""
        }
        return database(context).rawQuery(
            "SELECT (r.measured_at / ?) * ? AS bucket, AVG(r.v1) FROM $TABLE r " +
                "WHERE r.type = ? AND r.status = ? AND r.v1 IS NOT NULL AND r.measured_at >= ? AND r.measured_at < ?" +
                wornFilter +
                " GROUP BY bucket ORDER BY bucket",
            arrayOf(bucketMs.toString(), bucketMs.toString(), type, validStatus.toString(), startMs.toString(), endMs.toString()),
        ).use { c ->
            val out = ArrayList<List<Number>>()
            while (c.moveToNext()) out += listOf(c.getLong(0), c.getDouble(1))
            out
        }
    }

    /** [row]를 DB 한 행의 값으로 바꾼다. */
    private fun values(row: Row, receivedAt: Long) = ContentValues().apply {
        put("measured_at", row.measuredAt)
        put("type", row.type)
        put("v1", row.v1)
        put("v2", row.v2)
        put("v3", row.v3)
        put("status", row.status)
        put("received_at", receivedAt)
    }

    /**
     * [nowMs]에 지워야 하는 측정값의 경계 시각. 이보다 먼저 측정한 행을 지운다.
     * 측정한 날짜 + [RETENTION_DAYS]일의 0시에 지우므로, 경계는 오늘 0시에서 ([RETENTION_DAYS] − 1)일 앞의 0시다.
     * 예: 12월 4일 0시 이후면 12월 2일 0시 → 12월 1일까지 측정한 값을 지운다. 12월 3일 23:59에는 12월 1일 0시라 12월 1일 값은 남는다.
     */
    internal fun retentionCutoff(nowMs: Long, zone: TimeZone = TimeZone.getDefault()): Long {
        val cal = java.util.Calendar.getInstance(zone).apply {
            timeInMillis = nowMs
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
            add(java.util.Calendar.DAY_OF_MONTH, -(RETENTION_DAYS - 1))
        }
        return cal.timeInMillis
    }

    /** 보관 기간이 지난 행을 [PRUNE_INTERVAL_MS]에 한 번 지운다(저장할 때 덤으로 확인, 자정 알람이 늦거나 빠졌을 때 메움). */
    private fun pruneIfDue(database: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        if (now - lastPruneAt < PRUNE_INTERVAL_MS) return
        prune(database, now)
    }

    /** 자정 알람·앱 시작에서 지운 결과를 지운 행이 없어도 남긴다(확인용, 측정값은 남기지 않고 개수와 경계 시각만). */
    private fun pruneAndLog(database: SQLiteDatabase, now: Long) {
        val before = lastPruneLog
        prune(database, now)
        Log.i(TAG, "prune check cutoff=${retentionCutoff(now)} deleted=${lastPruneLog - before}")
    }

    // 지금까지 지운 행 수의 합. [pruneAndLog]가 이번에 지운 수를 셀 때 쓴다.
    private var lastPruneLog = 0L

    /** 경계 이전에 측정한 행과 오래된 청크 번호를 지금 지운다. */
    private fun prune(database: SQLiteDatabase, now: Long) {
        lastPruneAt = now
        val deleted = database.delete(TABLE, "measured_at < ?", arrayOf(retentionCutoff(now).toString()))
        lastPruneLog += deleted
        if (deleted > 0) Log.i(TAG, "pruned $deleted rows")
        database.delete(CHUNK_TABLE, "received_at < ?", arrayOf((now - CHUNK_RETENTION_MS).toString()))
    }

    /**
     * 자정 알람([RetentionAlarm])과 앱 시작에서 부른다. `vitals.db`가 있을 때만 열어 보관 기간이 지난 행을 바로 지운다.
     * 파일이 없으면(관리자 폰, 측정한 적 없는 폰) 만들지 않는다(이슈 #157). 근무가 없어도 기간이 지나면 지우기 위한 것이다.
     */
    fun pruneExpiredIfPresent(context: Context) {
        if (!PhoneDb.exists(context, DB_NAME)) return
        try {
            val database = database(context)
            synchronized(this) { pruneAndLog(database, System.currentTimeMillis()) }
        } catch (e: Exception) {
            Log.w(TAG, "prune at midnight failed", e)
        }
    }
}
