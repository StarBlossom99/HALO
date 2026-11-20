package com.safeshift.app

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.safeshift.app.analysis.AnalysisRecords
import com.safeshift.app.analysis.DayResult
import com.safeshift.app.analysis.LiveMonitor
import com.safeshift.app.analysis.MonitorEvent
import com.safeshift.app.analysis.RawRow
import com.safeshift.app.analysis.WallClock
import com.safeshift.app.analysis.WorkdayRecord
import com.safeshift.app.analysis.WorkerAnalyzer

/**
 * 13단계 분석기 실행기(연결 3단계). [WatchService]가 도는 동안 자기 스레드에서 1분마다([TICK_MS]) 아래를 한다.
 *
 * 1. 근무를 시작했으면 `analysis.db`에 빈 근무 행을 만든다([AnalysisStore.startDay]).
 * 2. 근무 중에는 휴식 창이 끝날 때마다([AnalysisRules.dueRests]) 근무 시작부터 지금까지의 원시값으로 그날을 처음부터 다시 분석해
 *    `OPEN`으로 덮어쓴다(분석기 상태는 그대로). 지금 시각까지만 분석하므로 진행 중인 휴식 후반 값(휴식 끝 심박 등)은 잠정이다.
 * 3. 근무가 끝나면([AnalysisRules.ending]) 근무 끝까지 다시 분석해 확정하고(`COMMITTED`), 학습 기간이 찼으면 개인 기준선을
 *    다시 학습한다. 앱이 죽어 놓친 근무도 다음에 켜질 때 원시값(3일 보관)으로 확정한다.
 *
 * 4. 근무 중에는 1분마다 최근 15분으로 상시 감시(최소 안전선·맥박 신호 소실)를 돌려 `monitor_events`에 사건을 한 번씩 남긴다
 *    ([LiveMonitor]). 2·3의 하루 전체 결과도 같은 규칙으로 합친다.
 *
 * 아직 알림은 내지 않는다(상태 엔진 연결은 5단계). 근무 시작·종료 때 [StatusEngine]이 [poke]로 깨운다.
 * 분석기 상태([WorkerAnalyzer])는 계정마다 DB에서 되살리고, 확정에 실패하면 버렸다가 다시 되살린다(메모리와 DB가 어긋나지 않게).
 * 기록([VitalsLog])에는 생체 값을 적지 않고 줄 수·판정 수·걸린 시간·메모리만 적는다.
 */
object AnalysisRunner {
    private const val TAG = "AnalysisRunner"

    // 판단 주기. 휴식 창 끝 + 2분 여유를 1분 안에 따라간다.
    private const val TICK_MS = 60_000L

    // 분석기가 가정하는 점심(근무 시작 4시간 뒤부터 1시간, 분석기 ScheduleSettings 기본값).
    private const val LUNCH_START_MIN = 240
    private const val LUNCH_MIN = 60

    private val thread = HandlerThread("analyzer").apply { start() }
    private val handler = Handler(thread.looper)
    private lateinit var appContext: Context

    // 아래는 이 객체의 스레드에서만 쓴다.
    private var running = false
    private var loaded: Loaded? = null

    // 근무(시작 epoch ms)마다 마지막으로 분석한 때 끝나 있던 휴식 수.
    private val previewed = HashMap<Long, Int>()

    // 마지막 1분 상시 감시의 원시 줄 수와 걸린 시간(다시 분석할 때 기록에 함께 적는다).
    private var lastLive = ""

    // 디버그 입구(DEBUG_ANALYZE mode=now)로 휴식 시각과 상관없이 다음 판단에서 한 번 분석한다.
    private var forcePreview = false
    private var debugTriggerRegistered = false

    private class Loaded(val userId: Long, val birthYear: Int?, val analyzer: WorkerAnalyzer)

    private val tick = object : Runnable {
        override fun run() {
            // 하나가 실패해도 다음 주기가 예약되도록 먼저 예약한다(StatusEngine과 같은 이유).
            handler.postDelayed(this, TICK_MS)
            step()
        }
    }

    /** 분석을 시작한다. 여러 번 불러도 한 번만 돈다. */
    fun start(context: Context) {
        appContext = context.applicationContext
        registerDebugTrigger(appContext)
        handler.post {
            if (running) return@post
            running = true
            tick.run()
        }
    }

    /** 멈추고 메모리의 분석기를 버린다. */
    fun stop() {
        handler.post {
            running = false
            handler.removeCallbacks(tick)
            loaded = null
            previewed.clear()
        }
    }

    /** 근무 시작·종료 직후 바로 한 번 판단한다. 돌고 있지 않으면 아무것도 하지 않는다. */
    fun poke() {
        handler.post { if (running) step() }
    }

    private fun step() {
        try {
            stepNow()
        } catch (e: OutOfMemoryError) {
            // 하루치 원시값을 올리다 메모리가 모자라면 이번 분석만 건너뛴다. 같은 프로세스의 상태 엔진(SOS·알림)이 죽지 않게 삼킨다.
            loaded = null
            Log.e(TAG, "analysis out of memory", e)
            VitalsLog.write(appContext, "analysis skipped: out of memory")
        } catch (e: Exception) {
            Log.w(TAG, "analysis step failed", e)
            VitalsLog.write(appContext, "analysis failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun stepNow() {
        if (!running) return
        val userId = AuthSession.get(appContext).current()?.takeIf { it.role == WatchService.WORKER_ROLE }?.userId
        if (userId == null) {
            loaded = null
            return
        }
        val birthYear = WorkerSession.birthYearOf(appContext, userId)
        val analyzer = loaded?.takeIf { it.userId == userId && it.birthYear == birthYear }?.analyzer ?: load(userId, birthYear)
        val now = System.currentTimeMillis()

        // 지금 진행 중인 이 계정의 근무. 시간표는 계정을 가리지 않으므로 마지막 근무 시작과 맞는지 본다.
        val active = ShiftSchedule.active(appContext)?.takeIf {
            StatusEngine.phase.onDuty && StatusStore.lastWorkStartAt(appContext, userId) == it.startMs
        }
        if (active != null) {
            val p = active.params
            val record = WorkdayRecord.started(WallClock.fromEpoch(active.startMs), p.workMinutes, p.breakMinutes,
                analyzer.learned, AnalysisRecords.baselineVersion(analyzer.baseline))
            if (p.lunchStartMinutes != LUNCH_START_MIN || p.lunchMinutes != LUNCH_MIN) {
                Log.w(TAG, "lunch ${p.lunchStartMinutes}+${p.lunchMinutes} differs from analyzer $LUNCH_START_MIN+$LUNCH_MIN")
            }
            AnalysisStore.startDay(appContext, userId, record, active.startMs, now)
        }

        val events = StatusStore.recentWorkEvents(appContext, userId, WORK_EVENT_LOOKBACK)
        // 분석기 이력은 근무 순서대로 쌓아야 하므로 앞 근무가 확정을 기다리면 뒤 근무는 다음 주기로 미룬다.
        for (open in AnalysisStore.openDays(appContext, userId)) {
            val isActive = active?.startMs == open.startEpoch
            when (val ending = AnalysisRules.ending(open.startEpoch, events, isActive, now)) {
                AnalysisRules.Ending.Ongoing -> if (isActive) {
                    previewIfDue(userId, analyzer, open, now)
                    monitorNow(userId, analyzer, open, now)
                }
                AnalysisRules.Ending.Rejected -> {
                    AnalysisStore.discardDay(appContext, userId, open.record.shiftStart)
                    previewed.remove(open.startEpoch)
                    VitalsLog.write(appContext, "analysis discarded rejected shift ${WallClock.iso(open.record.shiftStart)}")
                }
                is AnalysisRules.Ending.Ended -> {
                    if (ending.endEpoch <= open.startEpoch) {
                        AnalysisStore.discardDay(appContext, userId, open.record.shiftStart)
                        previewed.remove(open.startEpoch)
                        continue
                    }
                    if (now < ending.endEpoch + AnalysisRules.DATA_DELAY_MS) break
                    commit(userId, analyzer, open, ending.endEpoch, now)
                }
            }
        }
    }

    private fun load(userId: Long, birthYear: Int?): WorkerAnalyzer {
        val t0 = System.nanoTime()
        val analyzer = AnalysisStore.load(appContext, userId, birthYear)
        loaded = Loaded(userId, birthYear, analyzer)
        previewed.clear()
        VitalsLog.write(appContext, "analysis loaded ${analyzer.workDays.size} days, learned ${analyzer.learned}, " +
            "baseline ${AnalysisRecords.baselineVersion(analyzer.baseline)}, birthYear ${if (birthYear == null) "none" else "set"}, " +
            "${(System.nanoTime() - t0) / 1_000_000}ms")
        return analyzer
    }

    /** 근무 중: 새로 끝난 휴식이 있으면 지금까지로 그날을 다시 분석해 `OPEN`으로 남긴다. */
    private fun previewIfDue(userId: Long, analyzer: WorkerAnalyzer, open: AnalysisStore.OpenDay, now: Long) {
        val rec = open.record
        val due = AnalysisRules.dueRests(rec.shiftStart, rec.workMin, rec.restMin, WallClock.fromEpoch(now))
        if (!forcePreview && (due == 0 || previewed[open.startEpoch] == due)) return
        forcePreview = false
        val end = minOf(now, open.startEpoch + AnalysisRules.MAX_SHIFT_MS)
        val r = analyze("preview", analyzer, open, end)
        val record = WorkdayRecord.of(r, rec.shiftStart, null, rec.workMin, rec.restMin, false,
            analyzer.learned, AnalysisRecords.baselineVersion(analyzer.baseline))
        AnalysisStore.saveOpenDay(appContext, userId, record, open.startEpoch, r.events, now)
        recordMonitor(userId, rec.shiftStart, r.monitor, "preview", now)
        previewed[open.startEpoch] = due
    }

    /** 근무 중 1분마다: 최근 15분(근무 시작 기준 1분 경계부터)으로 상시 감시 사건을 찾아 기록에 합친다. */
    private fun monitorNow(userId: Long, analyzer: WorkerAnalyzer, open: AnalysisStore.OpenDay, now: Long) {
        val rec = open.record
        val endEpoch = minOf(now, open.startEpoch + AnalysisRules.MAX_SHIFT_MS)
        val endWall = WallClock.fromEpoch(endEpoch)
        if (endWall <= rec.shiftStart) return
        val sliceEpoch = open.startEpoch + (LiveMonitor.sliceStart(rec.shiftStart, endWall) - rec.shiftStart)
        val t0 = System.nanoTime()
        val rows = VitalsStore.analysisRows(appContext, sliceEpoch, endEpoch)
        val found = LiveMonitor.detect(rows, rec.shiftStart, endWall, rec.workMin, rec.restMin, analyzer.birthYear)
        lastLive = "live monitor rows ${rows.size} ${(System.nanoTime() - t0) / 1_000_000}ms"
        recordMonitor(userId, rec.shiftStart, found, "live", now)
    }

    /** 찾은 상시 감시 사건 [found]를 근무 [shiftStart]의 기록에 합친다. 새 사건은 종류·규칙·시각만 기록에 적는다(생체 값은 적지 않음). */
    private fun recordMonitor(userId: Long, shiftStart: Long, found: List<MonitorEvent>, source: String, now: Long) {
        if (found.isEmpty()) return
        val merge = LiveMonitor.merge(AnalysisStore.monitorEvents(appContext, userId, shiftStart), found)
        AnalysisStore.saveMonitor(appContext, userId, shiftStart, merge, now)
        for (e in merge.added) {
            VitalsLog.write(appContext, "analysis monitor new ${e.kind}/${e.rule} start ${WallClock.iso(e.start)} " +
                "fired ${WallClock.iso(e.firedAt)} ($source)")
        }
    }

    /**
     * 근무 종료 뒤: 근무 끝까지 다시 분석해 확정하고 학습한다. 상태 엔진이 적은 알림 결과(5단계)를 덮은 휴식 요약을 이력에 넣는다.
     * SOS 같은 분석기 밖 상시 감시 알림이 난 날(학습에서 뺌)은 5단계에서 넣는다.
     */
    private fun commit(userId: Long, analyzer: WorkerAnalyzer, open: AnalysisStore.OpenDay, endEpoch: Long, now: Long) {
        val rec = open.record
        val r = analyze("commit", analyzer, open, endEpoch)
        val events = AnalysisRecords.applyMarks(r.events, AnalysisStore.alertMarks(appContext, userId, rec.shiftStart))
        val learnedBefore = analyzer.learned
        val version = AnalysisRecords.baselineVersion(analyzer.baseline)
        val learned = analyzer.commit(r, events)
        val record = WorkdayRecord.of(r, rec.shiftStart, WallClock.fromEpoch(endEpoch), rec.workMin, rec.restMin, false, learnedBefore, version)
        try {
            AnalysisStore.commitDay(appContext, userId, record, open.startEpoch, events, r.minutes,
                if (learned) analyzer.baseline else null, analyzer.minuteDatesToKeep(), now)
        } catch (e: Exception) {
            // 메모리의 분석기가 DB보다 앞서 나갔다. 버리고 다음 주기에 DB에서 되살린다.
            loaded = null
            throw e
        }
        recordMonitor(userId, rec.shiftStart, r.monitor, "commit", now)
        previewed.remove(open.startEpoch)
        VitalsLog.write(appContext, "analysis committed ${WallClock.iso(rec.shiftStart)}: learned $learnedBefore -> ${analyzer.learned}" +
            (if (learned) ", new baseline ${AnalysisRecords.baselineVersion(analyzer.baseline)}" else ""))
    }

    /** 근무 시작부터 [endEpoch]까지 원시값을 읽어 그날을 분석한다. 상태는 바꾸지 않는다. */
    private fun analyze(kind: String, analyzer: WorkerAnalyzer, open: AnalysisStore.OpenDay, endEpoch: Long): DayResult {
        val rec = open.record
        val t0 = System.nanoTime()
        val rows = VitalsStore.analysisRows(appContext, open.startEpoch, endEpoch)
        val t1 = System.nanoTime()
        val r = analyzer.preview(rows, rec.shiftStart, WallClock.fromEpoch(endEpoch), rec.workMin, rec.restMin)
        val t2 = System.nanoTime()
        val rt = Runtime.getRuntime()
        val verdicts = r.events.groupingBy { it.verdict.ifEmpty { "-" } }.eachCount()
        VitalsLog.write(appContext, "analysis $kind ${WallClock.iso(rec.shiftStart)} to ${WallClock.iso(WallClock.fromEpoch(endEpoch))}: " +
            "rows ${rows.size}, rests ${r.events.size} $verdicts, monitor ${r.monitor.size}, minutes ${r.minutes.size}, " +
            "read ${(t1 - t0) / 1_000_000}ms, analyze ${(t2 - t1) / 1_000_000}ms, " +
            "heap ${(rt.totalMemory() - rt.freeMemory()) / 1_048_576}/${rt.maxMemory() / 1_048_576}MB, last $lastLive")
        return r
    }

    // ------------------------------------------------------------ 디버그 입구 (debug 빌드만)

    private const val ACTION_DEBUG_ANALYZE = "com.safeshift.app.DEBUG_ANALYZE"

    /**
     * 실기기 시험용 adb 입구. 앱이 debuggable(debug 빌드)일 때만 등록하므로 release 빌드에는 없다(WatchAlerts 와 같음).
     * - `mode=now`: 진행 중인 근무를 휴식 시각과 상관없이 바로 다시 분석해 `OPEN`으로 남긴다.
     *   adb shell am broadcast -a com.safeshift.app.DEBUG_ANALYZE --es mode now
     * - `mode=bench`: [benchRows] 의 9시간 합성 원시값으로 하루 분석의 걸린 시간·힙을 잰다(저장하지 않음).
     *   adb shell am broadcast -a com.safeshift.app.DEBUG_ANALYZE --es mode bench --ei hours 9
     */
    private fun registerDebugTrigger(app: Context) {
        val debuggable = (app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable || debugTriggerRegistered) return
        debugTriggerRegistered = true
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, intent: android.content.Intent) {
                when (intent.getStringExtra("mode")) {
                    "bench" -> {
                        val hours = intent.getIntExtra("hours", 9)
                        handler.post { runBench(hours) }
                    }
                    else -> handler.post {
                        forcePreview = true
                        if (running) step()
                    }
                }
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(
            app, receiver, android.content.IntentFilter(ACTION_DEBUG_ANALYZE), androidx.core.content.ContextCompat.RECEIVER_EXPORTED,
        )
    }

    private fun usedMb(gc: Boolean): Long {
        val rt = Runtime.getRuntime()
        if (gc) repeat(2) { System.gc(); Thread.sleep(100) }
        return (rt.totalMemory() - rt.freeMemory()) / 1_048_576
    }

    private fun runBench(hours: Int) {
        try {
            val base = usedMb(true)
            val t0 = System.nanoTime()
            val start = WallClock.parse("2026-11-23T08:00:00.000")
            val rows = benchRows(start, hours)
            val t1 = System.nanoTime()
            val held = usedMb(true)
            val r = WorkerAnalyzer(1995).preview(rows, start, start + hours * 3_600_000L, 50, 10)
            val t2 = System.nanoTime()
            val after = usedMb(false)
            val line = "analysis bench ${hours}h: rows ${rows.size}, build ${(t1 - t0) / 1_000_000}ms, analyze ${(t2 - t1) / 1_000_000}ms, " +
                "rests ${r.events.size}, minutes ${r.minutes.size}, heap base ${base}MB, rows held +${held - base}MB, " +
                "after analyze ${after}MB, max ${Runtime.getRuntime().maxMemory() / 1_048_576}MB"
            Log.i(TAG, line)
            VitalsLog.write(appContext, line)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "bench out of memory", e)
            VitalsLog.write(appContext, "analysis bench ${hours}h: out of memory")
        }
    }

    /**
     * 실기기 측정용 합성 원시값: 가속도 25Hz 계속(작업 중 걷기·들기 흉내, 휴식 창에는 거의 정지), PPG 25Hz 는 휴식 창과
     * 시작 기준선에서만(가속도와 20ms 어긋나 다른 줄), HR 1Hz 와 그 1초의 IBI. 새 앱이 9시간에 저장하는 양과 비슷하게 만든다.
     */
    private fun benchRows(start: Long, hours: Int): List<RawRow> {
        val rnd = kotlin.random.Random(1)
        val end = start + hours * 3_600_000L
        val rests = com.safeshift.app.analysis.Schedule.day(start, 50, 10, end)
            .filter { it.segment == com.safeshift.app.analysis.Segment.REST_WINDOW || it.segment == com.safeshift.app.analysis.Segment.BASELINE }
        fun inRest(t: Long) = rests.any { t >= it.start && t < it.end }
        val out = ArrayList<RawRow>(hours * 3600 * 52)
        var t = start
        while (t < end) {
            val rest = inRest(t)
            val sec = (t - start) / 1000
            val amp = if (rest) 20.0 else if ((sec / 30) % 2 == 0L) 600.0 else 150.0
            val hr = if (rest) 75.0 + 10 * rnd.nextDouble() else 110.0 + 20 * rnd.nextDouble()
            if (t % 1000 == 0L) {
                val ibi = 60_000.0 / hr
                out.add(RawRow(t, 100 + amp * rnd.nextDouble(), 200 + amp * rnd.nextDouble(), 4000 + amp * rnd.nextDouble(),
                    hr = hr, hrStatus = 1.0, ibiList = "%.0f".format(ibi), ibiStatusList = "0"))
            } else {
                out.add(RawRow(t, 100 + amp * rnd.nextDouble(), 200 + amp * rnd.nextDouble(), 4000 + amp * rnd.nextDouble()))
            }
            if (rest) out.add(RawRow(t + 20, ppgGreen = 1_000_000 + 5_000 * rnd.nextDouble(), ppgGreenStatus = 0.0))
            t += 40
        }
        return out
    }

    // 근무 끝을 찾을 때 읽는 최근 근무 기록 수. 원시값 보관(3일) 동안의 근무 기록이 들어가는 양이다(하루 수십 개).
    private const val WORK_EVENT_LOOKBACK = 300
}
