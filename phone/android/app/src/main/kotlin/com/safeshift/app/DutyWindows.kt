package com.safeshift.app

/**
 * 근무 구간(근무 시작 ~ 근무 종료)과 "이 측정값을 저장해도 되는지" 판단(2026-11-18, PR #89에서 찾은 문제).
 *
 * 워치는 재부팅 뒤 저장된 하루 시간표를 폰 확인 없이 이어 돌린다. 근무 종료 때 폰의 센서 없는 일정을 못 받았으면
 * 근무가 끝났어도 최대 근무 시작 + 12시간까지 측정하고, 그 값은 다음 연결 때 폰으로 온다. 동의서는 근무 중 수집이라
 * 근무 밖에서 잰 생체 신호는 저장하지 않는다(ACK는 해서 워치가 지우게 한다).
 *
 * - 판단은 **측정 시각**으로 한다. 받은 시각으로 하면 근무 중에 쟀지만 연결이 끊겨 근무 종료 뒤에 도착한 값까지 버린다.
 * - 배터리·착용 같은 기기 상태는 생체 신호가 아니라 거르지 않는다([BIOMETRIC_TYPES]만 거른다).
 * - 수집 기록(회복탄력성 데이터)은 근무 중에만 돌므로(`WorkPhase.collecting`) 이 판단과 겹치지 않는다.
 *
 * 순수 함수라 단위 테스트한다([DutyWindowsTest]).
 */
object DutyWindows {
    /**
     * 워치와 폰의 시계 차이를 감안한 여유(ms). 근무 시작 직전·종료 직후 이만큼은 근무 안으로 본다.
     * 워치 시각은 워치 시계라 폰의 버튼 시각과 몇 초 어긋날 수 있다.
     */
    const val CLOCK_SLACK_MS = 60_000L

    /** 근무 밖이면 저장하지 않는 행 종류(raw_samples.type). 생체 신호와 움직임이다. */
    val BIOMETRIC_TYPES = setOf("hr_device", "ibi", "temperature", "spo2", "ppg_green", "acc")

    /** 근무 구간 하나. [end]가 null이면 아직 근무 중이다. */
    data class Window(val start: Long, val end: Long?)

    /**
     * 근무 기록 [events](기록 순서, (종류, 시각))를 근무 구간으로 바꾼다.
     * - WORK_START가 구간을 열고 WORK_END가 닫는다. 휴게(BREAK_*)는 근무 안이다.
     * - WORK_START_REJECTED(서버가 동의 없음으로 거절)는 바로 앞 근무 시작을 근무로 보지 않으므로 그 구간을 버린다.
     * - 닫히지 않은 채 다시 WORK_START가 오면(기록 누락) 앞 구간을 새 시작 시각에 닫는다.
     */
    fun windows(events: List<Pair<WorkEventType, Long>>): List<Window> {
        val out = mutableListOf<Window>()
        var openStart: Long? = null
        for ((type, at) in events) {
            when (type) {
                WorkEventType.WORK_START -> {
                    openStart?.let { out += Window(it, at) }
                    openStart = at
                }
                WorkEventType.WORK_END -> {
                    openStart?.let { out += Window(it, at) }
                    openStart = null
                }
                WorkEventType.WORK_START_REJECTED -> openStart = null
                WorkEventType.BREAK_START, WorkEventType.BREAK_END -> Unit
            }
        }
        openStart?.let { out += Window(it, null) }
        return out
    }

    /** [measuredAt]에 잰 값이 근무 구간 [windows] 안(앞뒤 [CLOCK_SLACK_MS] 포함)인지. */
    fun onDuty(windows: List<Window>, measuredAt: Long): Boolean =
        windows.any { w ->
            measuredAt >= w.start - CLOCK_SLACK_MS && (w.end == null || measuredAt <= w.end + CLOCK_SLACK_MS)
        }

    /**
     * 저장할 행만 남긴다. 생체 신호 행은 근무 구간 안의 것만, 그 밖의 행(배터리·착용)은 그대로 둔다.
     * 버린 행 수와 함께 돌려준다.
     */
    fun keep(rows: List<VitalsStore.Row>, windows: List<Window>): Pair<List<VitalsStore.Row>, Int> {
        val kept = rows.filter { it.type !in BIOMETRIC_TYPES || onDuty(windows, it.measuredAt) }
        return kept to (rows.size - kept.size)
    }
}
