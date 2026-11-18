package com.safeshift.app

/**
 * 근무 종료 뒤(`OFF_WORK`)에 잰 생체 신호를 저장하지 않기 위한 구간 계산(2026-11-18, PR #89에서 찾은 문제).
 *
 * 워치는 재부팅 뒤 저장된 하루 시간표를 폰 확인 없이 이어 돈다. 근무 종료 때 폰의 센서 없는 일정을 못 받았으면
 * 근무가 끝났어도 최대 근무 시작 + 12시간까지 측정하고, 그 값은 다음 연결 때 폰으로 온다. 근무 종료 뒤는 워치를
 * 벗어도 되는 때이고 동의 범위 밖이므로 그때 잰 생체 신호는 저장하지 않는다(ACK는 해서 워치가 지우게 한다).
 *
 * - **버리는 구간은 워치가 센서를 켜는 조건([WorkPhase.collecting] = OFF_WORK가 아님)의 반대와 같다.** 근무 종료
 *   (WORK_END)부터 다음 근무 기록(보통 다음 WORK_START)까지만 버린다. 근무 전(BEFORE_WORK: 근무 기록이 없거나
 *   마지막이 WORK_START_REJECTED)에는 워치가 운영 일정으로 재고 회복탄력성 수집도 이때 하므로 지금처럼 저장한다
 *   (PR #92 리뷰: 처음 판은 근무 구간 밖을 모두 버려 근무 전 수집 CSV가 비었다).
 * - 판단은 **측정 시각**으로 한다. 받은 시각으로 하면 근무 중에 쟀지만 연결이 끊겨 종료 뒤에 도착한 값까지 버린다.
 * - 워치·폰 시계 차이 때문에 구간 앞뒤 [CLOCK_SLACK_MS]는 버리지 않는다.
 * - 배터리·착용 같은 기기 상태는 생체 신호가 아니라 거르지 않는다([BIOMETRIC_TYPES]만 거른다).
 *
 * 순수 함수라 단위 테스트한다([DutyWindowsTest]).
 */
object DutyWindows {
    /** 워치와 폰의 시계 차이를 감안한 여유(ms). 근무 종료 직후·다음 근무 기록 직전 이만큼은 버리지 않는다. */
    const val CLOCK_SLACK_MS = 60_000L

    /** 근무 종료 뒤면 저장하지 않는 행 종류(raw_samples.type). 생체 신호와 움직임이다. */
    val BIOMETRIC_TYPES = setOf("hr_device", "ibi", "temperature", "spo2", "ppg_green", "acc")

    /** 근무 종료 뒤 구간 하나(폰 근무 단계가 OFF_WORK였던 때). [end]가 null이면 지금도 근무 종료 상태다. */
    data class Window(val start: Long, val end: Long?)

    /**
     * 근무 기록 [events](기록 순서, (종류, 시각))에서 근무 종료 뒤 구간을 뽑는다. 각 기록 뒤의 근무 단계는
     * [WorkEventType.phaseAfter]로 정하므로, 단계가 OFF_WORK가 되는 기록(WORK_END)부터 다음 기록까지가 한 구간이다.
     */
    fun offWindows(events: List<Pair<WorkEventType, Long>>): List<Window> {
        val out = mutableListOf<Window>()
        var offStart: Long? = null
        for ((type, at) in events) {
            offStart?.let { out += Window(it, at) }
            offStart = if (type.phaseAfter == WorkPhase.OFF_WORK) at else null
        }
        offStart?.let { out += Window(it, null) }
        return out
    }

    /** [measuredAt]에 잰 값이 근무 종료 뒤 구간 [windows] 안(앞뒤 [CLOCK_SLACK_MS] 안쪽)이라 버려야 하는지. */
    fun offDuty(windows: List<Window>, measuredAt: Long): Boolean =
        windows.any { w ->
            measuredAt > w.start + CLOCK_SLACK_MS && (w.end == null || measuredAt < w.end - CLOCK_SLACK_MS)
        }

    /**
     * 저장할 행만 남긴다. 생체 신호 행은 근무 종료 뒤 구간 밖의 것만, 그 밖의 행(배터리·착용)은 그대로 둔다.
     * 버린 행 수와 함께 돌려준다.
     */
    fun keep(rows: List<VitalsStore.Row>, windows: List<Window>): Pair<List<VitalsStore.Row>, Int> {
        val kept = rows.filter { it.type !in BIOMETRIC_TYPES || !offDuty(windows, it.measuredAt) }
        return kept to (rows.size - kept.size)
    }
}
