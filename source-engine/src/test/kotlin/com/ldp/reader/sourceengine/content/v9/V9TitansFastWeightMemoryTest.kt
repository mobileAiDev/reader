package com.ldp.reader.sourceengine.content.v9

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt

class V9TitansFastWeightMemoryTest {

    @Test
    fun startsWithExactIdentityResidualMapping() {
        val titans = V9TitansFastWeightMemory()
        val x = FloatArray(128) { i -> ((i % 13) - 6) * 0.1f }
        val y = titans.forward(x)
        assertArrayEquals(x, y, 1e-6f)
    }

    @Test
    fun analyticGradientMatchesFiniteDifferenceAndProbeDoesNotMutate() {
        val titans = V9TitansFastWeightMemory()
        val x = unitVector(seed = 101L)
        val y = unitVector(seed = 102L)
        // Perform 2 commits so W2 becomes non-zero and W1 gradient becomes active too.
        titans.commitUpdate(x, y)
        titans.commitUpdate(x, y)

        val stateBefore = titans.snapshotState()
        val xTest = unitVector(seed = 201L)
        val yTest = unitVector(seed = 202L)
        val probe = titans.probe(xTest, yTest)
        assertEquals(stateBefore, titans.snapshotState())
        assertEquals(2, titans.steps)

        // Finite-difference check on sampled indices of W1, b1, W2, b2.
        val eps = 1e-3f
        val grad = probe.gradient
        for (idx in listOf(0, 17, 511, 4096, 8191)) {
            val plus = stateBefore.copyState().also { it.w1[idx] += eps }
            val minus = stateBefore.copyState().also { it.w1[idx] -= eps }
            val fd = (V9TitansFastWeightMemory.fromState(plus).loss(xTest, yTest) -
                V9TitansFastWeightMemory.fromState(minus).loss(xTest, yTest)) / (2f * eps)
            assertTrue("W1[$idx] analytic=${grad.gW1[idx]} fd=$fd", abs(grad.gW1[idx] - fd) <= 5e-4f)
        }
        for (idx in listOf(0, 15, 63)) {
            val plus = stateBefore.copyState().also { it.b1[idx] += eps }
            val minus = stateBefore.copyState().also { it.b1[idx] -= eps }
            val fd = (V9TitansFastWeightMemory.fromState(plus).loss(xTest, yTest) -
                V9TitansFastWeightMemory.fromState(minus).loss(xTest, yTest)) / (2f * eps)
            assertTrue("b1[$idx] analytic=${grad.gb1[idx]} fd=$fd", abs(grad.gb1[idx] - fd) <= 5e-4f)
        }
        for (idx in listOf(0, 33, 2000, 8191)) {
            val plus = stateBefore.copyState().also { it.w2[idx] += eps }
            val minus = stateBefore.copyState().also { it.w2[idx] -= eps }
            val fd = (V9TitansFastWeightMemory.fromState(plus).loss(xTest, yTest) -
                V9TitansFastWeightMemory.fromState(minus).loss(xTest, yTest)) / (2f * eps)
            assertTrue("W2[$idx] analytic=${grad.gW2[idx]} fd=$fd", abs(grad.gW2[idx] - fd) <= 5e-4f)
        }
        for (idx in listOf(0, 42, 127)) {
            val plus = stateBefore.copyState().also { it.b2[idx] += eps }
            val minus = stateBefore.copyState().also { it.b2[idx] -= eps }
            val fd = (V9TitansFastWeightMemory.fromState(plus).loss(xTest, yTest) -
                V9TitansFastWeightMemory.fromState(minus).loss(xTest, yTest)) / (2f * eps)
            assertTrue("b2[$idx] analytic=${grad.gb2[idx]} fd=$fd", abs(grad.gb2[idx] - fd) <= 5e-4f)
        }

        // Decoupled pure-gradient probe strictly lowers trial loss; commitUpdate reduces committed loss too.
        assertTrue(
            "Pure-gradient trial probe should reduce loss (${probe.lossAfter} < ${probe.lossBefore})",
            probe.lossAfter < probe.lossBefore
        )
        titans.commitUpdate(xTest, yTest)
        assertTrue(
            "Committed update should reduce loss (${titans.loss(xTest, yTest)} < ${probe.lossBefore})",
            titans.loss(xTest, yTest) < probe.lossBefore
        )
    }

    @Test
    fun povSwitchDropsLossInOneStepWhileConflictingForeignChapterTriggersImmuneRejection() {
        val titans = V9TitansFastWeightMemory()
        // Establish coherent book trajectory across 5 chapters along a consistent plot residual direction.
        val baseInput = FloatArray(128) { i -> if (i < 64) 1f / sqrt(64f) else 0f }
        val bookDelta = FloatArray(128) { i -> if (i < 64) 0.25f else 0f }
        repeat(5) { step ->
            val x = baseInput.copyOf()
            x[(step * 7) % 64] += 0.15f
            val y = FloatArray(128) { i -> x[i] + bookDelta[i] * (1f + 0.1f * step) }
            titans.commitUpdate(x, y)
        }

        // Legitimate POV switch: shifted scene embedding, aligned residual law -> strong 1-step loss drop.
        val povInput = FloatArray(128) { i -> if (i in 10 until 74) 1f / sqrt(64f) else 0f }
        val povTarget = FloatArray(128) { i -> povInput[i] + bookDelta[i] * 1.4f }
        val povProbe = titans.probe(povInput, povTarget)
        assertFalse("POV switch must NOT be immune-rejected: $povProbe", povProbe.immuneRejected)
        assertTrue("POV switch should achieve meaningful 1-step drop, got ${povProbe.oneStepLossDrop}", povProbe.oneStepLossDrop >= 0.20f)

        // Orthogonal / conflicting foreign book: opposing target jump -> negative momentum cosine & poor 1-step convergence.
        val foreignInput = FloatArray(128) { i -> if (i < 64) 1f / sqrt(64f) else 0f }
        val foreignTarget = FloatArray(128) { i ->
            if (i < 64) foreignInput[i] - 0.8f else 0.35f
        }
        val foreignProbe = titans.probe(foreignInput, foreignTarget)
        assertTrue("Conflicting foreign input expected negative/low cos, got ${foreignProbe.momentumCosine}", foreignProbe.momentumCosine < 0.05f)
        assertTrue("Expected immuneRejected=true for conflicting foreign chapter: $foreignProbe", foreignProbe.immuneRejected)
    }

    @Test
    fun enforcesWeightNormBoundsOver1000CommitsAndPureGradTrialPassesOrthogonalCleanTransition() {
        val cfg = V9TitansConfig()
        val titans = V9TitansFastWeightMemory(cfg)
        val rng = Random(2026L)

        // Run 1,000 updates with strong varied gradients and confirm anchored decay + norm clamps hold.
        repeat(1000) { step ->
            val x = unitVector(seed = 1000L + step)
            val y = FloatArray(128) { i -> x[i] + if (i < 64) 0.5f else -0.4f }
            titans.commitUpdate(x, y)
        }
        val state = titans.snapshotState()
        assertEquals(1000, state.stepCount)
        val w1Norm = l2Norm(state.w1)
        val w2Norm = l2Norm(state.w2)
        val b1Norm = l2Norm(state.b1)
        val b2Norm = l2Norm(state.b2)
        assertTrue("W1 norm $w1Norm exceeded ${cfg.maxWeightNorm}", w1Norm <= cfg.maxWeightNorm + 1e-4f)
        assertTrue("W2 norm $w2Norm exceeded ${cfg.maxWeightNorm}", w2Norm <= cfg.maxWeightNorm + 1e-4f)
        assertTrue("b1 norm $b1Norm exceeded ${cfg.maxBiasNorm}", b1Norm <= cfg.maxBiasNorm + 1e-4f)
        assertTrue("b2 norm $b2Norm exceeded ${cfg.maxBiasNorm}", b2Norm <= cfg.maxBiasNorm + 1e-4f)
        val testOut = titans.forward(unitVector(seed = 9999L))
        assertTrue(testOut.all { it.isFinite() })

        // Orthogonal clean transition on a calibrated unit-sphere trajectory must NOT trigger immune rejection.
        val orthoMem = V9TitansFastWeightMemory(cfg)
        val earlyX = FloatArray(128) { i -> if (i < 32) 1f / sqrt(32f) else 0f }
        val earlyY = FloatArray(128) { i -> earlyX[i] + if (i < 32) 0.12f else 0f }
        repeat(5) { orthoMem.commitUpdate(earlyX, earlyY) }

        val cleanOrthoX = FloatArray(128) { i -> if (i in 64 until 96) 1f / sqrt(32f) else 0f }
        val cleanOrthoY = FloatArray(128) { i -> cleanOrthoX[i] + if (i in 64 until 96) 0.12f else 0f }
        val orthoProbe = orthoMem.probe(cleanOrthoX, cleanOrthoY)
        assertFalse("Orthogonal clean transition must not be rejected: $orthoProbe", orthoProbe.immuneRejected)
        assertTrue("Pure-grad trial step should still drop loss, got ${orthoProbe.oneStepLossDrop}", orthoProbe.oneStepLossDrop > 0.05f)
        assertTrue(rng.nextFloat().isFinite())
    }

    @Test
    fun postReloadWarmupSuppressesFalseImmunityBeforeWarmupStepsComplete() {
        val cfg = V9TitansConfig(reloadWarmupSteps = 3)
        val initial = V9TitansFastWeightMemory(cfg)
        val xA = FloatArray(128) { i -> if (i < 64) 1f / sqrt(64f) else 0f }
        val delta = FloatArray(128) { i -> if (i < 64) 0.25f else 0f }
        repeat(4) { step ->
            val yStep = FloatArray(128) { i -> xA[i] + delta[i] * (1f + 0.1f * step) }
            initial.commitUpdate(xA, yStep)
        }

        // Reload from persisted snapshot -> sessionCommitCount=0, momentum cleared, warmup active for 3 commits.
        val reloaded = V9TitansFastWeightMemory.fromState(initial.snapshotState(), cfg)
        val yOpposing = FloatArray(128) { i -> if (i < 64) xA[i] - 0.8f else 0.35f }

        // Steps 0..2 after reload must NOT falsely trigger momentum immune rejection even on abrupt shifts.
        repeat(3) { stepIdx ->
            val p = reloaded.probe(xA, yOpposing)
            assertFalse("Warmup step $stepIdx should not immune-reject", p.immuneRejected)
            val yStep = FloatArray(128) { i -> xA[i] + delta[i] * (1.4f + 0.1f * stepIdx) }
            reloaded.commitUpdate(xA, yStep)
        }

        // After reloadWarmupSteps (3) commits, momentum immunity is re-armed for opposing trajectories.
        val postWarmupProbe = reloaded.probe(xA, yOpposing)
        assertTrue("Post-warmup opposing shift should trigger immune rejection: $postWarmupProbe", postWarmupProbe.immuneRejected)
    }

    private fun l2Norm(arr: FloatArray): Float {
        var sum = 0.0
        for (v in arr) sum += v.toDouble() * v.toDouble()
        return sqrt(sum).toFloat()
    }

    private fun unitVector(seed: Long): FloatArray {
        val rng = Random(seed)
        val raw = FloatArray(128) { rng.nextFloat() * 2f - 1f }
        val norm = sqrt(raw.sumOf { (it * it).toDouble() }).toFloat()
        return FloatArray(128) { i -> raw[i] / norm }
    }
}
