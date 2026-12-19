package com.ldp.reader.sourceengine.content.v9

import java.util.Random
import kotlin.math.exp
import kotlin.math.sqrt

/** Hyperparameters controlling online TTT probing, momentum smoothing, and immune rejection. */
data class V9TitansConfig(
    val learningRate: Float = 16.0f,
    val momentumBeta: Float = 0.70f,
    val conflictCosThreshold: Float = -0.10f,
    val highSurpriseGradNorm: Float = 0.03f,
    val minOneStepLossDrop: Float = 0.20f,
    val maxGradNorm: Float = 10.0f,
    val weightDecay: Float = 0.015f,
    val maxWeightNorm: Float = 16.0f,
    val maxBiasNorm: Float = 4.0f,
    val trialLearningRate: Float = 4.0f,
    val strongConflictCosThreshold: Float = -0.35f,
    val strongConflictGradNorm: Float = 0.08f,
    val reloadWarmupSteps: Int = 3
) {
    init {
        require(learningRate > 0f && learningRate.isFinite()) { "learningRate must be > 0, got $learningRate" }
        require(momentumBeta in 0f..0.999f) { "momentumBeta must be in [0, 0.999], got $momentumBeta" }
        require(conflictCosThreshold in -1f..1f && conflictCosThreshold.isFinite()) {
            "conflictCosThreshold must be in [-1, 1], got $conflictCosThreshold"
        }
        require(maxGradNorm > 0f && maxGradNorm.isFinite()) { "maxGradNorm must be > 0, got $maxGradNorm" }
        require(weightDecay in 0f..0.5f && weightDecay.isFinite()) {
            "weightDecay must be in [0, 0.5], got $weightDecay"
        }
        require(maxWeightNorm > 0f && maxWeightNorm.isFinite()) { "maxWeightNorm must be > 0, got $maxWeightNorm" }
        require(maxBiasNorm > 0f && maxBiasNorm.isFinite()) { "maxBiasNorm must be > 0, got $maxBiasNorm" }
        require(trialLearningRate > 0f && trialLearningRate.isFinite()) {
            "trialLearningRate must be > 0, got $trialLearningRate"
        }
        require(strongConflictCosThreshold in -1f..1f && strongConflictCosThreshold.isFinite()) {
            "strongConflictCosThreshold must be in [-1, 1], got $strongConflictCosThreshold"
        }
        require(strongConflictGradNorm >= 0f && strongConflictGradNorm.isFinite()) {
            "strongConflictGradNorm must be >= 0, got $strongConflictGradNorm"
        }
        require(reloadWarmupSteps >= 0) { "reloadWarmupSteps must be >= 0, got $reloadWarmupSteps" }
    }
}

/** Analytic parameter gradients of the 2-layer Titans residual MLP (`128 -> 64 -> 128`). */
data class V9TitansGrad(
    val gW1: FloatArray,
    val gb1: FloatArray,
    val gW2: FloatArray,
    val gb2: FloatArray,
    val norm: Float
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is V9TitansGrad) return false
        return norm == other.norm &&
            gW1.contentEquals(other.gW1) &&
            gb1.contentEquals(other.gb1) &&
            gW2.contentEquals(other.gW2) &&
            gb2.contentEquals(other.gb2)
    }

    override fun hashCode(): Int {
        var result = gW1.contentHashCode()
        result = 31 * result + gb1.contentHashCode()
        result = 31 * result + gW2.contentHashCode()
        result = 31 * result + gb2.contentHashCode()
        result = 31 * result + norm.hashCode()
        return result
    }
}

/** Diagnostic result returned by [V9TitansFastWeightMemory.probe] without mutating fast weights. */
data class V9TitansProbeResult(
    val lossBefore: Float,
    val lossAfter: Float,
    val oneStepLossDrop: Float,
    val gradNorm: Float,
    val momentumCosine: Float,
    val immuneRejected: Boolean,
    val gradient: V9TitansGrad
)

/**
 * Online Titans / TTT-Layer 2-layer residual MLP fast-weight memory:
 * `f_W(x) = x + W2 * SiLU(W1 * x + b1) + b2` (`128 -> 64 -> 128`).
 *
 * Initialized deterministically with Xavier `W1` and zero residual `W2 = 0, b2 = 0` so `f_W(x) == x` initially.
 * Supports non-mutating 1-step gradient probing with gradient-momentum immune rejection and momentum-smoothed commits.
 */
class V9TitansFastWeightMemory private constructor(
    private val w1: FloatArray,
    private val b1: FloatArray,
    private val w2: FloatArray,
    private val b2: FloatArray,
    private var stepCount: Int,
    private val config: V9TitansConfig,
    private val reloadedFromSnapshot: Boolean = false
) {
    private val mW1 = FloatArray(W1_SIZE)
    private val mb1 = FloatArray(HIDDEN_DIM)
    private val mW2 = FloatArray(W2_SIZE)
    private val mb2 = FloatArray(OUT_DIM)
    private var sessionCommitCount: Int = 0

    constructor(config: V9TitansConfig = V9TitansConfig()) : this(
        w1 = INIT_W1.copyOf(),
        b1 = FloatArray(HIDDEN_DIM),
        w2 = FloatArray(W2_SIZE),
        b2 = FloatArray(OUT_DIM),
        stepCount = 0,
        config = config,
        reloadedFromSnapshot = false
    )

    /** Total number of committed online TTT updates applied so far. */
    val steps: Int
        get() = stepCount

    /** Evaluates `f_W(input)` without modifying weights or momentum. */
    fun forward(input: FloatArray): FloatArray {
        require(input.size == IN_DIM) { "Expected input size $IN_DIM, got ${input.size}" }
        return forwardWithWeights(input, w1, b1, w2, b2).yHat
    }

    /** Computes MSE loss `mean((f_W(input) - target)^2)` without modifying weights or momentum. */
    fun loss(input: FloatArray, target: FloatArray): Float {
        require(input.size == IN_DIM) { "Expected input size $IN_DIM, got ${input.size}" }
        require(target.size == OUT_DIM) { "Expected target size $OUT_DIM, got ${target.size}" }
        val yHat = forward(input)
        return mseLoss(yHat, target)
    }

    /**
     * Probes a candidate `(input, target)` pair using a non-mutating 1-step momentum-guided trial update.
     *
     * Computes `lossBefore`, analytic gradient `∇_W ℓ`, gradient surprise norm `||∇ℓ||`,
     * cosine similarity `cos(∇ℓ, S)` against historical momentum `S`, 1-step trial loss `lossAfter`,
     * `oneStepLossDrop = (lossBefore - lossAfter) / (lossBefore + eps)`, and `immuneRejected`.
     */
    fun probe(input: FloatArray, target: FloatArray): V9TitansProbeResult {
        require(input.size == IN_DIM) { "Expected input size $IN_DIM, got ${input.size}" }
        require(target.size == OUT_DIM) { "Expected target size $OUT_DIM, got ${target.size}" }

        val fwd = forwardWithWeights(input, w1, b1, w2, b2)
        val lossBefore = mseLoss(fwd.yHat, target)
        val grad = computeAnalyticGradient(input, target, fwd)
        val clippedGrad = clipGradient(grad)

        val momentumNorm = l2Norm(mW1, mb1, mW2, mb2)
        val cosWithMomentum = if (sessionCommitCount == 0 || momentumNorm <= EPS || grad.norm <= EPS) {
            0f
        } else {
            val dot = dotProduct(
                grad.gW1, grad.gb1, grad.gW2, grad.gb2,
                mW1, mb1, mW2, mb2
            )
            (dot / (grad.norm * momentumNorm)).coerceIn(-1f, 1f)
        }

        // Evaluate pure 1-step gradient learnability without historical momentum bias.
        val trialW1 = w1.copyOf()
        val trialB1 = b1.copyOf()
        val trialW2 = w2.copyOf()
        val trialB2 = b2.copyOf()
        applyTrialStep(trialW1, trialB1, trialW2, trialB2, clippedGrad)
        val trialOut = forwardWithWeights(input, trialW1, trialB1, trialW2, trialB2).yHat
        val lossAfter = mseLoss(trialOut, target)
        val oneStepLossDrop = (lossBefore - lossAfter) / (lossBefore + EPS)

        val momentumWarmed = if (reloadedFromSnapshot) {
            sessionCommitCount >= config.reloadWarmupSteps
        } else {
            sessionCommitCount > 0
        }
        val hasHistory = momentumWarmed && momentumNorm > EPS
        val conflicting = cosWithMomentum < config.conflictCosThreshold
        val highSurprise = grad.norm >= config.highSurpriseGradNorm
        val lacksConvergence = oneStepLossDrop < config.minOneStepLossDrop
        val strongOpposingConflict = cosWithMomentum < config.strongConflictCosThreshold &&
            grad.norm >= config.strongConflictGradNorm
        val immuneRejected = hasHistory && highSurprise && (
            (conflicting && lacksConvergence) || strongOpposingConflict
            )

        return V9TitansProbeResult(
            lossBefore = lossBefore,
            lossAfter = lossAfter,
            oneStepLossDrop = oneStepLossDrop,
            gradNorm = grad.norm,
            momentumCosine = cosWithMomentum,
            immuneRejected = immuneRejected,
            gradient = grad
        )
    }

    /**
     * Applies one momentum-smoothed gradient update with anchored weight decay and L2 norm bounds
     * to fast weights `(W1, b1, W2, b2)`, returning the pre-update probe metrics.
     */
    fun commitUpdate(input: FloatArray, target: FloatArray): V9TitansProbeResult {
        val probeResult = probe(input, target)
        val clipped = clipGradient(probeResult.gradient)
        val beta = config.momentumBeta
        val oneMinusBeta = 1f - beta

        if (sessionCommitCount == 0) {
            clipped.gW1.copyInto(mW1)
            clipped.gb1.copyInto(mb1)
            clipped.gW2.copyInto(mW2)
            clipped.gb2.copyInto(mb2)
        } else {
            updateMomentumArray(mW1, clipped.gW1, beta, oneMinusBeta)
            updateMomentumArray(mb1, clipped.gb1, beta, oneMinusBeta)
            updateMomentumArray(mW2, clipped.gW2, beta, oneMinusBeta)
            updateMomentumArray(mb2, clipped.gb2, beta, oneMinusBeta)
        }

        val lrScale = if (reloadedFromSnapshot && sessionCommitCount < config.reloadWarmupSteps) {
            (sessionCommitCount + 1).toFloat() / (config.reloadWarmupSteps + 1).toFloat()
        } else {
            1f
        }
        val effectiveLr = config.learningRate * lrScale
        val wd = config.weightDecay
        val oneMinusWd = 1f - wd

        for (i in w1.indices) {
            w1[i] = w1[i] * oneMinusWd + INIT_W1[i] * wd - effectiveLr * mW1[i]
        }
        for (i in b1.indices) {
            b1[i] = b1[i] * oneMinusWd - effectiveLr * mb1[i]
        }
        for (i in w2.indices) {
            w2[i] = w2[i] * oneMinusWd - effectiveLr * mW2[i]
        }
        for (i in b2.indices) {
            b2[i] = b2[i] * oneMinusWd - effectiveLr * mb2[i]
        }

        clampL2Norm(w1, config.maxWeightNorm)
        clampL2Norm(w2, config.maxWeightNorm)
        clampL2Norm(b1, config.maxBiasNorm)
        clampL2Norm(b2, config.maxBiasNorm)

        stepCount += 1
        sessionCommitCount += 1
        return probeResult
    }

    /** Exports an immutable [V9TitansState] copy of the current fast weights and step count. */
    fun snapshotState(): V9TitansState {
        return V9TitansState(
            w1 = w1.copyOf(),
            b1 = b1.copyOf(),
            w2 = w2.copyOf(),
            b2 = b2.copyOf(),
            stepCount = stepCount
        )
    }

    private fun forwardWithWeights(
        x: FloatArray,
        matW1: FloatArray,
        vecB1: FloatArray,
        matW2: FloatArray,
        vecB2: FloatArray
    ): ForwardCache {
        val z1 = FloatArray(HIDDEN_DIM)
        val sig = FloatArray(HIDDEN_DIM)
        val h = FloatArray(HIDDEN_DIM)
        for (j in 0 until HIDDEN_DIM) {
            var acc = vecB1[j]
            val rowOffset = j * IN_DIM
            for (i in 0 until IN_DIM) {
                acc += matW1[rowOffset + i] * x[i]
            }
            z1[j] = acc
            val clamped = acc.coerceIn(-60f, 60f)
            val s = (1.0 / (1.0 + exp(-clamped.toDouble()))).toFloat()
            sig[j] = s
            h[j] = acc * s
        }
        val yHat = FloatArray(OUT_DIM)
        for (o in 0 until OUT_DIM) {
            var acc = x[o] + vecB2[o]
            val rowOffset = o * HIDDEN_DIM
            for (j in 0 until HIDDEN_DIM) {
                acc += matW2[rowOffset + j] * h[j]
            }
            yHat[o] = acc
        }
        return ForwardCache(z1, sig, h, yHat)
    }

    private fun computeAnalyticGradient(
        x: FloatArray,
        target: FloatArray,
        fwd: ForwardCache
    ): V9TitansGrad {
        val scale = 2f / OUT_DIM.toFloat()
        val dY = FloatArray(OUT_DIM)
        val gb2 = FloatArray(OUT_DIM)
        for (o in 0 until OUT_DIM) {
            val g = scale * (fwd.yHat[o] - target[o])
            dY[o] = g
            gb2[o] = g
        }

        val gW2 = FloatArray(W2_SIZE)
        for (o in 0 until OUT_DIM) {
            val rowOffset = o * HIDDEN_DIM
            val dy = dY[o]
            for (j in 0 until HIDDEN_DIM) {
                gW2[rowOffset + j] = dy * fwd.h[j]
            }
        }

        val dH = FloatArray(HIDDEN_DIM)
        for (o in 0 until OUT_DIM) {
            val rowOffset = o * HIDDEN_DIM
            val dy = dY[o]
            for (j in 0 until HIDDEN_DIM) {
                dH[j] += w2[rowOffset + j] * dy
            }
        }

        val gb1 = FloatArray(HIDDEN_DIM)
        val gW1 = FloatArray(W1_SIZE)
        for (j in 0 until HIDDEN_DIM) {
            val s = fwd.sig[j]
            val dSilu = s * (1f + fwd.z1[j] * (1f - s))
            val dz = dH[j] * dSilu
            gb1[j] = dz
            val rowOffset = j * IN_DIM
            for (i in 0 until IN_DIM) {
                gW1[rowOffset + i] = dz * x[i]
            }
        }

        val norm = l2Norm(gW1, gb1, gW2, gb2)
        return V9TitansGrad(gW1, gb1, gW2, gb2, norm)
    }

    private fun clipGradient(grad: V9TitansGrad): V9TitansGrad {
        if (grad.norm <= config.maxGradNorm) return grad
        val scale = config.maxGradNorm / (grad.norm + EPS)
        return V9TitansGrad(
            gW1 = scaleArray(grad.gW1, scale),
            gb1 = scaleArray(grad.gb1, scale),
            gW2 = scaleArray(grad.gW2, scale),
            gb2 = scaleArray(grad.gb2, scale),
            norm = config.maxGradNorm
        )
    }

    private fun applyTrialStep(
        trialW1: FloatArray,
        trialB1: FloatArray,
        trialW2: FloatArray,
        trialB2: FloatArray,
        grad: V9TitansGrad
    ) {
        val lr = config.trialLearningRate
        subtractScaled(trialW1, grad.gW1, lr)
        subtractScaled(trialB1, grad.gb1, lr)
        subtractScaled(trialW2, grad.gW2, lr)
        subtractScaled(trialB2, grad.gb2, lr)
    }

    private fun clampL2Norm(arr: FloatArray, maxNorm: Float) {
        var sumSq = 0.0
        for (v in arr) {
            sumSq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(sumSq)
        if (norm > maxNorm.toDouble() && norm > EPS.toDouble()) {
            val scale = (maxNorm.toDouble() / norm).toFloat()
            for (i in arr.indices) {
                arr[i] *= scale
            }
        }
    }

    private fun mseLoss(yHat: FloatArray, target: FloatArray): Float {
        var sumSq = 0.0
        for (i in 0 until OUT_DIM) {
            val d = (yHat[i] - target[i]).toDouble()
            sumSq += d * d
        }
        return (sumSq / OUT_DIM.toDouble()).toFloat()
    }

    private fun l2Norm(a1: FloatArray, a2: FloatArray, a3: FloatArray, a4: FloatArray): Float {
        var sum = 0.0
        for (v in a1) sum += v.toDouble() * v.toDouble()
        for (v in a2) sum += v.toDouble() * v.toDouble()
        for (v in a3) sum += v.toDouble() * v.toDouble()
        for (v in a4) sum += v.toDouble() * v.toDouble()
        return sqrt(sum).toFloat()
    }

    private fun dotProduct(
        a1: FloatArray, a2: FloatArray, a3: FloatArray, a4: FloatArray,
        b1: FloatArray, b2: FloatArray, b3: FloatArray, b4: FloatArray
    ): Float {
        var sum = 0.0
        for (i in a1.indices) sum += a1[i].toDouble() * b1[i].toDouble()
        for (i in a2.indices) sum += a2[i].toDouble() * b2[i].toDouble()
        for (i in a3.indices) sum += a3[i].toDouble() * b3[i].toDouble()
        for (i in a4.indices) sum += a4[i].toDouble() * b4[i].toDouble()
        return sum.toFloat()
    }

    private fun updateMomentumArray(momentum: FloatArray, grad: FloatArray, beta: Float, oneMinusBeta: Float) {
        for (i in momentum.indices) {
            momentum[i] = beta * momentum[i] + oneMinusBeta * grad[i]
        }
    }

    private fun subtractScaled(weights: FloatArray, step: FloatArray, lr: Float) {
        for (i in weights.indices) {
            weights[i] -= lr * step[i]
        }
    }

    private fun scaleArray(arr: FloatArray, scale: Float): FloatArray {
        return FloatArray(arr.size) { i -> arr[i] * scale }
    }

    private class ForwardCache(
        val z1: FloatArray,
        val sig: FloatArray,
        val h: FloatArray,
        val yHat: FloatArray
    )

    companion object {
        const val IN_DIM = V9BookMemorySnapshot.TTT_IN_DIM
        const val HIDDEN_DIM = V9BookMemorySnapshot.TTT_HIDDEN_DIM
        const val OUT_DIM = V9BookMemorySnapshot.TTT_OUT_DIM
        const val W1_SIZE = V9BookMemorySnapshot.TTT_W1_SIZE
        const val W2_SIZE = V9BookMemorySnapshot.TTT_W2_SIZE

        private const val INIT_SEED = 0x5639_5454L
        private const val EPS = 1e-6f
        private val INIT_W1: FloatArray = initXavierW1()

        /** Restores a [V9TitansFastWeightMemory] instance from a serialized [V9TitansState]. */
        fun fromState(
            state: V9TitansState,
            config: V9TitansConfig = V9TitansConfig()
        ): V9TitansFastWeightMemory {
            return V9TitansFastWeightMemory(
                w1 = state.w1.copyOf(),
                b1 = state.b1.copyOf(),
                w2 = state.w2.copyOf(),
                b2 = state.b2.copyOf(),
                stepCount = state.stepCount,
                config = config,
                reloadedFromSnapshot = state.stepCount > 0
            )
        }

        private fun initXavierW1(): FloatArray {
            val rng = Random(INIT_SEED)
            val limit = sqrt(6.0 / (IN_DIM + HIDDEN_DIM).toDouble()).toFloat()
            return FloatArray(W1_SIZE) {
                (rng.nextFloat() * 2f - 1f) * limit
            }
        }
    }
}
