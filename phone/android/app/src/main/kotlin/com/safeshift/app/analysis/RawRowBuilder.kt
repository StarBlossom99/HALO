package com.safeshift.app.analysis

import java.util.TimeZone

/**
 * 폰 내부 DB `raw_samples` 행 → 분석기 원시 줄([RawRow]) (13단계 연결 2단계).
 *
 * 분석기는 CSV(`Analysis/` Python 과 같은 입력)로 맞춰 봤으므로, CSV 내보내기(com.safeshift.app.CsvExport)가 한 줄을 만들고
 * 분석이 그 줄을 읽는 것과 같은 값을 만든다(같은지 `RawRowBuilderTest`로 확인):
 * - 같은 측정 시각(`measured_at`)의 행을 한 줄로 모은다. 행은 (측정 시각, id) 순으로 넣는다(CSV 내보내기와 같은 순서).
 * - 신호별 열: `acc` → 가속도 x·y·z, `ppg_green` → PPG와 상태, `hr_device` → 삼성 HR과 상태, `ibi` → 박동마다 한 행을
 *   `;`로 이어 IBI 목록·상태 목록, `temperature` → 피부 온도와 상태, `spo2` → SpO2와 상태. 같은 시각에 같은 신호가 또 오면 뒤 값.
 *   배터리·착용 등 다른 행도 줄은 만든다(값은 비어 있음).
 * - 값은 CSV 글자로 썼다 읽은 값과 같게 맞춘다: 정수 값은 정수로(−0.0 → 0.0), 상태 코드가 없으면 NaN, IBI 목록 글자는 CSV 와 같은 모양.
 * - 시각은 분석기 시각([WallClock.fromEpoch], 폰 시간대 [zone]).
 * - 라벨(`label_block`)은 '수집 기록' 화면에서만 생기므로 넣지 않는다(빈 글자).
 *
 * 하루치를 커서로 한 행씩 넣고 마지막에 [build] 한다. Android API 를 쓰지 않는다.
 */
class RawRowBuilder(private val zone: TimeZone = TimeZone.getDefault()) {
    private val out = ArrayList<RawRow>()
    private var at = Long.MIN_VALUE
    private var started = false

    private var accX = Double.NaN
    private var accY = Double.NaN
    private var accZ = Double.NaN
    private var ppg = Double.NaN
    private var ppgStatus = Double.NaN
    private var hr = Double.NaN
    private var hrStatus = Double.NaN
    private var ibiList: String? = null
    private var ibiStatusList: String? = null
    private var temp = Double.NaN
    private var tempStatus = Double.NaN
    private var spo2 = Double.NaN
    private var spo2Status = Double.NaN

    /** `raw_samples` 한 행. [measuredAt] 은 폰 epoch ms, 앞 행보다 이르면 안 된다. */
    fun add(measuredAt: Long, type: String, v1: Double?, v2: Double?, v3: Double?, status: Int?) {
        if (!started || measuredAt != at) {
            require(!started || measuredAt > at) { "raw_samples 행은 측정 시각 순으로 넣는다 ($measuredAt < $at)" }
            flush()
            at = measuredAt
            started = true
        }
        val code = status?.toDouble() ?: Double.NaN
        when (type) {
            "ppg_green" -> { ppg = num(v1); ppgStatus = code }
            "acc" -> { accX = num(v1); accY = num(v2); accZ = num(v3) }
            "hr_device" -> { hr = num(v1); hrStatus = code }
            "ibi" -> {
                val text = numberText(v1)
                val codeText = status?.toString() ?: ""
                ibiList = ibiList?.let { "$it;$text" } ?: text
                ibiStatusList = ibiStatusList?.let { "$it;$codeText" } ?: codeText
            }
            "temperature" -> { temp = num(v1); tempStatus = code }
            "spo2" -> { spo2 = num(v1); spo2Status = code }
        }
    }

    /** 모은 줄들. 한 번만 부른다. */
    fun build(): List<RawRow> {
        flush()
        started = false
        return out
    }

    private fun flush() {
        if (!started) return
        out.add(RawRow(
            WallClock.fromEpoch(at, zone), accX, accY, accZ, ppg, ppgStatus, hr, hrStatus,
            ibiList ?: "", ibiStatusList ?: "", temp, tempStatus, spo2, spo2Status, "",
        ))
        accX = Double.NaN; accY = Double.NaN; accZ = Double.NaN
        ppg = Double.NaN; ppgStatus = Double.NaN
        hr = Double.NaN; hrStatus = Double.NaN
        ibiList = null; ibiStatusList = null
        temp = Double.NaN; tempStatus = Double.NaN
        spo2 = Double.NaN; spo2Status = Double.NaN
    }

    companion object {
        /** CSV 숫자 글자: 정수 값은 `.0` 없이, 없으면 null. CSV 내보내기(CsvExport)도 이 함수를 쓰고, IBI 목록을 CSV 와 같은 모양으로 잇는 데 쓴다. */
        fun numberText(value: Double?): String? {
            if (value == null) return null
            val whole = value.toLong()
            return if (whole.toDouble() == value) whole.toString() else value.toString()
        }

        /** CSV 글자로 썼다 읽은 값: 정수 값은 정수로(−0.0 은 0.0), 없으면 NaN. */
        private fun num(value: Double?): Double {
            if (value == null) return Double.NaN
            val whole = value.toLong()
            return if (whole.toDouble() == value) whole.toDouble() else value
        }
    }
}
