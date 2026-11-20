package com.safeshift.app.analysis

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * 13단계 분석기 Kotlin 이식의 수학 도우미. Python(numpy·pandas·scipy)과 같은 정의를 쓴다.
 * 분석기 전체는 Analysis/anomaly/ 의 Python 버전을 옮긴 것이고, 같은 입력이면 같은 값이 나오는지
 * src/test 의 AnalyzerParityTest 가 Python 이 만든 기준값(src/test/resources/analysis/)으로 확인한다.
 */

/**
 * 분석기 시각: 기기 현지 벽시계를 UTC 로 본 epoch 밀리초. Python 분석(시간대 없는 pandas Timestamp)과 같게
 * "그날 0시"가 하루 칸의 경계가 되도록 이렇게 둔다. 폰에서 넣을 때는 `System.currentTimeMillis() + 현지 오프셋`.
 */
object WallClock {
    private val ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS")
    private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val HM = DateTimeFormatter.ofPattern("HH:mm")

    fun of(t: Long): LocalDateTime = LocalDateTime.ofEpochSecond(Math.floorDiv(t, 1000L), (Math.floorMod(t, 1000L) * 1_000_000).toInt(), ZoneOffset.UTC)
    fun ms(dt: LocalDateTime): Long = dt.toInstant(ZoneOffset.UTC).toEpochMilli()

    /**
     * "2026-11-23T09:00:00.000" → 시각. pandas Timestamp 처럼 초·소수 초가 없거나("2026-11-23T09:00") 날짜와 시각 사이가 빈칸이어도
     * 읽는다. 시간대가 붙어 있으면("+09:00") 적힌 벽시계 시각을 그대로 쓴다. 밀리초 아래는 버린다.
     */
    fun parse(s: String): Long {
        val text = s.trim().replaceFirst(' ', 'T')
        val dt = try {
            LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
        } catch (e: DateTimeParseException) {
            OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toLocalDateTime()
        }
        return ms(dt.withNano(dt.nano / 1_000_000 * 1_000_000))
    }

    /**
     * 폰 epoch 밀리초(`raw_samples.measured_at`, `work_events` 시각) → 분석기 시각. 폰 시간대 [zone] 의 그 순간 오프셋을 더한다.
     * CSV 내보내기가 같은 시간대로 시각 글자를 쓰고 분석이 그 글자를 읽는 것과 같다.
     */
    fun fromEpoch(epochMs: Long, zone: TimeZone = TimeZone.getDefault()): Long = epochMs + zone.getOffset(epochMs)

    fun year(t: Long): Int = of(t).year
    fun date(t: Long): String = of(t).format(DATE)
    fun hhmm(t: Long): String = of(t).format(HM)
    fun iso(t: Long): String = of(t).format(ISO)
}

/**
 * Python 의 숫자 문자열 포맷(반올림은 정확한 이진 값의 짝수 반올림)과 같은 결과를 내는 포맷.
 * NaN·무한대는 Python 처럼 "nan"·"inf"·"-inf"(퍼센트는 "nan%"·"+inf%"…)로 찍는다. BigDecimal 은 이 값을 받지 못해
 * 그대로 넘기면 하루 분석이 예외로 멈춘다 (PR #126 리뷰 1번: 추세 규칙에서 첫 비율이 0 이면 −inf).
 */
internal object PyFmt {
    /** NaN·무한대의 Python 글자 (부호 '+' 를 붙이는 포맷이면 sign). 보통 수면 null. */
    private fun special(x: Double, sign: Boolean): String? = when {
        x.isNaN() -> if (sign) "+nan" else "nan"
        x == Double.POSITIVE_INFINITY -> if (sign) "+inf" else "inf"
        x == Double.NEGATIVE_INFINITY -> "-inf"
        else -> null
    }

    fun f(x: Double, digits: Int): String {
        special(x, false)?.let { return it }
        val v = BigDecimal(x).setScale(digits, RoundingMode.HALF_EVEN)
        // Python 은 −0.4 → "-0" 처럼 부호를 남긴다 (BigDecimal 에는 −0 이 없음)
        return if (v.signum() == 0 && (x < 0 || 1.0 / x < 0)) "-" + v.toPlainString() else v.toPlainString()
    }

    /**
     * f"{x:.0%}" / f"{x:+.0%}". Python 은 x × 100 을 부동소수점으로 먼저 곱한 뒤 반올림한다(0.415 → 41.5 → "42%").
     * 정확한 이진 값으로 곱하면 41.4999… → "41%" 가 되어 실측 비교에서 메모 하나가 달랐다 (11-20).
     */
    fun pct(x: Double, digits: Int = 0, sign: Boolean = false): String {
        special(x, sign)?.let { return "$it%" }
        val v = BigDecimal(x * 100.0).setScale(digits, RoundingMode.HALF_EVEN)
        val negZero = v.signum() == 0 && x < 0
        val s = (if (negZero) "-" else "") + v.toPlainString()
        return (if (sign && v.signum() >= 0 && !negZero) "+" else "") + s + "%"
    }

    /** round(x, n) — 정확한 이진 값을 짝수 반올림. */
    fun round(x: Double, n: Int): Double = if (x.isNaN() || x.isInfinite()) x else BigDecimal(x).setScale(n, RoundingMode.HALF_EVEN).toDouble()
}

object Stats {
    /** numpy median: 짝수 개면 가운데 둘의 평균. 비면 NaN. */
    fun median(values: DoubleArray): Double {
        if (values.isEmpty()) return Double.NaN
        val s = values.sortedArray()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2.0
    }

    fun median(values: List<Double>): Double = median(values.toDoubleArray())

    fun mean(values: DoubleArray): Double = if (values.isEmpty()) Double.NaN else values.sum() / values.size

    /** 표본 표준편차(ddof). 값이 ddof 개 이하면 NaN. */
    fun std(values: DoubleArray, ddof: Int = 1): Double {
        val n = values.size
        if (n <= ddof) return Double.NaN
        val m = values.sum() / n
        var s = 0.0
        for (v in values) s += (v - m) * (v - m)
        return sqrt(s / (n - ddof))
    }

    /** 선형 보간 분위수(numpy.quantile·percentile 기본값). */
    fun quantile(values: DoubleArray, q: Double): Double {
        require(values.isNotEmpty()) { "빈 배열의 분위수" }
        val s = values.sortedArray()
        val pos = q * (s.size - 1)
        val lo = floor(pos).toInt()
        val hi = min(lo + 1, s.size - 1)
        return s[lo] + (s[hi] - s[lo]) * (pos - lo)
    }
}

object LinAlg {
    /** 부분 피벗 가우스-조르당 역행렬 (PR #69 와 같음). */
    fun invert(a: Array<DoubleArray>): Array<DoubleArray> {
        val d = a.size
        val m = Array(d) { i -> DoubleArray(2 * d) { j -> if (j < d) a[i][j] else if (j - d == i) 1.0 else 0.0 } }
        for (c in 0 until d) {
            val p = (c until d).maxBy { abs(m[it][c]) }
            require(abs(m[p][c]) > 1e-300) { "역행렬이 없음" }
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

    /** 대칭 행렬의 고유값·고유벡터(야코비 회전). 열 k 가 고유값 k 의 벡터. 특징이 몇 개뿐인 작은 행렬용. */
    fun symmetricEigen(a: Array<DoubleArray>): Pair<DoubleArray, Array<DoubleArray>> {
        val n = a.size
        val m = Array(n) { a[it].copyOf() }
        val v = Array(n) { i -> DoubleArray(n) { j -> if (i == j) 1.0 else 0.0 } }
        for (sweep in 0 until 100) {
            var off = 0.0
            for (i in 0 until n) for (j in i + 1 until n) off += m[i][j] * m[i][j]
            if (off < 1e-300) break   // 대각만 남음 (수렴)
            for (p in 0 until n) for (q in p + 1 until n) {
                if (abs(m[p][q]) < 1e-300) continue
                val theta = (m[q][q] - m[p][p]) / (2 * m[p][q])
                val t = (if (theta >= 0) 1.0 else -1.0) / (abs(theta) + sqrt(theta * theta + 1))
                val c = 1 / sqrt(t * t + 1)
                val s = t * c
                for (k in 0 until n) {
                    val mkp = m[k][p]; val mkq = m[k][q]
                    m[k][p] = c * mkp - s * mkq
                    m[k][q] = s * mkp + c * mkq
                }
                for (k in 0 until n) {
                    val mpk = m[p][k]; val mqk = m[q][k]
                    m[p][k] = c * mpk - s * mqk
                    m[q][k] = s * mpk + c * mqk
                }
                for (k in 0 until n) {
                    val vkp = v[k][p]; val vkq = v[k][q]
                    v[k][p] = c * vkp - s * vkq
                    v[k][q] = s * vkp + c * vkq
                }
            }
        }
        return DoubleArray(n) { m[it][it] } to v
    }

    /**
     * 최소제곱 해(numpy.linalg.lstsq, rcond=None 과 같은 최소 노름 해). X 는 행 n × 열 p.
     * 특이값 σ = √(XᵀX 고유값) 이 eps × max(n, p) × σ_max 이하인 방향은 버린다.
     */
    fun lstsq(x: Array<DoubleArray>, y: DoubleArray): DoubleArray {
        val n = x.size
        val p = x[0].size
        val xtx = Array(p) { i -> DoubleArray(p) { j -> (0 until n).sumOf { x[it][i] * x[it][j] } } }
        val xty = DoubleArray(p) { i -> (0 until n).sumOf { x[it][i] * y[it] } }
        val (lam, vec) = symmetricEigen(xtx)
        val sig = DoubleArray(p) { sqrt(max(lam[it], 0.0)) }
        val cut = Math.ulp(1.0) * max(n, p) * (sig.maxOrNull() ?: 0.0)
        val out = DoubleArray(p)
        for (k in 0 until p) {
            if (sig[k] <= cut) continue
            val proj = (0 until p).sumOf { vec[it][k] * xty[it] } / lam[k]
            for (i in 0 until p) out[i] += vec[i][k] * proj
        }
        return out
    }

    /** numpy.linalg.matrix_rank (특이값 > σ_max × max(n, p) × eps 인 수). 대칭 행렬용. */
    fun rankSymmetric(a: Array<DoubleArray>): Int {
        val (lam, _) = symmetricEigen(a)
        val s = lam.map { abs(it) }
        val tol = (s.maxOrNull() ?: 0.0) * a.size * Math.ulp(1.0)
        return s.count { it > tol }
    }
}

/** F 분포 분위수(scipy.stats.f.ppf). 정규화 불완전 베타 함수를 이분법으로 뒤집는다. */
object FDist {
    fun ppf(p: Double, d1: Double, d2: Double): Double {
        val a = d1 / 2
        val b = d2 / 2
        var lo = 0.0
        var hi = 1.0
        repeat(200) {
            val mid = (lo + hi) / 2
            if (betaInc(a, b, mid) < p) lo = mid else hi = mid
        }
        val x = (lo + hi) / 2
        return d2 * x / (d1 * (1 - x))
    }

    fun cdf(f: Double, d1: Double, d2: Double): Double = betaInc(d1 / 2, d2 / 2, d1 * f / (d1 * f + d2))

    /** 정규화 불완전 베타 함수 I_x(a, b) (연분수, Numerical Recipes betacf). */
    fun betaInc(a: Double, b: Double, x: Double): Double {
        if (x <= 0) return 0.0
        if (x >= 1) return 1.0
        val front = exp(lnGamma(a + b) - lnGamma(a) - lnGamma(b) + a * ln(x) + b * ln(1 - x))
        return if (x < (a + 1) / (a + b + 2)) front * betaCf(a, b, x) / a else 1 - front * betaCf(b, a, 1 - x) / b
    }

    private fun betaCf(a: Double, b: Double, x: Double): Double {
        val tiny = 1e-300
        var c = 1.0
        var d = 1 - (a + b) * x / (a + 1)
        if (abs(d) < tiny) d = tiny
        d = 1 / d
        var h = d
        for (m in 1..1000) {
            val m2 = 2 * m
            var aa = m * (b - m) * x / ((a + m2 - 1) * (a + m2))
            d = 1 + aa * d; if (abs(d) < tiny) d = tiny
            c = 1 + aa / c; if (abs(c) < tiny) c = tiny
            d = 1 / d
            h *= d * c
            aa = -(a + m) * (a + b + m) * x / ((a + m2) * (a + m2 + 1))
            d = 1 + aa * d; if (abs(d) < tiny) d = tiny
            c = 1 + aa / c; if (abs(c) < tiny) c = tiny
            d = 1 / d
            val del = d * c
            h *= del
            if (abs(del - 1) < 1e-16) break
        }
        return h
    }

    /** ln Γ(x), 란초스 근사(g = 7, 계수 9개, 상대 오차 1e-15 수준). */
    fun lnGamma(x: Double): Double {
        if (x < 0.5) return ln(Math.PI / Math.sin(Math.PI * x)) - lnGamma(1 - x)
        val g = 7.0
        val c = doubleArrayOf(0.99999999999980993, 676.5203681218851, -1259.1392167224028, 771.32342877765313,
            -176.61502916214059, 12.507343278686905, -0.13857109526572012, 9.9843695780195716e-6, 1.5056327351493116e-7)
        val xx = x - 1
        var s = c[0]
        for (i in 1 until 9) s += c[i] / (xx + i)
        val t = xx + g + 0.5
        return 0.5 * ln(2 * Math.PI) + (xx + 0.5) * ln(t) - t + ln(s)
    }
}
