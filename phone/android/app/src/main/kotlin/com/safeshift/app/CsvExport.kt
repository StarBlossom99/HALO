package com.safeshift.app

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import net.zetetic.database.sqlcipher.SQLiteDatabase
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.safeshift.app.analysis.RawRowBuilder
import java.io.BufferedWriter
import java.io.IOException
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * [VitalsStore]에 저장된 하루치를 CSV로 만들어 휴대폰 `Download/` 폴더에 저장한다.
 *
 * 형식은 기존 앱 `CsvExporter.kt`의 Galaxy 형식을 따른다. `Analysis/`의 분석 스크립트가 이 형식을 읽는다.
 * - 1번째 줄: `# participant_id=... | device_id=... | ...` 식별 정보
 * - 2번째 줄: 단위를 붙인 열 이름. `time`은 워치 측정 시각이다.
 * - 같은 측정 시각의 값을 한 줄에 모은다. 빈칸은 그 시각에 측정이 없다는 뜻이며 앞 값을 채우지 않는다.
 * - 한 HR 표본의 IBI는 `;`로 이어 `ibi_list`, `ibi_status_list`에 넣는다.
 *
 * 하루치를 메모리에 올리지 않고 커서로 한 줄씩 쓴다. 기존 앱은 하루치를 한 번에 읽다가 메모리 부족으로 꺼졌다.
 * 커서는 측정 시각 2분씩 잘라 연다([VitalsStore.forEachRow]). 한 커서로 하루치를 읽으면 줄 수의 제곱으로 느려진다(2026-11-25).
 */
object CsvExport {
    /** 저장 결과. 그날 데이터가 없으면 [path]가 null이다. */
    data class Result(val path: String?, val lines: Int)

    // 열 이름과 단위. CSV 열 순서이며 헤더에는 `이름[단위]`로 적는다.
    private val columnUnits = linkedMapOf(
        "phone_received_time" to "",
        "ppg_green" to "raw", "ppg_green_status" to "code",
        "acc_x" to "raw", "acc_y" to "raw", "acc_z" to "raw",
        "hr_device" to "bpm", "hr_device_status" to "code",
        "ibi_list" to "ms", "ibi_status_list" to "code",
        "temp_object" to "degC", "temp_ambient" to "degC", "temp_status" to "code",
        // 10단계 10-5 SpO2. 기존 앱 CSV와 같은 이름이다(CLAUDE.md "수집 생체 신호와 CSV 형식").
        "spo2" to "%", "spo2_hr" to "bpm", "spo2_status" to "code",
        "battery" to "%", "charging" to "flag", "wear" to "flag",
        // '수집 기록' 화면의 라벨(CollectLabelStore). 기존 앱과 같은 이름이라 `Analysis/` 스크립트가 그대로 읽는다.
        "label_block" to "", "label_posture" to "", "memo" to "", "wrist" to "",
    )
    private val columns = columnUnits.keys.toList()

    // 시각 형식. 'T'를 넣으면 엑셀이 날짜로 바꾸면서 밀리초를 숨기지 않는다.
    private const val ISO_SECOND = "yyyy-MM-dd'T'HH:mm:ss"

    /**
     * [day](`yyyy-MM-dd`, 폰 시간대)의 데이터를 `Download/`에 저장한다. [participant]는 CSV 첫 줄의
     * `participant_id`로 들어간다(로그인 아이디). 오래 걸리므로 메인 스레드에서 부르지 않는다.
     */
    fun exportDay(context: Context, day: String, participant: String): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw IOException("Android 10 이상에서만 저장할 수 있습니다")
        val (start, end) = dayRange(day)
        val db = VitalsStore.database(context)
        val (first, last) = db.rawQuery(
            "SELECT MIN(measured_at), MAX(measured_at) FROM ${VitalsStore.TABLE} WHERE measured_at >= ? AND measured_at < ?",
            arrayOf(start.toString(), end.toString()),
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) to it.getLong(1) else return Result(null, 0) }

        val watch = meta(db, VitalsStore.KEY_WATCH_NODE, end)
        val hm = SimpleDateFormat("HHmm", Locale.US)
        val fileName = "galaxy_watch_full_${day}_${fileSafe(watch)}_${hm.format(first)}-${hm.format(last)}.csv"
        val resolver = context.contentResolver
        val uri = resolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            },
        ) ?: throw IOException("Download 폴더에 파일을 만들지 못했습니다")
        val t0 = System.nanoTime()
        try {
            val stream = resolver.openOutputStream(uri) ?: throw IOException("파일을 열지 못했습니다")
            val lines = BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8), 1 shl 16).use { out ->
                // 엑셀이 한글을 UTF-8로 읽도록 BOM을 넣는다.
                out.write(0xFEFF)
                val labels = CollectLabelStore.snapshot(context, start, end)
                writeHeader(out, db, participant, first, last, end, labels)
                writeRows(out, db, start, end, labels)
            }
            // 걸린 시간만 남긴다(생체 값은 적지 않음). 내보내기가 느리다는 보고를 기기 기록으로 확인할 수 있게 한다.
            VitalsLog.write(context, "csv export $day: lines $lines, ${(System.nanoTime() - t0) / 1_000_000}ms")
            return Result("${Environment.DIRECTORY_DOWNLOADS}/$fileName", lines)
        } catch (e: Exception) {
            // 반쯤 쓴 파일이 Download에 남지 않게 지운다.
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /** `#` 식별 줄과 열 이름 줄을 쓴다. 착용 손목은 그날 적용된 값을 `wrist=`로 함께 적는다. */
    private fun writeHeader(
        out: BufferedWriter,
        db: SQLiteDatabase,
        participant: String,
        first: Long,
        last: Long,
        end: Long,
        labels: CollectLabelStore.Snapshot,
    ) {
        val zone = TimeZone.getDefault()
        val offsetMin = zone.getOffset(first) / 60_000
        val absMin = kotlin.math.abs(offsetMin)
        val offsetText = "UTC%s%02d:%02d".format(Locale.US, if (offsetMin < 0) "-" else "+", absMin / 60, absMin % 60)
        val zoneLabel = if (offsetMin == 9 * 60) "KST" else offsetText
        val session = SimpleDateFormat(ISO_SECOND, Locale.US)
        out.write(
            "# participant_id=${clean(participant)}" +
                " | device_id=${meta(db, VitalsStore.KEY_WATCH_NODE, end)}" +
                " | app_version=${meta(db, VitalsStore.KEY_APP_VERSION, end)}" +
                " | watch_app_version=${meta(db, VitalsStore.KEY_WATCH_APP_VERSION, end)}" +
                " | session_start=${session.format(first)} | session_end=${session.format(last)}" +
                " | timezone=${zone.id} ($offsetText)" +
                " | schedule=${meta(db, VitalsStore.KEY_SCHEDULE, end)}" +
                " | wrist=${labels.wrists.joinToString(" / ") { clean(it) }.ifEmpty { "unknown" }}\n",
        )
        out.write("time[$zoneLabel],")
        out.write(
            columns.joinToString(",") { column ->
                val unit = columnUnits[column]
                when {
                    column == "phone_received_time" -> "$column[$zoneLabel]"
                    // 손목은 측정 시각이 아니라 폰에서 바꾼 시각 기준이다. 기존 앱 헤더와 같게 적는다.
                    column == "wrist" -> "$column(phone_time)"
                    unit.isNullOrEmpty() -> column
                    else -> "$column[$unit]"
                }
            },
        )
        out.write("\n")
    }

    /**
     * 측정 시각 순으로 읽어 같은 시각의 행을 한 줄로 모아 쓴다. 쓴 줄 수를 돌려준다.
     *
     * 라벨은 기존 앱과 같은 규칙으로 넣는다. `label_block`·`label_posture`는 블록 안의 모든 줄에(상태이므로),
     * `memo`·`wrist`는 기록한 시각 이후 첫 줄에만 넣는다.
     *
     * 기존 앱과 다른 점: 마지막 측정 줄보다 늦게 남긴 메모·손목은 붙을 줄이 없어 기존 앱에서는 빠졌다. 여기서는
     * 측정값 없이 그 라벨만 있는 줄을 기록 시각으로 덧붙인다. 워치를 벗거나 연결이 끊긴 뒤의 메모가 이 경우다.
     */
    private fun writeRows(out: BufferedWriter, db: SQLiteDatabase, start: Long, end: Long, labels: CollectLabelStore.Snapshot): Int {
        val rowTime = TimeText()
        val receivedTime = TimeText()
        // 한 줄의 열별 값. 값이 없는 칸(null)은 빈칸으로 쓴다.
        val line = HashMap<String, String?>()
        var currentAt = Long.MIN_VALUE
        var latestReceived = Long.MIN_VALUE
        var lines = 0
        // 줄이 시각 순으로 나오므로 라벨 목록도 앞에서부터 한 번만 훑는다.
        var blockIndex = 0
        var memoIndex = 0
        var wristIndex = 0

        // [at] 시각 줄에 해당하는 블록 라벨을 넣는다.
        fun addBlock(at: Long) {
            val blocks = labels.blocks
            while (blockIndex < blocks.size && blocks[blockIndex].end.let { it != null && it <= at }) blockIndex++
            blocks.getOrNull(blockIndex)?.takeIf { it.start <= at }?.let {
                line["label_block"] = csvText(it.kind)
                line["label_posture"] = it.posture?.let(::csvText)
            }
        }

        // [at] 시각까지 남았고 아직 쓰지 않은 메모·손목 변경을 넣는다.
        fun addNotes(at: Long) {
            val notes = ArrayList<String>()
            while (memoIndex < labels.memos.size && labels.memos[memoIndex].at <= at) notes += labels.memos[memoIndex++].note
            if (notes.isNotEmpty()) line["memo"] = csvText(notes.joinToString(" / "))
            var wrist: String? = null
            while (wristIndex < labels.wristChanges.size && labels.wristChanges[wristIndex].first <= at) {
                wrist = labels.wristChanges[wristIndex++].second
            }
            if (wrist != null) line["wrist"] = csvText(wrist)
        }

        // 모은 한 줄을 [at] 시각으로 쓰고 비운다. [received]가 null이면 phone_received_time 칸을 비운다.
        fun writeLine(at: Long, received: Long?) {
            line["phone_received_time"] = received?.let(receivedTime::format)
            out.write(rowTime.format(at))
            for (column in columns) {
                out.write(",")
                line[column]?.let { out.write(it) }
            }
            out.write("\n")
            lines++
            line.clear()
        }

        // 모은 측정 줄에 라벨을 붙여 쓴다.
        fun flush() {
            if (currentAt == Long.MIN_VALUE) return
            addBlock(currentAt)
            addNotes(currentAt)
            writeLine(currentAt, latestReceived)
            latestReceived = Long.MIN_VALUE
        }

        // 측정 시각·id 순으로 읽는다(같은 시각의 IBI가 목록 순서대로 나옴). 하루치를 한 쿼리로 읽으면 매우 느려 잘라 읽는다([VitalsStore.forEachRow]).
        VitalsStore.forEachRow(db, "measured_at, type, v1, v2, v3, status, received_at", start, end) { c ->
            val at = c.getLong(0)
            if (at != currentAt) {
                flush()
                currentAt = at
            }
            latestReceived = maxOf(latestReceived, c.getLong(6))
            putSample(line, c.getString(1), c.doubleOrNull(2), c.doubleOrNull(3), c.doubleOrNull(4), if (c.isNull(5)) null else c.getInt(5))
        }
        flush()
        // 마지막 측정 줄 뒤에 남은 메모·손목은 기록 시각마다 라벨만 있는 줄로 쓴다. 블록 라벨은 넣지 않는다.
        // 넣으면 분석(`Analysis/resilience/sets.py`)이 측정이 없는 시각까지 블록이 이어진 것으로 본다.
        while (memoIndex < labels.memos.size || wristIndex < labels.wristChanges.size) {
            val at = minOf(
                labels.memos.getOrNull(memoIndex)?.at ?: Long.MAX_VALUE,
                labels.wristChanges.getOrNull(wristIndex)?.first ?: Long.MAX_VALUE,
            )
            addNotes(at)
            writeLine(at, null)
        }
        return lines
    }

    /** [key]의 값 중 [end] 전까지 마지막으로 남은 것. 없으면 unknown이다. */
    private fun meta(db: SQLiteDatabase, key: String, end: Long): String =
        db.rawQuery(
            "SELECT value FROM ${VitalsStore.META_TABLE} WHERE key = ? AND at < ? ORDER BY at DESC LIMIT 1",
            arrayOf(key, end.toString()),
        ).use { if (it.moveToFirst()) clean(it.getString(0)) else "unknown" }

    /** 라벨·메모 같은 자유 글을 CSV 칸 하나로 쓴다. 쉼표·따옴표·줄바꿈이 있으면 따옴표로 감싼다. */
    private fun csvText(text: String): String =
        if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"${text.replace("\"", "\"\"")}\"" else text

    /** `#` 줄의 구분자와 겹치지 않게 `|`, 쉼표, 줄바꿈을 지운다. */
    private fun clean(text: String): String = text.replace(Regex("[|,\\r\\n]"), " ").trim().ifEmpty { "unknown" }

    /** 파일 이름에 쓸 수 있게 워치 이름을 줄인다. `Galaxy Watch7 (ABCD) (id)` → `GalaxyWatch7-ABCD` */
    private fun fileSafe(watch: String): String =
        watch.let { if (it.count { ch -> ch == '(' } >= 2) it.substringBeforeLast(" (") else it }
            .replace(" (", "-")
            .replace(Regex("[^A-Za-z0-9_-]"), "")
            .ifEmpty { "unknown" }

    /** `yyyy-MM-dd`의 0시부터 다음 날 0시 전까지(폰 시간대). */
    private fun dayRange(day: String): Pair<Long, Long> {
        val (year, month, date) = day.split("-").map { it.toInt() }
        val calendar = Calendar.getInstance().apply {
            clear()
            set(year, month - 1, date, 0, 0, 0)
        }
        val start = calendar.timeInMillis
        calendar.add(Calendar.DAY_OF_MONTH, 1)
        return start to calendar.timeInMillis
    }

    /**
     * `raw_samples` 한 행(신호 [type], 값 [v1]~[v3], 상태 코드 [status])을 CSV 한 줄의 열별 글자 [line]에 넣는다.
     * 13단계 분석기가 DB에서 바로 읽는 [com.safeshift.app.analysis.RawRowBuilder]도 같은 규칙이다(같은지 `RawRowBuilderTest`로 확인).
     */
    internal fun putSample(line: MutableMap<String, String?>, type: String, v1: Double?, v2: Double?, v3: Double?, status: Int?) {
        val first = numberText(v1)
        val code = status?.toString() ?: ""
        when (type) {
            "ppg_green" -> { line["ppg_green"] = first; line["ppg_green_status"] = code }
            "acc" -> { line["acc_x"] = first; line["acc_y"] = numberText(v2); line["acc_z"] = numberText(v3) }
            "hr_device" -> { line["hr_device"] = first; line["hr_device_status"] = code }
            "ibi" -> {
                line["ibi_list"] = line["ibi_list"]?.let { "$it;$first" } ?: first
                line["ibi_status_list"] = line["ibi_status_list"]?.let { "$it;$code" } ?: code
            }
            "temperature" -> {
                line["temp_object"] = first
                line["temp_ambient"] = numberText(v2)
                line["temp_status"] = code
            }
            "spo2" -> { line["spo2"] = first; line["spo2_hr"] = numberText(v2); line["spo2_status"] = code }
            "battery" -> { line["battery"] = first; line["charging"] = numberText(v2) }
            "wear" -> line["wear"] = first
        }
    }

    /** 실수 칸을 글자로 쓴다. 정수 값은 `.0` 없이 쓴다. 값이 없으면 null이다. 분석기 입력과 같은 규칙이라 한 곳([RawRowBuilder.numberText])에 둔다. */
    internal fun numberText(value: Double?): String? = RawRowBuilder.numberText(value)

    private fun Cursor.doubleOrNull(index: Int): Double? = if (isNull(index)) null else getDouble(index)

    /** `yyyy-MM-ddTHH:mm:ss.SSS`. 초 단위까지는 1초에 한 번만 만들어 25Hz 줄을 빨리 쓴다. */
    private class TimeText {
        private val secondFormat = SimpleDateFormat(ISO_SECOND, Locale.US)
        private var cachedSecond = Long.MIN_VALUE
        private var cachedText = ""

        /** [millis]를 글자로 바꾼다. */
        fun format(millis: Long): String {
            val second = Math.floorDiv(millis, 1000L)
            if (second != cachedSecond) {
                cachedSecond = second
                cachedText = secondFormat.format(second * 1000L)
            }
            val ms = Math.floorMod(millis, 1000L).toInt()
            val msText = if (ms < 10) "00$ms" else if (ms < 100) "0$ms" else ms.toString()
            return "$cachedText.$msText"
        }
    }
}
