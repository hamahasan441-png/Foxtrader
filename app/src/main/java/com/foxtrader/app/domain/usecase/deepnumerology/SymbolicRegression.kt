package com.foxtrader.app.domain.usecase.deepnumerology

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Engine 19 - safe typed symbolic regression.
 *
 * Formulas are immutable expression trees. There is no eval, no reflection
 * and no code generation: the only operations that can run are the ones
 * listed in [BinaryOp], [UnaryOp] and [RollingStat], each with protected
 * domain handling. Trees are bounded by [Limits] before they can be scored.
 */
enum class BinaryOp(val symbol: String) { ADD("+"), SUB("-"), MUL("*"), DIV("/"), MOD("%") }
enum class UnaryOp(val symbol: String) { SQRT("sqrt"), LOG("log"), EXP("exp"), SIN("sin"), COS("cos") }
enum class RollingStat(val symbol: String) { MEAN("mean"), STD("std"), MIN("min"), MAX("max") }

sealed class NumExpr {
    data class Const(val value: Double) : NumExpr()
    data class Variable(val index: Int) : NumExpr()
    data class Binary(val op: BinaryOp, val left: NumExpr, val right: NumExpr) : NumExpr()
    data class Unary(val op: UnaryOp, val arg: NumExpr) : NumExpr()
    data class Lag(val periods: Int, val arg: NumExpr) : NumExpr()
    data class Rolling(val stat: RollingStat, val window: Int, val arg: NumExpr) : NumExpr()

    fun nodeCount(): Int = when (this) {
        is Const, is Variable -> 1
        is Binary -> 1 + left.nodeCount() + right.nodeCount()
        is Unary -> 1 + arg.nodeCount()
        is Lag -> 1 + arg.nodeCount()
        is Rolling -> 1 + arg.nodeCount()
    }

    fun depth(): Int = when (this) {
        is Const, is Variable -> 1
        is Binary -> 1 + max(left.depth(), right.depth())
        is Unary -> 1 + arg.depth()
        is Lag -> 1 + arg.depth()
        is Rolling -> 1 + arg.depth()
    }
}

/** Hard bounds for every expression that enters scoring. */
data class ExprLimits(
    val maxNodes: Int = 33,
    val maxDepth: Int = 9,
    val maxLag: Int = 32,
    val maxWindow: Int = 32,
    val featureCount: Int = 6,
    val maxAbsConstant: Double = 1_000.0,
)

/** Chronological dataset. Training, validation and untouched holdout are separate index ranges. */
class RegressionDataset(
    val features: Array<DoubleArray>,
    val target: DoubleArray,
    /** First index with a complete feature history. */
    val validFrom: Int,
    /** First validation index. Training uses [validFrom, validationFrom - purge). */
    val validationFrom: Int,
    /** First holdout index. Holdout is never used for selection. */
    val holdoutFrom: Int,
    val purgeBars: Int = 1,
) {
    val size: Int get() = target.size
    val featureCount: Int get() = features.size

    init {
        require(features.isNotEmpty() && features.all { it.size == target.size }) { "feature length mismatch" }
        require(validFrom >= 0 && validationFrom > validFrom && holdoutFrom > validationFrom && holdoutFrom <= target.size) {
            "invalid chronological split"
        }
    }

    /** Stable content hash for experiment reproducibility. */
    fun hash(): String {
        var h = -0x340d631b7bdddcdbL
        fun mix(v: Long) {
            h = h xor v
            h *= 0x100000001b3L
        }
        mix(size.toLong())
        mix(validFrom.toLong()); mix(validationFrom.toLong()); mix(holdoutFrom.toLong())
        for (f in features) for (v in f) mix(v.toRawBits())
        for (v in target) mix(v.toRawBits())
        return java.lang.Long.toHexString(h)
    }

    companion object {
        /** Builds a causal single-step regression dataset from raw feature rows. */
        fun nextReturn(
            rawFeatures: List<DoubleArray>,
            closes: DoubleArray,
            warmup: Int,
            trainFraction: Double = 0.6,
            validationFraction: Double = 0.2,
        ): RegressionDataset {
            val n = closes.size
            require(rawFeatures.all { it.size == n }) { "feature length mismatch" }
            val target = DoubleArray(n) { i ->
                if (i + 1 < n && closes[i] > 0.0 && closes[i + 1] > 0.0) closes[i + 1] / closes[i] - 1.0 else Double.NaN
            }
            val start = warmup.coerceIn(0, n - 3)
            val usable = n - start
            val validationFrom = start + max(1, floor(usable * trainFraction).toInt())
            val holdoutFrom = (validationFrom + max(1, floor(usable * validationFraction).toInt())).coerceAtMost(n)
            return RegressionDataset(
                features = rawFeatures.map { it.copyOf() }.toTypedArray(),
                target = target,
                validFrom = start,
                validationFrom = validationFrom.coerceAtMost(n - 1),
                holdoutFrom = holdoutFrom.coerceAtLeast(validationFrom.coerceAtMost(n - 1) + 1),
                purgeBars = 1,
            )
        }
    }
}

object SymbolicRegression {
    private const val EPS = 1e-9
    private const val MIN_COVERAGE = 0.6
    val constants: DoubleArray get() = doubleArrayOf(0.0, 0.5, 1.0, -1.0, 2.0, 3.0, 9.0, GoldenRatio.PHI, GoldenRatio.INV_PHI)

    /** Evaluates [expr] at every bar; NaN where a protected operation is undefined or history is short. */
    fun evaluate(expr: NumExpr, features: Array<DoubleArray>, limits: ExprLimits): DoubleArray {
        val n = features.firstOrNull()?.size ?: 0
        val out = DoubleArray(n) { Double.NaN }
        if (n == 0) return out
        eval(expr, features, n, limits, out, 0)
        return out
    }

    private fun eval(expr: NumExpr, features: Array<DoubleArray>, n: Int, limits: ExprLimits, out: DoubleArray, depth: Int): Unit {
        if (depth > limits.maxDepth + 2) return
        when (expr) {
            is NumExpr.Const -> {
                val v = expr.value.takeIf { it.isFinite() } ?: return
                for (i in 0 until n) out[i] = v
            }
            is NumExpr.Variable -> {
                if (expr.index !in features.indices) return
                val f = features[expr.index]
                for (i in 0 until n) out[i] = f[i]
            }
            is NumExpr.Unary -> {
                eval(expr.arg, features, n, limits, out, depth + 1)
                for (i in 0 until n) out[i] = applyUnary(expr.op, out[i])
            }
            is NumExpr.Binary -> {
                val left = DoubleArray(n)
                val right = DoubleArray(n)
                eval(expr.left, features, n, limits, left, depth + 1)
                eval(expr.right, features, n, limits, right, depth + 1)
                for (i in 0 until n) out[i] = applyBinary(expr.op, left[i], right[i])
            }
            is NumExpr.Lag -> {
                val periods = expr.periods
                if (periods <= 0 || periods > limits.maxLag) return
                val inner = DoubleArray(n)
                eval(expr.arg, features, n, limits, inner, depth + 1)
                for (i in 0 until n) out[i] = if (i >= periods) inner[i - periods] else Double.NaN
            }
            is NumExpr.Rolling -> {
                val w = expr.window
                if (w <= 0 || w > limits.maxWindow) return
                val inner = DoubleArray(n)
                eval(expr.arg, features, n, limits, inner, depth + 1)
                rolling(expr.stat, inner, w, out)
            }
        }
    }

    private fun rolling(stat: RollingStat, src: DoubleArray, w: Int, out: DoubleArray) {
        val n = src.size
        val buf = DoubleArray(w)
        for (t in 0 until n) {
            if (t < w - 1) {
                out[t] = Double.NaN
                continue
            }
            var ok = true
            for (k in 0 until w) {
                val v = src[t - k]
                if (!v.isFinite()) { ok = false; break }
                buf[k] = v
            }
            if (!ok) { out[t] = Double.NaN; continue }
            out[t] = when (stat) {
                RollingStat.MEAN -> buf.sum() / w
                RollingStat.MIN -> buf.min()
                RollingStat.MAX -> buf.max()
                RollingStat.STD -> {
                    val m = buf.sum() / w
                    sqrt(buf.sumOf { (it - m) * (it - m) } / w)
                }
            }
        }
    }

    internal fun applyUnary(op: UnaryOp, x: Double): Double {
        if (!x.isFinite()) return Double.NaN
        return when (op) {
            UnaryOp.SQRT -> if (x < 0.0) Double.NaN else sqrt(x)
            UnaryOp.LOG -> if (x <= 0.0) Double.NaN else ln(x)
            UnaryOp.EXP -> if (abs(x) > 30.0) Double.NaN else exp(x)
            UnaryOp.SIN -> sin(x)
            UnaryOp.COS -> cos(x)
        }.takeIf { it.isFinite() } ?: Double.NaN
    }

    internal fun applyBinary(op: BinaryOp, a: Double, b: Double): Double {
        if (!a.isFinite() || !b.isFinite()) return Double.NaN
        val v = when (op) {
            BinaryOp.ADD -> a + b
            BinaryOp.SUB -> a - b
            BinaryOp.MUL -> a * b
            BinaryOp.DIV -> if (abs(b) < EPS) Double.NaN else a / b
            BinaryOp.MOD -> if (abs(b) < EPS) Double.NaN else a - b * floor(a / b)
        }
        return if (v.isFinite()) v else Double.NaN
    }

    /** True when the tree respects node, depth, lag, window, variable and constant bounds. */
    fun isValid(expr: NumExpr, limits: ExprLimits): Boolean {
        if (expr.nodeCount() > limits.maxNodes || expr.depth() > limits.maxDepth) return false
        return when (expr) {
            is NumExpr.Const -> expr.value.isFinite() && abs(expr.value) <= limits.maxAbsConstant
            is NumExpr.Variable -> expr.index in 0 until limits.featureCount
            is NumExpr.Binary -> isValid(expr.left, limits) && isValid(expr.right, limits)
            is NumExpr.Unary -> isValid(expr.arg, limits)
            is NumExpr.Lag -> expr.periods in 1..limits.maxLag && isValid(expr.arg, limits)
            is NumExpr.Rolling -> expr.window in 1..limits.maxWindow && isValid(expr.arg, limits)
        }
    }

    data class Score(
        val rSquared: Double,
        val mse: Double,
        val coverage: Double,
        val directionHit: Double,
        val nodes: Int,
        val penalized: Double,
        val usable: Boolean,
    )

    /**
     * Scores [expr] on bars [from, to). The score is the out-of-mean R^2 of the
     * prediction against [RegressionDataset.target], with a per-node complexity
     * penalty. Bars with non-finite predictions are excluded from the error but
     * lower coverage; fewer than [MIN_COVERAGE] usable bars makes the formula invalid.
     */
    fun score(expr: NumExpr, dataset: RegressionDataset, from: Int, to: Int, limits: ExprLimits, complexityPenalty: Double = 0.01): Score {
        val nodes = expr.nodeCount()
        if (!isValid(expr, limits) || to <= from) {
            return Score(Double.NEGATIVE_INFINITY, Double.NaN, 0.0, 0.0, nodes, Double.NEGATIVE_INFINITY, false)
        }
        val pred = evaluate(expr, dataset.features, limits)
        val total = to - from
        var count = 0
        var sse = 0.0
        var sumTarget = 0.0
        var sumTargetSq = 0.0
        var dirHit = 0
        var dirTotal = 0
        for (i in from until to) {
            val p = pred[i]
            val y = dataset.target[i]
            if (!p.isFinite() || !y.isFinite()) continue
            count++
            val e = p - y
            sse += e * e
            sumTarget += y
            sumTargetSq += y * y
            if (p != 0.0 && y != 0.0) {
                dirTotal++
                if ((p > 0.0) == (y > 0.0)) dirHit++
            }
        }
        val coverage = count.toDouble() / total
        if (total == 0 || coverage < MIN_COVERAGE || count < 8) {
            return Score(Double.NEGATIVE_INFINITY, Double.NaN, coverage, 0.0, nodes, Double.NEGATIVE_INFINITY, false)
        }
        val mse = sse / count
        val meanY = sumTarget / count
        val varY = (sumTargetSq / count - meanY * meanY).coerceAtLeast(0.0)
        val r2 = if (varY > 1e-18) 1.0 - mse / varY else Double.NEGATIVE_INFINITY
        val penalty = complexityPenalty * nodes
        return Score(
            rSquared = r2,
            mse = mse,
            coverage = coverage,
            directionHit = if (dirTotal == 0) 0.0 else dirHit.toDouble() / dirTotal,
            nodes = nodes,
            penalized = r2 - penalty,
            usable = r2.isFinite(),
        )
    }

    // ---- Generation, mutation, combination, simplification, deduplication ----

    fun randomLeaf(rng: Random, limits: ExprLimits): NumExpr =
        if (rng.nextDouble() < 0.5) NumExpr.Const(if (rng.nextBoolean()) constants[rng.nextInt(constants.size)] else rng.nextDouble(-2.0, 2.0))
        else NumExpr.Variable(rng.nextInt(limits.featureCount))

    fun randomTree(rng: Random, limits: ExprLimits, maxDepth: Int = 3): NumExpr {
        fun build(depth: Int): NumExpr {
            if (depth <= 1 || rng.nextDouble() < 0.35) return randomLeaf(rng, limits)
            return when (rng.nextInt(10)) {
                in 0..4 -> NumExpr.Binary(
                    BinaryOp.entries[rng.nextInt(BinaryOp.entries.size)],
                    build(depth - 1),
                    build(depth - 1),
                )
                in 5..6 -> NumExpr.Unary(UnaryOp.entries[rng.nextInt(UnaryOp.entries.size)], build(depth - 1))
                7 -> NumExpr.Lag(rng.nextInt(1, min(limits.maxLag, 5) + 1), build(depth - 1))
                8 -> NumExpr.Rolling(
                    RollingStat.entries[rng.nextInt(RollingStat.entries.size)],
                    rng.nextInt(2, min(limits.maxWindow, 10) + 1),
                    build(depth - 1),
                )
                else -> build(depth - 1)
            }
        }
        return sanitize(build(maxDepth), limits) ?: NumExpr.Const(0.0)
    }

    /** Clamps unchecked values and rejects trees that exceed the hard limits. */
    fun sanitize(expr: NumExpr, limits: ExprLimits): NumExpr? {
        val clean: NumExpr = when (expr) {
            is NumExpr.Const -> NumExpr.Const(expr.value.takeIf { it.isFinite() }?.coerceIn(-limits.maxAbsConstant, limits.maxAbsConstant) ?: 0.0)
            is NumExpr.Variable -> NumExpr.Variable(expr.index.coerceIn(0, limits.featureCount - 1))
            is NumExpr.Binary -> NumExpr.Binary(expr.op, sanitize(expr.left, limits) ?: return null, sanitize(expr.right, limits) ?: return null)
            is NumExpr.Unary -> NumExpr.Unary(expr.op, sanitize(expr.arg, limits) ?: return null)
            is NumExpr.Lag -> NumExpr.Lag(expr.periods.coerceIn(1, limits.maxLag), sanitize(expr.arg, limits) ?: return null)
            is NumExpr.Rolling -> NumExpr.Rolling(expr.stat, expr.window.coerceIn(1, limits.maxWindow), sanitize(expr.arg, limits) ?: return null)
        }
        return clean.takeIf { isValid(it, limits) }
    }

    /** All sub-trees in pre-order, with a path describing where each one sits. */
    fun subtreePaths(expr: NumExpr): List<List<Int>> {
        val out = ArrayList<List<Int>>()
        fun walk(e: NumExpr, path: List<Int>) {
            out += path
            when (e) {
                is NumExpr.Binary -> { walk(e.left, path + 0); walk(e.right, path + 1) }
                is NumExpr.Unary -> walk(e.arg, path + 0)
                is NumExpr.Lag -> walk(e.arg, path + 0)
                is NumExpr.Rolling -> walk(e.arg, path + 0)
                is NumExpr.Const, is NumExpr.Variable -> Unit
            }
        }
        walk(expr, emptyList())
        return out
    }

    fun subtreeAt(expr: NumExpr, path: List<Int>): NumExpr? {
        if (path.isEmpty()) return expr
        val head = path.first()
        val rest = path.drop(1)
        return when (expr) {
            is NumExpr.Binary -> when (head) {
                0 -> subtreeAt(expr.left, rest)
                1 -> subtreeAt(expr.right, rest)
                else -> null
            }
            is NumExpr.Unary -> if (head == 0) subtreeAt(expr.arg, rest) else null
            is NumExpr.Lag -> if (head == 0) subtreeAt(expr.arg, rest) else null
            is NumExpr.Rolling -> if (head == 0) subtreeAt(expr.arg, rest) else null
            else -> null
        }
    }

    fun replaceAt(expr: NumExpr, path: List<Int>, replacement: NumExpr): NumExpr? {
        if (path.isEmpty()) return replacement
        val head = path.first()
        val rest = path.drop(1)
        return when (expr) {
            is NumExpr.Binary -> when (head) {
                0 -> replaceAt(expr.left, rest, replacement)?.let { expr.copy(left = it) }
                1 -> replaceAt(expr.right, rest, replacement)?.let { expr.copy(right = it) }
                else -> null
            }
            is NumExpr.Unary -> if (head == 0) replaceAt(expr.arg, rest, replacement)?.let { expr.copy(arg = it) } else null
            is NumExpr.Lag -> if (head == 0) replaceAt(expr.arg, rest, replacement)?.let { expr.copy(arg = it) } else null
            is NumExpr.Rolling -> if (head == 0) replaceAt(expr.arg, rest, replacement)?.let { expr.copy(arg = it) } else null
            else -> null
        }
    }

    /** Mutations: point replacement, constant nudge, operator change, lag/window change. */
    fun mutate(expr: NumExpr, rng: Random, limits: ExprLimits): NumExpr {
        val paths = subtreePaths(expr)
        if (paths.isEmpty()) return expr
        val path = paths[rng.nextInt(paths.size)]
        val target = subtreeAt(expr, path) ?: return expr
        val mutated: NumExpr = when {
            rng.nextDouble() < 0.4 -> randomTree(rng, limits, maxDepth = 2)
            target is NumExpr.Const -> NumExpr.Const(
                (target.value * (1.0 + rng.nextDouble(-0.35, 0.35)) + rng.nextDouble(-0.1, 0.1))
                    .coerceIn(-limits.maxAbsConstant, limits.maxAbsConstant),
            )
            target is NumExpr.Binary -> NumExpr.Binary(
                BinaryOp.entries[(target.op.ordinal + 1 + rng.nextInt(BinaryOp.entries.size - 1)) % BinaryOp.entries.size],
                target.left,
                target.right,
            )
            target is NumExpr.Unary -> target.copy(op = UnaryOp.entries[(target.op.ordinal + 1 + rng.nextInt(UnaryOp.entries.size - 1)) % UnaryOp.entries.size])
            target is NumExpr.Lag -> target.copy(periods = (target.periods + rng.nextInt(-1, 2)).coerceIn(1, limits.maxLag))
            target is NumExpr.Rolling -> target.copy(window = (target.window + rng.nextInt(-1, 2)).coerceIn(2, limits.maxWindow))
            else -> NumExpr.Variable(rng.nextInt(limits.featureCount))
        }
        val next = replaceAt(expr, path, mutated) ?: return expr
        val clean = sanitize(simplify(next), limits) ?: return expr
        return clean
    }

    /** Crossover: one sub-tree of [a] is replaced by a sub-tree of [b]. */
    fun combine(a: NumExpr, b: NumExpr, rng: Random, limits: ExprLimits): NumExpr {
        val pathsA = subtreePaths(a).filter { it.isNotEmpty() }
        val pathsB = subtreePaths(b)
        if (pathsA.isEmpty() || pathsB.isEmpty()) return a
        val pa = pathsA[rng.nextInt(pathsA.size)]
        val pb = pathsB[rng.nextInt(pathsB.size)]
        val donor = subtreeAt(b, pb) ?: return a
        val next = replaceAt(a, pa, donor) ?: return a
        return sanitize(simplify(next), limits) ?: a
    }

    /** Constant folding and simple algebraic identities. Never enlarges the tree. */
    fun simplify(expr: NumExpr): NumExpr = when (expr) {
        is NumExpr.Binary -> {
            val l = simplify(expr.left)
            val r = simplify(expr.right)
            if (l is NumExpr.Const && r is NumExpr.Const) {
                val v = applyBinary(expr.op, l.value, r.value)
                if (v.isFinite()) NumExpr.Const(v) else NumExpr.Binary(expr.op, l, r)
            } else when (expr.op) {
                BinaryOp.ADD -> when {
                    l is NumExpr.Const && l.value == 0.0 -> r
                    r is NumExpr.Const && r.value == 0.0 -> l
                    else -> NumExpr.Binary(expr.op, l, r)
                }
                BinaryOp.SUB -> when {
                    l == r -> NumExpr.Const(0.0)
                    r is NumExpr.Const && r.value == 0.0 -> l
                    else -> NumExpr.Binary(expr.op, l, r)
                }
                BinaryOp.MUL -> when {
                    (l is NumExpr.Const && l.value == 0.0) || (r is NumExpr.Const && r.value == 0.0) -> NumExpr.Const(0.0)
                    l is NumExpr.Const && l.value == 1.0 -> r
                    r is NumExpr.Const && r.value == 1.0 -> l
                    else -> NumExpr.Binary(expr.op, l, r)
                }
                BinaryOp.DIV -> when {
                    r is NumExpr.Const && r.value == 1.0 -> l
                    else -> NumExpr.Binary(expr.op, l, r)
                }
                BinaryOp.MOD -> NumExpr.Binary(expr.op, l, r)
            }
        }
        is NumExpr.Unary -> {
            val a = simplify(expr.arg)
            if (a is NumExpr.Const) {
                val v = applyUnary(expr.op, a.value)
                if (v.isFinite()) NumExpr.Const(v) else NumExpr.Unary(expr.op, a)
            } else NumExpr.Unary(expr.op, a)
        }
        is NumExpr.Lag -> {
            val a = simplify(expr.arg)
            if (a is NumExpr.Const) a else NumExpr.Lag(expr.periods, a)
        }
        is NumExpr.Rolling -> {
            val a = simplify(expr.arg)
            if (a is NumExpr.Const) a else NumExpr.Rolling(expr.stat, expr.window, a)
        }
        is NumExpr.Const, is NumExpr.Variable -> expr
    }

    /** Canonical text: stable structural identity for deduplication and the experiment registry. */
    fun canonical(expr: NumExpr): String = when (expr) {
        is NumExpr.Const -> "c(${normalizeNumber(expr.value)})"
        is NumExpr.Variable -> "x${expr.index}"
        is NumExpr.Binary -> "(${canonical(expr.left)}${expr.op.symbol}${canonical(expr.right)})"
        is NumExpr.Unary -> "${expr.op.symbol}(${canonical(expr.arg)})"
        is NumExpr.Lag -> "lag(${expr.periods},${canonical(expr.arg)})"
        is NumExpr.Rolling -> "${expr.stat.symbol}(${expr.window},${canonical(expr.arg)})"
    }

    /** Human-readable form with feature names for the Deep X-Ray panel. */
    fun describe(expr: NumExpr, featureNames: List<String>): String = when (expr) {
        is NumExpr.Const -> formatNumber(expr.value)
        is NumExpr.Variable -> featureNames.getOrElse(expr.index) { "x${expr.index}" }
        is NumExpr.Binary -> "(${describe(expr.left, featureNames)} ${expr.op.symbol} ${describe(expr.right, featureNames)})"
        is NumExpr.Unary -> "${expr.op.symbol}(${describe(expr.arg, featureNames)})"
        is NumExpr.Lag -> "lag${expr.periods}(${describe(expr.arg, featureNames)})"
        is NumExpr.Rolling -> "${expr.stat.symbol}${expr.window}(${describe(expr.arg, featureNames)})"
    }

    private fun normalizeNumber(v: Double): String {
        val rounded = Math.rint(v * 1e6) / 1e6
        return if (rounded == 0.0) "0" else BigDecimalFormat.of(rounded)
    }

    private fun formatNumber(v: Double): String = BigDecimalFormat.of(Math.rint(v * 1e4) / 1e4)
}

/** Plain decimal formatting without locale dependence. */
internal object BigDecimalFormat {
    fun of(value: Double): String {
        if (!value.isFinite()) return "NaN"
        if (value == value.toLong().toDouble() && abs(value) < 1e15) return value.toLong().toString()
        return java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
    }
}

/** Convenience: pow is used by tests of protected operations. */
internal fun square(x: Double): Double = x.pow(2.0)
