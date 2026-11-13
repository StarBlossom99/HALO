package com.safeshift.app.analysis

import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 13단계 분석기 초안의 두 모델을 실기기(ART)에서 돌려 본다.
 *
 * 1. 같은 값: JVM 단위 테스트(AnomalyModelsTest)와 같은 기준값으로 폰에서도 Python과 같은 값이 나오는지
 * 2. 시간·크기: 10근무일(8시간 × 10일 = 4,800분) 가상 1분 요약으로 근무 종료 뒤 재학습 1회와 1분 추론에 걸리는 시간
 *
 * 결과는 logcat 태그 `AnomalyDevice`와 `am instrument` 출력에 남는다. 입력은 모두 고정 시드 가상 데이터다(실측 생체 데이터 아님).
 * 실행 방법은 Analysis/README.md "실기기 테스트". `connectedDebugAndroidTest`는 끝나고 앱을 지워 폰 DB가 사라지므로 쓰지 않는다.
 */
@RunWith(AndroidJUnit4::class)
class AnomalyDeviceTest {
    private val fx: JSONObject by lazy {
        val stream = javaClass.getResourceAsStream("/anomaly/anomaly_fixture.json")
            ?: error("anomaly/anomaly_fixture.json 없음 — Analysis에서 python -m anomaly.fixtures")
        JSONObject(stream.bufferedReader(Charsets.UTF_8).readText())
    }
    private val train by lazy { rows(fx.getJSONArray("train")) }
    private val test by lazy { rows(fx.getJSONArray("test")) }
    private val signs = FeatureSet.STATIC.dangerSigns

    // ------------------------------------------------------------ 1. 폰에서도 Python과 같은 값

    @Test
    fun sameValuesAsPythonOnDevice() {
        val py = fx.getJSONObject("mahalanobis")
        val m = MahalanobisModel.fit(train, py.getInt("trim_percent"), py.getDouble("ridge"), py.getDouble("q"),
            py.getInt("min_per_feature"))!!
        assertEquals(py.getInt("n_kept"), m.nKept)
        assertClose(py.getDouble("threshold"), m.threshold, 1e-9)
        val dist = doubles(py.getJSONArray("test_distance"))
        val cand = booleans(py.getJSONArray("test_candidate"))
        test.forEachIndexed { i, x ->
            assertClose(dist[i], m.distance(x), 1e-9)
            assertEquals("마할라노비스 행 $i", cand[i], m.isOutlier(x) && DangerRule.isDanger(m.stats.z(x), signs))
        }

        val ex = fx.getJSONObject("iforest_exported")
        val trees = (0 until ex.getJSONArray("trees").length()).map { k ->
            val t = ex.getJSONArray("trees").getJSONObject(k)
            IsolationTree(ints(t.getJSONArray("left")), ints(t.getJSONArray("right")), ints(t.getJSONArray("feature")),
                doubles(t.getJSONArray("threshold")), ints(t.getJSONArray("n_node_samples")))
        }
        val stats = FeatureStats(doubles(ex.getJSONArray("stats_mean")), doubles(ex.getJSONArray("stats_std")))
        val exported = IsolationForestModel(trees, ex.getInt("max_samples"), ex.getDouble("threshold"), stats)
        val score = doubles(ex.getJSONArray("test_score"))
        test.forEachIndexed { i, x -> assertEquals("sklearn 트리 행 $i", score[i], exported.score(x), 1e-12) }

        // 폰에서 학습한 숲(sklearn과 난수가 달라 트리는 다름)의 후보 판정이 sklearn과 대부분 같은지 본다.
        val def = fx.getJSONObject("iforest_default")
        val forest = IsolationForestModel.fit(train, def.getInt("n_trees"), def.getInt("max_samples"), seed = 0, q = def.getDouble("q"))!!
        val pyCand = booleans(def.getJSONArray("test_candidate"))
        val agree = test.indices.count { i ->
            val x = test[i]
            (forest.isOutlier(x) && DangerRule.isDanger(forest.stats.z(x), signs)) == pyCand[i]
        }.toDouble() / test.size
        assertTrue("IF 후보 판정 sklearn과 일치 $agree", agree >= 0.9)
        report("같은 값 확인 통과 (기기 ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, IF 판정 일치 ${pct(agree)})")
    }

    // ------------------------------------------------------------ 2. 10근무일 재학습·추론 시간

    @Test
    fun dailyRetrainAndMinuteInferenceTime() {
        val days = 10
        val minutesPerDay = 480
        val data = TenDays.make(days, minutesPerDay, seed = 20261113)
        val byGrade = (0..2).map { g -> data.filter { it.grade == g } }
        val static = byGrade[0].map { it.staticRow }
        val moving = (byGrade[1] + byGrade[2]).map { it.movingRow }
        report("기기 ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, " +
            "가상 1분 요약 ${data.size}행(정지 ${byGrade[0].size}, 가벼움 ${byGrade[1].size}, 활동 ${byGrade[2].size})")

        // 재학습 1회 = 마할라노비스 3개(등급별) + Isolation Forest 2개(특징 세트별). 13단계에서 근무 종료 뒤 하루 한 번 돈다.
        fun retrain(): Models {
            val maha = listOf(
                MahalanobisModel.fit(static)!!,
                MahalanobisModel.fit(byGrade[1].map { it.movingRow })!!,
                MahalanobisModel.fit(byGrade[2].map { it.movingRow })!!,
            )
            val forests = listOf(IsolationForestModel.fit(static)!!, IsolationForestModel.fit(moving)!!)
            return Models(maha, forests)
        }

        val heapBefore = usedHeap()
        val t0 = SystemClock.elapsedRealtimeNanos()
        val models = retrain() // 첫 회(JIT 전, 실제 근무 종료 뒤 재학습과 비슷)
        val coldMs = ms(SystemClock.elapsedRealtimeNanos() - t0)
        val heapAfter = usedHeap()

        val warm = (1..3).map {
            val s = SystemClock.elapsedRealtimeNanos()
            retrain()
            ms(SystemClock.elapsedRealtimeNanos() - s)
        }.sorted()
        val parts = mapOf(
            "마할라노비스 3개" to timeMs { listOf(static, byGrade[1].map { it.movingRow }, byGrade[2].map { it.movingRow }).forEach { MahalanobisModel.fit(it) } },
            "IF 정지(${static.size}행)" to timeMs { IsolationForestModel.fit(static) },
            "IF 움직임(${moving.size}행)" to timeMs { IsolationForestModel.fit(moving) },
        )
        report("재학습 1회: 첫 회 ${fmt(coldMs)}ms, 이후 중앙값 ${fmt(warm[1])}ms (최대 ${fmt(warm.last())}ms)")
        parts.forEach { (k, v) -> report("  $k: ${fmt(v)}ms") }
        report("  힙 사용 증가(근사, GC 영향 받음): ${(heapAfter - heapBefore) / 1024}KB")

        // 1분 추론 = 그 분의 등급에 맞는 마할라노비스 1개 + IF 1개 + 위험 방향 + 지속 조건. 하루치(480분)를 돌려 1분당 시간을 본다.
        val today = TenDays.make(1, minutesPerDay, seed = 7)
        val persistMaha = PersistenceRule()
        val persistIf = PersistenceRule()
        var alarms = 0
        fun inferDay() {
            today.forEachIndexed { minute, w ->
                val (x, set) = if (w.grade == 0) w.staticRow to FeatureSet.STATIC else w.movingRow to FeatureSet.MOVING
                val m = models.maha[w.grade]
                val f = models.forests[if (w.grade == 0) 0 else 1]
                val mFlag = m.isOutlier(x) && DangerRule.isDanger(m.stats.z(x), set.dangerSigns)
                val fFlag = f.isOutlier(x) && DangerRule.isDanger(f.stats.z(x), set.dangerSigns)
                if (persistMaha.update(minute.toLong(), mFlag)) alarms++
                if (persistIf.update(minute.toLong(), fFlag)) alarms++
            }
        }
        inferDay() // 예열
        val inferRuns = (1..5).map { timeMs { inferDay() } / today.size }.sorted()
        report("1분 추론(두 모델 + 규칙): 중앙값 ${fmt(inferRuns[2], 4)}ms/분, 최대 ${fmt(inferRuns.last(), 4)}ms/분")

        val nodes = models.forests.sumOf { f -> f.trees.sumOf { it.nodeCount } }
        // 트리 배열 5개(정수 4개 × 4바이트 + 실수 1개 × 8바이트) = 노드당 24바이트
        report("모델 크기(배열 기준): IF 노드 ${nodes}개 ≈ ${nodes * 24 / 1024}KB, 마할라노비스는 숫자 십여 개")
        report("정상 가상 하루의 지속 조건 성립 횟수(두 모델 합): $alarms")

        // 근무 종료 뒤 WorkManager 한 번에 넉넉히 끝나고, 1분 추론이 수신 서비스를 막지 않는 수준인지만 본다.
        assertTrue("재학습이 30초 넘음: ${coldMs}ms", coldMs < 30_000)
        assertTrue("1분 추론이 50ms 넘음: ${inferRuns[2]}ms", inferRuns[2] < 50)
    }

    // ------------------------------------------------------------ 가상 10근무일

    private class Models(val maha: List<MahalanobisModel>, val forests: List<IsolationForestModel>)

    /** 1분 요약 한 행. 정지 등급은 [hr, rmssd], 움직임 등급은 [hr, acc_log]를 모델에 넣는다. */
    private class Window(val grade: Int, hr: Double, rmssd: Double, accLog: Double) {
        val staticRow = doubleArrayOf(hr, rmssd)
        val movingRow = doubleArrayOf(hr, accLog)
    }

    /**
     * 가상 근무일: 50분 작업 + 10분 휴게, 점심 40분. 작업 중은 가벼움·활동이 섞이고, 하루가 지날수록 심박이 조금 오른다.
     * 분포는 Analysis/anomaly/simulate.py의 기본값을 단순하게 옮긴 것이다(값 일치가 아니라 데이터 양·모양을 맞추는 용도).
     */
    private object TenDays {
        fun make(days: Int, minutesPerDay: Int, seed: Int): List<Window> {
            val rnd = Random(seed)
            fun gauss(): Double {
                val u = 1.0 - rnd.nextDouble()
                val v = rnd.nextDouble()
                return sqrt(-2.0 * ln(u)) * kotlin.math.cos(2 * Math.PI * v)
            }
            val out = ArrayList<Window>(days * minutesPerDay)
            repeat(days) { day ->
                val dayShift = gauss() * 3.0
                var noise = 0.0
                for (t in 0 until minutesPerDay) {
                    noise = 0.7 * noise + gauss() * 2.0 // 분 사이 상관(AR(1))
                    val fatigue = 4.0 * t / minutesPerDay
                    val rest = t in 240 until 280 || t % 60 >= 50
                    val grade = if (rest) 0 else if (rnd.nextDouble() < 0.55) 1 else 2
                    val w = when (grade) {
                        0 -> {
                            val hr = 78 + dayShift + fatigue + noise + gauss() * 4
                            Window(0, hr, max(8.0, 42 - 0.6 * (hr - 78) + gauss() * 7), ln(1 + 25 + abs(gauss()) * 10))
                        }
                        1 -> {
                            val acc = ln(1 + 120 + abs(gauss()) * 60)
                            Window(1, 92 + dayShift + fatigue + noise + 6 * (acc - 4.9) + gauss() * 5, 30.0, acc)
                        }
                        else -> {
                            val acc = ln(1 + 450 + abs(gauss()) * 200)
                            Window(2, 112 + dayShift + fatigue + noise + 8 * (acc - 6.2) + gauss() * 7, 20.0, acc)
                        }
                    }
                    if (rnd.nextDouble() >= 0.25) out += w // 25%는 측정 공백·품질 제외로 빠진다
                }
            }
            return out
        }
    }

    // ------------------------------------------------------------ 도우미

    private fun report(line: String) {
        Log.i(TAG, line)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("stream", "[$TAG] $line\n")
        })
    }

    private inline fun timeMs(block: () -> Unit): Double {
        val s = SystemClock.elapsedRealtimeNanos()
        block()
        return ms(SystemClock.elapsedRealtimeNanos() - s)
    }

    private fun ms(nanos: Long) = nanos / 1e6
    private fun fmt(v: Double, digits: Int = 1) = "%.${digits}f".format(v)
    private fun pct(v: Double) = "%.0f%%".format(v * 100)
    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    private fun assertClose(expected: Double, actual: Double, rel: Double) =
        assertTrue("기대 $expected, 실제 $actual", abs(expected - actual) <= rel * maxOf(1.0, abs(expected)))

    private fun doubles(a: JSONArray) = DoubleArray(a.length()) { a.getDouble(it) }
    private fun ints(a: JSONArray) = IntArray(a.length()) { a.getInt(it) }
    private fun booleans(a: JSONArray) = List(a.length()) { a.getBoolean(it) }
    private fun rows(a: JSONArray) = List(a.length()) { doubles(a.getJSONArray(it)) }

    private companion object {
        const val TAG = "AnomalyDevice"
    }
}
