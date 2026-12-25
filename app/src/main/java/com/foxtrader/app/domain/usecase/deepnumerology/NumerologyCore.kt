package com.foxtrader.app.domain.usecase.deepnumerology

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Numerical foundation for Deep Numerology (engines 03-10).
 *
 * Every function here is a pure, deterministic formula. The formulas are
 * experimental hypotheses about price-time geometry, not market laws. Each
 * function documents its domain and its behaviour for zero, negative and
 * non-finite input so that callers can reject bad values explicitly.
 */

/** Engine 06 - digital root and digit sums on a tick-normalised integer grid. */
object DigitalRoot {
    const val BASE = 10

    /**
     * DR(n) = 1 + ((|n| - 1) mod (base - 1)) for n != 0; DR(0) = 0.
     * The sign is dropped because price tick indices are compared by magnitude.
     * `base` must be at least 2. For base 2 every positive number has root 1.
     */
    fun of(n: Long, base: Int = BASE): Int {
        require(base >= 2) { "base must be at least 2" }
        val m = abs(n)
        if (m == 0L) return 0
        return (1L + (m - 1L) % (base - 1L)).toInt()
    }

    /** Repeated decimal digit sum of |n|; equals [of] for base 10. */
    fun iteratedDigitSum(n: Long): Int {
        var v = abs(n)
        if (v == 0L) return 0
        while (v >= 10L) {
            var sum = 0L
            while (v > 0L) {
                sum += v % 10L
                v /= 10L
            }
            v = sum
        }
        return v.toInt()
    }

    /** Integer tick index of [price] on a grid with step [tick], or null for invalid input. */
    fun tickIndex(price: Double, tick: Double): Long? {
        if (!price.isFinite() || !tick.isFinite() || tick <= 0.0) return null
        val raw = price / tick
        if (!raw.isFinite() || abs(raw) > 9.0e18) return null
        return raw.roundToLong()
    }

    /** Digital root of every tick index in [tickIndices]. */
    fun series(tickIndices: LongArray, base: Int = BASE): IntArray =
        IntArray(tickIndices.size) { of(tickIndices[it], base) }

    /** Bars where the digital root changes from the previous bar. */
    fun transitions(tickIndices: LongArray, base: Int = BASE): IntArray {
        if (tickIndices.isEmpty()) return IntArray(0)
        val roots = series(tickIndices, base)
        val out = ArrayList<Int>(4)
        for (i in 1 until roots.size) if (roots[i] != roots[i - 1]) out += i
        return out.toIntArray()
    }

    /** Alternative bases used as matched controls during validation. */
    val alternativeBases: IntArray get() = intArrayOf(8, 9, 11, 12)
}

/** Engine 07 - modular arithmetic on price ticks and bar time. */
object ModularArithmetic {
    const val DEFAULT_MODULUS = 144
    val moduli: IntArray get() = intArrayOf(9, 12, 16, 24, 36, 60, 72, 144)
    val controlModuli: IntArray get() = intArrayOf(7, 11, 13, 17, 19)

    /** Non-negative remainder; unlike `%` this never returns a negative value. */
    fun mod(x: Long, modulus: Int): Int {
        require(modulus > 0) { "modulus must be positive" }
        return Math.floorMod(x, modulus.toLong()).toInt()
    }

    fun priceResidue(price: Double, tick: Double, modulus: Int): Int? {
        val idx = DigitalRoot.tickIndex(price, tick) ?: return null
        return mod(idx, modulus)
    }

    /** Bar number inside the modulus, counted from [barOpenUtcMs] on a fixed [barMs] grid. */
    fun timeResidue(barOpenUtcMs: Long, barMs: Long, modulus: Int): Int {
        require(barMs > 0L) { "barMs must be positive" }
        return mod(Math.floorDiv(barOpenUtcMs, barMs), modulus)
    }

    /** Joint state packs the price residue and the time residue into one integer. */
    fun jointState(priceResidue: Int, timeResidue: Int, modulus: Int): Int =
        priceResidue * modulus + timeResidue

    /** Linear congruence x' = (a*x + c) mod m. Defaults are the classic LCG constants. */
    fun next(state: Long, modulus: Int, a: Long = 1_103_515_245L, c: Long = 12_345L): Int {
        require(modulus > 0)
        return mod(Math.floorMod(a, modulus.toLong()) * mod(state, modulus) + c, modulus)
    }

    /** First `count` price levels above (or below) [anchorPrice] whose tick index is 0 mod [modulus]. */
    fun levels(anchorPrice: Double, tick: Double, modulus: Int, count: Int, up: Boolean = true): List<Double> {
        require(modulus > 0 && count >= 0)
        val anchor = DigitalRoot.tickIndex(anchorPrice, tick) ?: return emptyList()
        val out = ArrayList<Double>(count)
        var k = if (up) anchor + 1 else anchor - 1
        val step = if (up) 1L else -1L
        while (out.size < count) {
            if (mod(k, modulus) == 0) {
                val price = k * tick
                if (price > 0.0) out += price
            }
            if (up && k > Long.MAX_VALUE - 1) break
            k += step
        }
        return out
    }
}

/** Engine 08 - 3-6-9 multiples and phase, with matched control groups. */
object ThreeSixNine {
    val PRIMARY: Set<Int> = setOf(3, 6, 9)
    val CONTROL_A: Set<Int> = setOf(2, 4, 8)
    val CONTROL_B: Set<Int> = setOf(5, 7, 11)
    val allGroups: List<Set<Int>> get() = listOf(PRIMARY, CONTROL_A, CONTROL_B)

    fun isMultiple(n: Long, group: Set<Int>): Boolean {
        val m = abs(n)
        if (m == 0L) return false
        return group.any { it > 0 && m % it == 0L }
    }

    /** Digital-root phase of a tick index in the primary 3-6-9 cycle. */
    fun phase(tickIndex: Long): Int = DigitalRoot.of(tickIndex)

    /** True when the price tick index is a multiple of a group member and the bar index is too. */
    fun aligned(priceTick: Long, barIndex: Long, group: Set<Int> = PRIMARY): Boolean =
        isMultiple(priceTick, group) && isMultiple(barIndex, group)

    /** Digital-root phase alignment: DR(price tick) is 3, 6 or 9 and the bar phase is 3, 6 or 9. */
    fun digitalAligned(priceTick: Long, barIndex: Long): Boolean {
        val p = phase(priceTick)
        val t = DigitalRoot.of(barIndex)
        return p in PRIMARY && t in PRIMARY
    }

    val validBarPhases: Set<Int> get() = setOf(0, 3, 6)

    /** Price levels on the tick grid at offsets that are multiples of a group member. */
    fun priceLevels(anchorPrice: Double, tick: Double, group: Set<Int>, count: Int, up: Boolean = true): List<Double> {
        val anchor = DigitalRoot.tickIndex(anchorPrice, tick) ?: return emptyList()
        val out = ArrayList<Double>(count)
        var k = anchor + if (up) 1 else -1
        while (out.size < count && abs(k) < Long.MAX_VALUE / 2) {
            if (isMultiple(k, group)) {
                val price = k * tick
                if (price > 0.0) out += price
            }
            k += if (up) 1 else -1
        }
        return out
    }

    /** Bar indices at or after [fromBar] that are multiples of a group member, up to [horizon]. */
    fun timeOffsets(group: Set<Int>, fromBar: Int, horizon: Int, limit: Int = 64): IntArray {
        if (horizon <= fromBar) return IntArray(0)
        val out = ArrayList<Int>()
        var i = max(1, fromBar)
        while (i <= horizon && out.size < limit) {
            if (isMultiple(i.toLong(), group)) out += i
            i++
        }
        return out.toIntArray()
    }
}

/** Engine 09 - prime-indexed cycles, gaps and boundaries with matched controls. */
object Primes {
    private const val CACHE_LIMIT = 60_000

    @Volatile
    private var cached: IntArray = sieveRaw(CACHE_LIMIT)

    private fun sieveRaw(limit: Int): IntArray {
        val composite = BooleanArray(limit + 1)
        val out = ArrayList<Int>(limit / 4)
        for (i in 2..limit) {
            if (!composite[i]) {
                out += i
                if (i.toLong() * i <= limit) {
                    var j = i * i
                    while (j <= limit) {
                        composite[j] = true
                        j += i
                    }
                }
            }
        }
        return out.toIntArray()
    }

    fun sieve(limit: Int): IntArray {
        if (limit <= 0) return IntArray(0)
        if (limit <= CACHE_LIMIT) {
            // Binary search in the shared sieve and slice only the prefix: the old
            // filter over all 60k cached primes ran on every projection of every bar.
            val p = cached
            var lo = 0
            var hi = p.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (p[mid] <= limit) lo = mid + 1 else hi = mid
            }
            return p.copyOf(lo)
        }
        return sieveRaw(limit)
    }

    fun isPrime(n: Int): Boolean {
        if (n < 2) return false
        if (n > CACHE_LIMIT) {
            var d = 2
            while (d.toLong() * d <= n) {
                if (n % d == 0) return false
                d++
            }
            return true
        }
        val p = cached
        var lo = 0
        var hi = p.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            when {
                p[mid] == n -> return true
                p[mid] < n -> lo = mid + 1
                else -> hi = mid - 1
            }
        }
        return false
    }

    fun nearestBelow(n: Int): Int? = if (n <= 2) null else sieve(n).lastOrNull { it < n }
    fun nearestAbove(n: Int): Int? = sieve(max(n + 64, 32)).firstOrNull { it > n }

    /** Gaps between consecutive primes up to [limit]. */
    fun gaps(limit: Int): IntArray {
        val p = sieve(limit)
        return IntArray(max(0, p.size - 1)) { p[it + 1] - p[it] }
    }

    /** Prime numbers not above [maxOffset], as bar offsets. */
    fun timeOffsets(count: Int, maxOffset: Int): IntArray =
        sieve(maxOffset).take(count).toIntArray()

    /** Price levels at prime tick offsets from the anchor. */
    fun priceLevels(anchorPrice: Double, tick: Double, count: Int, up: Boolean = true): List<Double> {
        val anchor = DigitalRoot.tickIndex(anchorPrice, tick) ?: return emptyList()
        val sign = if (up) 1L else -1L
        return sieve(count + 16).take(count).map { anchor + sign * it }.map { it * tick }.filter { it > 0.0 }
    }

    /** Density of primes near [n]: pi(n) / n. Used to normalise level density during scoring. */
    fun density(n: Int): Double {
        if (n < 2) return 0.0
        return sieve(n).size.toDouble() / n
    }

    /** Matched control: the first [count] composite numbers above 1, at the same tick offsets. */
    fun matchedComposites(anchorPrice: Double, tick: Double, count: Int, up: Boolean = true): List<Double> {
        val anchor = DigitalRoot.tickIndex(anchorPrice, tick) ?: return emptyList()
        val sign = if (up) 1L else -1L
        val out = ArrayList<Double>(count)
        var n = 4
        while (out.size < count) {
            if (!isPrime(n)) out += (anchor + sign * n) * tick
            n++
        }
        return out.filter { it > 0.0 }
    }

    /** Expected prime count at a random window of the same size, for density-matched controls. */
    fun expectedCount(startTick: Long, endTick: Long): Double {
        val a = max(2L, startTick)
        val b = max(a + 1, endTick)
        return sieve(b.toInt().coerceAtMost(CACHE_LIMIT)).count { it >= a && it <= b }.toDouble()
    }
}

/** Engines 03, 04, 05 - Fibonacci, Lucas, hexagonal and polygonal sequences. */
object Sequences {
    private const val MAX_COUNT = 90

    /** F(0)=0, F(1)=1, F(n)=F(n-1)+F(n-2). */
    fun fibonacci(count: Int): LongArray {
        val n = count.coerceIn(0, MAX_COUNT)
        val out = LongArray(n)
        for (i in 0 until n) out[i] = when (i) {
            0 -> 0L
            1 -> 1L
            else -> out[i - 1] + out[i - 2]
        }
        return out
    }

    /** L(0)=2, L(1)=1, L(n)=L(n-1)+L(n-2). */
    fun lucas(count: Int): LongArray {
        val n = count.coerceIn(0, MAX_COUNT)
        val out = LongArray(n)
        for (i in 0 until n) out[i] = when (i) {
            0 -> 2L
            1 -> 1L
            else -> out[i - 1] + out[i - 2]
        }
        return out
    }

    /** Padovan sequence as a matched non-Fibonacci recurrence: 1,1,1,2,2,3,4,5,7,9,12,... */
    fun padovan(count: Int): LongArray {
        val n = count.coerceIn(0, MAX_COUNT)
        val out = LongArray(n)
        for (i in 0 until n) out[i] = when (i) {
            0, 1, 2 -> 1L
            else -> out[i - 2] + out[i - 3]
        }
        return out
    }

    /** Centred hexagonal numbers H(n) = 3n(n-1)+1 starting at n=1: 1, 7, 19, 37, 61, ... */
    fun hexagonal(count: Int): LongArray {
        val n = count.coerceIn(0, MAX_COUNT)
        return LongArray(n) { i -> 3L * (i + 1) * i + 1L }
    }

    /** n-gonal numbers for side count s >= 3: P(s,k) = k((s-2)k-(s-4))/2, k=1..count. */
    fun polygonal(sides: Int, count: Int): LongArray {
        require(sides >= 3) { "a polygon needs at least 3 sides" }
        val n = count.coerceIn(0, MAX_COUNT)
        return LongArray(n) { i ->
            val k = (i + 1).toLong()
            k * ((sides - 2L) * k - (sides - 4L)) / 2L
        }
    }

    /** Fibonacci retracement of a confirmed swing leg. Ratios are bounded to (0, 1). */
    fun retracement(swingLow: Double, swingHigh: Double, ratio: Double): Double {
        require(ratio.isFinite() && ratio in 0.0..1.0) { "retracement ratio must be in [0,1]" }
        return swingLow + ratio * (swingHigh - swingLow)
    }

    /** Fibonacci extension beyond the swing end. */
    fun extension(swingStart: Double, swingEnd: Double, ratio: Double): Double {
        require(ratio.isFinite() && ratio > 0.0) { "extension ratio must be positive" }
        return swingStart + ratio * (swingEnd - swingStart)
    }

    /** Bar offsets at Fibonacci numbers F(k) for k >= 4 (3,5,8,13,...) above [anchorBar]. */
    fun timeOffsets(anchorBar: Int, count: Int, horizon: Int, startIndex: Int = 4): IntArray {
        val fib = fibonacci(startIndex + count + 1)
        val out = ArrayList<Int>()
        for (k in startIndex until minOf(startIndex + count, fib.size)) {
            val value = fib[k]
            if (value <= 0L || value > Int.MAX_VALUE) continue
            val bar = anchorBar + value.toInt()
            if (bar > anchorBar && bar <= horizon) out += bar
        }
        return out.toIntArray()
    }

    /** Bar offsets at Lucas numbers L(k) for k >= 3 (4,7,11,18,...) above [anchorBar]. */
    fun lucasTimeOffsets(anchorBar: Int, count: Int, horizon: Int, startIndex: Int = 3): IntArray {
        val luc = lucas(startIndex + count + 1)
        val out = ArrayList<Int>()
        for (k in startIndex until minOf(startIndex + count, luc.size)) {
            val value = luc[k]
            if (value <= 0L || value > Int.MAX_VALUE) continue
            val bar = anchorBar + value.toInt()
            if (bar > anchorBar && bar <= horizon) out += bar
        }
        return out.toIntArray()
    }

    /** Sorted values present in both arrays within [tolerance]. */
    fun intersections(a: IntArray, b: IntArray, tolerance: Int = 0): IntArray {
        val out = ArrayList<Int>()
        for (x in a.sortedArray()) {
            if (b.any { abs(it - x) <= tolerance }) out += x
        }
        return out.toIntArray()
    }

    /** Price levels at anchor +/- value*unit for every value, dropping non-positive prices. */
    fun priceLevels(anchorPrice: Double, unit: Double, values: LongArray, up: Boolean = true): List<Double> {
        if (!anchorPrice.isFinite() || !unit.isFinite()) return emptyList()
        val sign = if (up) 1.0 else -1.0
        return values.map { anchorPrice + sign * it * unit }.filter { it > 0.0 && it.isFinite() }
    }
}

/** Engine 10 - golden ratio powers and transforms with neighbouring-ratio controls. */
object GoldenRatio {
    val PHI: Double = (1.0 + sqrt(5.0)) / 2.0
    val INV_PHI: Double = 1.0 / PHI
    val neighbors: DoubleArray get() = doubleArrayOf(1.382, 1.5, 1.6, 1.62, 1.7, 1.786)

    fun power(k: Int): Double = Math.pow(PHI, k.toDouble())
    fun inversePower(k: Int): Double = Math.pow(INV_PHI, k.toDouble())

    /** anchor * phi^k for k in [kMin, kMax]; non-positive levels are dropped. */
    fun levels(anchor: Double, kMin: Int = -3, kMax: Int = 3): List<Double> {
        require(kMin <= kMax) { "kMin must not exceed kMax" }
        if (!anchor.isFinite() || anchor <= 0.0) return emptyList()
        return (kMin..kMax).map { anchor * power(it) }.filter { it.isFinite() && it > 0.0 }
    }

    /** anchor * (1 +/- (1/phi)^n) for n in 1..[steps], the classic golden transforms. */
    fun transforms(anchor: Double, steps: Int = 5): List<Double> {
        require(steps >= 0)
        if (!anchor.isFinite() || anchor <= 0.0) return emptyList()
        val out = ArrayList<Double>(steps * 2)
        for (n in 1..steps) {
            val d = anchor * inversePower(n)
            if (anchor - d > 0.0) out += anchor - d
            out += anchor + d
        }
        return out
    }

    /** Nearest integer power k such that ratio ~= phi^k; ties pick the smaller |k|. */
    fun nearestPower(ratio: Double): Int {
        require(ratio.isFinite() && ratio > 0.0) { "ratio must be positive" }
        val k = ln(ratio) / ln(PHI)
        return floor(k + 0.5).toInt()
    }

    /** Neighbouring-ratio controls at the same distance class as phi, for matched tests. */
    fun neighborLevels(anchor: Double, ratio: Double, steps: Int = 4): List<Double> {
        require(ratio.isFinite() && ratio > 1.0)
        if (!anchor.isFinite() || anchor <= 0.0) return emptyList()
        return (1..steps).map { anchor * Math.pow(ratio, it.toDouble()) }.filter { it.isFinite() }
    }
}

/** Shared safe rounding helper used by level builders. */
internal fun roundToTick(price: Double, tick: Double): Double {
    if (!price.isFinite() || !tick.isFinite() || tick <= 0.0) return price
    return (price / tick).roundToLong() * tick
}
