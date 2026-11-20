package com.safeshift.app

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.safeshift.app.analysis.AnalysisRecords
import com.safeshift.app.analysis.DayResult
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
 * 아직 알림은 내지 않는다(상시 감시·상태 엔진 연결은 4·5단계). 근무 시작·종료 때 [StatusEngine]이 [poke]로 깨운다.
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
                AnalysisRules.Ending.Ongoing -> if (isActive) previewIfDue(userId, analyzer, open, now)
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
        if (due == 0 || previewed[open.startEpoch] == due) return
        val end = minOf(now, open.startEpoch + AnalysisRules.MAX_SHIFT_MS)
        val r = analyze("preview", analyzer, open, end)
        val record = WorkdayRecord.of(r, rec.shiftStart, null, rec.workMin, rec.restMin, false,
            analyzer.learned, AnalysisRecords.baselineVersion(analyzer.baseline))
        AnalysisStore.saveOpenDay(appContext, userId, record, open.startEpoch, r.events, now)
        previewed[open.startEpoch] = due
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
            "heap ${(rt.totalMemory() - rt.freeMemory()) / 1_048_576}/${rt.maxMemory() / 1_048_576}MB")
        return r
    }

    // 근무 끝을 찾을 때 읽는 최근 근무 기록 수. 원시값 보관(3일) 동안의 근무 기록이 들어가는 양이다(하루 수십 개).
    private const val WORK_EVENT_LOOKBACK = 300
}
