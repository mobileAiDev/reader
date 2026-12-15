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

    @Test
    fun locatesDisjointPatchyBadBlockAndBadTailPreservingCleanIsland() {
        val total = 2_986
        val chapters = (0 until total).map { V8ValidationChapter(it, "第${it + 1}章 正文") }
        val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)
        val lengths = chapters.associate { ch ->
            val len = if ((ch.index in 2840..2931 && ch.index != 2842) || ch.index >= 2979) 1_170 else 4_140
            ch.index to len
        }
        session.recordChapterLengths(lengths, referenceMedianLength = 4_140)

        var lastPct = 0
        while (true) {
            val batch = session.nextBatch() ?: break
            val marks = batch.targetIndexes.map { idx ->
                when {
                    idx == 2842 -> mark(idx, V8ChapterMarkState.NON_STORY)
                    idx in 2840..2931 || idx >= 2979 -> mark(idx, V8ChapterMarkState.WRONG, listOf("v8 dualStrongWrong=true"))
                    else -> mark(idx, V8ChapterMarkState.NORMAL)
                }
            }
            session.acceptBatch(batch.targetIndexes, marks)
            val pct = session.estimatedProgressPercent()
            assertTrue("progress must stay monotonic (prev=$lastPct, now=$pct)", pct >= lastPct)
            if (!session.isDone) assertTrue("running pct=$pct must be in 1..99", pct in 1..99)
            lastPct = pct
        }
        assertEquals(100, session.estimatedProgressPercent())
        assertFalse(session.earlyStoppedClean)

        val stabilized = V8TailBoundarySelector.stabilize(session.mergedPlanningMarks)
        val boundary = V8TailBoundarySelector.firstCredibleBadTailIndex(stabilized)
        val afterSuffix = V8TailBoundarySelector.extrapolateBadTailSuffix(chapters, stabilized, boundary)
        val finalMarks = V8TailBoundarySelector.extrapolateInteriorBadBlocks(chapters, afterSuffix)

        assertTrue((2840..2931).filter { it != 2842 }.all { idx ->
            finalMarks.firstOrNull { it.chapterIndex == idx }?.state == V8ChapterMarkState.WRONG
        })
        assertTrue((2932..2978).all { idx ->
            finalMarks.firstOrNull { it.chapterIndex == idx }?.state != V8ChapterMarkState.WRONG
        })
        assertTrue((2979 until total).all { idx ->
            finalMarks.firstOrNull { it.chapterIndex == idx }?.state == V8ChapterMarkState.WRONG
        })
    }

    @Test
    fun lengthCliffRefusesFirstBatchCleanEarlyStopAndProbesNeighbors() {
        val total = 500
        val chapters = (0 until total).map { V8ValidationChapter(it, "第${it + 1}章 正文") }
        val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)
        // Sparse probe offset 12 from catalog size (500 - 12 = 488) is a short length cliff whose neighbors are unprobed.
        val cliffPos = total - 12
        val cliffMap = chapters.associate { ch ->
            ch.index to if (ch.index == cliffPos) 1_170 else 4_100
        }
        session.recordChapterLengths(cliffMap, referenceMedianLength = 4_100)

        val first = session.nextBatch()!!
        assertEquals(V8TailBoundarySearchSession.Phase.TAIL_PROBE, first.phase)
        assertTrue(cliffPos in first.targetIndexes)
        session.acceptBatch(first.targetIndexes, first.targetIndexes.map { mark(it, V8ChapterMarkState.NORMAL) })

        assertFalse("sharp non-paginated length cliff must refuse batch-1 clean early stop", session.earlyStoppedClean)
        val followUp = session.nextBatch()!!
        assertEquals(V8TailBoundarySearchSession.Phase.PATCHY_EXPAND, followUp.phase)
        assertTrue(followUp.targetIndexes.containsAll(listOf(486, 487, 489, 490)))

        // Epilogue protection: an isolated short final chapter (total - 1) whose dense neighbors (494..498)
        // were already probed clean and full-length allows normal clean early stop without wasted batches.
        val epilogueSession = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)
        val epilogueMap = chapters.associate { ch ->
            ch.index to if (ch.index == total - 1) 1_170 else 4_100
        }
        epilogueSession.recordChapterLengths(epilogueMap, referenceMedianLength = 4_100)
        val epilogueFirst = epilogueSession.nextBatch()!!
        epilogueSession.acceptBatch(epilogueFirst.targetIndexes, epilogueFirst.targetIndexes.map { mark(it, V8ChapterMarkState.NORMAL) })
        assertTrue(epilogueSession.earlyStoppedClean)
    }

    @Test
    fun expandsInternalPatchyWrongGapsAndRightCleanGuardBeyondTailLo() {
        val total = 500
        val chapters = (0 until total).map { idx -> V8ValidationChapter(index = idx, title = "第${idx + 1}章") }
        val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)
        // Corrupt blocks: trailing cluster 489..499, patchy cluster 467..469? Notice INITIAL_SPARSE_TAIL_OFFSETS=32
        // lands on 499-32=467 and 24->475, 16->483. Putting an earlier bad mark at 467 with clean 468(N) tests
        // the symmetric right clean guard (469), and putting clean 484..486 with wrong 489..499 (<3 gap from
        // probed 483->489) tests trailing bad-start refinement across 487..488 even when HOLE_SKIP_LOOKBACK bridges!
        val badSet = (489..total - 1).toSet() + setOf(468, 470)
        var guard = 0
        val probed = LinkedHashSet<Int>()
        while (!session.isDone && guard++ < 25) {
            val batch = session.nextBatch() ?: break
            probed.addAll(batch.targetIndexes)
            val batchMarks = batch.targetIndexes.map { idx ->
                mark(idx, if (idx in badSet) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
            }
            session.acceptBatch(batch.targetIndexes, batchMarks)
        }
        assertTrue("expected symmetric 2-chapter right guard to probe ch470 after 468(W)+469(N) or ch469, probed=$probed", 470 in probed)
        assertTrue("expected trailing gap before 489(W) to be probed (487 or 488), probed=$probed", 487 in probed || 488 in probed)
    }

    @Test
    fun refinesAllDisjointRunsAndNarrowGapsAboveVerifiedLoWithinBoundedBudget() {
        val total = 304
        val chapters = (0 until total).map { idx -> V8ValidationChapter(index = idx, title = "第${idx + 1}章") }
        val cachedBad = setOf(274, 292, 295, 297, 299, 300, 301, 302, 303)
        val cachedNormal = setOf(91, 156, 205, 225, 226, 238, 257, 258, 264, 265, 266, 267, 268, 269, 270, 271, 273, 276, 277, 278, 280, 288, 298)
        val cachedMarks = cachedBad.map { idx -> mark(idx, V8ChapterMarkState.WRONG) } +
            cachedNormal.map { idx -> mark(idx, V8ChapterMarkState.NORMAL) }
        val session = V8TailBoundarySearchSession(
            chapters = chapters,
            cachedTargetIndexes = cachedBad + cachedNormal,
            cachedMarks = cachedMarks,
            batchSize = 16
        )

        val newlyProbed = LinkedHashSet<Int>()
        var guard = 0
        while (!session.isDone && guard++ < 20) {
            val batch = session.nextBatch() ?: break
            newlyProbed.addAll(batch.targetIndexes)
            val batchMarks = batch.targetIndexes.map { idx ->
                mark(idx, if (idx >= 290 && idx != 298) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
            }
            session.acceptBatch(batch.targetIndexes, batchMarks)
        }

        assertTrue("expected edge & interior gaps 289, 290, 291, 293, 294, 296 to be probed, got $newlyProbed",
            newlyProbed.containsAll(listOf(289, 290, 291, 293, 294, 296)))
    }

    @Test
    fun schedulesMidpointProbeForHollowDumbbellInteriorRun() {
        val total = 200
        val chapters = (0 until total).map { idx -> V8ValidationChapter(index = idx, title = "第${idx + 1}章") }
        val cachedBad = setOf(20, 22, 37, 39) + (190 until total).toSet()
        val cachedNormal = (10..19).toSet() + (40..49).toSet() + setOf(70, 100, 130, 160) + (180..189).toSet()
        val cachedMarks = cachedBad.map { mark(it, V8ChapterMarkState.WRONG) } +
            cachedNormal.map { mark(it, V8ChapterMarkState.NORMAL) }
        val session = V8TailBoundarySearchSession(
            chapters = chapters,
            cachedTargetIndexes = cachedBad + cachedNormal,
            cachedMarks = cachedMarks,
            batchSize = 16
        )

        val newlyProbed = LinkedHashSet<Int>()
        var guard = 0
        while (!session.isDone && guard++ < 15) {
            val batch = session.nextBatch() ?: break
            newlyProbed.addAll(batch.targetIndexes)
            val batchMarks = batch.targetIndexes.map { idx ->
                mark(idx, V8ChapterMarkState.NORMAL)
            }
            session.acceptBatch(batch.targetIndexes, batchMarks)
        }

        assertTrue(
            "expected hollow gap (22..37) midpoint 29 to be probed, got $newlyProbed",
            29 in newlyProbed
        )
    }

    @Test
    fun disambiguatesSparseNormalsAndProbesBlindSpanStrictlyAboveTailLo() {
        val total = 200
        val chapters = (0 until total).map { idx -> V8ValidationChapter(idx, "第${idx + 1}章") }
        val cachedNormal = (10..19).toSet() + setOf(40, 80)
        val cachedBad = (20..25).toSet() + (81..85).toSet() + setOf(115, 150) + (194 until total).toSet()
        val cachedMarks = cachedNormal.map { mark(it, V8ChapterMarkState.NORMAL) } +
            cachedBad.map { mark(it, V8ChapterMarkState.WRONG) }
        val session = V8TailBoundarySearchSession(
            chapters = chapters,
            cachedTargetIndexes = cachedNormal + cachedBad,
            cachedMarks = cachedMarks,
            batchSize = 16
        )

        val newlyProbed = LinkedHashSet<Int>()
        var guard = 0
        while (!session.isDone && guard++ < 20) {
            val batch = session.nextBatch() ?: break
            newlyProbed.addAll(batch.targetIndexes)
            session.acceptBatch(
                batch.targetIndexes,
                batch.targetIndexes.map { idx -> mark(idx, V8ChapterMarkState.WRONG) }
            )
        }

        assertTrue(
            "expected isolated NORMAL 40 neighbors (39, 41), 80 neighbor (79), and blind span midpoint 60 to be probed, got $newlyProbed",
            newlyProbed.containsAll(listOf(39, 41, 60, 79))
        )
    }

    @Test
    fun probesBoundedRightEdgeWhenRightNormalIsNullAboveBadRun() {
        val total = 100
        val chapters = (0 until total).map { idx -> V8ValidationChapter(idx, "第${idx + 1}章") }
        val cachedNormal = (60..69).toSet()
        val cachedBad = (70..78).toSet()
        val cachedInconclusive = (94..99).toSet()
        val cachedMarks = cachedNormal.map { mark(it, V8ChapterMarkState.NORMAL) } +
            cachedBad.map { mark(it, V8ChapterMarkState.WRONG) } +
            cachedInconclusive.map { mark(it, V8ChapterMarkState.INCONCLUSIVE) }
        val session = V8TailBoundarySearchSession(
            chapters = chapters,
            cachedTargetIndexes = cachedNormal + cachedBad + cachedInconclusive,
            cachedMarks = cachedMarks,
            batchSize = 16
        )

        val patchyProbed = LinkedHashSet<Int>()
        var guard = 0
        while (!session.isDone && guard++ < 10) {
            val batch = session.nextBatch() ?: break
            if (batch.phase == V8TailBoundarySearchSession.Phase.PATCHY_EXPAND) {
                patchyProbed.addAll(batch.targetIndexes)
            }
            session.acceptBatch(
                batch.targetIndexes,
                batch.targetIndexes.map { idx -> mark(idx, V8ChapterMarkState.INCONCLUSIVE) }
            )
        }

        assertTrue(
            "expected bounded right edge 79..82 probed in PATCHY_EXPAND when rightNormal == null, got $patchyProbed",
            patchyProbed.containsAll(listOf(79, 80, 81, 82))
        )
    }

    @Test
    fun gapVerifyRunsTwoRoundsOnLargeSpan() {
        val total = 1_000
        val boundary = 600
        val chapters = (0 until total).map { idx -> V8ValidationChapter(idx, "第${idx + 1}章") }
        val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)

        var gapVerifyRounds = 0
        while (true) {
            val batch = session.nextBatch() ?: break
            if (batch.phase == V8TailBoundarySearchSession.Phase.GAP_VERIFY) {
                gapVerifyRounds += 1
            }
            session.acceptBatch(
                batch.targetIndexes,
                batch.targetIndexes.map { idx ->
                    mark(idx, if (idx >= boundary) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
                }
            )
        }

        assertEquals(2, gapVerifyRounds)
        val stabilized = V8TailBoundarySelector.stabilize(session.mergedPlanningMarks)
        assertEquals(boundary, V8TailBoundarySelector.firstCredibleBadTailIndex(stabilized))
    }

    @Test
    fun isolatedCheckDoesNotConfirmIsolationOnInconclusiveNeighbors() {
        val total = 500
        val glitchIndex = total - 32
        val inconclusiveNeighbors = setOf(glitchIndex - 2, glitchIndex - 1, glitchIndex + 1, glitchIndex + 2)
        val chapters = (0 until total).map { idx -> V8ValidationChapter(idx, "第${idx + 1}章") }
        val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)

        val phases = ArrayList<V8TailBoundarySearchSession.Phase>()
        while (true) {
            val batch = session.nextBatch() ?: break
            phases.add(batch.phase)
            session.acceptBatch(
                batch.targetIndexes,
                batch.targetIndexes.map { idx ->
                    val state = when {
                        idx == glitchIndex -> V8ChapterMarkState.WRONG
                        idx in inconclusiveNeighbors -> V8ChapterMarkState.INCONCLUSIVE
                        else -> V8ChapterMarkState.NORMAL
                    }
                    mark(idx, state)
                }
            )
        }

        assertTrue(V8TailBoundarySearchSession.Phase.ISOLATED_CHECK in phases)
        val isolatedIdx = phases.indexOf(V8TailBoundarySearchSession.Phase.ISOLATED_CHECK)
        assertTrue(
            "expected further verification phases after INCONCLUSIVE ISOLATED_CHECK neighbors, phases=$phases",
            phases.size > isolatedIdx + 1
        )
    }

    @Test
    fun binarySearchDoesNotStallOnInconclusiveMidpoint() {
        val total = 500
        val chapters = (0 until total).map { idx -> V8ValidationChapter(idx, "第${idx + 1}章") }
        val session = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)

        val binaryBatchSizes = ArrayList<Int>()
        while (true) {
            val batch = session.nextBatch() ?: break
            if (batch.phase == V8TailBoundarySearchSession.Phase.BINARY_SEARCH) {
                binaryBatchSizes.add(batch.targetIndexes.size)
            }
            session.acceptBatch(
                batch.targetIndexes,
                batch.targetIndexes.map { idx ->
                    val state = when {
                        idx < 200 -> V8ChapterMarkState.NORMAL
                        idx <= 300 -> V8ChapterMarkState.INCONCLUSIVE
                        else -> V8ChapterMarkState.WRONG
                    }
                    mark(idx, state)
                }
            )
        }

        assertTrue(
            "expected strided multi-probe BINARY_SEARCH batches when mid lands on INCONCLUSIVE, sizes=$binaryBatchSizes",
            binaryBatchSizes.any { it >= 3 }
        )
        assertTrue("probed=${session.probedTargetIndexes.size}", session.probedTargetIndexes.size <= 64)
        assertTrue(301 in session.probedTargetIndexes)
    }

    @Test
    fun inconclusiveTailTriggersOneShotAlternativeOffsetsWhileCleanStopsInOneBatch() {
        val total = 500
        val chapters = (0 until total).map { idx -> V8ValidationChapter(idx, "第${idx + 1}章") }

        // All INCONCLUSIVE -> 1 TAIL_PROBE + 1 one-shot PATCHY_EXPAND (8 alternative offsets), then DONE.
        val allInconclusiveSession = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)
        val allIncBatches = ArrayList<V8TailBoundarySearchSession.Batch>()
        while (true) {
            val batch = allInconclusiveSession.nextBatch() ?: break
            allIncBatches.add(batch)
            allInconclusiveSession.acceptBatch(
                batch.targetIndexes,
                batch.targetIndexes.map { idx -> mark(idx, V8ChapterMarkState.INCONCLUSIVE) }
            )
        }
        assertEquals(2, allIncBatches.size)
        assertEquals(V8TailBoundarySearchSession.Phase.TAIL_PROBE, allIncBatches[0].phase)
        assertEquals(V8TailBoundarySearchSession.Phase.PATCHY_EXPAND, allIncBatches[1].phase)
        assertFalse(allInconclusiveSession.earlyStoppedClean)
        assertTrue(allIncBatches[1].targetIndexes.containsAll(listOf(493, 492, 490, 489, 486, 482, 480, 460)))

        // Alternative offset 460 (offset 40) discovers WRONG -> continues backtrack/refine to find clean guard < 460.
        val hiddenWrongSession = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)
        val hiddenPhases = ArrayList<V8TailBoundarySearchSession.Phase>()
        while (true) {
            val batch = hiddenWrongSession.nextBatch() ?: break
            hiddenPhases.add(batch.phase)
            hiddenWrongSession.acceptBatch(
                batch.targetIndexes,
                batch.targetIndexes.map { idx ->
                    val state = when {
                        idx < 450 -> V8ChapterMarkState.NORMAL
                        idx == 460 -> V8ChapterMarkState.WRONG
                        else -> V8ChapterMarkState.INCONCLUSIVE
                    }
                    mark(idx, state)
                }
            )
        }
        assertTrue(V8TailBoundarySearchSession.Phase.PATCHY_EXPAND in hiddenPhases)
        assertTrue(
            "expected search to backtrack into clean < 450 after offset 40 found WRONG, probed=${hiddenWrongSession.probedTargetIndexes}",
            hiddenWrongSession.probedTargetIndexes.any { it < 450 }
        )

        // Clean book still early-stops in 1 batch with 0 extra requests.
        val cleanSession = V8TailBoundarySearchSession(chapters = chapters, batchSize = 16)
        val first = cleanSession.nextBatch()!!
        cleanSession.acceptBatch(first.targetIndexes, first.targetIndexes.map { mark(it, V8ChapterMarkState.NORMAL) })
        assertNull(cleanSession.nextBatch())
        assertTrue(cleanSession.earlyStoppedClean)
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
