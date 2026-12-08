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
            monitor.copy(stillSd = MonitorSettings.from(accel).stillSd, binS = accel.binS),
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
     * forgiven: 찾은 상시 감시 사건 중 '알림 난 근무'로 세지 않을 것(폰: 작업자가 취소한 맥박 신호 소실, 2026-12-01).
     * 기본값은 모두 셈이라 Python 과 같다.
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
        forgiven: (MonitorEvent) -> Boolean = { false },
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
        val alertDay = mon.any { !forgiven(it) } || extraAlertDay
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
 * (recovery_events.py 의 작업자별 상태와 같음). 폰에서는 이 상태를 내부 DB(`analysis.db`)에 두고 [restore] 로 되살린다.
 *
 * 폰에서는 근무 중 휴식 창이 끝날 때마다 [preview] 로 그날을 처음부터 다시 분석하고(상태는 그대로), 근무가 끝나면
 * 마지막 결과를 [commit] 한다. 하루를 여러 번 분석해도 이력이 한 번만 쌓이게 하려는 것이다. [runDay] = preview + commit.
 */
class WorkerAnalyzer(val birthYear: Int?, val cfg: AnalyzerConfig = AnalyzerConfig()) {
    val history = ArrayList<RecoveryEvent>()
    val minutes = ArrayList<MinuteRow>()
    val workDays = ArrayList<String>()
    val dayInfos = ArrayList<WorkdayInfo>()
    /** 상시 감시 알림이 난 근무의 날짜(기록·비교용). 학습에서 빼는 것은 [alertShifts] 로 근무 단위다. */
    val alertDays = LinkedHashSet<String>()

    /**
     * 상시 감시 알림이 난 근무의 표시. 근무 표시는 [add] 순번(0부터)이고, 휴식·1분 요약의 `shift` 에 붙인다. 학습 기간 셈
     * ([Recovery.applyLearning])이 근무 단위라 기준선 학습도 근무 단위로 뺀다(2026-11-27: 날짜로 빼면 같은 날 다른 근무의 정상
     * 휴식까지 빠져 셈은 12인데 기준선이 안 생김, SM-F711N 11-26). 하루 한 근무면 날짜로 뺄 때와 같다.
     */
    val alertShifts = LinkedHashSet<String>()
    var learned = 0
        private set
    var baseline: PersonalBaseline? = null
        private set

    /** 지금 기준선을 학습한 근무일의 [workDays] 순번. 기준선이 없으면 null. */
    var baselineDay: Int? = null
        private set

    /** [restore] 에서 저장한 기준선을 다시 학습하지 못했는지(기록이 빠짐). 다음 근무 종료 때 다시 학습한다. */
    var baselineLost: Boolean = false
        private set

    /**
     * [restore] 가 저장된 기준선 없이 되살렸는데 학습 기간이 차 있어 마지막 근무까지로 기준선을 새로 만들었는지. 부르는 쪽
     * ([AnalysisStore.load])이 이 기준선을 저장해 다음 되살리기도 같은 날에서 학습하게 한다.
     */
    var learnedOnRestore: Boolean = false
        private set

    fun runDay(rows: List<RawRow>, shiftStart: Long, shiftEnd: Long?, workMin: Int, restMin: Int, extraAlertDay: Boolean = false): DayResult =
        preview(rows, shiftStart, shiftEnd, workMin, restMin, extraAlertDay).also { commit(it) }

    /** 지금까지 확정한 상태로 하루를 분석만 한다. 상태는 바꾸지 않는다. */
    fun preview(rows: List<RawRow>, shiftStart: Long, shiftEnd: Long?, workMin: Int, restMin: Int, extraAlertDay: Boolean = false,
                forgiven: (MonitorEvent) -> Boolean = { false }): DayResult =
        AnomalyDay.run(rows, shiftStart, shiftEnd, workMin, restMin, birthYear, dayInfos, learned, baseline, extraAlertDay, cfg, forgiven)

    /**
     * 근무 종료 뒤 하루 결과 [r] 을 이력에 넣고, 학습 기간이 찼으면 오늘까지의 기록으로 개인 기준선을 다시 만든다
     * (못 만들면 지금 것 유지). 새 기준선을 만들었으면 true. [r] 은 이 분석기의 [preview] 결과여야 한다.
     * [events] 는 폰에서 알림 결과(워치 취소 등)를 반영한 휴식 요약이다([AnalysisRecords.applyMarks]). 없으면 분석기 값 그대로.
     */
    fun commit(r: DayResult, events: List<RecoveryEvent> = r.events): Boolean {
        add(r.date, r.info, events, r.minutes, r.alertDay, r.learnedAfter)
        if (learned >= cfg.recovery.learningRests && history.isNotEmpty()) {
            learnNow()?.let {
                baseline = it
                baselineDay = workDays.size - 1
                return true
            }
        }
        return false
    }

    /**
     * 학습 기간은 찼는데([learned] ≥ 학습 휴식 수) 개인 기준선이 없을 때, 지금 이력으로 기준선 학습에 쓸 휴식 수와
     * 뺀 이유별 개수([Baseline.trainingRests]). 기록에 남겨 왜 기준선을 못 만들었는지 볼 때 쓴다. 해당하지 않으면 null.
     */
    fun baselineSkipReason(): String? {
        if (baseline != null || learned < cfg.recovery.learningRests) return null
        val (tr, excluded) = Baseline.trainingRests(history, workDays, st = cfg.baseline, alertShifts = alertShifts)
        return "training ${tr.size}/${cfg.baseline.minRests}, excluded $excluded, history ${history.size} rests in ${workDays.size} shifts" +
            (if (alertShifts.isEmpty()) "" else ", alert shifts ${alertShifts.size}")
    }

    /** 지금 이력으로 개인 기준선을 학습한다(상시 감시 알림은 근무 단위로 뺌). 학습 휴식이 모자라면 null. */
    private fun learnNow(): PersonalBaseline? =
        Baseline.learn(history, workDays, minutes, st = cfg.baseline, alertShifts = alertShifts)

    private fun add(date: String, info: WorkdayInfo, events: List<RecoveryEvent>, dayMinutes: List<MinuteRow>, alertDay: Boolean, learnedAfter: Int) {
        val shift = workDays.size.toString()
        learned = learnedAfter
        if (alertDay) {
            alertDays.add(date)
            alertShifts.add(shift)
        }
        dayInfos.add(info)
        for (e in events) e.shift = shift
        for (m in dayMinutes) m.shift = shift
        history.addAll(events)
        workDays.add(date)
        minutes.addAll(dayMinutes)
        val keep = Baseline.windowDays(workDays, cfg.baseline)
        minutes.removeAll { it.date !in keep }
    }

    /**
     * 내부 DB 에 남길 1분 요약의 근무일: 지금 학습 창과, 지금 기준선을 학습한 날의 학습 창. 마지막 학습이 실패해 앞 기준선을
     * 계속 쓰면 그 기준선을 [restore] 에서 다시 학습할 1분 요약이 있어야 해서 둘 다 남긴다.
     */
    fun minuteDatesToKeep(): Set<String> {
        val now = Baseline.windowDays(workDays, cfg.baseline)
        val day = baselineDay ?: return now
        return now + Baseline.windowDays(workDays.subList(0, day + 1), cfg.baseline)
    }

    companion object {
        /**
         * 내부 DB 에 남긴 확정 근무일 [days](근무 시작 순, 휴식은 휴식 번호 순, 1분 요약은 시각 순)로 분석기를 되살린다.
         * [commit] 을 날마다 다시 하는 것과 같은 순서로 쌓되, 기준선은 [baselineDayIndex] 번째 날에서 한 번만 학습한다.
         * 학습은 같은 입력이면 같은 결과(IF 시드 고정)라 트리를 저장하지 않아도 같은 기준선이 나온다.
         * 저장한 기록이 빠져 다시 학습하지 못하면 기준선 없이 되살린다(예외로 멈추면 상시 감시까지 멈추므로, PR #132 리뷰 1).
         * 그때는 [baselineLost] 가 참이다.
         * 저장된 기준선이 없는데 학습 기간이 차 있으면(근무 확정 때 학습 휴식이 모자랐던 경우) 마지막 근무까지로 한 번 더
         * 학습한다. 판정 규칙이 바뀌어 예전 기록으로 기준선이 생길 수 있을 때 다음 근무 종료까지 기다리지 않게 하려는 것이다
         * (2026-11-27 근무 단위 알림 제외). 만들면 [learnedOnRestore] 가 참이다.
         */
        fun restore(birthYear: Int?, cfg: AnalyzerConfig, days: List<SavedDay>, baselineDayIndex: Int?): WorkerAnalyzer {
            val wa = WorkerAnalyzer(birthYear, cfg)
            for ((i, d) in days.withIndex()) {
                wa.add(d.record.date, d.record.info, d.events, d.minutes, d.record.alertDay, d.record.learnedAfter)
                if (i == baselineDayIndex) {
                    val bl = wa.learnNow()
                    if (bl == null) {
                        wa.baselineLost = true
                    } else {
                        wa.baseline = bl
                        wa.baselineDay = i
                    }
                }
            }
            if (baselineDayIndex == null && days.isNotEmpty() && wa.learned >= cfg.recovery.learningRests && wa.history.isNotEmpty()) {
                wa.learnNow()?.let {
                    wa.baseline = it
                    wa.baselineDay = days.size - 1
                    wa.learnedOnRestore = true
                }
            }
            return wa
        }
    }
}
