package com.safeshift.app.analysis

/**
 * 근무 중 1분마다 도는 상시 감시(최소 안전선·맥박 신호 소실, 13단계 연결 4단계).
 *
 * [Monitor.events] 는 하루 전체를 한 번에 본다. 폰은 1분마다 최근 [LOOKBACK_MS]만 읽어 같은 함수로 사건을 찾고([detect]),
 * 이미 기록한 사건과 같은 것은 끝 시각만 고친다([merge]). 하루 전체로 다시 분석할 때(휴식 뒤·근무 종료)의 사건도 같은 규칙으로
 * 합치므로, 사건 하나는 한 번만 기록된다(그래야 5단계에서 한 번만 알린다).
 *
 * 같은 사건인지:
 * - 맥박 신호 소실: 시작 시각(소실 직전 마지막 유효 HR·박동)이 같다. 소실이 보이려면 그 시각이 구간 안에 있어야 하므로 흔들리지 않는다.
 * - 최소 안전선: 시작 시각이 같거나 기록한 구간 [시작, 끝]과 겹친다. 15분보다 길게 이어진 사건은 최근 15분만 보면 앞이 잘려
 *   시작 시각이 늦게 나오기 때문이다. 심박이 기준 아래로 한 번 내려가면 사건이 끝나므로(Monitor), 겹치지 않는 다음 사건은 따로 센다.
 *
 * 최근 15분이면 되는 이유: 최소 안전선은 5분(작업 중, 2026-12-01 10분에서 되돌림)·1분(정지·가벼움) 이어지면 생기고 그 사이 60초 넘게 비면 끊긴다.
 * 맥박 신호 소실은 60~90초. 구간은 근무 시작 기준 1분 경계에서 자른다(1분 요약의 활동 등급이 하루 분석과 같게).
 */
object LiveMonitor {
    const val LOOKBACK_MS = 15 * 60_000L
    private const val MIN = 60_000L

    /** 분석기 시각 [now]에 볼 구간의 시작: [now] − [lookbackMs]를 근무 시작 [shiftStart] 기준 1분 경계로 내린 것(근무 시작 앞은 안 봄). */
    fun sliceStart(shiftStart: Long, now: Long, lookbackMs: Long = LOOKBACK_MS): Long =
        maxOf(shiftStart, floorTo(now - lookbackMs, shiftStart, MIN))

    /**
     * [rows](구간 시작부터 [now] 전까지의 원시 줄)에서 상시 감시 사건을 찾는다. 시간표·1분 요약의 활동 등급은 하루 분석과 같게
     * 근무 시작 [shiftStart]·작업 [workMin]·휴식 [restMin]으로 만든다.
     */
    fun detect(rows: List<RawRow>, shiftStart: Long, now: Long, workMin: Int, restMin: Int, birthYear: Int?,
               cfg: AnalyzerConfig = AnalyzerConfig()): List<MonitorEvent> {
        if (rows.isEmpty() || now <= shiftStart) return emptyList()
        val intervals = Schedule.day(shiftStart, workMin, restMin, now, cfg.schedule)
        val list = rows.filter { it.t < now }
        val sig = DaySignals.of(list, cfg.ibi)
        val minutes = WindowFeatures.compute(list, cfg.ibi, cfg.accel, cfg.window, intervals, birthYear, shiftStart)
        val grades = minutes.associate { it.minute to it.grade }
        return Monitor.events(list, sig, birthYear, grades, intervals, cfg.accel, cfg.monitor)
    }

    // ------------------------------------------------------------ 측정 불량(6단계)

    /** 다시 착용 1분을 볼 때 최근 몇 분까지 보는지. 1분마다 보므로 몇 분이면 되고, 워치 값이 늦게 와도 놓치지 않게 넉넉히 둔다. */
    const val REWEAR_LOOKBACK_MS = 5 * 60_000L

    /** 박동 유효 판정(직전 박동 대비 ±20%)이 하루 분석과 같게 구간 앞에 더 읽는 시간. */
    const val BEAT_MARGIN_MS = 2 * 60_000L

    /** 측정 불량이 [openedAt]에 열려 있을 때 [now]에 읽을 구간의 시작(분석기 시각). */
    fun rewearSliceStart(openedAt: Long, now: Long): Long = maxOf(openedAt, now - REWEAR_LOOKBACK_MS) - BEAT_MARGIN_MS

    /**
     * 측정 불량이 열린 뒤 '다시 차고 1분 동안 유효 IBI 70%'를 채운 시각([MeasurementPoor.rewearTime], 하루 분석과 같은 함수).
     * [rows]는 [rewearSliceStart]부터 지금까지. 아직이면 null.
     */
    fun rewear(rows: List<RawRow>, openedAt: Long, cfg: AnalyzerConfig = AnalyzerConfig()): Long? =
        MeasurementPoor.rewearTime(DaySignals.of(rows, cfg.ibi).beats, openedAt, null, cfg.poor)

    /**
     * 하루 분석의 측정 불량 사건 중 기록할 것. 근무 중에 다시 분석한 결과는 마지막 데이터 시각에 '근무 종료'로 닫는 사건을 붙이는데
     * (근무가 끝난 것이 아님), 그대로 쓰면 휴식마다 측정 불량이 닫히므로 근무 중([ongoing])에는 뺀다.
     */
    fun poorToRecord(events: List<PoorEvent>, ongoing: Boolean): List<PoorEvent> =
        if (ongoing) events.filterNot { it.action == MeasurementPoor.CLOSE && it.why == MeasurementPoor.CLOSE_DAY_END } else events

    /** [a]와 [b]가 같은 사건인지(맨 위 규칙). */
    fun sameIncident(a: MonitorEvent, b: MonitorEvent): Boolean {
        if (a.kind != b.kind) return false
        if (a.start == b.start) return true
        if (a.kind != Monitor.MIN_SAFETY) return false
        val aEnd = a.end ?: a.firedAt
        val bEnd = b.end ?: b.firedAt
        return a.start <= bEnd && b.start <= aEnd
    }

    /** 합친 결과: 새로 생긴 사건과, 끝 시각이 바뀐 기록(바뀌기 전, 바뀐 뒤). */
    class Merge(val added: List<MonitorEvent>, val updated: List<Pair<MonitorEvent, MonitorEvent>>)

    /**
     * 기록 [recorded]에 찾은 사건 [found]를 합친다. 같은 사건이면 처음 기록(시작·발생 시각·규칙)을 지키고 끝만 늦은 쪽으로 고친다
     * (맥박 신호 소실은 끝나지 않았으면 끝이 없음). 같은 사건이 없으면 새로 더한다.
     */
    fun merge(recorded: List<MonitorEvent>, found: List<MonitorEvent>): Merge {
        val cur = recorded.toMutableList()
        for (f in found) {
            val i = cur.indexOfFirst { sameIncident(it, f) }
            if (i < 0) {
                cur.add(f)
                continue
            }
            val old = cur[i]
            val end = when {
                old.end == null -> f.end
                f.end == null -> old.end
                else -> maxOf(old.end, f.end)
            }
            if (end != old.end) cur[i] = old.copy(end = end)
        }
        val updated = recorded.indices.filter { cur[it] != recorded[it] }.map { recorded[it] to cur[it] }
        return Merge(cur.subList(recorded.size, cur.size).toList(), updated)
    }
}
