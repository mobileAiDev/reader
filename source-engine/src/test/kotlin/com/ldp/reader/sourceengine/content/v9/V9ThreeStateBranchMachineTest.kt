package com.ldp.reader.sourceengine.content.v9

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class V9ThreeStateBranchMachineTest {

    private fun makeEmbed(offset: Int, scale: Float = 1f, dim: Int = 128): FloatArray {
        val arr = FloatArray(dim)
        val norm = sqrt(16.0).toFloat()
        for (i in 0 until 16) {
            arr[(offset + i) % dim] = scale / norm
        }
        return arr
    }

    private fun makePlotVec(seed: Float): FloatArray {
        return FloatArray(V9BookMemorySnapshot.SLOT_DIM) { i -> if (i < 8) seed else 0f }
    }

    @Test
    fun mainSuspendsPovSwitchAndRetroactivelyPromotesOnHippoBridge() {
        val machine = V9ThreeStateBranchMachine()
        val eMain = makeEmbed(0)
        val eMainTarget = makeEmbed(0, 1.2f)

        // Chapters 1..2: normal MAIN progression.
        val r1 = machine.step(
            V9BranchObservation(
                chapterIndex = 1,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = true,
                tttEmbed = eMain,
                tttTarget = eMainTarget,
                memPlotCandidate = makePlotVec(1f),
                entities = setOf("林渊", "青云宗")
            )
        )
        assertEquals(V9BranchState.MAIN, r1.state)

        val r2 = machine.step(
            V9BranchObservation(
                chapterIndex = 2,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = true,
                tttEmbed = eMain,
                tttTarget = eMainTarget,
                memPlotCandidate = makePlotVec(2f),
                entities = setOf("林渊", "苏晴")
            )
        )
        assertEquals(V9BranchState.MAIN, r2.state)
        assertEquals(2, machine.titansMemory.steps)

        // Chapters 3..4: unfamiliar POV arc (style passes, soup low, coherent, plot unfamiliar).
        val ePov = makeEmbed(16)
        val ePovTarget = makeEmbed(16, 1.2f)
        val r3 = machine.step(
            V9BranchObservation(
                chapterIndex = 3,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = ePov,
                tttTarget = ePovTarget,
                memPlotCandidate = makePlotVec(3f),
                entities = setOf("韩立", "天南域")
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r3.state)
        assertEquals(1, r3.activePendingCount)
        assertEquals(2, machine.titansMemory.steps) // Deferred: W_book NOT updated yet!

        val r4 = machine.step(
            V9BranchObservation(
                chapterIndex = 4,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = ePov,
                tttTarget = ePovTarget,
                memPlotCandidate = makePlotVec(4f),
                entities = setOf("韩立", "青元剑")
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r4.state)
        assertEquals(2, r4.activePendingCount)
        assertEquals(2, machine.titansMemory.steps)

        // Chapter 5: bridge back to MAIN entity 苏晴 -> PPR converges -> retroactive promotion of [3, 4, 5].
        val r5 = machine.step(
            V9BranchObservation(
                chapterIndex = 5,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = ePov,
                tttTarget = ePovTarget,
                memPlotCandidate = makePlotVec(5f),
                entities = setOf("韩立", "苏晴")
            )
        )
        assertEquals(V9BranchState.MAIN, r5.state)
        assertEquals(listOf(3, 4, 5), r5.promotedChapterIndexes)
        assertTrue(r5.trippedChapterIndexes.isEmpty())
        assertEquals(0, r5.activePendingCount)
        assertEquals(5, machine.titansMemory.steps) // All 3 deferred updates now committed!
        val snapshot = machine.toSnapshot()
        assertEquals(5, snapshot.confirmedChapterCount)

        // Verify full snapshot binary round-trip restores state machine cleanly.
        val restored = V9ThreeStateBranchMachine.fromSnapshot(V9BookMemorySnapshot.fromBytes(snapshot.toBytes()))
        assertEquals(5, restored.titansMemory.steps)
        assertEquals(V9HippoNodeState.MAIN, restored.hippoGraph.node("韩立")?.state)
        assertEquals(V9HippoNodeState.MAIN, restored.hippoGraph.node("青元剑")?.state)
    }

    @Test
    fun expiresSameAuthorBleedAfterCreditWindowAndTripsCircuitBrokenWithoutPollutingMemory() {
        val machine = V9ThreeStateBranchMachine(
            config = V9BranchMachineConfig(creditWindow = 5)
        )
        val eMain = makeEmbed(0)
        val eMainTarget = makeEmbed(0, 1.2f)

        // Chapters 1..2: confirmed MAIN.
        for (ch in 1..2) {
            val res = machine.step(
                V9BranchObservation(
                    chapterIndex = ch,
                    stylePasses = true,
                    soupLow = true,
                    localCoherenceHealthy = true,
                    plotFamiliar = true,
                    tttEmbed = eMain,
                    tttTarget = eMainTarget,
                    memPlotCandidate = makePlotVec(ch.toFloat()),
                    entities = setOf("林渊", "青云宗")
                )
            )
            assertEquals(V9BranchState.MAIN, res.state)
        }
        val wBeforeBleed = machine.titansMemory.snapshotState()

        // Chapters 10..13: same-author bleed (passes style/soup/coherence, unfamiliar plot, no HippoRAG bridge).
        val eBleed = makeEmbed(32)
        for (ch in 10..13) {
            val res = machine.step(
                V9BranchObservation(
                    chapterIndex = ch,
                    stylePasses = true,
                    soupLow = true,
                    localCoherenceHealthy = true,
                    plotFamiliar = false,
                    tttEmbed = eBleed,
                    tttTarget = makeEmbed(32, 1.1f),
                    memPlotCandidate = makePlotVec(ch.toFloat()),
                    entities = setOf("他书主角$ch", "他书宗门")
                )
            )
            assertEquals(V9BranchState.SUSPENDED_BRANCH, res.state)
            assertEquals(wBeforeBleed, machine.titansMemory.snapshotState())
        }

        // Chapter 14 (5th chapter in creditWindow=5) still fails to bridge -> CIRCUIT_BROKEN trips [10..14].
        val tripResult = machine.step(
            V9BranchObservation(
                chapterIndex = 14,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = eBleed,
                tttTarget = makeEmbed(32, 1.1f),
                memPlotCandidate = makePlotVec(14f),
                entities = setOf("他书主角14", "他书宗门")
            )
        )
        assertEquals(V9BranchState.CIRCUIT_BROKEN, tripResult.state)
        assertEquals(listOf(10, 11, 12, 13, 14), tripResult.trippedChapterIndexes)
        assertTrue(tripResult.promotedChapterIndexes.isEmpty())
        assertEquals(0, tripResult.activePendingCount)
        assertEquals(wBeforeBleed, machine.titansMemory.snapshotState())
        assertNull(machine.hippoGraph.node("他书宗门"))
        assertEquals(2, machine.toSnapshot().confirmedChapterCount)
    }

    @Test
    fun tripsCircuitBrokenImmediatelyOnStyleSoupOrMidSpliceFailure() {
        val machine = V9ThreeStateBranchMachine()
        val eMain = makeEmbed(0)
        machine.step(
            V9BranchObservation(
                chapterIndex = 1,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = true,
                tttEmbed = eMain,
                entities = setOf("林渊", "青云宗")
            )
        )
        machine.step(
            V9BranchObservation(
                chapterIndex = 2,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(24),
                entities = setOf("暂存人物", "暂存地点")
            )
        )

        val broken = machine.step(
            V9BranchObservation(
                chapterIndex = 3,
                stylePasses = true,
                soupLow = false,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                hasMidSplice = true,
                tttEmbed = makeEmbed(24),
                entities = setOf("拼接杂质")
            )
        )
        assertEquals(V9BranchState.CIRCUIT_BROKEN, broken.state)
        assertEquals(listOf(3), broken.trippedChapterIndexes)
        assertEquals(0, broken.activePendingCount)
        assertNull(machine.hippoGraph.node("暂存人物"))
    }

    @Test
    fun incomingMainChapterStaysMainWhenUnrelatedPendingExpiresSimultaneously() {
        val machine = V9ThreeStateBranchMachine(
            config = V9BranchMachineConfig(creditWindow = 3)
        )
        val eMain = makeEmbed(0)
        val eMainTarget = makeEmbed(0, 1.2f)

        for (ch in 1..2) {
            val res = machine.step(
                V9BranchObservation(
                    chapterIndex = ch,
                    stylePasses = true,
                    soupLow = true,
                    localCoherenceHealthy = true,
                    plotFamiliar = true,
                    tttEmbed = eMain,
                    tttTarget = eMainTarget,
                    memPlotCandidate = makePlotVec(ch.toFloat()),
                    entities = setOf("林渊", "青云宗")
                )
            )
            assertEquals(V9BranchState.MAIN, res.state)
        }

        // Unrelated POV branch opens pending queue.
        val pendingStep = machine.step(
            V9BranchObservation(
                chapterIndex = 3,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(0, 1.05f),
                tttTarget = makeEmbed(0, 1.15f),
                memPlotCandidate = makePlotVec(3f),
                entities = setOf("无关路人")
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, pendingStep.state)
        assertEquals(1, pendingStep.activePendingCount)

        // Subsequent clean MAIN chapters stay MAIN even on the exact step the old branch expires.
        val allTripped = ArrayList<Int>()
        for (ch in 4..7) {
            val res = machine.step(
                V9BranchObservation(
                    chapterIndex = ch,
                    stylePasses = true,
                    soupLow = true,
                    localCoherenceHealthy = true,
                    plotFamiliar = true,
                    tttEmbed = eMain,
                    tttTarget = eMainTarget,
                    memPlotCandidate = makePlotVec(ch.toFloat()),
                    entities = setOf("林渊", "青云宗")
                )
            )
            assertEquals(V9BranchState.MAIN, res.state)
            allTripped.addAll(res.trippedChapterIndexes)
        }
        assertEquals(listOf(3), allTripped)
        assertEquals(0, machine.pendingRecords().size)
        assertEquals(6, machine.toSnapshot().confirmedChapterCount)
    }

    @Test
    fun pendingChainBridgingMainEntitiesPromotesWithoutPlotFamiliarFlag() {
        val machine = V9ThreeStateBranchMachine(
            config = V9BranchMachineConfig(creditWindow = 5)
        )
        val eMain = makeEmbed(0)
        val eMainTarget = makeEmbed(0, 1.2f)

        for (ch in 1..2) {
            val res = machine.step(
                V9BranchObservation(
                    chapterIndex = ch,
                    stylePasses = true,
                    soupLow = true,
                    localCoherenceHealthy = true,
                    plotFamiliar = true,
                    tttEmbed = eMain,
                    tttTarget = eMainTarget,
                    memPlotCandidate = makePlotVec(ch.toFloat()),
                    entities = setOf("林渊", "苏晴")
                )
            )
            assertEquals(V9BranchState.MAIN, res.state)
        }

        val r3 = machine.step(
            V9BranchObservation(
                chapterIndex = 3,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(0, 1.05f),
                tttTarget = makeEmbed(0, 1.15f),
                memPlotCandidate = makePlotVec(3f),
                entities = setOf("韩立")
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r3.state)

        val r4 = machine.step(
            V9BranchObservation(
                chapterIndex = 4,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(0, 1.05f),
                tttTarget = makeEmbed(0, 1.15f),
                memPlotCandidate = makePlotVec(4f),
                entities = setOf("韩立", "小陈")
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r4.state)

        // Connects pending sub-arc (小陈 -> 韩立) directly to existing MAIN entity 苏晴 even with plotFamiliar=false.
        val r5 = machine.step(
            V9BranchObservation(
                chapterIndex = 5,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(0, 1.05f),
                tttTarget = makeEmbed(0, 1.15f),
                memPlotCandidate = makePlotVec(5f),
                entities = setOf("小陈", "苏晴")
            )
        )
        assertEquals(V9BranchState.MAIN, r5.state)
        assertEquals(listOf(3, 4, 5), r5.promotedChapterIndexes)
        assertEquals(5, machine.toSnapshot().confirmedChapterCount)
    }

    @Test
    fun blockHippoBridgePreventsSoftForeignSelfPromotionAndFastTripsStrongAnomaly() {
        val eMain = makeEmbed(0)
        val eMainTarget = makeEmbed(0, 1.2f)
        val baseObs = V9BranchObservation(
            chapterIndex = 1,
            stylePasses = true,
            soupLow = true,
            localCoherenceHealthy = true,
            plotFamiliar = false,
            tttEmbed = eMain,
            tttTarget = eMainTarget,
            entities = setOf("长老")
        )
        assertNotEquals(baseObs, baseObs.copy(blockHippoBridge = true))
        assertNotEquals(baseObs, baseObs.copy(cleanSideArcEligible = true))
        assertNotEquals(baseObs, baseObs.copy(strongTailAnomaly = true))

        val machine = V9ThreeStateBranchMachine(config = V9BranchMachineConfig(creditWindow = 4))
        assertEquals(
            V9BranchState.MAIN,
            machine.step(
                V9BranchObservation(
                    chapterIndex = 0,
                    stylePasses = true,
                    soupLow = true,
                    localCoherenceHealthy = true,
                    plotFamiliar = true,
                    tttEmbed = eMain,
                    tttTarget = eMainTarget,
                    memPlotCandidate = makePlotVec(1f),
                    memStyleCandidate = makePlotVec(1f),
                    entities = setOf("林渊", "长老")
                )
            ).state
        )

        // Soft-foreign chapter sharing generic MAIN entity "长老" must stay suspended without polluting HippoRAG.
        val r1 = machine.step(
            V9BranchObservation(
                chapterIndex = 1,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(16),
                tttTarget = makeEmbed(16, 1.1f),
                entities = setOf("长老", "星际海盗"),
                blockHippoBridge = true
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r1.state)
        assertTrue(r1.promotedChapterIndexes.isEmpty())
        assertNull(machine.hippoGraph.node("星际海盗"))

        // Even a subsequent MAIN chapter sharing "长老" must NOT direct-bridge a blockHippoBridge branch.
        val r2 = machine.step(
            V9BranchObservation(
                chapterIndex = 2,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = true,
                tttEmbed = eMain,
                tttTarget = eMainTarget,
                entities = setOf("林渊", "长老")
            )
        )
        assertEquals(V9BranchState.MAIN, r2.state)
        assertTrue(r2.promotedChapterIndexes.isEmpty())
        assertEquals(1, machine.pendingRecords().size)

        // Two consecutive strongTailAnomaly + blockHippoBridge chapters fast-trip to CIRCUIT_BROKEN.
        val r3 = machine.step(
            V9BranchObservation(
                chapterIndex = 3,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(24),
                tttTarget = makeEmbed(24, 1.1f),
                entities = setOf("异界主角A"),
                blockHippoBridge = true,
                strongTailAnomaly = true
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r3.state)
        val r4 = machine.step(
            V9BranchObservation(
                chapterIndex = 4,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(24),
                tttTarget = makeEmbed(24, 1.1f),
                entities = setOf("异界主角B"),
                blockHippoBridge = true,
                strongTailAnomaly = true
            )
        )
        assertEquals(V9BranchState.CIRCUIT_BROKEN, r4.state)
        assertEquals("consecutive_anomaly_fast_trip", r4.reason)
        assertEquals(listOf(1, 3, 4), r4.trippedChapterIndexes)
        assertTrue(r4.promotedChapterIndexes.isEmpty())
        assertNull(machine.hippoGraph.node("异界主角A"))
        assertNull(machine.hippoGraph.node("异界主角B"))
    }

    @Test
    fun cleanSideArcPromotesAtCreditWindowWithMemStyleAndAvoidsCollateralHardFailureTrip() {
        val eMain = makeEmbed(0)
        val eMainTarget = makeEmbed(0, 1.2f)
        val machine = V9ThreeStateBranchMachine(config = V9BranchMachineConfig(creditWindow = 3))

        machine.step(
            V9BranchObservation(
                chapterIndex = 0,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = true,
                tttEmbed = eMain,
                tttTarget = eMainTarget,
                memPlotCandidate = makePlotVec(1f),
                memStyleCandidate = makePlotVec(1f),
                entities = setOf("林渊")
            )
        )

        val r1 = machine.step(
            V9BranchObservation(
                chapterIndex = 1,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(8),
                tttTarget = makeEmbed(8, 1.1f),
                memPlotCandidate = makePlotVec(2f),
                memStyleCandidate = makePlotVec(7f),
                entities = setOf("江南府"),
                cleanSideArcEligible = true
            )
        )
        val r2 = machine.step(
            V9BranchObservation(
                chapterIndex = 2,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(8),
                tttTarget = makeEmbed(8, 1.1f),
                memPlotCandidate = makePlotVec(3f),
                memStyleCandidate = makePlotVec(8f),
                entities = setOf("江南府"),
                cleanSideArcEligible = true
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r1.state)
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r2.state)

        // Third chapter reaches creditWindow=3 -> promotes [1, 2, 3] cleanly with memStyleCandidate!
        val r3 = machine.step(
            V9BranchObservation(
                chapterIndex = 3,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(8),
                tttTarget = makeEmbed(8, 1.1f),
                memPlotCandidate = makePlotVec(4f),
                memStyleCandidate = makePlotVec(9f),
                entities = setOf("江南府"),
                cleanSideArcEligible = true
            )
        )
        assertEquals(V9BranchState.MAIN, r3.state)
        assertEquals("clean_side_arc_exempted", r3.reason)
        assertEquals(listOf(1, 2, 3), r3.promotedChapterIndexes)
        assertEquals(V9HippoNodeState.MAIN, machine.hippoGraph.node("江南府")?.state)
        val snap = machine.toSnapshot()
        assertEquals(4, snap.confirmedChapterCount)
        assertEquals(9f, snap.memStyle[3 * V9BookMemorySnapshot.SLOT_DIM], 1e-5f)

        // A cleanSideArcEligible pending chapter must NOT be collaterally tripped by a following hardFailure.
        val r4 = machine.step(
            V9BranchObservation(
                chapterIndex = 4,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(16),
                tttTarget = makeEmbed(16, 1.1f),
                entities = setOf("边城驿"),
                cleanSideArcEligible = true
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r4.state)

        val r5 = machine.step(
            V9BranchObservation(
                chapterIndex = 5,
                stylePasses = false,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(32),
                entities = setOf("坏章")
            )
        )
        assertEquals(V9BranchState.CIRCUIT_BROKEN, r5.state)
        assertEquals(listOf(5), r5.trippedChapterIndexes)
        assertFalse(4 in r5.trippedChapterIndexes)
        assertEquals(0, r5.activePendingCount)
        assertNull(machine.hippoGraph.node("边城驿"))
    }

    @Test
    fun hardFailureProtectsInnocentPendingWhileTrippingSuspiciousPendingAndPostBreakFastTrip() {
        val eMain = makeEmbed(0)
        val eMainTarget = makeEmbed(0, 1.2f)
        val machine = V9ThreeStateBranchMachine(config = V9BranchMachineConfig(creditWindow = 5))
        machine.step(
            V9BranchObservation(
                chapterIndex = 0,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = true,
                tttEmbed = eMain,
                tttTarget = eMainTarget,
                entities = setOf("林渊")
            )
        )

        // Ch 1: innocent pending chapter (not blockHippoBridge, not strongTailAnomaly).
        val innocent = machine.step(
            V9BranchObservation(
                chapterIndex = 1,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(8),
                entities = setOf("无辜角色")
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, innocent.state)

        // Ch 2: suspicious pending chapter (blockHippoBridge = true).
        val suspicious = machine.step(
            V9BranchObservation(
                chapterIndex = 2,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(16),
                entities = setOf("可疑角色"),
                blockHippoBridge = true
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, suspicious.state)

        // Ch 3: hardFailure retroactively trips suspicious Ch 2 + Ch 3, sparing innocent Ch 1.
        val hardBreak = machine.step(
            V9BranchObservation(
                chapterIndex = 3,
                stylePasses = false,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(32),
                entities = setOf("硬错章")
            )
        )
        assertEquals(V9BranchState.CIRCUIT_BROKEN, hardBreak.state)
        assertEquals(listOf(2, 3), hardBreak.trippedChapterIndexes)
        assertFalse(1 in hardBreak.trippedChapterIndexes)

        // Ch 4 (gap=1 in 1..2) with strongTailAnomaly && !cleanSideArcEligible -> post_circuit_break_fast_trip!
        val postBreak = machine.step(
            V9BranchObservation(
                chapterIndex = 4,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(40),
                entities = setOf("余波异常"),
                strongTailAnomaly = true
            )
        )
        assertEquals(V9BranchState.CIRCUIT_BROKEN, postBreak.state)
        assertEquals("post_circuit_break_fast_trip", postBreak.reason)
        assertEquals(listOf(4), postBreak.trippedChapterIndexes)

        // Ch 7 (gap=3 > 2 from lastHardFailure=4) is outside post-break window so suspends normally.
        val outsideWindow = machine.step(
            V9BranchObservation(
                chapterIndex = 7,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(48),
                entities = setOf("远距角色"),
                strongTailAnomaly = true
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, outsideWindow.state)
    }

    @Test
    fun exemptsSingleChapterCleanSideArcAndBenignReturnAndShieldsNeuralCleanFromTitansReject() {
        val eMain = makeEmbed(0)
        val eMainTarget = makeEmbed(0, 1.2f)
        val machine = V9ThreeStateBranchMachine(config = V9BranchMachineConfig(creditWindow = 2))
        for (ch in 0..1) {
            machine.step(
                V9BranchObservation(
                    chapterIndex = ch,
                    stylePasses = true,
                    soupLow = true,
                    localCoherenceHealthy = true,
                    plotFamiliar = true,
                    tttEmbed = eMain,
                    tttTarget = eMainTarget,
                    memPlotCandidate = makePlotVec((ch + 1).toFloat()),
                    memStyleCandidate = makePlotVec((ch + 1).toFloat()),
                    entities = setOf("林渊")
                )
            )
        }

        // Single-chapter cleanSideArcEligible suspension promotes at creditWindow=2!
        val r2 = machine.step(
            V9BranchObservation(
                chapterIndex = 2,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(8),
                tttTarget = makeEmbed(8, 1.1f),
                memPlotCandidate = makePlotVec(3f),
                memStyleCandidate = makePlotVec(3f),
                entities = setOf("单章侧线"),
                cleanSideArcEligible = true
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r2.state)
        // Ch 3 is a MAIN chapter (so age of ch2 reaches 2 on ch3); cleanSideArcEligible promotes ch2!
        val r3 = machine.step(
            V9BranchObservation(
                chapterIndex = 3,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = true,
                tttEmbed = eMain,
                tttTarget = eMainTarget,
                memPlotCandidate = makePlotVec(4f),
                memStyleCandidate = makePlotVec(4f),
                entities = setOf("林渊")
            )
        )
        assertEquals(V9BranchState.MAIN, r3.state)
        assertEquals(listOf(2), r3.promotedChapterIndexes)

        // Benign return exemption: !cleanSideArcEligible, !blockHippoBridge, styleMatchOk -> promotes when returning to MAIN.
        val r4 = machine.step(
            V9BranchObservation(
                chapterIndex = 4,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = false,
                tttEmbed = makeEmbed(16),
                tttTarget = makeEmbed(16, 1.1f),
                memPlotCandidate = makePlotVec(5f),
                memStyleCandidate = makePlotVec(5f),
                entities = setOf("温和过渡"),
                styleMatchOk = true
            )
        )
        assertEquals(V9BranchState.SUSPENDED_BRANCH, r4.state)
        val r5 = machine.step(
            V9BranchObservation(
                chapterIndex = 5,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = true,
                tttEmbed = eMain,
                tttTarget = eMainTarget,
                memPlotCandidate = makePlotVec(6f),
                memStyleCandidate = makePlotVec(6f),
                entities = setOf("林渊")
            )
        )
        assertEquals(V9BranchState.MAIN, r5.state)
        assertEquals(listOf(4), r5.promotedChapterIndexes)

        // Pinned early-book slots 0..1 remain intact after >8 commits while ring slots 2..7 rotate.
        for (ch in 6..15) {
            machine.step(
                V9BranchObservation(
                    chapterIndex = ch,
                    stylePasses = true,
                    soupLow = true,
                    localCoherenceHealthy = true,
                    plotFamiliar = true,
                    tttEmbed = eMain,
                    tttTarget = eMainTarget,
                    memPlotCandidate = makePlotVec(99f),
                    memStyleCandidate = makePlotVec(99f),
                    entities = setOf("林渊")
                )
            )
        }
        val snap = machine.toSnapshot()
        assertEquals(1f, snap.memStyle[0], 1e-5f)
        assertEquals(2f, snap.memStyle[V9BookMemorySnapshot.SLOT_DIM], 1e-5f)
        assertEquals(99f, snap.memStyle[2 * V9BookMemorySnapshot.SLOT_DIM], 1e-5f)

        // Neural corroboration (neuralClearlyClean=true) shields conflicting Titans probe from tripping MAIN.
        val opposingTarget = FloatArray(128) { i ->
            if (i < 16) eMain[i] - 0.8f else 0.35f
        }
        val shielded = machine.step(
            V9BranchObservation(
                chapterIndex = 16,
                stylePasses = true,
                soupLow = true,
                localCoherenceHealthy = true,
                plotFamiliar = true,
                tttEmbed = eMain,
                tttTarget = opposingTarget,
                entities = setOf("林渊"),
                neuralClearlyClean = true
            )
        )
        assertTrue("Expected raw Titans probe immuneRejected=true", shielded.probeResult.immuneRejected)
        assertEquals(V9BranchState.MAIN, shielded.state)
    }
}
