package com.safeshift.app.analysis

/*
 * 하루 분석 흐름 (Python Analysis/recovery_events.py 의 시간표 모드와 같은 순서).
 *   시간표 → 휴식 목록 → 하루 신호 → 대체 기준선 → 휴식 요약 → 1분 요약 → 상시 감시 → 학습 기간
 *   → 근무일 정보 → IF 주의(전날까지의 기준선) → 개인 기준선 판정 → 측정 불량
 * 근무 종료 뒤 [WorkerAnalyzer.endDay] 가 그날까지의 기록으로 개인 기준선을 다시 학습한다(다음 근무일부터 씀).
 * 아직 수신 서비스·상태 엔진에 연결하지 않았다. Android API 를 쓰지 않아 JVM 단위 테스트로 검사한다.
 */

data class AnalyzerConfig(
    val ibi: IbiSettings = IbiSettings(),
    val windows: WindowsSettings = WindowsSettings(),
    val accel: AccelSettings = AccelSettings(),
    val window: WindowSettings = WindowSettings(),
    val recovery: RecoverySettings = RecoverySettings(),
    // 아래 둘은 앞 설정을 따라간다 (Python 드라이버: BaselineSettings(min_rests=max(learning_rests, 1)), MonitorSettings.from_config(accel)).
    // copy() 는 기본값을 다시 계산하지 않으므로 recovery·accel 을 바꿀 때는 of(…) 로 만든다 (PR #126 리뷰 2번·승인 리뷰 제안)
    val baseline: BaselineSettings = BaselineSettings(minRests = maxOf(recovery.learningRests, 1)),
    val monitor: MonitorSettings = MonitorSettings.from(accel),
    val poor: PoorSettings = PoorSettings(),
    val schedule: ScheduleSettings = ScheduleSettings(),
) {
    companion object {
        /**
         * 설정을 바꿔 만들 때 쓰는 생성 함수. 넘긴 baseline·monitor 의 다른 값은 그대로 두고, 앞 설정을 따라가는 두 값
         * (기준선 최소 휴식 수 = max(학습 기간, 1), 상시 감시 정지 기준 = 가속도 정지·가벼움 경계)은 늘 recovery·accel 로 다시 맞춘다.
         * 예: `AnalyzerConfig.of(recovery = RecoverySettings(learningRests = 6))` → 기준선도 6번에서 생김.
         */
        fun of(
            recovery: RecoverySettings = RecoverySettings(),
            accel: AccelSettings = AccelSettings(),
            baseline: BaselineSettings = BaselineSettings(),
            monitor: MonitorSettings = MonitorSettings(),
            ibi: IbiSettings = IbiSettings(),
            windows: WindowsSettings = WindowsSettings(),
            window: WindowSettings = WindowSettings(),
            poor: PoorSettings = PoorSettings(),
            schedule: ScheduleSettings = ScheduleSettings(),
        ): AnalyzerConfig = AnalyzerConfig(
            ibi, windows, accel, window, recovery,
            baseline.copy(minRests = maxOf(recovery.learningRests, 1)),
            monitor.copy(stillSd = MonitorSettings.from(accel).stillSd),
            poor, schedule,
        )
    }
}

class DayResult(
    val date: String,
    val intervals: List<Interval>,
    val minutes: List<MinuteRow>,
    val events: List<RecoveryEvent>,
    val monitor: List<MonitorEvent>,
    val poor: List<PoorEvent>,
    val info: WorkdayInfo,
    val learnedAfter: Int,
    val alertDay: Boolean,
    val cautions: List<Long>,
    val fallback: Pair<Double, Double>?,
)

object AnomalyDay {
    /**
     * 하루 분석. rows 는 그날 원시 줄(시각 순), shiftEnd 가 있으면 그 전 줄만 쓴다.
     * priorDays: 앞 근무일 정보(대체 기준선용), learnedBefore: 앞까지 쌓인 판정 가능한 휴식 수,
     * baseline: 전날까지로 학습한 개인 기준선(없으면 null), extraAlertDay: SOS 처럼 분석기 밖의 상시 감시 알림이 난 날.
     */
    fun run(
        rowsAll: List<RawRow>,
        shiftStart: Long,
        shiftEnd: Long?,
        workMin: Int,
        restMin: Int,
        birthYear: Int?,
        priorDays: List<WorkdayInfo> = emptyList(),
        learnedBefore: Int = 0,
        baseline: PersonalBaseline? = null,
        extraAlertDay: Boolean = false,
        cfg: AnalyzerConfig = AnalyzerConfig(),
    ): DayResult {
        val date = WallClock.date(shiftStart)
        val intervals = Schedule.day(shiftStart, workMin, restMin, shiftEnd, cfg.schedule)
        val list = if (shiftEnd != null) rowsAll.filter { it.t < shiftEnd } else rowsAll
        val rows = Rows(list)
        val rests = Recovery.restsFromSchedule(intervals)
        val sig = DaySignals.of(list, cfg.ibi)
        val fallback = Baseline.startBaselineFallback(priorDays, cfg.baseline)
        val acc10 = accStdBins(list, cfg.accel.binS, cfg.accel.minSamples)   // 휴식 요약·상시 감시가 같이 씀
        var ev = Recovery.events(rows, rests, intervals, cfg.ibi, cfg.windows, birthYear, null, cfg.recovery, sig, cfg.accel,
            fallback = fallback, acc10 = acc10)
        val minutes = WindowFeatures.compute(list, cfg.ibi, cfg.accel, cfg.window, intervals, birthYear, shiftStart)
        val grades = minutes.associate { it.minute to it.grade }
        val mon = Monitor.events(list, sig, birthYear, grades, intervals, cfg.accel, cfg.monitor, acc10)
        val alertDay = mon.isNotEmpty() || extraAlertDay
        val (learnedEv, learned) = Recovery.applyLearning(ev, learnedBefore, cfg.recovery, alertDay)
        ev = learnedEv
        val info = Recovery.workdayInfo(intervals, ev, sig, cfg.ibi, cfg.recovery, cfg.windows)

        var dayHr = info.baselineHr
        var substituted = false
        if (dayHr.isNaN() && fallback != null) {
            dayHr = fallback.first
            substituted = !fallback.first.isNaN()
        }
        for (m in minutes) {
            m.date = date
            m.dayBaselineHr = dayHr
            m.dayBaselineFallback = substituted
        }
        val cautions = if (baseline != null) Baseline.ifCautions(minutes, baseline, cfg.baseline) else emptyList()
        val (_, dropped) = Baseline.placeCautions(ev, cautions, info.lunchStart)
        info.ifCautionDropped = Baseline.formatDropped(dropped)
        ev = Baseline.judgePersonal(Baseline.markNextRest(ev, cautions, info.lunchStart), baseline, cfg.recovery, cfg.baseline)
        val poor = MeasurementPoor.events(ev, sig.beats, list.lastOrNull()?.t, cfg.poor)
        Recovery.countVerdicts(info, ev)
        for (e in ev) e.date = date
        return DayResult(date, intervals, minutes, ev, mon, poor, info, learned, alertDay, cautions, fallback)
    }
}

/**
 * 작업자 한 명의 날짜별 기록을 들고 날마다 [AnomalyDay.run] 을 부르고, 근무 종료 뒤 개인 기준선을 다시 학습한다
 * (recovery_events.py 의 작업자별 상태와 같음). 폰에서는 이 상태를 내부 DB 에 둔다.
 */
class WorkerAnalyzer(val birthYear: Int?, val cfg: AnalyzerConfig = AnalyzerConfig()) {
    val history = ArrayList<RecoveryEvent>()
    val minutes = ArrayList<MinuteRow>()
    val workDays = ArrayList<String>()
    val dayInfos = ArrayList<WorkdayInfo>()
    val alertDays = LinkedHashSet<String>()
    var learned = 0
        private set
    var baseline: PersonalBaseline? = null
        private set

    fun runDay(rows: List<RawRow>, shiftStart: Long, shiftEnd: Long?, workMin: Int, restMin: Int, extraAlertDay: Boolean = false): DayResult {
        val r = AnomalyDay.run(rows, shiftStart, shiftEnd, workMin, restMin, birthYear, dayInfos, learned, baseline, extraAlertDay, cfg)
        learned = r.learnedAfter
        if (r.alertDay) alertDays.add(r.date)
        dayInfos.add(r.info)
        history.addAll(r.events)
        workDays.add(r.date)
        minutes.addAll(r.minutes)
        val keep = Baseline.windowDays(workDays, cfg.baseline)
        minutes.removeAll { it.date !in keep }
        // 근무 종료 뒤 학습: 학습 기간이 찼으면 오늘까지의 기록으로 개인 기준선을 다시 만든다 (못 만들면 지금 것 유지)
        if (learned >= cfg.recovery.learningRests && history.isNotEmpty()) {
            Baseline.learn(history, workDays, minutes, alertDays, cfg.baseline)?.let { baseline = it }
        }
        return r
    }
}
