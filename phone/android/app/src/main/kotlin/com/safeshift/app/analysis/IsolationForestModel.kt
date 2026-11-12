package com.safeshift.app.analysis

import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * Isolation Forest의 트리 하나. sklearn `tree_`와 같은 배열 구조이고 잎은 left == right == −1이다.
 *
 * sklearn은 입력을 float32로 바꿔 비교(x ≤ 기준값이면 왼쪽)하므로 여기서도 float32로 반올림해 비교한다.
 * 그래야 Python에서 내보낸 트리를 넣었을 때 점수가 같다.
 */
class IsolationTree(
    val left: IntArray,
    val right: IntArray,
    val feature: IntArray,
    val threshold: DoubleArray,
    val nodeSamples: IntArray,
) {
    init {
        val n = left.size
        require(right.size == n && feature.size == n && threshold.size == n && nodeSamples.size == n) { "트리 배열 길이가 다름" }
    }

    /** 경로 길이 = 잎까지 내려간 횟수 + c(잎의 학습 샘플 수). */
    fun pathLength(x: DoubleArray): Double {
        var node = 0
        var depth = 0
        while (left[node] != -1) {
            node = if (f32(x[feature[node]]) <= threshold[node]) left[node] else right[node]
            depth++
        }
        return depth + AnomalyMath.averagePathLength(nodeSamples[node])
    }

    val nodeCount: Int get() = left.size

    companion object {
        internal fun f32(v: Double): Double = v.toFloat().toDouble()
    }
}

/**
 * 특징 세트 하나의 Isolation Forest(13단계 분석기 초안, 데이터가 쌓인 뒤 주 모델).
 *
 * 점수 s = 2^(−평균 경로 길이 / c(maxSamples)), 0~1이고 클수록 이상. 기준값([threshold])은 학습 데이터 점수의 분위수다.
 * 트리는 [fit]으로 폰에서 학습하거나, sklearn에서 내보낸 배열로 만든다(점수 비교 테스트용).
 */
class IsolationForestModel(
    val trees: List<IsolationTree>,
    val maxSamples: Int,
    val threshold: Double,
    val stats: FeatureStats,
) {
    fun score(x: DoubleArray): Double {
        val c = AnomalyMath.averagePathLength(maxSamples)
        if (c == 0.0) return 1.0
        val mean = trees.sumOf { it.pathLength(x) } / trees.size
        return 2.0.pow(-mean / c)
    }

    fun isOutlier(x: DoubleArray): Boolean = score(x) > threshold

    companion object {
        /**
         * 트리 [nTrees]개를 학습한다. 트리마다 [maxSamples]개(데이터가 적으면 전부)를 중복 없이 뽑고,
         * 특징 하나와 자를 값을 무작위로 골라 깊이 ceil(log2(maxSamples))까지 나눈다.
         * 데이터가 [minSamples]보다 적으면 null(마할라노비스나 13-A를 쓴다).
         * 같은 [seed]면 같은 모델이 나온다. sklearn과 난수가 달라 트리는 다르고, 점수 분포가 비슷한지는 테스트로 본다.
         */
        fun fit(
            rows: List<DoubleArray>,
            nTrees: Int = 100,
            maxSamples: Int = 256,
            seed: Long = 0,
            q: Double = 0.99,
            minSamples: Int = 50,
        ): IsolationForestModel? {
            if (rows.size < max(minSamples, 1)) return null
            val data = rows.map { r -> DoubleArray(r.size) { IsolationTree.f32(r[it]) } }
            val psi = min(maxSamples, data.size)
            val maxDepth = ceil(ln(max(psi, 2).toDouble()) / ln(2.0)).toInt()
            val rnd = Random(seed)
            val trees = List(nTrees) {
                val idx = IntArray(data.size) { it }
                for (k in 0 until psi) {
                    val j = rnd.nextInt(k, idx.size)
                    val t = idx[k]; idx[k] = idx[j]; idx[j] = t
                }
                TreeBuilder(data, rnd, maxDepth).build(idx.copyOf(psi))
            }
            val partial = IsolationForestModel(trees, psi, 0.0, FeatureStats.of(rows))
            val scores = DoubleArray(rows.size) { partial.score(rows[it]) }
            return IsolationForestModel(trees, psi, AnomalyMath.quantile(scores, q), partial.stats)
        }
    }

    private class TreeBuilder(val data: List<DoubleArray>, val rnd: Random, val maxDepth: Int) {
        val left = ArrayList<Int>()
        val right = ArrayList<Int>()
        val feature = ArrayList<Int>()
        val threshold = ArrayList<Double>()
        val samples = ArrayList<Int>()

        fun build(idx: IntArray): IsolationTree {
            grow(idx, 0)
            return IsolationTree(left.toIntArray(), right.toIntArray(), feature.toIntArray(),
                threshold.toDoubleArray(), samples.toIntArray())
        }

        private fun grow(idx: IntArray, depth: Int): Int {
            val node = left.size
            left.add(-1); right.add(-1); feature.add(-2); threshold.add(-2.0); samples.add(idx.size)
            if (depth >= maxDepth || idx.size <= 1) return node
            // 값이 모두 같은 특징은 건너뛰고 다른 특징을 고른다. 모두 같으면 잎.
            for (f in (0 until data[0].size).shuffled(rnd)) {
                var lo = Double.POSITIVE_INFINITY
                var hi = Double.NEGATIVE_INFINITY
                for (i in idx) {
                    val v = data[i][f]
                    if (v < lo) lo = v
                    if (v > hi) hi = v
                }
                if (hi <= lo) continue
                var t = lo + rnd.nextDouble() * (hi - lo)
                if (t >= hi) t = lo // [lo, hi) 안: 왼쪽(≤ t)에 lo가, 오른쪽에 hi가 반드시 들어간다
                val l = idx.filter { data[it][f] <= t }.toIntArray()
                val r = idx.filter { data[it][f] > t }.toIntArray()
                feature[node] = f
                threshold[node] = t
                val li = grow(l, depth + 1)
                val ri = grow(r, depth + 1)
                left[node] = li
                right[node] = ri
                return node
            }
            return node
        }
    }
}
