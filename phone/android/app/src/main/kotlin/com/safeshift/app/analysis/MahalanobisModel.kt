package com.safeshift.app.analysis

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 활동 등급 하나의 마할라노비스 거리 모델(13단계 분석기 초안, 학습 초기·대체 모델).
 *
 * 학습은 평균과 공분산(n으로 나눔, sklearn `EmpiricalCovariance`와 같음)을 구하는 것뿐이고, 기준값([threshold])은
 * 학습 데이터 거리의 분위수다. Python `Analysis/anomaly/models.py`의 `MahalanobisModel.fit`과 절차가 같다.
 */
class MahalanobisModel(
    val mean: DoubleArray,
    val cov: Array<DoubleArray>,
    val inv: Array<DoubleArray>,
    val threshold: Double,
    val nTrain: Int,
    val nKept: Int,
) {
    val stats: FeatureStats get() = FeatureStats(mean, DoubleArray(mean.size) { sqrt(cov[it][it]) })

    fun d2(x: DoubleArray): Double = squaredDistance(x, mean, inv)

    fun distance(x: DoubleArray): Double = sqrt(max(d2(x), 0.0))

    fun isOutlier(x: DoubleArray): Boolean = distance(x) > threshold

    companion object {
        /**
         * 1) 전체로 평균·공분산 → 2) 거리가 먼 상위 [trimPercent]%를 빼고 다시 계산 → 3) 전체 거리의 [q] 분위수가 기준.
         * 데이터가 특징 수 × [minPerFeature]보다 적으면 null(그 등급은 13-A로 판정한다).
         * [ridge]: 값이 거의 변하지 않는 특징이 있어도 역행렬이 깨지지 않게 공분산 대각에 (ridge × 대각 평균)을 더한다.
         */
        fun fit(
            rows: List<DoubleArray>,
            trimPercent: Int = 5,
            ridge: Double = 1e-6,
            q: Double = 0.99,
            minPerFeature: Int = 10,
        ): MahalanobisModel? {
            if (rows.isEmpty()) return null
            val n = rows.size
            val d = rows[0].size
            if (n < minPerFeature * d) return null
            val first = estimate(rows, ridge)
            val d2 = DoubleArray(n) { squaredDistance(rows[it], first.mean, first.inv) }
            // 정렬은 안정 정렬(같은 거리면 원래 순서) — numpy argsort(kind="stable")와 같게
            val kept = rows.indices.sortedBy { d2[it] }.take(n - n * trimPercent / 100).map { rows[it] }
            val fin = estimate(kept, ridge)
            val dist = DoubleArray(n) { sqrt(max(squaredDistance(rows[it], fin.mean, fin.inv), 0.0)) }
            return MahalanobisModel(fin.mean, fin.cov, fin.inv, AnomalyMath.quantile(dist, q), n, kept.size)
        }

        private class Estimate(val mean: DoubleArray, val cov: Array<DoubleArray>, val inv: Array<DoubleArray>)

        private fun estimate(rows: List<DoubleArray>, ridge: Double): Estimate {
            val n = rows.size
            val d = rows[0].size
            val mean = DoubleArray(d) { j -> rows.sumOf { it[j] } / n }
            val cov = Array(d) { i ->
                DoubleArray(d) { j -> rows.sumOf { (it[i] - mean[i]) * (it[j] - mean[j]) } / n }
            }
            if (ridge > 0) {
                val add = ridge * (0 until d).sumOf { cov[it][it] } / d
                for (i in 0 until d) cov[i][i] += add
            }
            return Estimate(mean, cov, invert(cov))
        }

        private fun squaredDistance(x: DoubleArray, mean: DoubleArray, inv: Array<DoubleArray>): Double {
            val d = mean.size
            var s = 0.0
            for (i in 0 until d) for (j in 0 until d) s += (x[i] - mean[i]) * inv[i][j] * (x[j] - mean[j])
            return s
        }

        /** 부분 피벗 가우스-조르당 역행렬. 특징이 몇 개뿐이라 이것으로 충분하다. */
        internal fun invert(a: Array<DoubleArray>): Array<DoubleArray> {
            val d = a.size
            val m = Array(d) { i -> DoubleArray(2 * d) { j -> if (j < d) a[i][j] else if (j - d == i) 1.0 else 0.0 } }
            for (c in 0 until d) {
                val p = (c until d).maxBy { abs(m[it][c]) }
                require(abs(m[p][c]) > 1e-300) { "공분산 행렬의 역행렬이 없음" }
                val tmp = m[c]; m[c] = m[p]; m[p] = tmp
                val pv = m[c][c]
                for (j in 0 until 2 * d) m[c][j] /= pv
                for (r in 0 until d) {
                    if (r == c) continue
                    val f = m[r][c]
                    if (f != 0.0) for (j in 0 until 2 * d) m[r][j] -= f * m[c][j]
                }
            }
            return Array(d) { i -> DoubleArray(d) { j -> m[i][j + d] } }
        }
    }
}
