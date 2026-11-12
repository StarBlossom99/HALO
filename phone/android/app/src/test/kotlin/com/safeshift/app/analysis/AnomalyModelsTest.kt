package com.safeshift.app.analysis

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 13단계 분석기 초안의 두 모델이 Python(numpy·sklearn)과 같은 값을 내는지 검사한다(step-plan 13단계 완료 기준 1번).
 *
 * 기준값은 `Analysis/`에서 `python -m anomaly.fixtures`로 만든 고정 시드 가상 데이터다(실측 생체 데이터 아님).
 * Python 코드를 고치면 기준값을 다시 만들고 이 테스트를 돌린다.
 */
class AnomalyModelsTest {
    private val fx: JSONObject by lazy {
        val stream = javaClass.getResourceAsStream("/anomaly/anomaly_fixture.json")
            ?: error("src/test/resources/anomaly/anomaly_fixture.json 없음 — Analysis에서 python -m anomaly.fixtures")
        JSONObject(stream.bufferedReader(Charsets.UTF_8).readText())
    }
    private val train by lazy { rows(fx.getJSONArray("train")) }
    private val test by lazy { rows(fx.getJSONArray("test")) }
    private val scenario by lazy { strings(fx.getJSONArray("test_scenario")) }
    private val signs = FeatureSet.STATIC.dangerSigns

    // ------------------------------------------------------------ 규칙

    @Test
    fun quantileMatchesNumpyLinear() {
        val q = fx.getJSONObject("quantile")
        val values = doubles(q.getJSONArray("values"))
        val qs = doubles(q.getJSONArray("q"))
        val expected = doubles(q.getJSONArray("expected"))
        qs.forEachIndexed { i, v -> assertEquals(expected[i], AnomalyMath.quantile(values, v), 1e-12) }
    }

    @Test
    fun dangerRuleExamples() {
        assertEquals(4.0, DangerRule.directionScore(doubleArrayOf(2.0, -2.0), signs), 0.0) // A
        assertFalse(DangerRule.isDanger(doubleArrayOf(2.0, 2.0), signs)) // B: 이상한 조합 → 품질 확인
        assertTrue(DangerRule.isDanger(doubleArrayOf(3.0, -3.0), signs)) // C
        assertFalse(DangerRule.isDanger(doubleArrayOf(3.0, 2.5), signs)) // RMSSD가 좋은 쪽으로 2σ 넘음
        assertTrue(DangerRule.isDanger(doubleArrayOf(2.0, -5.0), FeatureSet.MOVING.dangerSigns)) // 가속도 방향은 안 봄
    }

    @Test
    fun persistenceNeedsNOfMMinutes() {
        val r = PersistenceRule(3, 5)
        val out = listOf(0L to true, 1L to false, 2L to true, 3L to false, 4L to true).map { r.update(it.first, it.second) }
        assertEquals(listOf(false, false, false, false, true), out)
        val far = PersistenceRule(3, 5)
        assertFalse(listOf(0L, 5L, 10L).map { far.update(it, true) }.any { it })
    }

    // ------------------------------------------------------------ 마할라노비스

    @Test
    fun mahalanobisFitMatchesPython() {
        val py = fx.getJSONObject("mahalanobis")
        val m = MahalanobisModel.fit(train, py.getInt("trim_percent"), py.getDouble("ridge"), py.getDouble("q"),
            py.getInt("min_per_feature"))!!
        assertEquals(py.getInt("n_kept"), m.nKept)
        doubles(py.getJSONArray("mean")).forEachIndexed { i, v -> assertClose(v, m.mean[i], 1e-9) }
        rows(py.getJSONArray("cov")).forEachIndexed { i, row -> row.forEachIndexed { j, v -> assertClose(v, m.cov[i][j], 1e-9) } }
        assertClose(py.getDouble("threshold"), m.threshold, 1e-9)

        val dist = doubles(py.getJSONArray("test_distance"))
        val cand = booleans(py.getJSONArray("test_candidate"))
        test.forEachIndexed { i, x ->
            assertClose(dist[i], m.distance(x), 1e-9)
            val mine = m.isOutlier(x) && DangerRule.isDanger(m.stats.z(x), signs, fx.getDouble("opposite_limit"))
            assertEquals("행 $i (${scenario[i]})", cand[i], mine)
        }
    }

    @Test
    fun mahalanobisNeedsMinimumSamples() {
        assertNull(MahalanobisModel.fit(train.take(19)))
        val inv = MahalanobisModel.invert(arrayOf(doubleArrayOf(4.0, 1.0), doubleArrayOf(1.0, 3.0)))
        assertEquals(3.0 / 11, inv[0][0], 1e-15)
        assertEquals(-1.0 / 11, inv[0][1], 1e-15)
    }

    // ------------------------------------------------------------ Isolation Forest

    @Test
    fun exportedSklearnTreesGiveSameScores() {
        val py = fx.getJSONObject("iforest_exported")
        val trees = (0 until py.getJSONArray("trees").length()).map { k ->
            val t = py.getJSONArray("trees").getJSONObject(k)
            IsolationTree(ints(t.getJSONArray("left")), ints(t.getJSONArray("right")), ints(t.getJSONArray("feature")),
                doubles(t.getJSONArray("threshold")), ints(t.getJSONArray("n_node_samples")))
        }
        val stats = FeatureStats(doubles(py.getJSONArray("stats_mean")), doubles(py.getJSONArray("stats_std")))
        val model = IsolationForestModel(trees, py.getInt("max_samples"), py.getDouble("threshold"), stats)
        val expected = doubles(py.getJSONArray("test_score"))
        test.forEachIndexed { i, x -> assertEquals("행 $i", expected[i], model.score(x), 1e-12) }
    }

    @Test
    fun kotlinTrainedForestAgreesWithSklearn() {
        val py = fx.getJSONObject("iforest_default")
        val model = IsolationForestModel.fit(train, py.getInt("n_trees"), py.getInt("max_samples"), seed = 0, q = py.getDouble("q"))!!
        val mine = test.map { model.score(it) }.toDoubleArray()
        val theirs = doubles(py.getJSONArray("test_score"))
        val rho = spearman(mine, theirs)
        assertTrue("순위 상관 $rho", rho >= 0.9)

        val pyCand = booleans(py.getJSONArray("test_candidate"))
        val myCand = test.map { model.isOutlier(it) && DangerRule.isDanger(model.stats.z(it), signs) }
        val agree = myCand.indices.count { myCand[it] == pyCand[it] }.toDouble() / myCand.size
        assertTrue("후보 판정 일치 $agree", agree >= 0.9)

        fun rate(name: String) = scenario.indices.filter { scenario[it] == name }.let { ix -> ix.count { myCand[it] }.toDouble() / ix.size }
        assertTrue("정상 오알람 ${rate("normal")}", rate("normal") <= 0.05)
        assertTrue("심박 +20 검출 ${rate("hr_only")}", rate("hr_only") >= 0.7)
    }

    @Test
    fun forestIsDeterministicAndSmall() {
        val a = IsolationForestModel.fit(train, seed = 42)!!
        val b = IsolationForestModel.fit(train, seed = 42)!!
        test.take(10).forEach { assertEquals(a.score(it), b.score(it), 0.0) }
        assertTrue(a.trees.all { it.nodeCount <= 511 }) // 깊이 8 → 노드 최대 511개
        assertNull(IsolationForestModel.fit(train.take(49)))
    }

    // ------------------------------------------------------------ 도우미

    private fun assertClose(expected: Double, actual: Double, rel: Double) =
        assertTrue("기대 $expected, 실제 $actual", abs(expected - actual) <= rel * maxOf(1.0, abs(expected)))

    private fun spearman(a: DoubleArray, b: DoubleArray): Double {
        fun rank(v: DoubleArray): DoubleArray {
            val order = v.indices.sortedBy { v[it] }
            val r = DoubleArray(v.size)
            order.forEachIndexed { pos, i -> r[i] = pos.toDouble() }
            return r
        }
        val ra = rank(a)
        val rb = rank(b)
        val ma = ra.average()
        val mb = rb.average()
        var num = 0.0
        var da = 0.0
        var db = 0.0
        for (i in ra.indices) {
            num += (ra[i] - ma) * (rb[i] - mb)
            da += (ra[i] - ma) * (ra[i] - ma)
            db += (rb[i] - mb) * (rb[i] - mb)
        }
        return num / kotlin.math.sqrt(da * db)
    }

    private fun doubles(a: JSONArray) = DoubleArray(a.length()) { a.getDouble(it) }
    private fun ints(a: JSONArray) = IntArray(a.length()) { a.getInt(it) }
    private fun booleans(a: JSONArray) = List(a.length()) { a.getBoolean(it) }
    private fun strings(a: JSONArray) = List(a.length()) { a.getString(it) }
    private fun rows(a: JSONArray) = List(a.length()) { doubles(a.getJSONArray(it)) }
}
