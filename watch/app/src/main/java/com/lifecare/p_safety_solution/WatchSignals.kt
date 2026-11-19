package com.lifecare.p_safety_solution

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 작업자 홈 옆 '내 몸의 신호'(HALO 시안 W04)에 보일 워치 자기 측정값의 최신값.
 *
 * 측정 서비스([SamsungTrackingService])가 센서 묶음을 받을 때마다 여기에 넣고, 홈([MainActivity])이 화면이 보일 때 읽는다.
 * 폰 → 워치 값 경로 없이 워치가 이미 가진 값만 쓴다(2026-11-19 앱 파트 결정, 담당 허재석).
 * - 심박·박동 간격: 삼성 자동 심박(Auto HR)과 함께 오는 IBI. 폰과 관리자 화면의 심박은 폰이 원시 PPG로 따로 계산한
 *   값이라 숫자가 조금 다를 수 있다. 두 값은 섞지 않는다(CLAUDE.md "Watch architecture").
 * - 피부 온도·산소포화도: 워치가 하루 시간표대로 재는 값.
 * 유효 기준은 폰 `WatchVitals`와 같다(심박 상태 1, IBI 상태 0이고 300~2000ms, 온도 상태 0, SpO2 상태 2이고 0보다 큼).
 * 메모리에만 두므로 앱 프로세스가 다시 뜨면 비어 있다('–').
 */
object WatchSignals {
    // 마지막 유효값과 그 측정 시각(ms). 값이 없으면 null·0.
    @Volatile private var hr: Int? = null
    @Volatile private var ibi: Int? = null
    @Volatile private var skinTemp: Double? = null
    @Volatile private var spo2: Int? = null
    @Volatile private var lastAt = 0L

    /** 삼성 심박 묶음에서 마지막 유효 심박과 마지막 유효 박동 간격을 고른다. */
    fun onHr(samples: List<SamsungHealthSensorManager.HrDeviceSample>) {
        samples.lastOrNull { it.status == HR_STATUS_VALID && it.bpm > 0 }?.let {
            hr = it.bpm
            touch(it.timestamp)
        }
        for (sample in samples.asReversed()) {
            val beat = sample.ibiList.indices.lastOrNull { i ->
                sample.ibiStatusList.getOrNull(i) == IBI_STATUS_VALID && sample.ibiList[i] in IBI_MIN_MS..IBI_MAX_MS
            } ?: continue
            ibi = sample.ibiList[beat]
            touch(sample.timestamp)
            break
        }
    }

    /** 피부 온도 묶음에서 마지막 정상값(상태 0)을 고른다. */
    fun onSkinTemperature(samples: List<SamsungHealthSensorManager.SkinTemperatureSample>) {
        samples.lastOrNull { it.status == TEMP_STATUS_VALID }?.let {
            skinTemp = it.objectTemperature.toDouble()
            touch(it.timestamp)
        }
    }

    /** SpO2 묶음에서 측정을 마친(상태 2) 마지막 값을 고른다. */
    fun onSpo2(samples: List<SamsungHealthSensorManager.Spo2Sample>) {
        samples.lastOrNull { it.status == SPO2_STATUS_VALID && it.spo2 > 0 }?.let {
            spo2 = it.spo2
            touch(it.timestamp)
        }
    }

    /** 화면에 그릴 값. 측정 시각은 네 값 중 가장 최근에 바뀐 시각(HH:mm)이다. */
    fun current(): SignalValues = SignalValues(
        hr = hr,
        ibi = ibi,
        skinTemp = skinTemp,
        spo2 = spo2,
        measuredAt = lastAt.takeIf { it > 0 }?.let { SimpleDateFormat("HH:mm", Locale.KOREA).format(Date(it)) },
    )

    // 센서 시각이 0이거나 비정상이면 지금 시각으로 둔다.
    private fun touch(timestamp: Long) {
        val at = if (timestamp > 0) timestamp else System.currentTimeMillis()
        if (at > lastAt) lastAt = at
    }

    // 폰 WatchVitals와 같은 유효 기준.
    private const val HR_STATUS_VALID = 1
    private const val IBI_STATUS_VALID = 0
    private const val IBI_MIN_MS = 300
    private const val IBI_MAX_MS = 2_000
    private const val TEMP_STATUS_VALID = 0
    private const val SPO2_STATUS_VALID = 2
}
