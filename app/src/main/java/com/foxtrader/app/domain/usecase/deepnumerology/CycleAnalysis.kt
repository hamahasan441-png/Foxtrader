package com.foxtrader.app.domain.usecase.deepnumerology

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Cycle, frequency, fractal and phase engines (12-16).
 *
 * Every estimator here is bounded: input length is capped, window sizes are
 * powers of two, and the work per call is O(n log n) at most. Estimators
 * state their delays and edge rules so that a caller never uses a value that
 * depends on data it could not have known at decision time.
 */

/** Engine 12 - harmonic resonance: fundamental cycle, harmonics, coherence and stability. */
object HarmonicResonance {
    const val MIN_WINDOW = 64
    const val MAX_WINDOW = 512

    data class Harmonic(
        val order: Int,
        val frequency: Double,
        val periodBars: Double,
        val amplitude: Double,
        val phaseRad: Double,
        val powerShare: Double,
    )

    data class Result(
        val fundamentalPeriodBars: Double,
        val fundamentalFrequency: Double,
        val harmonics: List<Harmonic>,
        /** Share of variance explained by the harmonic fit, clamped to [0,1]. */
        val coherence: Double,
        /** Similarity of the dominant period between the first and second half, [0,1]. */
        val stability: Double,
        /** Closeness of the second-to-first period ratio to a simple ratio (2, 3/2, 4/3). */
        val harmonicRatio: Double,
        val ratioMatch: Double?,
        val phaseRad: Double,
        val amplitude: Double,
    )

    /**
     * Finds the strongest cycle by autocorrelation of the detrended [values]
     * (usually log closes), fits its harmonics by least squares and reports
     * coherence, stability and ratio agreement.
     */
    fun analyse(values: DoubleArray): Result? {
        if (values.size < MIN_WINDOW) return null
        val n = values.size
        val tail = detrend(values, max(0, n - MAX_WINDOW), n - 1)
        if (tail.isEmpty()) return null
        val m = tail.size
        val period = dominantPeriod(tail) ?: return null
        val freq = 1.0 / period
        val t = DoubleArray(m) { it.toDouble() }
        val fit = harmonicFit(tail, t, freq, 3) ?: return null
        val stability = stability(values, period)
        val second = fit.harmonics.getOrNull(1)?.periodBars ?: period / 2.0
        val ratio = period / second
        val match = simpleRatioMatch(ratio)
        return Result(
            fundamentalPeriodBars = period,
            fundamentalFrequency = freq,
            harmonics = fit.harmonics,
            coherence = fit.r2.coerceIn(0.0, 1.0),
            stability = stability,
            harmonicRatio = ratio,
            ratioMatch = match,
            phaseRad = fit.fundamentalPhase,
            amplitude = fit.fundamentalAmplitude,
        )
    }

    /** Autocorrelation peak between lag 4 and half the window, after the first zero crossing. */
    internal fun dominantPeriod(series: DoubleArray): Double? {
        val n = series.size
        if (n < 16) return null
        val maxLag = min(n / 2, 160)
        val mean = series.average()
        val centered = DoubleArray(n) { series[it] - mean }
        val variance = centered.sumOf { it * it }
        if (variance <= 1e-18) return null
        var bestLag = -1
        var best = 0.0
        var passedZero = false
        for (lag in 2..maxLag) {
            var sum = 0.0
            for (i in 0 until n - lag) sum += centered[i] * centered[i + lag]
            val r = sum / variance
            if (r <= 0.0) {
                passedZero = true
                continue
            }
            if (passedZero && lag >= 4 && r > best) {
                best = r
                bestLag = lag
            }
        }
        if (bestLag < 0) return null
        // Parabolic refinement of the peak for sub-bar resolution.
        fun corr(lag: Int): Double {
            var sum = 0.0
            for (i in 0 until n - lag) sum += centered[i] * centered[i + lag]
            return sum / variance
        }
        if (bestLag <= 2 || bestLag >= maxLag) return bestLag.toDouble()
        val y0 = corr(bestLag - 1)
        val y1 = corr(bestLag)
        val y2 = corr(bestLag + 1)
        val denom = y0 - 2 * y1 + y2
        if (abs(denom) < 1e-12) return bestLag.toDouble()
        val shift = 0.5 * (y0 - y2) / denom
        return (bestLag + shift.coerceIn(-0.5, 0.5)).coerceAtLeast(1.0)
    }

    internal data class Fit(
        val harmonics: List<Harmonic>,
        val r2: Double,
        val fundamentalPhase: Double,
        val fundamentalAmplitude: Double,
    )

    /** Least-squares fit of a constant plus harmonics 1..[orders] of [freq]. */
    internal fun harmonicFit(y: DoubleArray, t: DoubleArray, freq: Double, orders: Int): Fit? {
        val p = 1 + 2 * orders
        if (y.size < p + 2) return null
        // Normal equations A^T A b = A^T y.
        val ata = Array(p) { DoubleArray(p) }
        val aty = DoubleArray(p)
        val row = DoubleArray(p)
        for (i in y.indices) {
            row[0] = 1.0
            for (k in 1..orders) {
                val w = 2.0 * PI * k * freq * t[i]
                row[2 * k - 1] = cos(w)
                row[2 * k] = sin(w)
            }
            for (r in 0 until p) {
                aty[r] += row[r] * y[i]
                for (c in 0 until p) ata[r][c] += row[r] * row[c]
            }
        }
        val beta = solveLinear(ata, aty) ?: return null
        val mean = y.average()
        var sse = 0.0
        var sst = 0.0
        for (i in y.indices) {
            var pred = beta[0]
            for (k in 1..orders) {
                val w = 2.0 * PI * k * freq * t[i]
                pred += beta[2 * k - 1] * cos(w) + beta[2 * k] * sin(w)
            }
            sse += (y[i] - pred).pow(2)
            sst += (y[i] - mean).pow(2)
        }
        val r2 = if (sst > 1e-18) 1.0 - sse / sst else 0.0
        val components = (1..orders).mapNotNull { k ->
            val a = beta[2 * k - 1]
            val b = beta[2 * k]
            val amp = sqrt(a * a + b * b)
            val power = amp * amp * 0.5
            val phase = atan2(b, a)
            Harmonic(k, freq * k, 1.0 / (freq * k), amp, phase, power)
        }
        val totalPower = components.sumOf { it.powerShare }.coerceAtLeast(1e-18)
        val first = components.firstOrNull() ?: return null
        return Fit(
            harmonics = components.map { it.copy(powerShare = it.powerShare / totalPower) },
            r2 = r2,
            fundamentalPhase = first.phaseRad,
            fundamentalAmplitude = first.amplitude,
        )
    }

    /** Stability: agreement of dominant periods measured on the two halves of the lookback. */
    private fun stability(values: DoubleArray, period: Double): Double {
        if (values.size < 2 * MIN_WINDOW) return 0.0
        val half = values.size / 2
        val p1 = dominantPeriod(detrend(values, 0, half - 1)) ?: return 0.0
        val p2 = dominantPeriod(detrend(values, half, values.size - 1)) ?: return 0.0
        val same = 1.0 - abs(p1 - p2) / max(p1, p2).coerceAtLeast(1e-9)
        val consistent = 1.0 - abs(period - (p1 + p2) / 2.0) / period.coerceAtLeast(1e-9)
        return (0.5 * same.coerceIn(0.0, 1.0) + 0.5 * consistent.coerceIn(0.0, 1.0)).coerceIn(0.0, 1.0)
    }

    /** How close [ratio] is to 2, 3/2 or 4/3; 1 = exact match, 0 = far. */
    internal fun simpleRatioMatch(ratio: Double): Double? {
        if (!ratio.isFinite() || ratio <= 0.0) return null
        val targets = doubleArrayOf(2.0, 1.5, 4.0 / 3.0, 1.0)
        val best = targets.minOf { abs(ratio - it) / it }
        return (1.0 - best).coerceIn(0.0, 1.0)
    }

    /** Removes the least-squares line from the slice of values between start and end, inclusive. */
    internal fun detrend(values: DoubleArray, start: Int, end: Int): DoubleArray {
        val from = start.coerceAtLeast(0)
        val to = end.coerceAtMost(values.lastIndex)
        if (to <= from) return DoubleArray(0)
        val n = to - from + 1
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (i in 0 until n) {
            val x = i.toDouble()
            val y = values[from + i]
            sx += x
            sy += y
            sxx += x * x
            sxy += x * y
        }
        val denom = n * sxx - sx * sx
        val slope = if (abs(denom) < 1e-18) 0.0 else (n * sxy - sx * sy) / denom
        val intercept = (sy - slope * sx) / n
        return DoubleArray(n) { values[from + it] - (intercept + slope * it) }
    }

    /** Gaussian elimination with partial pivoting; null for singular systems. */
    internal fun solveLinear(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val m = Array(n) { a[it].copyOf() }
        val x = b.copyOf()
        for (col in 0 until n) {
            var pivot = col
            for (r in col + 1 until n) if (abs(m[r][col]) > abs(m[pivot][col])) pivot = r
            if (abs(m[pivot][col]) < 1e-12) return null
            if (pivot != col) {
                val tmp = m[pivot]; m[pivot] = m[col]; m[col] = tmp
                val tb = x[pivot]; x[pivot] = x[col]; x[col] = tb
            }
            for (r in col + 1 until n) {
                val f = m[r][col] / m[col][col]
                if (f == 0.0) continue
                for (c in col until n) m[r][c] -= f * m[col][c]
                x[r] -= f * x[col]
            }
        }
        val out = DoubleArray(n)
        for (r in n - 1 downTo 0) {
            var s = x[r]
            for (c in r + 1 until n) s -= m[r][c] * out[c]
            out[r] = s / m[r][r]
        }
        return out
    }
}

/** Engine 13 - FFT spectral power, entropy, dominant cycles and noise rejection. */
object FourierEngine {
    const val MAX_FFT = 4096
    const val MIN_FFT = 16

    data class Peak(val periodBars: Double, val frequency: Double, val power: Double, val share: Double)

    data class Spectrum(
        val windowSize: Int,
        val spectralEntropy: Double,
        val peaks: List<Peak>,
        val dominantPeriodBars: Double?,
        val noiseFloor: Double,
        val noiseMultiple: Double,
        /** Highest bin frequency (cycles per bar); no cycle shorter than 2 bars is resolved. */
        val nyquist: Double,
    )

    /** In-place iterative radix-2 Cooley-Tukey FFT. Size must be a power of two. */
    fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        val n = re.size
        require(n == im.size && n > 0 && (n and (n - 1)) == 0) { "FFT size must be a power of two" }
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2.0 * PI / len * (if (inverse) 1.0 else -1.0)
            val wr = cos(ang)
            val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0
                var ci = 0.0
                val half = len / 2
                for (k in 0 until half) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val xr = re[i + k + half]
                    val xi = im[i + k + half]
                    val vr = xr * cr - xi * ci
                    val vi = xr * ci + xi * cr
                    re[i + k] = ur + vr
                    im[i + k] = ui + vi
                    re[i + k + half] = ur - vr
                    im[i + k + half] = ui - vi
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            for (i in 0 until n) {
                re[i] /= n
                im[i] /= n
            }
        }
    }

    /**
     * Power spectrum of the newest power-of-two window that fits in [values].
     * The series is linearly detrended and Hann-windowed to limit leakage.
     * The Nyquist limit is 0.5 cycles per bar; cycles shorter than two bars are not resolved.
     */
    fun spectrum(values: DoubleArray, maxPeaks: Int = 5, noiseMultiple: Double = 3.0): Spectrum? {
        if (values.size < MIN_FFT) return null
        val n = highestPowerOfTwo(values.size.coerceAtMost(MAX_FFT))
        if (n < MIN_FFT) return null
        val tail = values.copyOfRange(values.size - n, values.size)
        // Remove the mean and linear trend before windowing.
        val detrended = HarmonicResonance.detrend(tail, 0, n - 1)
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (i in 0 until n) {
            val hann = 0.5 * (1.0 - cos(2.0 * PI * i / (n - 1)))
            re[i] = detrended[i] * hann
        }
        fft(re, im, inverse = false)
        val half = n / 2
        val power = DoubleArray(half - 1) { k ->
            val idx = k + 1
            re[idx] * re[idx] + im[idx] * im[idx]
        }
        val total = power.sum()
        if (!total.isFinite() || total <= 1e-18) return null
        val pooled = power.sliceArray(0 until power.size.coerceAtMost(half / 2))
        val floor = median(pooled)
        val entropy = -power.sumOf { p ->
            val q = p / total
            if (q > 1e-15) q * ln(q) else 0.0
        } / ln(power.size.coerceAtLeast(2).toDouble())
        val candidates = ArrayList<Int>()
        for (k in power.indices) {
            val left = if (k == 0) 0.0 else power[k - 1]
            val right = if (k == power.lastIndex) 0.0 else power[k + 1]
            if (power[k] > left && power[k] >= right) candidates += k
        }
        var selected = candidates.filter { power[it] > floor * noiseMultiple && power[it] > 0.0 }
            .sortedByDescending { power[it] }
            .take(maxPeaks)
        if (selected.isEmpty()) selected = candidates.sortedByDescending { power[it] }.take(1)
        val peaks = selected.map { k ->
            val freq = (k + 1).toDouble() / n
            Peak(
                periodBars = 1.0 / freq,
                frequency = freq,
                power = power[k] / n,
                share = power[k] / total,
            )
        }
        return Spectrum(
            windowSize = n,
            spectralEntropy = entropy.coerceIn(0.0, 1.0),
            peaks = peaks,
            dominantPeriodBars = peaks.firstOrNull()?.periodBars,
            noiseFloor = floor,
            noiseMultiple = noiseMultiple,
            nyquist = 0.5,
        )
    }

    internal fun highestPowerOfTwo(n: Int): Int {
        if (n <= 1) return 1
        var p = 1
        while (p shl 1 <= n) p = p shl 1
        return p
    }

    internal fun median(values: DoubleArray): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sortedArray()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2.0
    }

    /** Adaptive number of non-overlapping windows for the given length (non-stationarity check). */
    fun adaptiveWindows(length: Int, minWindow: Int = 64): Int = (length / minWindow.coerceAtLeast(MIN_FFT)).coerceIn(1, 8)
}

/** Engine 14 - causal undecimated Haar wavelets (a trous) with explicit delays. */
object WaveletEngine {
    const val MAX_LEVELS = 5
    const val TRANSIENT_Z = 2.0

    data class Level(
        /** Scale in bars: detail j compares bar t with bar t - 2^(j-1). */
        val scaleBars: Int,
        val latestDetail: Double,
        val energy: Double,
        val latestEnergyZ: Double,
        val validBars: Int,
    )

    data class Result(
        val levels: List<Level>,
        /** Mean sign agreement of the newest detail across levels, [-1, 1]. */
        val crossScaleResonance: Double,
        /** True when at least two scales show the same-sign transient above [TRANSIENT_Z]. */
        val transient: Boolean,
        /** Total delay of the coarsest level in bars (its scale). */
        val coarsestDelayBars: Int,
    )

    /**
     * Causal a trous Haar transform:
     * a_0[t] = x[t]; a_j[t] = (a_{j-1}[t] + a_{j-1}[t - 2^(j-1)]) / 2;
     * d_j[t] = a_{j-1}[t] - a_j[t].
     *
     * Each coefficient uses only bars up to t. A coefficient is valid only when
     * t >= 2^j - 1 so that the full support of the filter is inside the data.
     */
    fun analyse(values: DoubleArray, levels: Int = 4): Result? {
        val n = values.size
        if (n < 16) return null
        val maxLevel = min(levels.coerceIn(1, MAX_LEVELS), floor(log2(n.toDouble())).toInt() - 1)
        if (maxLevel < 1) return null
        var approx = values.copyOf()
        val out = ArrayList<Level>(maxLevel)
        for (j in 1..maxLevel) {
            val lag = 1 shl (j - 1)
            val next = DoubleArray(n)
            val detail = DoubleArray(n)
            val validFrom = (1 shl j) - 1
            var count = 0
            var sum = 0.0
            var sumSq = 0.0
            for (t in 0 until n) {
                val prev = if (t - lag >= 0) approx[t - lag] else Double.NaN
                if (t >= validFrom) {
                    next[t] = (approx[t] + prev) / 2.0
                    detail[t] = approx[t] - next[t]
                    count++
                    sum += detail[t]
                    sumSq += detail[t] * detail[t]
                } else {
                    next[t] = approx[t]
                    detail[t] = 0.0
                }
            }
            val mean = if (count > 0) sum / count else 0.0
            val variance = if (count > 1) (sumSq / count - mean * mean).coerceAtLeast(0.0) else 0.0
            val sd = sqrt(variance)
            val latest = if (n - 1 >= validFrom) detail[n - 1] else Double.NaN
            val z = if (sd > 1e-12 && latest.isFinite()) (latest - mean) / sd else 0.0
            out += Level(lag, latest, variance, z, count)
            approx = next
        }
        val signs = out.map { if (it.latestDetail > 0) 1 else if (it.latestDetail < 0) -1 else 0 }
        val resonance = if (signs.isEmpty()) 0.0 else signs.sum().toDouble() / signs.size
        val strongSameSign = signs.count { it != 0 } >= 2 &&
            out.filter { abs(it.latestEnergyZ) >= TRANSIENT_Z }.map { if (it.latestDetail > 0) 1 else -1 }.let { s ->
                s.isNotEmpty() && (s.all { it > 0 } || s.all { it < 0 })
            }
        return Result(out, resonance, strongSameSign, out.last().scaleBars)
    }
}

/** Engine 15 - fractal dimension, Hurst exponent, multifractal width and recurrence. */
object FractalMath {
    const val MIN_SAMPLES = 32

    data class HurstEstimate(
        val hurst: Double,
        val ciLow: Double,
        val ciHigh: Double,
        val rSquared: Double,
        val lags: Int,
        val method: String,
    ) {
        val fractalDimension: Double get() = (2.0 - hurst).coerceIn(1.0, 2.0)
        val uncertainty: Double get() = (ciHigh - ciLow) / 2.0
    }

    /**
     * Variance-of-differences Hurst: Var(x_{t+m} - x_t) scales as m^(2H).
     * The slope of log variance on log lag, divided by 2, estimates H.
     * The 95% interval is the regression slope standard error times 1.96, halved.
     */
    fun varianceHurst(series: DoubleArray, maxLag: Int = 64): HurstEstimate? {
        val n = series.size
        if (n < MIN_SAMPLES) return null
        val cap = min(maxLag, n / 4).coerceAtLeast(4)
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        for (lag in 2..cap) {
            var sum = 0.0
            var count = 0
            for (i in 0 until n - lag) {
                val d = series[i + lag] - series[i]
                if (d.isFinite()) {
                    sum += d * d
                    count++
                }
            }
            if (count == 0) continue
            val variance = sum / count
            if (variance > 1e-18) {
                xs += ln(lag.toDouble())
                ys += ln(variance)
            }
        }
        if (xs.size < 4) return null
        val k = xs.size
        val sx = xs.sum()
        val sy = ys.sum()
        val sxx = xs.sumOf { it * it }
        val sxy = xs.indices.sumOf { xs[it] * ys[it] }
        val denom = k * sxx - sx * sx
        if (abs(denom) < 1e-18) return null
        val slope = (k * sxy - sx * sy) / denom
        val intercept = (sy - slope * sx) / k
        var sse = 0.0
        var sst = 0.0
        val my = sy / k
        for (i in 0 until k) {
            val pred = intercept + slope * xs[i]
            sse += (ys[i] - pred).pow(2)
            sst += (ys[i] - my).pow(2)
        }
        val se = if (k > 2) sqrt((sse / (k - 2)) / (sxx - sx * sx / k)) else 0.0
        val h = slope / 2.0
        val err = 1.96 * se / 2.0
        return HurstEstimate(
            hurst = h,
            ciLow = h - err,
            ciHigh = h + err,
            rSquared = if (sst > 1e-18) 1.0 - sse / sst else 0.0,
            lags = k,
            method = "variance-of-differences",
        )
    }

    /** Classic rescaled-range H over power-of-two chunks (independent cross-check). */
    fun rsHurst(returns: DoubleArray): HurstEstimate? {
        val n = returns.size
        if (n < MIN_SAMPLES) return null
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        var size = 8
        while (size <= n / 2) {
            val chunks = n / size
            var acc = 0.0
            var used = 0
            for (c in 0 until chunks) {
                val start = c * size
                val mean = (start until start + size).sumOf { returns[it] } / size
                var cum = 0.0
                var maxC = Double.NEGATIVE_INFINITY
                var minC = Double.POSITIVE_INFINITY
                var sq = 0.0
                for (i in start until start + size) {
                    val d = returns[i] - mean
                    cum += d
                    maxC = max(maxC, cum)
                    minC = min(minC, cum)
                    sq += d * d
                }
                val sd = sqrt(sq / size)
                if (sd > 1e-12 && maxC > minC) {
                    acc += (maxC - minC) / sd
                    used++
                }
            }
            if (used > 0) {
                xs += ln(size.toDouble())
                ys += ln(acc / used)
            }
            size *= 2
        }
        if (xs.size < 3) return null
        val k = xs.size
        val sx = xs.sum()
        val sy = ys.sum()
        val sxx = xs.sumOf { it * it }
        val sxy = xs.indices.sumOf { xs[it] * ys[it] }
        val denom = k * sxx - sx * sx
        if (abs(denom) < 1e-18) return null
        val slope = (k * sxy - sx * sy) / denom
        val intercept = (sy - slope * sx) / k
        var sse = 0.0
        val my = sy / k
        var sst = 0.0
        for (i in 0 until k) {
            val pred = intercept + slope * xs[i]
            sse += (ys[i] - pred).pow(2)
            sst += (ys[i] - my).pow(2)
        }
        val se = if (k > 2) sqrt((sse / (k - 2)) / (sxx - sx * sx / k)) else 0.0
        return HurstEstimate(
            hurst = slope,
            ciLow = slope - 1.96 * se,
            ciHigh = slope + 1.96 * se,
            rSquared = if (sst > 1e-18) 1.0 - sse / sst else 0.0,
            lags = k,
            method = "rescaled-range",
        )
    }

    /** Box-counting dimension of the normalised price path; ~1 for a straight line, ~2 for a plane filler. */
    fun boxCountingDimension(series: DoubleArray, maxBoxes: Int = 64): Double? {
        if (series.size < MIN_SAMPLES) return null
        val lo = series.min()
        val hi = series.max()
        val range = hi - lo
        if (!range.isFinite() || range <= 1e-12) return null
        val xs = DoubleArray(series.size) { it.toDouble() / (series.size - 1) }
        val ys = DoubleArray(series.size) { (series[it] - lo) / range }
        val logN = ArrayList<Double>()
        val logInv = ArrayList<Double>()
        var boxes = 2
        while (boxes <= maxBoxes) {
            val eps = 1.0 / boxes
            val cells = HashSet<Long>()
            val stepsPerSegment = 16
            for (i in 0 until series.size - 1) {
                for (s in 0 until stepsPerSegment) {
                    val f = s.toDouble() / stepsPerSegment
                    val x = xs[i] + (xs[i + 1] - xs[i]) * f
                    val y = ys[i] + (ys[i + 1] - ys[i]) * f
                    val cx = floor(x / eps).toLong()
                    val cy = floor(y / eps).toLong()
                    // Pack (cx, cy) into a Long and mix it: with the raw packing Long.hashCode()
                    // returned cx only, so every cell of a column landed in one HashMap bucket
                    // and the set treeified. The multiply and xorshift are both bijections, so
                    // distinct cells keep distinct keys.
                    val packed = (cx shl 32) or (cy and 0xFFFFFFFFL)
                    var mixed = packed * -7046029254386353131L
                    mixed = mixed xor (mixed ushr 32)
                    cells += mixed
                }
            }
            if (cells.isNotEmpty()) {
                logN += ln(cells.size.toDouble())
                logInv += ln((1.0 / eps))
            }
            boxes *= 2
        }
        if (logN.size < 3) return null
        val k = logN.size
        val sx = logInv.sum()
        val sy = logN.sum()
        val sxx = logInv.sumOf { it * it }
        val sxy = logInv.indices.sumOf { logInv[it] * logN[it] }
        val denom = k * sxx - sx * sx
        if (abs(denom) < 1e-18) return null
        return ((k * sxy - sx * sy) / denom).coerceIn(0.0, 3.0)
    }

    /** Generalised Hurst h(q) from structure functions E|dx|^q ~ lag^(q*h(q)). */
    fun generalizedHurst(series: DoubleArray, q: Double, maxLag: Int = 32): Double? {
        val n = series.size
        if (n < MIN_SAMPLES || !q.isFinite() || abs(q) < 1e-6) return null
        val cap = min(maxLag, n / 4).coerceAtLeast(4)
        val sd = sqrt(series.sumOf { (it - series.average()).pow(2) } / n).coerceAtLeast(1e-12)
        val floor = sd * 1e-6
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        for (lag in 2..cap) {
            var sum = 0.0
            var count = 0
            for (i in 0 until n - lag) {
                val d = abs(series[i + lag] - series[i]) + floor
                if (d.isFinite()) {
                    sum += d.pow(q)
                    count++
                }
            }
            if (count > 0 && sum.isFinite() && sum > 0.0) {
                xs += ln(lag.toDouble())
                ys += ln(sum / count)
            }
        }
        if (xs.size < 4) return null
        val k = xs.size
        val sx = xs.sum()
        val sy = ys.sum()
        val sxx = xs.sumOf { it * it }
        val sxy = xs.indices.sumOf { xs[it] * ys[it] }
        val denom = k * sxx - sx * sx
        if (abs(denom) < 1e-18) return null
        return ((k * sxy - sx * sy) / denom) / q
    }

    /** Multifractal width h(-2) - h(2); positive width means scale-dependent variability. */
    fun multifractalWidth(series: DoubleArray): Double? {
        val hNeg = generalizedHurst(series, -2.0) ?: return null
        val hPos = generalizedHurst(series, 2.0) ?: return null
        return hNeg - hPos
    }

    /** Recurrence of return signs: share of bars whose direction repeats the previous bar. */
    fun recurrenceRate(returns: DoubleArray): Double {
        if (returns.size < 2) return 0.0
        var repeat = 0
        var total = 0
        for (i in 1 until returns.size) {
            val a = returns[i - 1]
            val b = returns[i]
            if (a == 0.0 || b == 0.0) continue
            total++
            if ((a > 0.0) == (b > 0.0)) repeat++
        }
        return if (total == 0) 0.0 else repeat.toDouble() / total
    }

    data class Result(
        val varianceHurst: HurstEstimate?,
        val rsHurst: HurstEstimate?,
        val boxDimension: Double?,
        val multifractalWidth: Double?,
        val recurrenceRate: Double,
    ) {
        val fractalDimension: Double? get() = varianceHurst?.fractalDimension ?: boxDimension
    }

    fun analyse(logCloses: DoubleArray, returns: DoubleArray): Result = Result(
        varianceHurst = varianceHurst(logCloses),
        rsHurst = rsHurst(returns),
        boxDimension = boxCountingDimension(logCloses.takeLast(256).toDoubleArray()),
        multifractalWidth = multifractalWidth(logCloses.takeLast(256).toDoubleArray()),
        recurrenceRate = recurrenceRate(returns.takeLast(256).toDoubleArray()),
    )
}

/** Engine 16 - causal phase estimation, cross-scale locking and transitions. */
object PhaseSync {
    const val WINDOW = 64
    const val PHASE_LOCK_THRESHOLD = 0.6

    data class Result(
        val pricePhaseRad: Double?,
        val cyclePhaseRad: Double?,
        /** Phase-locking value between price phase and the dominant-cycle phase, [0,1]. */
        val cycleLocking: Double,
        /** Phase-locking value between a fast and a slow phase estimate, [0,1]. */
        val scaleLocking: Double,
        val aligned: Boolean,
        /** Bars of delay in the phase estimate (half the trailing window). */
        val delayBars: Int,
    )

    /**
     * Instantaneous phase from the analytic signal of the trailing [window]
     * ending at [endIndex]. The window is linearly detrended and Hann-weighted
     * so the newest bar does not dominate the transform. Uses no data after
     * [endIndex]; the phase is delayed by about half the window.
     */
    fun analyticPhase(values: DoubleArray, endIndex: Int = values.lastIndex, window: Int = WINDOW): Double? {
        if (endIndex < 0 || endIndex >= values.size) return null
        val w = min(window, endIndex + 1)
        if (w < 8) return null
        val raw = DoubleArray(w) { values[endIndex - w + 1 + it] }
        val detrended = HarmonicResonance.detrend(raw, 0, w - 1)
        var n = 1
        while (n < w) n = n shl 1
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (i in 0 until w) {
            val hann = 0.5 * (1.0 - cos(2.0 * PI * i / (w - 1)))
            re[i] = detrended[i] * hann
        }
        FourierEngine.fft(re, im, inverse = false)
        // Analytic signal: zero negative frequencies, double positive ones.
        im[0] = 0.0
        if (n > 1) im[n / 2] = 0.0
        for (k in 1 until n / 2) {
            re[k] *= 2.0
            im[k] *= 2.0
        }
        for (k in n / 2 + 1 until n) {
            re[k] = 0.0
            im[k] = 0.0
        }
        FourierEngine.fft(re, im, inverse = true)
        val phase = atan2(im[w - 1], re[w - 1])
        return if (phase.isFinite()) phase else null
    }

    /** Phase-locking value: |mean(exp(i(a - b)))| over paired phase samples. */
    fun phaseLockingValue(a: DoubleArray, b: DoubleArray): Double {
        val n = min(a.size, b.size)
        if (n == 0) return 0.0
        var re = 0.0
        var im = 0.0
        for (i in 0 until n) {
            val d = a[i] - b[i]
            re += cos(d)
            im += sin(d)
        }
        return sqrt(re * re + im * im) / n
    }

    /** Circular coherence of one phase series: resultant length in [0,1]. */
    fun circularCoherence(phases: DoubleArray): Double {
        if (phases.isEmpty()) return 0.0
        val re = phases.sumOf { cos(it) }
        val im = phases.sumOf { sin(it) }
        return sqrt(re * re + im * im) / phases.size
    }

    /** Circular mean of phases; null for an empty array. */
    fun circularMean(phases: DoubleArray): Double? {
        if (phases.isEmpty()) return null
        val re = phases.sumOf { cos(it) }
        val im = phases.sumOf { sin(it) }
        if (abs(re) < 1e-15 && abs(im) < 1e-15) return null
        return atan2(im, re)
    }

    /**
     * Causal phase state at the newest bar. The dominant [cyclePeriodBars]
     * sets the reference phase; locking is measured over the last [samples]
     * trailing windows, each of which uses only data up to its own bar.
     */
    fun analyse(logCloses: DoubleArray, cyclePeriodBars: Double?, samples: Int = 12): Result {
        val last = logCloses.lastIndex
        val pricePhase = analyticPhase(logCloses, last, WINDOW)
        if (last < WINDOW + samples) return Result(pricePhase, null, 0.0, 0.0, false, WINDOW / 2)
        val fast = DoubleArray(samples) { analyticPhase(logCloses, last - samples + 1 + it, 32) ?: Double.NaN }
        val slow = DoubleArray(samples) { analyticPhase(logCloses, last - samples + 1 + it, WINDOW) ?: Double.NaN }
        val valid = fast.indices.filter { fast[it].isFinite() && slow[it].isFinite() }
        val scaleLocking = if (valid.size < 4) 0.0 else {
            phaseLockingValue(
                valid.map { fast[it] }.toDoubleArray(),
                valid.map { slow[it] }.toDoubleArray(),
            )
        }
        val period = cyclePeriodBars?.takeIf { it.isFinite() && it >= 2.0 }
        if (period == null) {
            return Result(pricePhase, null, 0.0, scaleLocking, false, WINDOW / 2)
        }
        val cyclePhase = 2.0 * PI * Math.floorMod(last.toLong(), kotlin.math.round(period).toLong().coerceAtLeast(2L)) / period
        val priceSeries = DoubleArray(samples) { analyticPhase(logCloses, last - samples + 1 + it, WINDOW) ?: Double.NaN }
        val cycleSeries = DoubleArray(samples) { i ->
            val bar = (last - samples + 1 + i).toLong()
            2.0 * PI * Math.floorMod(bar, kotlin.math.round(period).toLong().coerceAtLeast(2L)) / period
        }
        val ok = priceSeries.indices.filter { priceSeries[it].isFinite() }
        val cycleLock = if (ok.size < 4) 0.0 else phaseLockingValue(
            ok.map { priceSeries[it] }.toDoubleArray(),
            ok.map { cycleSeries[it] }.toDoubleArray(),
        )
        return Result(
            pricePhaseRad = pricePhase,
            cyclePhaseRad = cyclePhase,
            cycleLocking = cycleLock,
            scaleLocking = scaleLocking,
            aligned = cycleLock >= PHASE_LOCK_THRESHOLD && scaleLocking >= PHASE_LOCK_THRESHOLD,
            delayBars = WINDOW / 2,
        )
    }
}

/** Small shared statistics helpers for numerical modules. */
internal object NumericStats {
    fun mean(values: DoubleArray): Double = if (values.isEmpty()) 0.0 else values.sum() / values.size

    fun std(values: DoubleArray): Double {
        if (values.size < 2) return 0.0
        val m = mean(values)
        return sqrt(values.sumOf { (it - m) * (it - m) } / (values.size - 1))
    }
}

/** Suppress unused warnings for math helpers kept as part of the public formula surface. */
internal val numerologyMathVersion: String = "deep-numerology-1.0"
