package com.safeshift.app.analysis

import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/*
 * 13단계 분석기 초안: 판정 규칙(특징 세트, 분위수, 위험 방향, 지속 조건).
 * Python Analysis/anomaly/rules.py와 정의가 같아야 한다. 같은 입력이면 같은 판정이 나오는지
 * AnomalyModelsTest가 Python이 만든 기준값(src/test/resources/anomaly/)으로 확인한다.
 * 아직 수신 서비스·상태 엔진에 연결하지 않았다(팀 합의 뒤 13단계에서 연결).
 */

/**
 * 1분 구간 요약에서 모델에 넣는 특징 세트.
 *
 * [dangerSigns]: 그 특징이 커질 때 위험해지면 +1, 작아질 때 위험해지면 −1, 방향과 무관하면 0.
 * - STATIC(정지 등급): 심박 ↑, RMSSD ↓ 가 위험 방향
 * - MOVING(가벼움·활동 등급): 같은 활동 강도에서 심박 ↑ 가 위험 방향. 가속도(acc_log = ln(1 + 10초 SD 중앙값))는 맥락이라 0
 */
enum class FeatureSet(val features: List<String>, val dangerSigns: IntArray) {
    STATIC(listOf("hr_mean", "rmssd"), intArrayOf(1, -1)),
    MOVING(listOf("hr_mean", "acc_log"), intArrayOf(1, 0)),
}

object AnomalyMath {
    const val EULER_GAMMA = 0.5772156649015329

    /** 선형 보간 분위수(numpy.quantile 기본값과 같음). */
    fun quantile(values: DoubleArray, q: Double): Double {
        require(values.isNotEmpty()) { "빈 배열의 분위수" }
        val s = values.sortedArray()
        val pos = q * (s.size - 1)
        val lo = floor(pos).toInt()
        val hi = min(lo + 1, s.size - 1)
        return s[lo] + (s[hi] - s[lo]) * (pos - lo)
    }

    /** c(n): 샘플 n개짜리 이진 탐색 트리에서 실패한 검색의 평균 경로 길이(sklearn `_average_path_length`). */
    fun averagePathLength(n: Int): Double = when {
        n <= 1 -> 0.0
        n == 2 -> 1.0
        else -> 2.0 * (ln(n - 1.0) + EULER_GAMMA) - 2.0 * (n - 1.0) / n
    }
}

/** 위험 방향 판정용 특징별 평균·표준편차. */
class FeatureStats(val mean: DoubleArray, val std: DoubleArray) {
    fun z(x: DoubleArray): DoubleArray = DoubleArray(x.size) { if (std[it] > 0) (x[it] - mean[it]) / std[it] else 0.0 }

    companion object {
        /** 모표준편차(n으로 나눔, numpy `std` 기본값). */
        fun of(rows: List<DoubleArray>): FeatureStats {
            val d = rows[0].size
            val mean = DoubleArray(d) { j -> rows.sumOf { it[j] } / rows.size }
            val std = DoubleArray(d) { j -> sqrt(rows.sumOf { (it[j] - mean[j]) * (it[j] - mean[j]) } / rows.size) }
            return FeatureStats(mean, std)
        }
    }
}

object DangerRule {
    /** 위험 방향 점수 = Σ 부호 × z. 0보다 크면 위험 방향으로 벗어났다. */
    fun directionScore(z: DoubleArray, signs: IntArray): Double = z.indices.sumOf { signs[it] * z[it] }

    /**
     * 위험 방향인지: 방향 점수 > 0 이고, 어떤 신호도 반대(좋은) 방향으로 [oppositeLimit]σ 넘게 벗어나지 않았다.
     * 심박 ↑ 인데 RMSSD도 크게 ↑ 처럼 함께 나오기 어려운 조합은 센서 이상일 가능성이 커서 알리지 않고 품질 확인으로 돌린다.
     */
    fun isDanger(z: DoubleArray, signs: IntArray, oppositeLimit: Double = 2.0): Boolean {
        if (directionScore(z, signs) <= 0) return false
        return z.indices.filter { signs[it] != 0 }.all { signs[it] * z[it] > -oppositeLimit }
    }
}

/**
 * 지속 조건: 최근 [m]분(분 번호 기준) 안에 이상 구간이 [n]개 이상이면 참.
 * 측정이 없던 분은 이상이 아닌 것으로 센다. 분 번호는 늘어나는 순서로 넣는다.
 */
class PersistenceRule(val n: Int = 3, val m: Int = 5) {
    private val flagged = ArrayDeque<Long>()

    init {
        require(n in 1..m) { "1 ≤ n ≤ m 이어야 함" }
    }

    fun update(minute: Long, flag: Boolean): Boolean {
        while (flagged.isNotEmpty() && flagged.first() <= minute - m) flagged.removeFirst()
        if (flag) flagged.addLast(minute)
        return flagged.size >= n
    }
}
