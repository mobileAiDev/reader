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
        assertEquals(setOf(V9ProbeStrategy.INTERIOR_TAIL_ROT), summary.strategiesTriggered)
        assertTrue(stages.contains(V9ProbeStage.EXPAND_TAIL_CUSHION))
        assertFalse(stages.contains(V9ProbeStage.EXPAND_BACK_JUMP))
        assertEquals(firstBad, summary.firstBadPosition)
        // Confirm all 8 cushion chapters [1468..1475] were verified NORMAL.
        for (pos in 1468..1475) {
            assertTrue("Expected cushion ch $pos verified NORMAL", pos in summary.verifiedNormalPositions)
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
        assertEquals(firstBad, summary.firstBadPosition)
        assertTrue(
            "Expected <= 110 evaluated chapters for 350-ch tail rot, got ${summary.evaluatedChapterCount}",
            summary.evaluatedChapterCount <= 110
        )
        // Every chapter from 1150..1499 must be verified or extrapolated bad, none below 1150.
        assertTrue(summary.verifiedBadPositions.all { it >= firstBad })
        assertTrue(summary.extrapolatedBadPositions.all { it >= firstBad })
        val coveredBad = summary.verifiedBadPositions + summary.extrapolatedBadPositions
        for (pos in firstBad until 1500) {
            assertTrue("Expected ch $pos covered as bad", pos in coveredBad)
        }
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
    fun isolatedSuspendedBranchDoesNotEscalateButTwoConsecutiveDo() {
        // Case 1: Single isolated SUSPENDED_BRANCH at pos 1485 -> stays earlyStoppedHealthy.
        val plannerSingle = V9DynamicProbePlanner(buildDescriptors(1500))
        val (singleSummary, singleStages) = runPlanner(plannerSingle) { pos ->
            if (pos == 1485) V8ChapterMarkState.INCONCLUSIVE to V9BranchState.SUSPENDED_BRANCH
            else V8ChapterMarkState.NORMAL to V9BranchState.MAIN
        }
        assertTrue("Isolated SUSPENDED_BRANCH must not escalate", singleSummary.earlyStoppedHealthy)
        assertTrue(singleSummary.strategiesTriggered.isEmpty())
        assertFalse(singleStages.contains(V9ProbeStage.EXPAND_TAIL_CUSHION))

        // Case 2: Two consecutive SUSPENDED_BRANCH at pos 1485..1486 -> escalates to Strategy A.
        val plannerDouble = V9DynamicProbePlanner(buildDescriptors(1500))
        val (doubleSummary, doubleStages) = runPlanner(plannerDouble) { pos ->
            if (pos == 1485 || pos == 1486) V8ChapterMarkState.INCONCLUSIVE to V9BranchState.SUSPENDED_BRANCH
            else V8ChapterMarkState.NORMAL to V9BranchState.MAIN
        }
        assertFalse("Two consecutive SUSPENDED_BRANCH must escalate", doubleSummary.earlyStoppedHealthy)
        assertEquals(setOf(V9ProbeStrategy.INTERIOR_TAIL_ROT), doubleSummary.strategiesTriggered)
        assertTrue(doubleStages.contains(V9ProbeStage.EXPAND_TAIL_CUSHION))
        assertEquals(1485, doubleSummary.firstBadPosition)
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
}
