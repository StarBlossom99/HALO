package com.safeshift.app

import com.safeshift.app.analysis.AnalysisRecords
import com.safeshift.app.analysis.AnomalyDay
import com.safeshift.app.analysis.Fx
import com.safeshift.app.analysis.RawRow
import com.safeshift.app.analysis.RawRowBuilder
import com.safeshift.app.analysis.WallClock
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * 13단계 연결 2단계: 폰 `raw_samples` 행을 분석기가 바로 읽은 값([RawRowBuilder])이, 같은 행을 CSV 로 내보내([CsvExport.putSample])
 * 분석이 읽은 값(CSV 읽기 = Python 과 맞춰 본 경로)과 같은지 본다.
 *
 * `raw_samples` 행은 시험 CSV(합성 근무일)를 신호별 행으로 나눠 만들고(폰 [WatchVitals]가 저장하는 모양), 배터리·착용·모르는 신호,
 * 상태 코드 없음, 같은 시각 같은 신호 두 번, 정수가 아닌 값, −0.0, 값 없는 IBI 같은 경우를 끼워 넣는다.
 * CSV 쪽은 CsvExport 의 시각 글자(폰 시간대 `yyyy-MM-ddTHH:mm:ss.SSS`)와 열 순서를 따라 쓴 뒤 시험용 CSV 읽기로 읽는다.
 */
class RawRowBuilderTest {
    private val zone: TimeZone = TimeZone.getTimeZone("Asia/Seoul")

    private class Sample(val at: Long, val type: String, val v1: Double?, val v2: Double? = null, val v3: Double? = null, val status: Int? = null)

    private fun fx(): JSONObject = JSONObject(Fx.resource("/analysis/analysis_fixture.json").bufferedReader(Charsets.UTF_8).readText())

    private fun csvRows(name: String): List<RawRow> = Fx.readCsv(Fx.resource("/analysis/$name"), name.endsWith(".gz"))

    private fun opt(x: Double): Double? = if (x.isNaN()) null else x
    private fun code(x: Double): Int? = if (x.isNaN()) null else x.toInt()

    /** CSV 에서 읽은 줄 → 폰이 저장했을 `raw_samples` 행들(같은 시각 안에서는 id 순). 시각은 분석기 시각 → epoch. */
    private fun samplesOf(rows: List<RawRow>): List<Sample> {
        val out = ArrayList<Sample>()
        for (r in rows) {
            val at = r.t - zone.getOffset(r.t - zone.rawOffset)
            if (r.hasAnyAcc) out.add(Sample(at, "acc", opt(r.accX), opt(r.accY), opt(r.accZ)))
            if (!r.ppgGreen.isNaN() || !r.ppgGreenStatus.isNaN()) out.add(Sample(at, "ppg_green", opt(r.ppgGreen), status = code(r.ppgGreenStatus)))
            if (!r.hr.isNaN() || !r.hrStatus.isNaN()) out.add(Sample(at, "hr_device", opt(r.hr), status = code(r.hrStatus)))
            if (r.ibiList != "") {
                val v = r.ibiList.split(";")
                val s = r.ibiStatusList.split(";")
                for (i in v.indices) {
                    out.add(Sample(at, "ibi", v[i].trim().toDoubleOrNull(), i.toDouble(), status = s.getOrNull(i)?.trim()?.toIntOrNull()))
                }
            }
            if (!r.tempObject.isNaN() || !r.tempStatus.isNaN()) out.add(Sample(at, "temperature", opt(r.tempObject), 30.5, status = code(r.tempStatus)))
            if (!r.spo2.isNaN() || !r.spo2Status.isNaN()) out.add(Sample(at, "spo2", opt(r.spo2), 70.0, status = code(r.spo2Status)))
        }
        return out
    }

    /** 시험 CSV 에 없는 경우들. [t0] 은 epoch ms. */
    private fun edgeSamples(t0: Long): List<Sample> = listOf(
        Sample(t0, "battery", 80.0, 1.0),                              // 배터리만 있는 줄
        Sample(t0 + 1, "wear", 1.0),                                   // 착용만 있는 줄
        Sample(t0 + 2, "unknown_signal", 5.0),                          // 모르는 신호도 줄은 생김
        Sample(t0 + 3, "hr_device", 72.0, status = null),               // 상태 코드 없음
        Sample(t0 + 3, "acc", 10.0, -0.0, 3999.75),                     // −0.0, 정수 아닌 값
        Sample(t0 + 3, "acc", 11.0, 21.0, 4001.0),                      // 같은 시각 같은 신호 → 뒤 값
        Sample(t0 + 4, "ibi", 812.0, 0.0, status = 0),
        Sample(t0 + 4, "ibi", null, 1.0, status = null),                // 값·상태 없는 IBI
        Sample(t0 + 4, "ibi", 805.5, 2.0, status = -1),
        Sample(t0 + 5, "ibi", null, 0.0, status = 0),                   // 줄의 첫 IBI 값이 없음
        Sample(t0 + 5, "ibi", 790.0, 1.0, status = 0),
        Sample(t0 + 6, "ppg_green", 1.234e6, status = -1),
        Sample(t0 + 6, "spo2", 97.0, 68.0, status = 2),
        Sample(t0 + 7, "temperature", 33.25, 24.0, status = 0),
    )

    /** CsvExport 가 쓰는 대로 CSV 글자를 만들어 시험용 CSV 읽기로 읽는다. */
    private fun throughCsv(samples: List<Sample>): List<RawRow> {
        val columns = listOf("acc_x", "acc_y", "acc_z", "ppg_green", "ppg_green_status", "hr_device", "hr_device_status",
            "ibi_list", "ibi_status_list", "temp_object", "temp_status", "spo2", "spo2_status", "label_block")
        val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).apply { timeZone = zone }
        val sb = StringBuilder("# participant_id=test\ntime[KST],").append(columns.joinToString(",")).append('\n')
        var i = 0
        while (i < samples.size) {
            val at = samples[i].at
            val line = HashMap<String, String?>()
            while (i < samples.size && samples[i].at == at) {
                val s = samples[i++]
                CsvExport.putSample(line, s.type, s.v1, s.v2, s.v3, s.status)
            }
            sb.append(time.format(at))
            for (c in columns) sb.append(',').append(line[c] ?: "")
            sb.append('\n')
        }
        return Fx.readCsv(sb.toString().byteInputStream(Charsets.UTF_8), false)
    }

    private fun direct(samples: List<Sample>): List<RawRow> {
        val b = RawRowBuilder(zone)
        for (s in samples) b.add(s.at, s.type, s.v1, s.v2, s.v3, s.status)
        return b.build()
    }

    private fun same(where: String, expected: List<RawRow>, actual: List<RawRow>) {
        assertEquals("$where 줄 수", expected.size, actual.size)
        fun fields(r: RawRow): List<Any> = listOf(r.t, r.accX, r.accY, r.accZ, r.ppgGreen, r.ppgGreenStatus, r.hr, r.hrStatus,
            r.ibiList, r.ibiStatusList, r.tempObject, r.tempStatus, r.spo2, r.spo2Status, r.label)
        for (k in expected.indices) {
            // Double 은 상자에 넣어 비교한다(NaN 끼리 같음, 0.0 과 −0.0 은 다름).
            assertEquals("$where ${WallClock.iso(expected[k].t)}", fields(expected[k]), fields(actual[k]))
        }
    }

    @Test
    fun edgeCasesMatchCsvExport() {
        val samples = edgeSamples(1_764_000_000_000L)
        val viaCsv = throughCsv(samples)
        same("경우들", viaCsv, direct(samples))
        assertEquals("줄 수 = 측정 시각 수", 8, viaCsv.size)
    }

    @Test
    fun fixtureDaysMatchCsvExportAndGiveSameAnalysis() {
        val fx = fx()
        val days = Fx.objs(fx.getJSONArray("chain")) + Fx.objs(fx.getJSONArray("csv_days"))
        for (o in days) {
            val name = o.getString("file")
            val samples = samplesOf(csvRows(name))
            val viaCsv = throughCsv(samples)
            val rows = direct(samples)
            same(name, viaCsv, rows)
            // 하루 분석도 같다(CSV 시험 기준값과 같은 경로라 Python 과 맞춰 본 결과와 같음).
            val a = AnomalyDay.run(viaCsv, o.getLong("shift_start"), o.getLong("shift_end"), o.getInt("work_min"), o.getInt("rest_min"), fx.getInt("birth_year"))
            val b = AnomalyDay.run(rows, o.getLong("shift_start"), o.getLong("shift_end"), o.getInt("work_min"), o.getInt("rest_min"), fx.getInt("birth_year"))
            assertEquals("$name 휴식 요약", a.events.map(AnalysisRecords::eventRow), b.events.map(AnalysisRecords::eventRow))
            assertEquals("$name 1분 요약", a.minutes.map(AnalysisRecords::minuteRow), b.minutes.map(AnalysisRecords::minuteRow))
            assertEquals("$name 상시 감시", a.monitor.map(AnalysisRecords::monitorRow), b.monitor.map(AnalysisRecords::monitorRow))
            assertTrue("$name 휴식이 있어야 비교가 뜻이 있음", a.events.isNotEmpty())
        }
    }

    /** 시각은 폰 시간대 오프셋을 더한 분석기 시각이다(CSV 시각 글자를 읽은 것과 같음). */
    @Test
    fun timesAreWallClock() {
        val at = 1_764_032_400_000L   // 2025-11-25T01:00:00Z = 한국 10:00
        val rows = RawRowBuilder(zone).apply { add(at, "hr_device", 70.0, null, null, 1) }.build()
        assertEquals("2025-11-25T10:00:00.000", WallClock.iso(rows[0].t))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRowsOutOfOrder() {
        RawRowBuilder(zone).apply { add(2_000, "acc", 1.0, 2.0, 3.0, null); add(1_000, "acc", 1.0, 2.0, 3.0, null) }
    }
}
