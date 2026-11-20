package com.safeshift.app.analysis

import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/*
 * Isolation Forest (PR #69 초안을 가져와 sklearn IsolationForest(contamination=c) 의 판정 기준에 맞춤).
 * 폰에서 학습하므로 sklearn 과 난수가 달라 트리는 다르다. sklearn 에서 내보낸 트리를 넣으면 점수가 같고(1e-12),
 * Kotlin 으로 학습한 숲은 판정 일치율로 비교한다 (AnalyzerParityTest).
 */

internal const val EULER_GAMMA = 0.5772156649015329

/** c(n): 샘플 n개 이진 탐색 트리의 실패 검색 평균 경로 길이 (sklearn _average_path_length). */
internal fun averagePathLength(n: Int): Double = when {
    n <= 1 -> 0.0
    n == 2 -> 1.0
    else -> 2.0 * (ln(n - 1.0) + EULER_GAMMA) - 2.0 * (n - 1.0) / n
}

/** 트리 하나. sklearn tree_ 와 같은 배열 구조, 잎은 left == right == −1. 비교는 float32 로 (sklearn 이 입력을 float32 로 바꿈). */
class IsolationTree(
    val left: IntArray,
    val right: IntArray,
    val feature: IntArray,
    val threshold: DoubleArray,
    val nodeSamples: IntArray,
) {
    fun pathLength(x: DoubleArray): Double {
        var node = 0
        var depth = 0
        while (left[node] != -1) {
            node = if (f32(x[feature[node]]) <= threshold[node]) left[node] else right[node]
            depth++
        }
        return depth + averagePathLength(nodeSamples[node])
    }

    val nodeCount: Int get() = left.size

    companion object {
        internal fun f32(v: Double): Double = v.toFloat().toDouble()
    }
}

/**
 * 점수 s = 2^(−평균 경로 길이 / c(maxSamples)), 클수록 이상. [threshold] 를 넘으면 이상(sklearn predict −1).
 * sklearn 의 offset_ = 학습 점수(−s)의 contamination 분위수이므로 threshold = −offset_ 이다.
 */
class IsolationForestModel(val trees: List<IsolationTree>, val maxSamples: Int, val threshold: Double) {
    fun score(x: DoubleArray): Double {
        val c = averagePathLength(maxSamples)
        if (c == 0.0) return 1.0
        val mean = trees.sumOf { it.pathLength(x) } / trees.size
        return 2.0.pow(-mean / c)
    }

    fun isOutlier(x: DoubleArray): Boolean = score(x) > threshold

    companion object {
        /** 트리 nTrees 개. 트리마다 maxSamples 개(적으면 전부)를 중복 없이 뽑아 깊이 ceil(log2(ψ))까지 무작위로 나눈다. */
        fun fit(rows: List<DoubleArray>, nTrees: Int = 100, maxSamples: Int = 256, seed: Long = 0, contamination: Double = 0.05): IsolationForestModel? {
            if (rows.isEmpty()) return null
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
            val partial = IsolationForestModel(trees, psi, 0.0)
            val scores = DoubleArray(rows.size) { partial.score(rows[it]) }
            // sklearn: offset_ = percentile(−s, 100 × contamination) → 이상 = s > −offset_ = quantile(s, 1 − contamination)
            return IsolationForestModel(trees, psi, -Stats.quantile(DoubleArray(scores.size) { -scores[it] }, contamination))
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
            return IsolationTree(left.toIntArray(), right.toIntArray(), feature.toIntArray(), threshold.toDoubleArray(), samples.toIntArray())
        }

        private fun grow(idx: IntArray, depth: Int): Int {
            val node = left.size
            left.add(-1); right.add(-1); feature.add(-2); threshold.add(-2.0); samples.add(idx.size)
            if (depth >= maxDepth || idx.size <= 1) return node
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
                if (t >= hi) t = lo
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
