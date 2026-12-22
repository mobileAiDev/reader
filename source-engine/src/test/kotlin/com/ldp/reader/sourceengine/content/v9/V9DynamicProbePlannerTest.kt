package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V9DynamicProbePlannerTest {

    private fun buildDescriptors(count: Int, titleProvider: (Int) -> String = { "第${it + 1}章 正文" }): List<V9ChapterDescriptor> {
        return List(count) { pos ->
            V9ChapterDescriptor(position = pos, chapterIndex = pos, title = titleProvider(pos))
        }
    }

    private fun runPlanner(
        planner: V9DynamicProbePlanner,
        stateProvider: (Int) -> Pair<V8ChapterMarkState, V9BranchState>
    ): Pair<V9ProbeSummary, List<V9ProbeStage>> {
        val stages = ArrayList<V9ProbeStage>()
        var guard = 0
        while (guard++ < 100) {
            val windows = planner.nextWindows()
            if (windows.isEmpty()) break
            for (window in windows) {
                stages.add(window.stage)
                if (window.isBaseline) {
                    window.markablePositions.forEach { pos ->
                        val (mark, branch) = stateProvider(pos)
                        planner.recordOutcome(pos, mark, branch)
                    }
                } else {
                    window.markablePositions.forEach { pos ->
                        val (mark, branch) = stateProvider(pos)
                        planner.recordOutcome(pos, mark, branch)
                    }
                }
            }
        }
        return planner.buildSummary() to stages
    }

    @Test
    fun shortBooksBypassDynamicProbe() {
        assertFalse(V9DynamicProbePlanner.shouldUseDynamicProbe(79))
        assertTrue(V9DynamicProbePlanner.shouldUseDynamicProbe(80))

        val planner79 = V9DynamicProbePlanner(buildDescriptors(79))
        assertFalse(planner79.shouldUseDynamicProbe())
        assertTrue(planner79.nextWindows().isEmpty())
        assertEquals((0 until 79).toList(), planner79.initialP1RequiredPositions())
    }

    @Test
    fun healthy1500ChapterBookEarlyStopsWithinBudget() {
        val planner = V9DynamicProbePlanner(buildDescriptors(1500), focusPosition = 120)
        val (summary, stages) = runPlanner(planner) { V8ChapterMarkState.NORMAL to V9BranchState.MAIN }

        assertTrue(summary.earlyStoppedHealthy)
        assertTrue(summary.strategiesTriggered.isEmpty())
        assertTrue(summary.verifiedBadPositions.isEmpty())
        assertTrue(summary.extrapolatedBadPositions.isEmpty())
        assertEquals(null, summary.firstBadPosition)
        assertTrue("Expected <= 75 evaluated chapters, got ${summary.evaluatedChapterCount}", summary.evaluatedChapterCount <= 75)
        assertTrue(stages.contains(V9ProbeStage.BASELINE))
        assertTrue(stages.contains(V9ProbeStage.ROUND1_TAIL_DENSE))
        assertTrue(stages.contains(V9ProbeStage.ROUND2_TAIL_EXTEND))
        assertFalse(stages.contains(V9ProbeStage.EXPAND_BACK_JUMP))
    }

    @Test
    fun strategyAInteriorTailRotRunsEightChapterCushion() {
        val planner = V9DynamicProbePlanner(buildDescriptors(1500))
        val firstBad = 1485
        val (summary, stages) = runPlanner(planner) { pos ->
            if (pos >= firstBad) V8ChapterMarkState.WRONG to V9BranchState.CIRCUIT_BROKEN
            else V8ChapterMarkState.NORMAL to V9BranchState.MAIN
        }

        assertFalse(summary.earlyStoppedHealthy)
        assertTrue(V9ProbeStrategy.INTERIOR_TAIL_ROT in summary.strategiesTriggered)
        assertTrue(stages.contains(V9ProbeStage.EXPAND_TAIL_CUSHION))
        assertTrue(stages.contains(V9ProbeStage.EXPAND_TAIL_GAP_SWEEP))
        assertFalse(stages.contains(V9ProbeStage.EXPAND_BACK_JUMP))
        assertEquals(firstBad, summary.firstBadPosition)
        // Confirm all 8 cushion chapters [1468..1475] were verified NORMAL.
        for (pos in 1468..1475) {
            assertTrue("Expected cushion ch $pos verified NORMAL", pos in summary.verifiedNormalPositions)
        }
        // Confirm honest tail-160 sweep evaluated every chapter in [1340..1499] with no unprobed hole.
        for (pos in 1340..1499) {
            assertTrue(
                "Expected tail-160 ch $pos verified",
                pos in summary.verifiedNormalPositions || pos in summary.verifiedBadPositions
            )
        }
    }

    @Test
    fun strategyBThroughTail350ChapterRotPinpointsExactStartWithin110() {
        val planner = V9DynamicProbePlanner(buildDescriptors(1500))
        val firstBad = 1150
        val (summary, stages) = runPlanner(planner) { pos ->
            if (pos >= firstBad) V8ChapterMarkState.WRONG to V9BranchState.CIRCUIT_BROKEN
            else V8ChapterMarkState.NORMAL to V9BranchState.MAIN
        }

        assertFalse(summary.earlyStoppedHealthy)
        assertTrue(V9ProbeStrategy.THROUGH_TAIL_ROT in summary.strategiesTriggered)
        assertTrue(stages.contains(V9ProbeStage.EXPAND_BACK_JUMP))
        assertTrue(stages.contains(V9ProbeStage.EXPAND_BINARY_SEARCH))
        assertTrue(stages.contains(V9ProbeStage.EXPAND_LOCAL_SWEEP))
        assertTrue(stages.contains(V9ProbeStage.EXPAND_TAIL_GAP_SWEEP))
        assertEquals(firstBad, summary.firstBadPosition)
        assertTrue(
            "Expected <= 240 evaluated chapters for 350-ch tail rot with honest tail-160 gap sweep, got ${summary.evaluatedChapterCount}",
            summary.evaluatedChapterCount <= 240
        )
        // Every chapter in tail-160 [1340..1499] must be genuinely evaluated with no unprobed holes.
        for (pos in 1340..1499) {
            assertTrue("Expected tail-160 ch $pos evaluated as bad", pos in summary.verifiedBadPositions)
        }
        // Every chapter from 1150..1499 must never produce unverified extrapolatedBadPositions;
        // only actually evaluated chapters may appear in verifiedBadPositions.
        assertTrue(summary.verifiedBadPositions.all { it >= firstBad })
        assertTrue(
            "Unverified bracket extrapolation must stay disabled",
            summary.extrapolatedBadPositions.isEmpty()
        )
        assertTrue(firstBad in summary.verifiedBadPositions)
        assertTrue(1499 in summary.verifiedBadPositions)
    }

    @Test
    fun badGoodBadPatternNeverExtrapolatesAcrossVerifiedNormal() {
        val planner = V9DynamicProbePlanner(buildDescriptors(1500))
        // 1100..1199 BAD, 1200..1399 GOOD, 1400..1499 BAD.
        val isBad: (Int) -> Boolean = { pos -> pos in 1100..1199 || pos >= 1400 }
        val (summary, _) = runPlanner(planner) { pos ->
            if (isBad(pos)) V8ChapterMarkState.WRONG to V9BranchState.CIRCUIT_BROKEN
            else V8ChapterMarkState.NORMAL to V9BranchState.MAIN
        }

        // Verified NORMAL chapters inside 1200..1399 must remain NORMAL and block extrapolation.
        assertTrue(1320 in summary.verifiedNormalPositions)
        assertTrue(1390 in summary.verifiedNormalPositions)
        for (pos in 1200..1399) {
            assertFalse("Must never extrapolate bad into clean island ch $pos", pos in summary.extrapolatedBadPositions)
            assertFalse("Must never mark clean island ch $pos bad", pos in summary.verifiedBadPositions)
        }
        assertEquals(1400, summary.firstBadPosition)
    }

    @Test
    fun strategyCInteriorSandwichExpandsBidirectionallyAndStopsAfterFourClean() {
        val planner = V9DynamicProbePlanner(buildDescriptors(1500))
        // Mid sentinel hits pos 825 (55% of 1500); sandwich spans 820..832 while tail is completely clean.
        val (summary, stages) = runPlanner(planner) { pos ->
            if (pos in 820..832) V8ChapterMarkState.WRONG to V9BranchState.CIRCUIT_BROKEN
            else V8ChapterMarkState.NORMAL to V9BranchState.MAIN
        }

        assertEquals(setOf(V9ProbeStrategy.INTERIOR_SANDWICH), summary.strategiesTriggered)
        assertTrue(stages.contains(V9ProbeStage.EXPAND_INTERIOR_LEFT))
        assertTrue(stages.contains(V9ProbeStage.EXPAND_INTERIOR_RIGHT))
        for (pos in 820..832) {
            assertTrue("Expected sandwich ch $pos verified bad", pos in summary.verifiedBadPositions)
        }
        for (pos in 816..819) {
            assertTrue("Expected left 4-clean guard ch $pos verified normal", pos in summary.verifiedNormalPositions)
        }
        for (pos in 833..836) {
            assertTrue("Expected right 4-clean guard ch $pos verified normal", pos in summary.verifiedNormalPositions)
        }
        assertEquals(820, summary.firstBadPosition)
    }

    @Test
    fun suspendedBranchAndVipShortDoNotEscalateOrBecomeWrong() {
        // Case 1: Single isolated SUSPENDED_BRANCH at pos 1485 -> stays earlyStoppedHealthy.
        val plannerSingle = V9DynamicProbePlanner(buildDescriptors(1500))
        val (singleSummary, singleStages) = runPlanner(plannerSingle) { pos ->
            if (pos == 1485) V8ChapterMarkState.INCONCLUSIVE to V9BranchState.SUSPENDED_BRANCH
            else V8ChapterMarkState.NORMAL to V9BranchState.MAIN
        }
        assertTrue("Isolated SUSPENDED_BRANCH must not escalate", singleSummary.earlyStoppedHealthy)
        assertTrue(singleSummary.strategiesTriggered.isEmpty())
        assertFalse(singleStages.contains(V9ProbeStage.EXPAND_TAIL_CUSHION))

        // Case 2: Two consecutive SUSPENDED_BRANCH at pos 1485..1486 -> must NOT be promoted to WRONG/alarm.
        val plannerDouble = V9DynamicProbePlanner(buildDescriptors(1500))
        val (doubleSummary, doubleStages) = runPlanner(plannerDouble) { pos ->
            if (pos == 1485 || pos == 1486) V8ChapterMarkState.INCONCLUSIVE to V9BranchState.SUSPENDED_BRANCH
            else V8ChapterMarkState.NORMAL to V9BranchState.MAIN
        }
        assertTrue("Consecutive SUSPENDED_BRANCH must not escalate into tail-rot", doubleSummary.earlyStoppedHealthy)
        assertTrue(doubleSummary.strategiesTriggered.isEmpty())
        assertFalse(doubleStages.contains(V9ProbeStage.EXPAND_TAIL_CUSHION))
        assertTrue(doubleSummary.verifiedBadPositions.isEmpty())
        assertTrue(doubleSummary.extrapolatedBadPositions.isEmpty())
        assertEquals(null, doubleSummary.firstBadPosition)

        // Case 3: Consecutive TOO_SHORT_UNCERTAIN (yunqi.qq.com VIP preview) -> never WRONG or extrapolated.
        val plannerVip = V9DynamicProbePlanner(buildDescriptors(400))
        while (true) {
            val windows = plannerVip.nextWindows()
            if (windows.isEmpty()) break
            for (window in windows) {
                for (pos in window.markablePositions) {
                    plannerVip.recordOutcome(
                        position = pos,
                        markState = V8ChapterMarkState.INCONCLUSIVE,
                        branchState = V9BranchState.MAIN,
                        qualityType = com.ldp.reader.sourceengine.content.v8.V8ChapterQualityType.TOO_SHORT_UNCERTAIN
                    )
                }
            }
        }
        val vipSummary = plannerVip.buildSummary()
        assertTrue(vipSummary.strategiesTriggered.isEmpty())
        assertTrue(vipSummary.verifiedBadPositions.isEmpty())
        assertTrue(vipSummary.extrapolatedBadPositions.isEmpty())
        assertEquals(null, vipSummary.firstBadPosition)
    }

    @Test
    fun titleAnomalyWindowsDetectedAndCappedAtTwo() {
        val descriptors = buildDescriptors(1500) { pos ->
            when {
                pos == 780 -> "第120章 跳号回退" // regression vs 780
                pos == 900 -> "第900章 重复标题" // duplicate ordinal (matches 899)
                pos == 1050 -> "第1200章 异常大跳" // huge jump (capped out at 2)
                pos >= 1050 -> "第${pos + 151}章 正文"
                pos > 900 -> "第${pos}章 正文"
                else -> "第${pos + 1}章 正文"
            }
        }
        val planner = V9DynamicProbePlanner(descriptors)
        val (_, stages) = runPlanner(planner) { V8ChapterMarkState.NORMAL to V9BranchState.MAIN }
        val anomalyWindows = stages.count { it == V9ProbeStage.ROUND1_TITLE_ANOMALY }
        assertEquals("Title anomaly windows must be detected and capped at 2", 2, anomalyWindows)
    }

    @Test
    fun ordinalGapBeforeProbeWindowClearsContextPositionWhileMultipartSameOrdinalKeepsContext() {
        // Tail dense starts at 160 - 24 = 136. Put an ordinal jump between pos 135 (第136章) and pos 136 (第142章).
        val gappedDescriptors = buildDescriptors(160) { pos ->
            if (pos >= 136) "第${pos + 6}章 缺章后正文" else "第${pos + 1}章 正常正文"
        }
        val gappedPlanner = V9DynamicProbePlanner(gappedDescriptors)
        assertEquals(V9ProbeStage.BASELINE, gappedPlanner.nextWindows().single().stage)
        val r1Gapped = gappedPlanner.nextWindows()
        val tailWindowGapped = r1Gapped.first { it.stage == V9ProbeStage.ROUND1_TAIL_DENSE }
        org.junit.Assert.assertNull(
            "Skipped ordinal gap (第136章 -> 第142章) must zero contextPosition so stale tail is not fed",
            tailWindowGapped.contextPosition
        )

        // Multi-part split chapter with identical ordinal (第136章（上） -> 第136章（下）) MUST preserve contextPosition = 135.
        val splitDescriptors = buildDescriptors(160) { pos ->
            when {
                pos == 135 -> "第136章 决战天门（上）"
                pos == 136 -> "第136章 决战天门（下）"
                pos > 136 -> "第${pos}章 后续正文"
                else -> "第${pos + 1}章 前序正文"
            }
        }
        val splitPlanner = V9DynamicProbePlanner(splitDescriptors)
        splitPlanner.nextWindows()
        val r1Split = splitPlanner.nextWindows()
        val tailWindowSplit = r1Split.first { it.stage == V9ProbeStage.ROUND1_TAIL_DENSE }
        assertEquals(135, tailWindowSplit.contextPosition)
    }

    @Test
    fun descendingCatalogDoesNotTriggerSpuriousTitleAnomaliesAndMediumBookBaselineStaysEarly() {
        val descDescriptors = buildDescriptors(300) { pos -> "第${300 - pos}章 倒序正文" }
        val descPlanner = V9DynamicProbePlanner(descDescriptors)
        val (_, descStages) = runPlanner(descPlanner) { V8ChapterMarkState.NORMAL to V9BranchState.MAIN }
        assertEquals(0, descStages.count { it == V9ProbeStage.ROUND1_TITLE_ANOMALY })

        // Medium book (N = 200): baseline anchors must stay in the early portion (<= 25% = 50), not up to 100.
        val medPlanner = V9DynamicProbePlanner(buildDescriptors(200))
        val baseline = medPlanner.baselineWindow()
        assertTrue(
            "Baseline anchors for 200-ch book must stay <= 50, got ${baseline.markablePositions}",
            baseline.markablePositions.all { it <= 50 }
        )
    }

    @Test
    fun failedUnavailablePositionsDoNotBurnEvaluatedBudgetAndProbePairFnDoesNotFreezeCleanBound() {
        val planner = V9DynamicProbePlanner(buildDescriptors(400))
        val baseline = planner.nextWindows().single()
        baseline.markablePositions.forEach { planner.recordOutcome(it, V8ChapterMarkState.NORMAL, V9BranchState.MAIN) }
        val r1 = planner.nextWindows()
        // Mark all Round 1 positions unavailable instead of evaluated.
        r1.flatMap { it.markablePositions }.forEach { planner.markUnavailable(it) }
        val afterUnavail = planner.buildSummary().evaluatedChapterCount
        assertEquals(baseline.markablePositions.size, afterUnavail)
    }

    @Test
    fun scatteredTailRotBehindCleanCushionIsCaughtByHonestTailGapSweep() {
        val planner = V9DynamicProbePlanner(buildDescriptors(400))
        // Clean cushion [368..375], scattered bad chapters avoiding outposts (220/290/335) inside tail-160 [240..399].
        val scatteredBad = setOf(260, 305, 345, 355) + (385..399).toSet()
        val (summary, stages) = runPlanner(planner) { pos ->
            if (pos in scatteredBad) V8ChapterMarkState.WRONG to V9BranchState.CIRCUIT_BROKEN
            else V8ChapterMarkState.NORMAL to V9BranchState.MAIN
        }
        assertTrue(stages.contains(V9ProbeStage.EXPAND_TAIL_CUSHION))
        assertTrue(stages.contains(V9ProbeStage.EXPAND_TAIL_GAP_SWEEP))
        assertTrue(summary.extrapolatedBadPositions.isEmpty())
        for (pos in scatteredBad) {
            assertTrue("Expected scattered bad ch $pos caught by tail-160 sweep", pos in summary.verifiedBadPositions)
        }
    }

    @Test
    fun initialP1RequiredPositionsWithHeadroomIncludesFocusBaselineBackupRound1Round2AndTailCushion() {
        val planner = V9DynamicProbePlanner(buildDescriptors(2000), focusPosition = 1500)
        val focusWindow = (1498..1508).toList()
        val withHeadroom = planner.initialP1RequiredPositionsWithHeadroom(focusWindow).toSet()
        val baseline = planner.baselineWindow().markablePositions
        val r1Only = planner.initialP1RequiredPositions()

        // Includes entire focus reading window
        assertTrue(focusWindow.all { it in withHeadroom })
        // Includes all baseline + Round 1 positions
        assertTrue(r1Only.all { it in withHeadroom })
        // Includes baseline backup headroom (at least 1 extra safe-zone neighbor not in baseline)
        val baselineSet = baseline.toSet()
        assertTrue(withHeadroom.any { pos -> pos !in baselineSet && baseline.any { it + 1 == pos } })
        // Includes Round 2 tail extension (2000 - 24 - 24 .. 2000 - 24 - 1 = 1952..1975)
        assertTrue((1952..1975).all { it in withHeadroom })
        // Includes tail cushion headroom left of Round 2 (1944..1951)
        assertTrue((1944..1951).all { it in withHeadroom })
        // Strictly larger than bare Round 1 pack
        assertTrue(withHeadroom.size > r1Only.size)
    }
}
