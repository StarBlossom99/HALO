package com.safeshift.app

import android.content.Context
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.safeshift.app.analysis.AnalysisRecords
import com.safeshift.app.analysis.AnalyzerConfig
import com.safeshift.app.analysis.Baseline
import com.safeshift.app.analysis.DayResult
import com.safeshift.app.analysis.LiveMonitor
import com.safeshift.app.analysis.MeasurementPoor
import com.safeshift.app.analysis.Monitor
import com.safeshift.app.analysis.MonitorEvent
import com.safeshift.app.analysis.PoorEvent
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
 * 5. 근무 중에는 1분마다 아직 알리지 않은 회복 판정 후보(학습 기간 뒤 '후보')와 상시 감시 사건을 생긴 순서대로 하나씩
 *    [StatusEngine.raiseAnomalyCandidate](워치 10초 취소 → 관리자)에 올리고 결과를 남긴다([AnalysisRules.planAlerts]).
 *    확정할 때는 작업자가 취소한 휴식을 '취소'로 반영하고, SOS를 누른 근무는 학습에서 뺀다.
 * 6. 측정 불량(판정 휴식 3번 연속 품질 보류): 2·3의 분석 결과에서 새로 생긴 착용 안내(2번째)·열림(3번째)·닫힘(판정 휴식 품질 통과)을
 *    처리하고(폰 알림, `MEASUREMENT_POOR` 사유), 열려 있는 동안 1분마다 '다시 차고 1분 동안 유효 IBI 70%'를 보면 닫는다.
 *
 * 근무 시작·종료 때 [StatusEngine]이 [poke]로 깨운다.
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

    // 근무(시작 epoch ms)마다 1분 상시 감시가 다음 분에 넘길 맥박 소실 셈 시작과 그때 본 구간 끝(둘 다 분석기 시각,
    // LiveMonitor.Scan.pulseCarry). 최근 15분 앞에서 시작한 맥박 소실 간격도 보려고 둔다. 다음 구간이 앞 구간 끝보다 뒤에서
    // 시작하면(감시가 쉬어 못 본 줄이 있음) 쓰지 않는다. 앱이 다시 시작되면 비어 전처럼 구간 안만 본다.
    private val pulseCarry = HashMap<Long, Pair<Long, Long>>()

    // 마지막 1분 상시 감시의 원시 줄 수와 걸린 시간(다시 분석할 때 기록에 함께 적는다).
    private var lastLive = ""

    // 상태 엔진에 올린 알림의 결과를 기다리는 중인지. 결과가 오기 전에는 다음 것을 올리지 않는다.
    private var raising = false

    // 지난 근무(시작 epoch ms)마다 확정에 실패한 횟수. [MAX_COMMIT_FAILURES]번이면 FAILED로 두고 넘어간다(PR #132 리뷰 1).
    private val commitFailures = HashMap<Long, Int>()
    private const val MAX_COMMIT_FAILURES = 3

    // 점심 설정이 분석기와 다르다고 이미 남긴 근무(시작 epoch ms). 매분 남기지 않는다.
    private val lunchWarned = HashSet<Long>()

    // 배터리 비교(7단계): 이 스레드가 판단에 쓴 CPU 시간 합계와, 마지막으로 기록에 적은 때(15분마다).
    private const val POWER_LOG_MS = 15 * 60_000L
    private var cpuMs = 0L
    private var powerLoggedAt = 0L
    private var cpuAtLastLog = 0L

    // 디버그 입구(DEBUG_ANALYZE mode=now)로 휴식 시각과 상관없이 다음 판단에서 한 번 분석한다.
    private var forcePreview = false
    private var debugTriggerRegistered = false

    private class Loaded(val userId: Long, val birthYear: Int?, val analyzer: WorkerAnalyzer)

    /**
     * 작업자 화면의 기준선 학습 진행(7단계, 시안 baseline). [learnedRests]는 판정 가능한 휴식 수로, 근무 중이면 오늘 휴식까지 센
     * 마지막 분석 값이다. [learningRests]번이 쌓이면 학습 기간이 끝난다. [baselineReady]는 개인 기준선을 학습했는지.
     */
    data class Progress(val userId: Long, val learnedRests: Int, val learningRests: Int, val baselineReady: Boolean)

    /** 마지막으로 안 학습 진행. 상태 엔진이 화면에 줄 상태에 싣는다([StatusEngine.state]). 분석기를 아직 읽지 않았으면 null. */
    @Volatile
    var progress: Progress? = null
        private set

    private fun setProgress(userId: Long, analyzer: WorkerAnalyzer, learnedRests: Int = analyzer.learned) {
        progress = Progress(userId, learnedRests, analyzer.cfg.recovery.learningRests, analyzer.baseline != null)
    }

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
            raising = false
            handler.removeCallbacks(tick)
            loaded = null
            previewed.clear()
            pulseCarry.clear()
        }
    }

    /**
     * 동의 철회(14단계): 이 스레드에서 메모리의 분석기와 진행 상태를 버리고 [userId] 계정의 `analysis.db` 기록을 지운 뒤 [done]을
     * 이 스레드에서 부른다. 실패하면 예외를 [done]에 넘긴다(성공이면 null).
     *
     * 분석기를 버리지 않으면, 같은 계정·같은 출생연도면 메모리의 분석기를 그대로 다시 쓰므로([stepNow]) 다시 동의한 뒤 첫 근무를
     * 확정할 때 옛 학습 이력과 기준선이 새 DB에 다시 저장된다. 같은 스레드에서 지우므로 진행 중인 판단과 겹치지 않고, 확정을
     * 기다리던 근무도 함께 지워져 다시 쓰이지 않는다. 실행기는 멈추지 않는다(다시 동의하면 빈 분석기로 이어서 돈다).
     * 실행기를 아직 켜지 않았어도(서비스가 꺼진 채 철회) 지운다.
     */
    fun forget(context: Context, userId: Long, done: (Exception?) -> Unit) {
        val app = context.applicationContext
        handler.post {
            val error = try {
                loaded = null
                previewed.clear()
                pulseCarry.clear()
                commitFailures.clear()
                lunchWarned.clear()
                raising = false
                if (progress?.userId == userId) progress = null
                AnalysisStore.wipe(app, userId)
                null
            } catch (e: Exception) {
                Log.w(TAG, "forget failed", e)
                e
            }
            done(error)
        }
    }

    /** 근무 시작·종료 직후 바로 한 번 판단한다. 돌고 있지 않으면 아무것도 하지 않는다. */
    fun poke() {
        handler.post { if (running) step() }
    }

    private fun step() {
        val cpu0 = SystemClock.currentThreadTimeMillis()
        try {
            if (debugDisabled()) return
            stepNow()
        } catch (e: OutOfMemoryError) {
            // 하루치 원시값을 올리다 메모리가 모자라면 이번 분석만 건너뛴다. 같은 프로세스의 상태 엔진(SOS·알림)이 죽지 않게 삼킨다.
            loaded = null
            Log.e(TAG, "analysis out of memory", e)
            VitalsLog.write(appContext, "analysis skipped: out of memory")
        } catch (e: Exception) {
            Log.w(TAG, "analysis step failed", e)
            VitalsLog.write(appContext, "analysis failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            cpuMs += SystemClock.currentThreadTimeMillis() - cpu0
            logPowerIfDue()
        }
    }

    /**
     * 15분마다 그 사이 분석기 CPU 시간과 폰 배터리(%, 남은 전하 µAh)를 기록에 남긴다(7단계 배터리 비교). 분석기를 끈 시험(디버그)
     * 때도 남겨 켠 때와 견준다. 배터리 값은 권한 없이 읽는 BatteryManager 속성이고, 기기가 주지 않으면 빈 값이다.
     */
    private fun logPowerIfDue() {
        val now = SystemClock.elapsedRealtime()
        if (powerLoggedAt != 0L && now - powerLoggedAt < POWER_LOG_MS) return
        val battery = appContext.getSystemService(BatteryManager::class.java)
        val pct = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charge = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 && it != Int.MIN_VALUE }
        val minutes = if (powerLoggedAt == 0L) 0 else (now - powerLoggedAt) / 60_000
        VitalsLog.write(appContext, "analysis power: cpu ${cpuMs - cpuAtLastLog}ms in ${minutes}min (total ${cpuMs}ms), " +
            "enabled ${!debugDisabled()}, onDuty ${StatusEngine.phase.onDuty}, phone battery $pct% charge ${charge ?: "-"}uAh, " +
            "charging ${battery?.isCharging}")
        powerLoggedAt = now
        cpuAtLastLog = cpuMs
    }

    private fun stepNow() {
        if (!running) return
        val userId = AuthSession.get(appContext).current()?.takeIf { it.role == WatchService.WORKER_ROLE }?.userId
        if (userId == null) {
            loaded = null
            return
        }
        val birthYear = WorkerSession.birthYearOf(appContext, userId)
        // 되살리기가 실패해도 진행 중인 근무의 상시 감시·알림은 돌아야 하므로 분석기 없이 이어 간다(PR #132 리뷰 1).
        val analyzer = loaded?.takeIf { it.userId == userId && it.birthYear == birthYear }?.analyzer ?: guardedPart("load") { load(userId, birthYear) }
        val now = System.currentTimeMillis()

        // 지금 진행 중인 이 계정의 근무. 시간표는 계정을 가리지 않으므로 마지막 근무 시작과 맞는지 본다.
        val active = ShiftSchedule.activeFor(appContext, userId)
        if (active != null) {
            val p = active.params
            val record = WorkdayRecord.started(WallClock.fromEpoch(active.startMs), p.workMinutes, p.breakMinutes,
                analyzer?.learned ?: 0, AnalysisRecords.baselineVersion(analyzer?.baseline))
            if ((p.lunchStartMinutes != LUNCH_START_MIN || p.lunchMinutes != LUNCH_MIN) && lunchWarned.add(active.startMs)) {
                Log.w(TAG, "lunch ${p.lunchStartMinutes}+${p.lunchMinutes} differs from analyzer $LUNCH_START_MIN+$LUNCH_MIN")
                VitalsLog.write(appContext, "analysis lunch ${p.lunchStartMinutes}+${p.lunchMinutes} differs from analyzer $LUNCH_START_MIN+$LUNCH_MIN")
            }
            AnalysisStore.startDay(appContext, userId, record, active.startMs, now)
        }

        val events = StatusStore.recentWorkEvents(appContext, userId, WORK_EVENT_LOOKBACK)
        val openDays = AnalysisStore.openDays(appContext, userId)
        var activeDay: AnalysisStore.OpenDay? = null
        // 지난 근무 확정. 분석기 이력은 근무 순서대로 쌓아야 하므로 앞 근무가 확정을 기다리거나 실패하면 뒤 근무는 다음 주기로 미룬다.
        // 진행 중인 근무는 여기서 다루지 않고 아래에서 따로 처리한다(지난 근무가 실패해도 지금 근무의 감시는 돈다).
        for (open in openDays) {
            val isActive = active?.startMs == open.startEpoch
            val ending = AnalysisRules.ending(open.startEpoch, events, isActive, now)
            if (ending == AnalysisRules.Ending.Ongoing) {
                if (isActive) activeDay = open
                continue
            }
            if (analyzer == null) break
            if (!finishPastDay(userId, analyzer, open, ending, now)) break
        }
        val today = activeDay ?: return
        guardedPart("active shift") { workOnActive(userId, analyzer, today, birthYear, now) }
    }

    /**
     * 지난 근무 [open]을 [ending]에 따라 버리거나 확정한다. 다음 근무로 넘어가도 되면 true, 이 근무가 아직 기다리거나 실패했으면 false.
     * 확정에 [MAX_COMMIT_FAILURES]번 실패하면 `FAILED`로 두고 넘어간다(그 근무는 학습에 들어가지 않음).
     */
    private fun finishPastDay(userId: Long, analyzer: WorkerAnalyzer, open: AnalysisStore.OpenDay, ending: AnalysisRules.Ending, now: Long): Boolean {
        when (ending) {
            AnalysisRules.Ending.Ongoing -> return false
            AnalysisRules.Ending.Rejected -> {
                AnalysisStore.discardDay(appContext, userId, open.record.shiftStart)
                previewed.remove(open.startEpoch)
                pulseCarry.remove(open.startEpoch)
                VitalsLog.write(appContext, "analysis discarded rejected shift ${WallClock.iso(open.record.shiftStart)}")
                return true
            }
            is AnalysisRules.Ending.Ended -> {
                if (ending.endEpoch <= open.startEpoch) {
                    AnalysisStore.discardDay(appContext, userId, open.record.shiftStart)
                    previewed.remove(open.startEpoch)
                    pulseCarry.remove(open.startEpoch)
                    return true
                }
                if (now < ending.endEpoch + AnalysisRules.DATA_DELAY_MS) return false
                if (AnalysisRules.waitForPendingCancel(pulseLossAlertStates(userId, open.record.shiftStart), now, ending.endEpoch)) return false
                val ok = guardedPart("commit") { commit(userId, analyzer, open, ending.endEpoch, now); true } == true
                if (ok) {
                    commitFailures.remove(open.startEpoch)
                    return true
                }
                val n = (commitFailures[open.startEpoch] ?: 0) + 1
                commitFailures[open.startEpoch] = n
                if (n < MAX_COMMIT_FAILURES) return false
                AnalysisStore.markFailed(appContext, userId, open.record.shiftStart, now)
                commitFailures.remove(open.startEpoch)
                previewed.remove(open.startEpoch)
                pulseCarry.remove(open.startEpoch)
                VitalsLog.write(appContext, "analysis gave up committing ${WallClock.iso(open.record.shiftStart)} after $n failures (FAILED)")
                return true
            }
        }
    }

    /** 진행 중인 근무: 휴식 뒤 다시 분석(분석기가 있을 때), 1분 상시 감시·다시 착용 확인, SOS 표시, 알림. */
    private fun workOnActive(userId: Long, analyzer: WorkerAnalyzer?, open: AnalysisStore.OpenDay, birthYear: Int?, now: Long) {
        if (sosDuring(userId, open.startEpoch, now)) AnalysisStore.markSosDay(appContext, userId, open.record.shiftStart, now)
        if (analyzer != null) guardedPart("preview") { previewIfDue(userId, analyzer, open, now) }
        val cfg = analyzer?.cfg ?: AnalyzerConfig()
        val rows = guardedPart("monitor") { monitorNow(userId, open, birthYear, cfg, now) }
        if (rows != null) guardedPart("rewear") { rewearNow(userId, open, rows, cfg, now) }
        alertIfDue(userId, open, now)
    }

    /** 실패해도 다른 일을 막지 않게 [block]을 감싼다. 실패하면 기록하고 null. 메모리 부족이면 메모리의 분석기를 버린다. */
    private inline fun <T> guardedPart(name: String, block: () -> T): T? = try {
        block()
    } catch (e: OutOfMemoryError) {
        loaded = null
        Log.e(TAG, "analysis $name out of memory", e)
        VitalsLog.write(appContext, "analysis $name skipped: out of memory")
        null
    } catch (e: Exception) {
        Log.w(TAG, "analysis $name failed", e)
        VitalsLog.write(appContext, "analysis $name failed: ${e.javaClass.simpleName}: ${e.message}")
        null
    }

    private fun load(userId: Long, birthYear: Int?): WorkerAnalyzer {
        val t0 = System.nanoTime()
        val analyzer = AnalysisStore.load(appContext, userId, birthYear)
        loaded = Loaded(userId, birthYear, analyzer)
        previewed.clear()
        pulseCarry.clear()
        // 진행 중인 근무가 있으면 마지막 다시 분석 값(오늘 휴식까지)을, 없으면 확정한 값을 보인다.
        val today = AnalysisStore.openDays(appContext, userId).lastOrNull()?.record?.learnedAfter
        setProgress(userId, analyzer, maxOf(analyzer.learned, today ?: 0))
        VitalsLog.write(appContext, "analysis loaded ${analyzer.workDays.size} days, learned ${analyzer.learned}, " +
            "baseline ${AnalysisRecords.baselineVersion(analyzer.baseline)}, birthYear ${if (birthYear == null) "none" else "set"}, " +
            "${(System.nanoTime() - t0) / 1_000_000}ms" + (if (analyzer.learnedOnRestore) ", learned on load" else "") +
            (analyzer.baselineSkipReason()?.let { ", baseline skipped: $it" } ?: ""))
        return analyzer
    }

    /** 근무 중: 새로 끝난 휴식이 있으면 지금까지로 그날을 다시 분석해 `OPEN`으로 남긴다. */
    private fun previewIfDue(userId: Long, analyzer: WorkerAnalyzer, open: AnalysisStore.OpenDay, now: Long) {
        val rec = open.record
        val due = AnalysisRules.dueRests(rec.shiftStart, rec.workMin, rec.restMin, WallClock.fromEpoch(now))
        if (!forcePreview && (due == 0 || previewed[open.startEpoch] == due)) return
        forcePreview = false
        val end = minOf(now, open.startEpoch + AnalysisRules.MAX_SHIFT_MS)
        val sos = rec.extraAlertDay || sosDuring(userId, open.startEpoch, end)
        val r = analyze("preview", userId, analyzer, open, end, sos)
        val record = WorkdayRecord.of(r, rec.shiftStart, null, rec.workMin, rec.restMin, sos,
            analyzer.learned, AnalysisRecords.baselineVersion(analyzer.baseline))
        AnalysisStore.saveOpenDay(appContext, userId, record, open.startEpoch, r.events, now)
        setProgress(userId, analyzer, r.learnedAfter)
        recordMonitor(userId, rec.shiftStart, r.monitor, "preview", now)
        recordPoor(userId, rec.shiftStart, LiveMonitor.poorToRecord(r.poor, ongoing = true), "preview", active = true, now = now,
            rests = r.events.associate { it.restNo to it.restTime })
        previewed[open.startEpoch] = due
    }

    /**
     * 근무 중 1분마다: 최근 15분(근무 시작 기준 1분 경계부터)으로 상시 감시 사건을 찾아 기록에 합친다. 읽은 원시 줄을 돌려준다
     * (다시 착용 확인이 같은 구간을 쓴다). 근무 시작 직후라 볼 구간이 없으면 null.
     */
    private fun monitorNow(userId: Long, open: AnalysisStore.OpenDay, birthYear: Int?, cfg: AnalyzerConfig, now: Long): List<RawRow>? {
        val rec = open.record
        val endEpoch = minOf(now, open.startEpoch + AnalysisRules.MAX_SHIFT_MS)
        val endWall = WallClock.fromEpoch(endEpoch)
        if (endWall <= rec.shiftStart) return null
        val sliceEpoch = open.startEpoch + (LiveMonitor.sliceStart(rec.shiftStart, endWall) - rec.shiftStart)
        val t0 = System.nanoTime()
        val rows = VitalsStore.analysisRows(appContext, sliceEpoch, endEpoch)
        val anchor = pulseCarry[open.startEpoch]?.takeIf { it.second >= LiveMonitor.sliceStart(rec.shiftStart, endWall) }?.first
        val scan = LiveMonitor.scan(rows, rec.shiftStart, endWall, rec.workMin, rec.restMin, birthYear, cfg, anchor)
        val found = scan.events
        val carry = scan.pulseCarry
        if (carry != null) pulseCarry[open.startEpoch] = carry to endWall else pulseCarry.remove(open.startEpoch)
        lastLive = "live monitor rows ${rows.size} ${(System.nanoTime() - t0) / 1_000_000}ms"
        recordMonitor(userId, rec.shiftStart, found, "live", now)
        return rows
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
     * 근무 종료 뒤: 근무 끝까지 다시 분석해 확정하고 학습한다. 알림 결과(작업자 취소 → '취소', 올리지 못함 → '없음')를 덮은 휴식
     * 요약을 이력에 넣는다. 근무가 끝나 알리지 못한 후보·사건은 '지남'으로 남기고, SOS를 누른 근무는 학습에서 뺀다.
     */
    private fun commit(userId: Long, analyzer: WorkerAnalyzer, open: AnalysisStore.OpenDay, endEpoch: Long, now: Long) {
        val rec = open.record
        val sos = rec.extraAlertDay || sosDuring(userId, open.startEpoch, endEpoch)
        val r = analyze("commit", userId, analyzer, open, endEpoch, sos)
        val learnedBefore = analyzer.learned
        val version = AnalysisRecords.baselineVersion(analyzer.baseline)
        // 마지막 결과로 휴식 행을 먼저 쓰고(아직 OPEN), 알리지 못한 후보를 '지남'으로 적은 뒤 알림 결과를 덮어 이력에 넣는다.
        AnalysisStore.saveOpenDay(appContext, userId, WorkdayRecord.of(r, rec.shiftStart, null, rec.workMin, rec.restMin, sos,
            learnedBefore, version), open.startEpoch, r.events, now)
        refreshAlerted(userId, rec.shiftStart, now)
        val stalePlan = AnalysisRules.planAlerts(AnalysisStore.unhandledCandidates(appContext, userId, rec.shiftStart), emptyList(), Long.MAX_VALUE)
        for (item in stalePlan.stale) markAlert(userId, rec.shiftStart, item, null, AnalysisRules.RESULT_STALE, now)
        val events = AnalysisRecords.applyMarks(r.events, AnalysisStore.alertMarks(appContext, userId, rec.shiftStart))
        val learned = analyzer.commit(r, events)
        val record = WorkdayRecord.of(r, rec.shiftStart, WallClock.fromEpoch(endEpoch), rec.workMin, rec.restMin, sos, learnedBefore, version)
        try {
            AnalysisStore.commitDay(appContext, userId, record, open.startEpoch, events, r.minutes,
                if (learned) analyzer.baseline else null, analyzer.minuteDatesToKeep(), now)
        } catch (e: Exception) {
            // 메모리의 분석기가 DB보다 앞서 나갔다. 버리고 다음 주기에 DB에서 되살린다.
            loaded = null
            throw e
        }
        setProgress(userId, analyzer)
        recordMonitor(userId, rec.shiftStart, r.monitor, "commit", now)
        for (e in AnalysisStore.unhandledMonitor(appContext, userId, rec.shiftStart)) {
            markAlert(userId, rec.shiftStart, AnalysisRules.AlertItem.Watch(e), null, AnalysisRules.RESULT_STALE, now)
        }
        // 측정 불량은 기록만 한다(근무 종료로 사유가 이미 닫혔고 근무 밖에는 열지 않음).
        recordPoor(userId, rec.shiftStart, LiveMonitor.poorToRecord(r.poor, ongoing = false), "commit", active = false, now = now)
        previewed.remove(open.startEpoch)
        pulseCarry.remove(open.startEpoch)
        VitalsLog.write(appContext, "analysis committed ${WallClock.iso(rec.shiftStart)}: learned $learnedBefore -> ${analyzer.learned}" +
            (if (learned) ", new baseline ${AnalysisRecords.baselineVersion(analyzer.baseline)}" else "") +
            (if (sos) ", SOS day (not learned)" else "") +
            (analyzer.baselineSkipReason()?.let { ", baseline skipped: $it" } ?: ""))
    }

    /** 마지막 SOS를 [startEpoch]~[endEpoch] 근무 중에 눌렀는지. 계정마다 마지막 SOS 하나만 남는다(`sos_state`). */
    private fun sosDuring(userId: Long, startEpoch: Long, endEpoch: Long): Boolean =
        AnalysisRules.sosInShift(StatusStore.sos(appContext, userId)?.openedAt, startEpoch, endEpoch)

    // ------------------------------------------------------------ 측정 불량(6단계)

    /**
     * 측정 불량 사건 [found]를 기록하고 새로 생긴 것만 처리한다. 진행 중인 근무([active])일 때만: 착용 안내는 생긴 지 10분 안이면
     * 폰 알림, 열림·닫힘은 `MEASUREMENT_POOR` 사유를 열고 닫는다(상태 엔진 스레드에서 넣은 순서대로).
     * 착용 안내가 생긴 때는 그 휴식의 휴식 창 끝(T + 7분, [rests]: 휴식 번호 → T)으로 본다. 판정 시각은 회복 시작을 못 찾으면 T라
     * 그대로 쓰면 휴식 뒤 다시 분석(T + 9~10분) 때 이미 10분이 지나 안내가 빠지기 때문이다(PR #132 리뷰 2).
     */
    private fun recordPoor(userId: Long, shiftStart: Long, found: List<PoorEvent>, source: String, active: Boolean, now: Long,
                           rests: Map<Int, Long> = emptyMap()) {
        val added = AnalysisStore.savePoor(appContext, userId, shiftStart, found, source, now)
        val nowWall = WallClock.fromEpoch(now)
        for (e in added) {
            VitalsLog.write(appContext, "analysis poor ${e.action} at ${WallClock.iso(e.at)} rest ${e.restNo ?: "-"} streak ${e.streak} ($source)")
            if (!active) continue
            when (e.action) {
                MeasurementPoor.GUIDE -> if (nowWall - AnalysisRules.poorGuideAt(e, rests) <= AnalysisRules.STALE_MS) {
                    val shown = PoorNotice.show(appContext)
                    VitalsLog.write(appContext, "analysis poor guide notice shown=$shown")
                }
                MeasurementPoor.OPEN -> StatusEngine.setAnalysisReason(appContext, Reasons.MEASUREMENT_POOR, true) { error ->
                    if (error != null) VitalsLog.write(appContext, "analysis poor open skipped: $error")
                }
                MeasurementPoor.CLOSE -> {
                    StatusEngine.setAnalysisReason(appContext, Reasons.MEASUREMENT_POOR, false)
                    PoorNotice.cancel(appContext)
                }
            }
        }
    }

    /**
     * 근무 중 1분마다: 측정 불량이 열려 있으면 최근 몇 분으로 '다시 착용 1분'을 보고, 채웠으면 닫는다. [rows]는 1분 상시 감시가 읽은
     * 최근 15분이고, 그중 다시 착용 구간만 쓴다(같은 원시값을 두 번 읽지 않음).
     */
    private fun rewearNow(userId: Long, open: AnalysisStore.OpenDay, rows: List<RawRow>, cfg: AnalyzerConfig, now: Long) {
        val rec = open.record
        val opened = AnalysisStore.poorOpenSince(appContext, userId, rec.shiftStart) ?: return
        val endWall = WallClock.fromEpoch(minOf(now, open.startEpoch + AnalysisRules.MAX_SHIFT_MS))
        val from = maxOf(rec.shiftStart, LiveMonitor.rewearSliceStart(opened, endWall))
        val t = LiveMonitor.rewear(rows.filter { it.t >= from }, opened, cfg) ?: return
        recordPoor(userId, rec.shiftStart, listOf(PoorEvent(t, MeasurementPoor.CLOSE, null, 0, MeasurementPoor.CLOSE_REWEAR)), "live",
            active = true, now = now)
    }

    // ------------------------------------------------------------ 알림(5단계)

    /**
     * 근무 중 1분마다: 올린 알림의 결과를 휴식 요약에 반영하고, 취소를 기다리는 알림이 없으면 아직 알리지 않은 것 중 가장 이른 것을
     * 상태 엔진에 올린다. 생긴 지 10분이 넘은 것은 올리지 않고 '지남'으로 남긴다.
     */
    private fun alertIfDue(userId: Long, open: AnalysisStore.OpenDay, now: Long) {
        val rec = open.record
        refreshAlerted(userId, rec.shiftStart, now)
        if (raising || StatusStore.pendingAlerts(appContext).any { it.userId == userId }) return
        val plan = AnalysisRules.planAlerts(
            AnalysisStore.unhandledCandidates(appContext, userId, rec.shiftStart),
            AnalysisStore.unhandledMonitor(appContext, userId, rec.shiftStart),
            WallClock.fromEpoch(now),
        )
        for (item in plan.stale) markAlert(userId, rec.shiftStart, item, null, AnalysisRules.RESULT_STALE, now)
        val next = plan.next ?: return
        raising = true
        StatusEngine.raiseAnomalyCandidate(
            appContext, next.source, AnalysisRules.evidence(next), rec.baselineVersion, skipCooldown = false,
            callback = { error ->
                handler.post {
                    guardedPost("alert result") {
                        if (error != null) {
                            if (AnalysisRules.retriesAfterBlock(next, error)) {
                                // 상시 감시 사건이 잠깐 막혔다(쿨다운 등): 남겨 두고 다음 주기에 다시 올린다. 10분이 지나면 '지남'.
                                VitalsLog.write(appContext, "analysis alert ${next.source} retry later: $error")
                            } else {
                                markAlert(userId, rec.shiftStart, next, null, AnalysisRules.blocked(error), System.currentTimeMillis())
                            }
                        }
                    }
                    raising = false
                }
            },
            onRaised = { key ->
                handler.post { guardedPost("alert raised") { markAlert(userId, rec.shiftStart, next, key, AnalysisRules.RESULT_RAISED, System.currentTimeMillis()) } }
            },
        )
    }

    /** 알림 결과를 적는다. 회복 판정은 휴식 요약 `alerted`도 함께 바꾼다(올림 → '알림', 그 밖 → '없음'). */
    private fun markAlert(userId: Long, shiftStart: Long, item: AnalysisRules.AlertItem, key: String?, result: String, now: Long) {
        when (item) {
            is AnalysisRules.AlertItem.Recovery -> AnalysisStore.markEventAlert(appContext, userId, shiftStart, item.event.restNo,
                AnalysisRules.alertedOf(result, null), key, result, now)
            is AnalysisRules.AlertItem.Watch -> AnalysisStore.markMonitorAlert(appContext, userId, item.event.kind, item.event.start, key, result)
        }
        val what = when (item) {
            is AnalysisRules.AlertItem.Recovery -> "rest ${item.event.restNo}"
            is AnalysisRules.AlertItem.Watch -> "${item.event.kind}/${item.event.rule} ${WallClock.iso(item.event.start)}"
        }
        VitalsLog.write(appContext, "analysis alert ${item.source} $what -> $result${if (key != null) " $key" else ""}")
    }

    /** 올린 회복 판정 알림을 작업자가 취소했으면 휴식 요약 `alerted`를 '취소'로 바꾼다(`local_alerts` 상태를 본다). */
    private fun refreshAlerted(userId: Long, shiftStart: Long, now: Long) {
        for ((restNo, m) in AnalysisStore.alertMarks(appContext, userId, shiftStart)) {
            val key = m.alertKey ?: continue
            val alerted = AnalysisRules.alertedOf(m.result, StatusStore.alert(appContext, key)?.state)
            if (alerted != m.alerted) {
                AnalysisStore.markEventAlert(appContext, userId, shiftStart, restNo, alerted, key, m.result ?: AnalysisRules.RESULT_RAISED, now)
            }
        }
    }

    /** 다른 스레드의 콜백에서 이 스레드로 넘긴 일. 예외가 이 스레드를 죽이지 않게 삼킨다. */
    private inline fun guardedPost(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "$name failed", e)
            VitalsLog.write(appContext, "analysis $name failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * 근무 [shiftStart]에서 작업자가 '괜찮아요'로 취소한 맥박 신호 소실 사건. 그 근무를 '알림 난 근무'로 세지 않는다
     * ([AnalysisRules.cancelKeepsLearning], 2026-12-01).
     */
    private fun cancelledPulseLoss(userId: Long, shiftStart: Long): List<MonitorEvent> =
        AnalysisStore.monitorAlerts(appContext, userId, shiftStart)
            .filter { (e, key, result) -> AnalysisRules.cancelKeepsLearning(e.kind, result, key?.let { StatusStore.alert(appContext, it)?.state }) }
            .map { it.first }

    /** 근무 [shiftStart]에서 올린 맥박 신호 소실 알림들의 지금 상태(취소 창 안이면 PENDING). */
    private fun pulseLossAlertStates(userId: Long, shiftStart: Long): List<CancelRules.State?> =
        AnalysisStore.monitorAlerts(appContext, userId, shiftStart)
            .filter { (e, key, result) -> e.kind == Monitor.PULSE_LOSS && result == AnalysisRules.RESULT_RAISED && key != null }
            .map { (_, key, _) -> StatusStore.alert(appContext, key!!)?.state }

    /** 근무 시작부터 [endEpoch]까지 원시값을 읽어 그날을 분석한다. 상태는 바꾸지 않는다. */
    private fun analyze(kind: String, userId: Long, analyzer: WorkerAnalyzer, open: AnalysisStore.OpenDay, endEpoch: Long, sosDay: Boolean): DayResult {
        val rec = open.record
        val cancelled = cancelledPulseLoss(userId, rec.shiftStart)
        val t0 = System.nanoTime()
        val rows = VitalsStore.analysisRows(appContext, open.startEpoch, endEpoch)
        val t1 = System.nanoTime()
        val r = analyzer.preview(rows, rec.shiftStart, WallClock.fromEpoch(endEpoch), rec.workMin, rec.restMin, sosDay) {
            AnalysisRules.cancelledIncident(it, cancelled)
        }
        val t2 = System.nanoTime()
        val rt = Runtime.getRuntime()
        val verdicts = r.events.groupingBy { it.verdict.ifEmpty { "-" } }.eachCount()
        VitalsLog.write(appContext, "analysis $kind ${WallClock.iso(rec.shiftStart)} to ${WallClock.iso(WallClock.fromEpoch(endEpoch))}: " +
            "rows ${rows.size}, rests ${r.events.size} $verdicts, monitor ${r.monitor.size} " +
            "(cancelled pulse loss ${r.monitor.count { AnalysisRules.cancelledIncident(it, cancelled) }}, alertDay ${r.alertDay}), " +
            "minutes ${r.minutes.size}, " +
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
     * - `mode=inject`: 진행 중인 근무에 가짜 상시 감시 사건(맥박 신호 소실, 규칙 `DEBUG`)을 지금 시각으로 넣는다. 다음 판단에서
     *   상태 엔진에 올라가 워치 10초 취소가 뜬다(알림 연결 시험). 학습에는 영향이 없다(학습은 분석기가 찾은 사건만 봄).
     *   adb shell am broadcast -a com.safeshift.app.DEBUG_ANALYZE --es mode inject
     * - `mode=poor`: 진행 중인 근무에 측정 불량 사건 [action](GUIDE 착용 안내, OPEN 열림)을 지금 시각으로 넣어 처리한다(6단계 시험).
     *   열림을 넣은 뒤 워치를 차고 가만히 있으면 1분마다 보는 '다시 착용 1분'으로 닫히는지 볼 수 있다.
     *   adb shell am broadcast -a com.safeshift.app.DEBUG_ANALYZE --es mode poor --es action OPEN
     * - `mode=dump`: 확정한 근무마다 날짜·시각·알림 난 날 여부·학습 셈, 휴식마다 판정·학습에 쓰였는지(뺀 이유), 상시 감시
     *   사건과 알림 결과를 기록(`vitals_log.txt`)에 남긴다. 생체 수치는 남기지 않는다. 기준선이 왜 안 생겼는지 볼 때 쓴다.
     *   adb shell am broadcast -a com.safeshift.app.DEBUG_ANALYZE --es mode dump
     *   `--ez values true` 를 더하면 근무·휴식마다 지표 값(JSON 한 줄씩)을 logcat 태그 `SafeShiftDump` 에만 쓴다(파일에 남기지
     *   않음: 생체 값이 든 파일은 동의 철회 때 지우는 목록에 넣어야 하므로). Python 분석기와 폰 결과를 맞춰 볼 때 쓴다.
     *   adb logcat -d -s SafeShiftDump
     * - `mode=off`·`mode=on`: 배터리 비교 시험용으로 분석기를 끄고 켠다(앱을 다시 켜도 유지, debug 빌드에서만 읽음). 끈 동안에도
     *   15분 배터리 기록은 남는다.
     *   adb shell am broadcast -a com.safeshift.app.DEBUG_ANALYZE --es mode off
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
                    "inject" -> handler.post { guardedPost("debug inject") { injectDebugEvent() } }
                    "dump" -> {
                        val values = intent.getBooleanExtra("values", false)
                        handler.post { guardedPost("debug dump") { dumpDebug(values) } }
                    }
                    "off", "on" -> {
                        val off = intent.getStringExtra("mode") == "off"
                        debugPrefs().edit().putBoolean(KEY_DEBUG_DISABLED, off).apply()
                        VitalsLog.write(appContext, "analysis debug ${if (off) "disabled" else "enabled"}")
                    }
                    "poor" -> {
                        val action = intent.getStringExtra("action") ?: MeasurementPoor.OPEN
                        handler.post { guardedPost("debug poor") { injectDebugPoor(action) } }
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

    private fun injectDebugEvent() {
        val userId = AuthSession.get(appContext).current()?.takeIf { it.role == WatchService.WORKER_ROLE }?.userId ?: return
        val active = ShiftSchedule.active(appContext) ?: return
        val shiftStart = WallClock.fromEpoch(active.startMs)
        val now = WallClock.fromEpoch(System.currentTimeMillis())
        val e = MonitorEvent(Monitor.PULSE_LOSS, "DEBUG", now - 60_000L, now, null, "", Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN)
        AnalysisStore.saveMonitor(appContext, userId, shiftStart, LiveMonitor.Merge(listOf(e), emptyList()), System.currentTimeMillis())
        VitalsLog.write(appContext, "analysis debug event injected ${WallClock.iso(e.start)}")
        if (running) step()
    }

    private fun dumpDebug(values: Boolean) {
        val userId = AuthSession.get(appContext).current()?.takeIf { it.role == WatchService.WORKER_ROLE }?.userId ?: return
        val (days, baselineIndex) = AnalysisStore.savedDays(appContext, userId)
        val cfg = AnalyzerConfig()
        val window = Baseline.windowDays(days.map { it.record.date }, cfg.baseline)
        // WorkerAnalyzer 와 같게 근무 표시 = 근무 순번, 상시 감시 알림은 그 근무만 뺀다
        val alertShifts = days.indices.filter { days[it].record.alertDay }.map { it.toString() }.toSet()
        VitalsLog.write(appContext, "analysis dump: ${days.size} shifts, baseline day ${baselineIndex ?: "none"}, " +
            "alert shifts ${alertShifts.sorted()}, window ${window.toSortedSet()}")
        // 메모리 기준선(앱을 켤 때 저장된 휴식으로 다시 학습한 것)의 부하 보정 β 와 방향이 반대라 끈 β(PR #280)
        val bl = loaded?.takeIf { it.userId == userId }?.analyzer?.baseline
        VitalsLog.write(appContext, if (bl == null) "analysis dump baseline: none in memory" else
            "analysis dump baseline ${AnalysisRecords.baselineVersion(bl)}: beta ${bl.beta}, beta_off ${bl.betaOff}")
        for ((i, d) in days.withIndex()) {
            val r = d.record
            val monitor = AnalysisStore.monitorWithResults(appContext, userId, r.shiftStart)
                .joinToString(prefix = "[", postfix = "]") { (e, result) -> "${e.kind}/${e.rule} ${WallClock.iso(e.start)} -> ${result ?: "-"}" }
            VitalsLog.write(appContext, "analysis dump shift #$i ${r.date} ${WallClock.iso(r.shiftStart)} ~ ${r.shiftEnd?.let { WallClock.iso(it) } ?: "-"}, " +
                "${r.workMin}/${r.restMin}, alertDay ${r.alertDay}, sos ${r.extraAlertDay}, learned ${r.learnedBefore} -> ${r.learnedAfter}, " +
                "rests ${d.events.size}, monitor $monitor")
            for (e in d.events) {
                e.shift = i.toString()
                val why = Baseline.exclusionReason(e, window, alertShifts = alertShifts) ?: "학습에 씀"
                VitalsLog.write(appContext, "analysis dump   rest ${e.restNo} ${WallClock.iso(e.restTime)}: verdict '${e.verdict}', " +
                    "judgeable ${e.judgeable}, hold '${e.holdReason}', start '${e.baselineSource}', alerted '${e.alerted}', " +
                    "count ${e.learningCount ?: "-"}, training: $why")
                if (values) Log.i(DUMP_TAG, dumpJson("rest", i, r.date, e))
            }
            if (values) Log.i(DUMP_TAG, org.json.JSONObject().apply {
                put("kind", "shift"); put("shift", i); put("date", r.date); put("shift_start", r.shiftStart); put("shift_end", r.shiftEnd)
                put("work_min", r.workMin); put("rest_min", r.restMin); put("learned_before", r.learnedBefore)
                put("learned_after", r.learnedAfter); put("alert_day", r.alertDay); put("birth_year", loaded?.birthYear)
                put("info_shift_start", r.info.shiftStart); put("info_lunch_start", r.info.lunchStart); put("info_rests", r.info.rests)
                putNum(this, "info_baseline_hr", r.info.baselineHr); putNum(this, "info_baseline_rmssd", r.info.baselineRmssd)
                put("minutes", d.minutes.size)
                put("monitor", org.json.JSONArray(AnalysisStore.monitorWithResults(appContext, userId, r.shiftStart).map { (m, res) ->
                    org.json.JSONObject().apply { put("kind", m.kind); put("rule", m.rule); put("start", m.start); put("result", res) } }))
            }.toString())
        }
    }

    private const val DUMP_TAG = "SafeShiftDump"

    private fun putNum(o: org.json.JSONObject, k: String, v: Double) {
        o.put(k, if (v.isNaN() || v.isInfinite()) org.json.JSONObject.NULL else v)
    }

    /** 휴식 요약 한 줄(지표는 Python recovery.COLUMNS 이름). 디버그 비교용으로 logcat 에만 쓴다. */
    private fun dumpJson(kind: String, shift: Int, date: String, e: com.safeshift.app.analysis.RecoveryEvent): String =
        org.json.JSONObject().apply {
            put("kind", kind); put("shift", shift); put("date", date); put("rest_no", e.restNo); put("slot", e.slot)
            put("rest_time", e.restTime); put("recovery_start", e.recoveryStart); put("partial", e.partial)
            put("baseline_source", e.baselineSource); put("departure_source", e.departureSource); put("hold_reason", e.holdReason)
            put("verdict", e.verdict); put("judgeable", e.judgeable); put("learning_count", e.learningCount)
            val nums = mapOf("start_offset_s" to e.startOffsetS, "scored_s" to e.scoredS, "baseline_hr" to e.baselineHr,
                "baseline_rmssd" to e.baselineRmssd, "departure_hr" to e.departureHr, "departure_hrr_pct" to e.departureHrrPct,
                "hr_1min" to e.hr1min, "hr_3min" to e.hr3min, "hrr60" to e.hrr60, "frac_1min" to e.frac1min, "frac_3min" to e.frac3min,
                "drop_1_3" to e.drop13, "recovery_ibi_valid_ratio" to e.recoveryIbiValidRatio,
                "recovery_ibi_range_ratio" to e.recoveryIbiRangeRatio, "recovery_rmssd" to e.recoveryRmssd, "rmssd_ratio" to e.rmssdRatio,
                "half_recovery_s" to e.halfRecoveryS, "half_recovery_over_s" to e.halfRecoveryOverS, "rest_end_hr" to e.restEndHr,
                "score_acc_sd_median" to e.scoreAccSdMedian, "rest_acc_sd_median" to e.restAccSdMedian, "rest_active_ratio" to e.restActiveRatio)
            for ((k, v) in nums) putNum(this, k, v)
        }.toString()

    private fun injectDebugPoor(action: String) {
        val userId = AuthSession.get(appContext).current()?.takeIf { it.role == WatchService.WORKER_ROLE }?.userId ?: return
        val active = ShiftSchedule.active(appContext) ?: return
        val now = System.currentTimeMillis()
        val e = PoorEvent(WallClock.fromEpoch(now), action, null, if (action == MeasurementPoor.GUIDE) 2 else 3, "DEBUG")
        recordPoor(userId, WallClock.fromEpoch(active.startMs), listOf(e), "debug", active = true, now = now)
    }

    private const val DEBUG_PREFS = "analysis_debug"
    private const val KEY_DEBUG_DISABLED = "disabled"

    private fun debugPrefs() = appContext.getSharedPreferences(DEBUG_PREFS, Context.MODE_PRIVATE)

    /** 배터리 비교 시험으로 분석기를 껐는지. debug 빌드에서만 본다(release 빌드에는 끄는 입구가 없음). */
    private fun debugDisabled(): Boolean {
        val debuggable = (appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return debuggable && debugPrefs().getBoolean(KEY_DEBUG_DISABLED, false)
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
