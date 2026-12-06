package com.ldp.reader.sourceengine.content.v8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V8TailBoundarySearchSessionTest {
    @Test
    fun shortBookBelowThresholdScansAllFromTailWithoutEarlyStop() {
        val chapters = (0 until 12).map { V8ValidationChapter(it, "第${it + 1}章 正文") }
        val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)

        val seenOrder = ArrayList<Int>()
        while (true) {
            val batch = session.nextBatch() ?: break
            assertEquals(V8TailBoundarySearchSession.Phase.SHORT_BOOK_SCAN, batch.phase)
            seenOrder.addAll(batch.targetIndexes)
            session.acceptBatch(batch.targetIndexes, batch.targetIndexes.map { mark(it, V8ChapterMarkState.NORMAL) })
        }

        assertEquals((0 until 12).toSet(), seenOrder.toSet())
        assertFalse(session.earlyStoppedClean)
        assertTrue(session.isDone)
    }

    @Test
    fun cleanLongBookEarlyStopsInSingleBatch() {
        val chapters = (0 until 2_871).map { V8ValidationChapter(it, "第${it + 1}章 正文") }
        val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)

        val first = session.nextBatch()!!
        assertEquals(V8TailBoundarySearchSession.Phase.TAIL_PROBE, first.phase)
        assertTrue(first.targetIndexes.size <= 16)
        session.acceptBatch(first.targetIndexes, first.targetIndexes.map { mark(it, V8ChapterMarkState.NORMAL) })

        assertNull(session.nextBatch())
        assertTrue(session.earlyStoppedClean)
        assertTrue(session.isDone)
        assertTrue(session.probedTargetIndexes.size <= 16)
    }

    @Test
    fun locatesExactBoundaryAcross4To400ChapterBadTailsWithinBudget() {
        val total = 2_871
        val chapters = (0 until total).map { V8ValidationChapter(it, "第${it + 1}章 正文") }

        for (badLen in listOf(4, 16, 50, 200, 400)) {
            val boundary = total - badLen
            val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)
            while (true) {
                val batch = session.nextBatch() ?: break
                val marks = batch.targetIndexes.map { idx ->
                    mark(idx, if (idx >= boundary) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
                }
                session.acceptBatch(batch.targetIndexes, marks)
            }

            assertFalse("badLen=$badLen should not early-stop", session.earlyStoppedClean)
            assertTrue(
                "badLen=$badLen probed=${session.probedTargetIndexes.size} exceeded budget",
                session.probedTargetIndexes.size <= 48
            )
            val stabilized = V8TailBoundarySelector.stabilize(session.mergedPlanningMarks)
            val foundBoundary = V8TailBoundarySelector.firstCredibleBadTailIndex(stabilized)
            assertEquals("badLen=$badLen boundary mismatch", boundary, foundBoundary)

            val extrapolated = V8TailBoundarySelector.extrapolateBadTailSuffix(chapters, stabilized, foundBoundary)
            assertTrue(
                "all $badLen bad tail chapters must be marked WRONG",
                (boundary until total).all { idx ->
                    extrapolated.first { it.chapterIndex == idx }.state == V8ChapterMarkState.WRONG
                }
            )
            assertTrue(
                "no clean chapter < $boundary may be marked WRONG",
                extrapolated.none { it.chapterIndex < boundary && it.state == V8ChapterMarkState.WRONG }
            )
        }
    }

    @Test
    fun defeatsRandomNormalHolesInsideDeep400ChapterBadTail() {
        val total = 2_871
        val boundary = total - 400 // 2471
        val chapters = (0 until total).map { V8ValidationChapter(it, "第${it + 1}章 正文") }
        val holes = ((boundary + 2) until total).filter { (it - boundary) % 9 == 0 }.toSet()

        val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)
        while (true) {
            val batch = session.nextBatch() ?: break
            val marks = batch.targetIndexes.map { idx ->
                val state = when {
                    idx < boundary -> V8ChapterMarkState.NORMAL
                    idx in holes -> V8ChapterMarkState.NORMAL
                    else -> V8ChapterMarkState.WRONG
                }
                mark(
                    idx,
                    state,
                    extraReasons = if (idx in holes) listOf(V8TailBoundarySelector.OWN_CAST_ZERO_REASON) else emptyList()
                )
            }
            session.acceptBatch(batch.targetIndexes, marks)
        }

        assertTrue("probed=${session.probedTargetIndexes.size}", session.probedTargetIndexes.size <= 52)
        val stabilized = V8TailBoundarySelector.stabilize(session.mergedPlanningMarks)
        val foundBoundary = V8TailBoundarySelector.firstCredibleBadTailIndex(stabilized)
        assertEquals(boundary, foundBoundary)
    }

    @Test
    fun titleAnomalyHintPinpoints400ChapterBoundaryInMinimalProbes() {
        val total = 2_871
        val boundary = total - 400
        val chapters = (0 until total).map { V8ValidationChapter(it, "第${it + 1}章 正文") }
        val session = V8TailBoundarySearchSession(
            chapters = chapters,
            titleAnomalyHintPositions = listOf(boundary),
            batchSize = 16
        )

        while (true) {
            val batch = session.nextBatch() ?: break
            session.acceptBatch(
                batch.targetIndexes,
                batch.targetIndexes.map { idx ->
                    mark(idx, if (idx >= boundary) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
                }
            )
        }

        assertTrue("expected <= 30 probes with title hint, got ${session.probedTargetIndexes.size}", session.probedTargetIndexes.size <= 30)
        val stabilized = V8TailBoundarySelector.stabilize(session.mergedPlanningMarks)
        assertEquals(boundary, V8TailBoundarySelector.firstCredibleBadTailIndex(stabilized))
    }

    @Test
    fun isolatedNonTailGlitchChecksNeighborsAndStopsCleanly() {
        val total = 2_871
        val glitchIndex = total - 32
        val chapters = (0 until total).map { V8ValidationChapter(it, "第${it + 1}章 正文") }
        val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)

        val phases = ArrayList<V8TailBoundarySearchSession.Phase>()
        while (true) {
            val batch = session.nextBatch() ?: break
            phases.add(batch.phase)
            session.acceptBatch(
                batch.targetIndexes,
                batch.targetIndexes.map { idx ->
                    mark(idx, if (idx == glitchIndex) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
                }
            )
        }

        assertTrue(V8TailBoundarySearchSession.Phase.ISOLATED_CHECK in phases)
        assertTrue(session.probedTargetIndexes.size <= 20)
        val stabilized = V8TailBoundarySelector.stabilize(session.mergedPlanningMarks)
        assertNull(V8TailBoundarySelector.firstCredibleBadTailIndex(stabilized))
    }

    @Test
    fun extrapolateDoesNotPolluteRecoveredTail() {
        val total = 400
        val chapters = (0 until total).map { V8ValidationChapter(it, "第${it + 1}章 正文") }
        val marks = (290..297).map { mark(it, V8ChapterMarkState.NORMAL) } +
            (298..320).map { mark(it, V8ChapterMarkState.WRONG) } +
            (380..399).map { mark(it, V8ChapterMarkState.NORMAL) }

        val extrapolated = V8TailBoundarySelector.extrapolateBadTailSuffix(chapters, marks, boundaryIndex = 298)
        assertEquals(marks.size, extrapolated.size)
        assertTrue((321..379).none { idx -> extrapolated.any { it.chapterIndex == idx } })
    }

    private fun mark(
        index: Int,
        state: V8ChapterMarkState,
        extraReasons: List<String> = emptyList()
    ): V8ChapterMarkResult {
        return V8ChapterMarkResult(
            chapterIndex = index,
            chapterTitle = "第${index + 1}章",
            state = state,
            confidence = 0.9,
            qualityType = null,
            suggestionState = if (state == V8ChapterMarkState.WRONG) {
                V8NovelStateOutputType.POLLUTED_SUFFIX
            } else {
                V8NovelStateOutputType.NORMAL
            },
            action = if (state == V8ChapterMarkState.WRONG) V8CleanAction.MARK_ONLY else V8CleanAction.KEEP,
            reasons = extraReasons
        )
    }
}
