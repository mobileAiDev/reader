package com.ldp.reader.sourceengine.content.v8

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V8TailBoundarySelectorTest {
    @Test
    fun downgradesIsolatedWrongBeforeCredibleBadTailBoundary() {
        val marks = (20..25).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            listOf(mark(26, V8ChapterMarkState.WRONG)) +
            (27..78).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            (79..83).map { index -> mark(index, V8ChapterMarkState.WRONG) }

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.INCONCLUSIVE, stable.single { mark -> mark.chapterIndex == 26 }.state)
        assertTrue(stable.single { mark -> mark.chapterIndex == 26 }
            .reasons.any { reason -> reason.contains("isolated before credible bad-tail boundary") })
        assertEquals(V8ChapterMarkState.WRONG, stable.single { mark -> mark.chapterIndex == 79 }.state)
        assertEquals(80, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun removesWrongWhenNoCredibleBadTailBoundaryExists() {
        val marks = (10..17).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            listOf(mark(18, V8ChapterMarkState.WRONG)) +
            (19..40).map { index -> mark(index, V8ChapterMarkState.NORMAL) }

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.INCONCLUSIVE, stable.single { mark -> mark.chapterIndex == 18 }.state)
        assertEquals(null, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun downgradesSingleNearTailWrongWhenCleanGuardExists() {
        val marks = (90..97).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            listOf(mark(98, V8ChapterMarkState.WRONG))

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.INCONCLUSIVE, stable.single { mark -> mark.chapterIndex == 98 }.state)
        assertEquals(null, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun keepsNearTailBadClusterWhenCleanGuardExists() {
        val marks = (90..97).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            listOf(
                mark(98, V8ChapterMarkState.WRONG),
                mark(99, V8ChapterMarkState.WRONG)
            )

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.WRONG, stable.single { mark -> mark.chapterIndex == 98 }.state)
        assertEquals(V8ChapterMarkState.WRONG, stable.single { mark -> mark.chapterIndex == 99 }.state)
        assertEquals(99, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun promotesSustainedTailClusterSuspectsWhenCleanGuardExists() {
        val marks = (90..97).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            (98..105).map { index -> tailClusterSuspect(index) }

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.WRONG, stable.single { mark -> mark.chapterIndex == 98 }.state)
        assertEquals(V8ChapterMarkState.WRONG, stable.single { mark -> mark.chapterIndex == 105 }.state)
        assertTrue(stable.single { mark -> mark.chapterIndex == 98 }
            .reasons.any { reason -> reason.contains("sustained possible tail cluster") })
        assertEquals(99, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun keepsIsolatedTailClusterSuspectInconclusiveWithoutCredibleBoundary() {
        val marks = (90..97).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            listOf(tailClusterSuspect(98))

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.INCONCLUSIVE, stable.single { mark -> mark.chapterIndex == 98 }.state)
        assertEquals(null, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun keepsGenericInconclusiveInsideBadTailBoundary() {
        val marks = (90..97).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            listOf(mark(98, V8ChapterMarkState.WRONG)) +
            listOf(genericInconclusive(99)) +
            listOf(mark(100, V8ChapterMarkState.WRONG))

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.INCONCLUSIVE, stable.single { mark -> mark.chapterIndex == 99 }.state)
        assertEquals(99, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun keepsIsolatedNormalHoleInsideCredibleBadTail() {
        val marks = (20..27).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            listOf(
                mark(28, V8ChapterMarkState.WRONG),
                mark(29, V8ChapterMarkState.WRONG),
                mark(30, V8ChapterMarkState.NORMAL),
                mark(31, V8ChapterMarkState.WRONG),
                mark(32, V8ChapterMarkState.WRONG)
            )

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.NORMAL, stable.single { mark -> mark.chapterIndex == 30 }.state)
    }

    @Test
    fun keepsLowConfidenceNormalPreludeBeforeCredibleBadTail() {
        val marks = (386..394).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            listOf(
                mark(395, V8ChapterMarkState.NORMAL, confidence = 0.67),
                mark(396, V8ChapterMarkState.NORMAL, confidence = 0.68)
            ) +
            (397..404).map { index -> mark(index, V8ChapterMarkState.WRONG) }

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.NORMAL, stable.single { mark -> mark.chapterIndex == 394 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, stable.single { mark -> mark.chapterIndex == 395 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, stable.single { mark -> mark.chapterIndex == 396 }.state)
        assertEquals(398, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun keepsConfidentNormalPreludeBeforeCredibleBadTail() {
        val marks = (386..396).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            (397..404).map { index -> mark(index, V8ChapterMarkState.WRONG) }

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.NORMAL, stable.single { mark -> mark.chapterIndex == 395 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, stable.single { mark -> mark.chapterIndex == 396 }.state)
        assertEquals(398, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun keepsLongNormalRecoveryInsideBadTailBoundary() {
        val marks = (20..27).map { index -> mark(index, V8ChapterMarkState.NORMAL) } +
            listOf(
                mark(28, V8ChapterMarkState.WRONG),
                mark(29, V8ChapterMarkState.WRONG),
                mark(30, V8ChapterMarkState.NORMAL),
                mark(31, V8ChapterMarkState.NORMAL),
                mark(32, V8ChapterMarkState.NORMAL),
                mark(33, V8ChapterMarkState.WRONG),
                mark(34, V8ChapterMarkState.WRONG)
            )

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.NORMAL, stable.single { mark -> mark.chapterIndex == 30 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, stable.single { mark -> mark.chapterIndex == 31 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, stable.single { mark -> mark.chapterIndex == 32 }.state)
    }

    @Test
    fun promotesWholeChapterForeignSuspectWhenSustainedInTailCluster() {
        val marks = (0..5).map { idx -> mark(idx, V8ChapterMarkState.NORMAL) } +
            (6..9).map { idx ->
                mark(idx, V8ChapterMarkState.INCONCLUSIVE).copy(
                    suggestionState = V8NovelStateOutputType.UNCERTAIN,
                    action = V8CleanAction.KEEP,
                    reasons = listOf(
                        "v8 status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED} " +
                            "type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT} offset=null",
                        "v8 confidence=0.4500 ms=8"
                    )
                )
            }

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(7, V8TailBoundarySelector.firstBadTailOrdinal(stable))
        (6..9).forEach { idx ->
            assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == idx }.state)
        }
    }

    @Test
    fun exemptsIsolatedDualStrongWrongWhileDowngradingOrdinaryIsolatedWrong() {
        val dualWrong = mark(3, V8ChapterMarkState.WRONG).copy(
            reasons = listOf(
                "v8 status=${V8PsbmtStatus.WRONG_CONFIRMED} type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT} offset=null",
                "v8 dualStrongWrong=true"
            )
        )
        val ordinaryWrong = mark(5, V8ChapterMarkState.WRONG).copy(
            reasons = listOf(
                "v8 status=${V8PsbmtStatus.WRONG_CONFIRMED} type=${V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT} offset=160"
            )
        )
        val marks = (0..2).map { mark(it, V8ChapterMarkState.NORMAL) } +
            listOf(dualWrong, mark(4, V8ChapterMarkState.NORMAL), ordinaryWrong) +
            (6..8).map { mark(it, V8ChapterMarkState.NORMAL) }

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == 3 }.state)
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, stable.single { it.chapterIndex == 5 }.state)
        assertEquals(null, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun resilientCleanGuardAllowsNonAdjacentRiskWhenTailEndsClean() {
        val marks = (0..10).map { index ->
            when (index) {
                2, 3, 4 -> tailClusterSuspect(index)
                6 -> tailClusterSuspect(index).copy(
                    state = V8ChapterMarkState.NORMAL,
                    reasons = listOf(V8TailBoundarySelector.OWN_CAST_ZERO_REASON)
                )
                else -> tailClusterSuspect(index).copy(
                    state = V8ChapterMarkState.NORMAL,
                    reasons = listOf(V8TailBoundarySelector.OWN_CAST_CLEAN_REASON)
                )
            }
        }
        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.INCONCLUSIVE, stable.single { it.chapterIndex == 2 }.state)
        assertEquals(null, V8TailBoundarySelector.firstBadTailOrdinal(stable))
    }

    @Test
    fun promotesDualCastAndDualBigramAndSandwichedZeroCastHolesInsideTailCluster() {
        val guard = (5..10).map { index ->
            tailClusterSuspect(index).copy(
                state = V8ChapterMarkState.NORMAL,
                reasons = listOf(V8TailBoundarySelector.OWN_CAST_CLEAN_REASON)
            )
        }
        val tail = listOf(
            tailClusterSuspect(11),
            tailClusterSuspect(12).copy(
                state = V8ChapterMarkState.NORMAL,
                reasons = listOf(V8TailBoundarySelector.DUAL_CAST_BAD_TAIL_REASON)
            ),
            tailClusterSuspect(13).copy(
                state = V8ChapterMarkState.NORMAL,
                reasons = listOf(V8TailBoundarySelector.DUAL_BIGRAM_BAD_TAIL_REASON)
            ),
            tailClusterSuspect(14).copy(
                state = V8ChapterMarkState.NORMAL,
                reasons = listOf(V8TailBoundarySelector.OWN_CAST_ZERO_REASON)
            ),
            tailClusterSuspect(15)
        )
        val stable = V8TailBoundarySelector.stabilize(guard + tail)

        assertEquals(11, V8TailBoundarySelector.firstCredibleBadTailIndex(stable))
        assertEquals(12, V8TailBoundarySelector.firstBadTailOrdinal(stable))
        assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == 12 }.state)
        assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == 13 }.state)
        assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == 14 }.state)
        assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == 15 }.state)
    }

    @Test
    fun extrapolateBadTailSuffixFillsLongBadTailAndSkipsShortBookOrRecoveredTail() {
        val longChapters = (0 until 50).map { V8ValidationChapter(it, "第${it + 1}章") }
        val longMarks = listOf(
            tailClusterSuspect(29).copy(state = V8ChapterMarkState.NORMAL, reasons = emptyList()),
            tailClusterSuspect(30).copy(state = V8ChapterMarkState.WRONG),
            tailClusterSuspect(35).copy(state = V8ChapterMarkState.WRONG),
            tailClusterSuspect(42).copy(state = V8ChapterMarkState.WRONG),
            tailClusterSuspect(49).copy(state = V8ChapterMarkState.WRONG)
        )
        val extrapolated = V8TailBoundarySelector.extrapolateBadTailSuffix(longChapters, longMarks, 30)
        assertTrue((30..49).all { idx -> extrapolated.any { it.chapterIndex == idx && it.state == V8ChapterMarkState.WRONG } })

        val shortChapters = (0 until 15).map { V8ValidationChapter(it, "第${it + 1}章") }
        val shortMarks = listOf(
            tailClusterSuspect(10).copy(state = V8ChapterMarkState.NORMAL, reasons = emptyList()),
            tailClusterSuspect(11).copy(state = V8ChapterMarkState.WRONG),
            tailClusterSuspect(12).copy(state = V8ChapterMarkState.WRONG)
        )
        val shortExtrapolated = V8TailBoundarySelector.extrapolateBadTailSuffix(shortChapters, shortMarks, 11)
        assertEquals(shortMarks, shortExtrapolated)

        val recoveredMarks = listOf(
            tailClusterSuspect(30).copy(state = V8ChapterMarkState.WRONG),
            tailClusterSuspect(35).copy(state = V8ChapterMarkState.WRONG),
            tailClusterSuspect(42).copy(state = V8ChapterMarkState.WRONG),
            tailClusterSuspect(48).copy(state = V8ChapterMarkState.NORMAL, reasons = emptyList()),
            tailClusterSuspect(49).copy(state = V8ChapterMarkState.NORMAL, reasons = emptyList())
        )
        val recoveredExtrapolated = V8TailBoundarySelector.extrapolateBadTailSuffix(longChapters, recoveredMarks, 30)
        assertEquals(recoveredMarks, recoveredExtrapolated)
    }

    @Test
    fun allowsOneNonRiskInconclusiveInCleanGuardWhenRiskCountIsZero() {
        val marks = (0..4).map { idx -> mark(idx, V8ChapterMarkState.NORMAL) } +
            listOf(genericInconclusive(5)) +
            (6..8).map { idx -> mark(idx, V8ChapterMarkState.WRONG) }

        val stable = V8TailBoundarySelector.stabilize(marks)
        assertEquals(7, V8TailBoundarySelector.firstBadTailOrdinal(stable))
        assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == 6 }.state)
    }

    @Test
    fun promotesDualSalientHoleWhileNotPromotingSoloDualWorldHoleInsideTailCluster() {
        val guard = (5..10).map { index ->
            mark(index, V8ChapterMarkState.NORMAL, reasons = listOf(V8TailBoundarySelector.OWN_CAST_CLEAN_REASON))
        }
        val tail = listOf(
            tailClusterSuspect(11),
            mark(12, V8ChapterMarkState.NORMAL, reasons = listOf(V8TailBoundarySelector.DUAL_SALIENT_BAD_TAIL_REASON)),
            mark(13, V8ChapterMarkState.NORMAL, reasons = listOf(V8TailBoundarySelector.DUAL_WORLD_BAD_TAIL_REASON)),
            tailClusterSuspect(14)
        )
        val stable = V8TailBoundarySelector.stabilize(guard + tail)

        assertEquals(11, V8TailBoundarySelector.firstCredibleBadTailIndex(stable))
        assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == 12 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, stable.single { it.chapterIndex == 13 }.state)
    }

    private fun mark(
        index: Int,
        state: V8ChapterMarkState,
        confidence: Double = 0.9,
        reasons: List<String> = emptyList()
    ): V8ChapterMarkResult {
        return V8ChapterMarkResult(
            chapterIndex = index,
            chapterTitle = "Chapter ${index + 1}",
            state = state,
            confidence = confidence,
            qualityType = null,
            suggestionState = if (state == V8ChapterMarkState.WRONG) {
                V8NovelStateOutputType.POLLUTED_SUFFIX
            } else {
                V8NovelStateOutputType.NORMAL
            },
            action = if (state == V8ChapterMarkState.WRONG) V8CleanAction.MARK_ONLY else V8CleanAction.KEEP,
            reasons = reasons
        )
    }

    private fun tailClusterSuspect(index: Int): V8ChapterMarkResult {
        return mark(index, V8ChapterMarkState.INCONCLUSIVE).copy(
            suggestionState = V8NovelStateOutputType.UNCERTAIN,
            action = V8CleanAction.KEEP,
            reasons = listOf(
                "v8 status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED} " +
                    "type=${V8PsbmtType.POSSIBLE_TAIL_CLUSTER} offset=null",
                "v8 confidence=0.3800 ms=10"
            )
        )
    }

    @Test
    fun stabilizesIsolatedCrossSourceConfirmedWrongWithoutDowngradingToInconclusive() {
        val marks = (0..10).map { idx -> mark(idx, V8ChapterMarkState.NORMAL) } +
            listOf(
                mark(11, V8ChapterMarkState.WRONG).copy(
                    reasons = listOf("v8 suspect", "cross_source=CONFIRMED_WRONG(book_cast_mismatch)")
                )
            )
        val stable = V8TailBoundarySelector.stabilize(marks)
        assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == 11 }.state)
    }

    @Test
    fun promotesDualWorldAndCliffSoupTailHolesAndExtrapolatesInteriorBlockSafely() {
        val chapters = (0 until 120).map { V8ValidationChapter(it, "第${it + 1}章") }
        val interiorMarks = (40..47).map { mark(it, V8ChapterMarkState.NORMAL) } +
            listOf(
                mark(50, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true")),
                mark(54, V8ChapterMarkState.INCONCLUSIVE).copy(
                    reasons = listOf("v8 status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED}", V8TailBoundarySelector.DUAL_WORLD_BAD_TAIL_REASON)
                ),
                mark(55, V8ChapterMarkState.NORMAL).copy(reasons = listOf(V8TailBoundarySelector.DUAL_CLIFF_SOUP_BAD_TAIL_REASON)),
                mark(58, V8ChapterMarkState.NON_STORY),
                mark(60, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true")),
                mark(65, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true"))
            ) +
            (70..80).map { mark(it, V8ChapterMarkState.NORMAL) } +
            (95..98).map { mark(it, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true")) }

        val stabilized = V8TailBoundarySelector.stabilize(interiorMarks)
        assertEquals(V8ChapterMarkState.WRONG, stabilized.single { it.chapterIndex == 54 }.state)
        assertEquals(V8ChapterMarkState.WRONG, stabilized.single { it.chapterIndex == 55 }.state)

        val afterSuffix = V8TailBoundarySelector.extrapolateBadTailSuffix(chapters, stabilized, boundaryIndex = 50)
        // Clean island 70..80 must NOT be overwritten, while trailing 95..119 is extrapolated
        assertTrue((70..80).all { idx -> afterSuffix.single { it.chapterIndex == idx }.state == V8ChapterMarkState.NORMAL })
        assertTrue((95 until 120).all { idx -> afterSuffix.firstOrNull { it.chapterIndex == idx }?.state == V8ChapterMarkState.WRONG })

        val afterInterior = V8TailBoundarySelector.extrapolateInteriorBadBlocks(chapters, afterSuffix)
        assertTrue((50..65).filter { it != 58 }.all { idx ->
            afterInterior.firstOrNull { it.chapterIndex == idx }?.state == V8ChapterMarkState.WRONG
        })
        assertEquals(V8ChapterMarkState.NON_STORY, afterInterior.single { it.chapterIndex == 58 }.state)

        // ISO_GLITCH: 2 isolated WRONG marks inside clean sequence must NOT trigger interior extrapolation
        val glitchMarks = (0..10).map { mark(it, V8ChapterMarkState.NORMAL) } +
            listOf(
                mark(12, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true")),
                mark(14, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true"))
            ) +
            (18..30).map { mark(it, V8ChapterMarkState.NORMAL) }
        val glitchAfter = V8TailBoundarySelector.extrapolateInteriorBadBlocks(chapters, glitchMarks)
        assertEquals(glitchMarks.size, glitchAfter.size)
    }

    @Test
    fun doesNotPromoteNormalsInsidePrequelShiftWithoutPrecedingCleanGuard() {
        val sliceMarks = listOf(
            mark(5, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true")),
            mark(6, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true")),
            mark(7, V8ChapterMarkState.NORMAL).copy(reasons = listOf(V8TailBoundarySelector.DUAL_SALIENT_BAD_TAIL_REASON)),
            mark(8, V8ChapterMarkState.NORMAL).copy(
                reasons = listOf(
                    V8TailBoundarySelector.DUAL_BIGRAM_BAD_TAIL_REASON,
                    V8TailBoundarySelector.DUAL_SALIENT_BAD_TAIL_REASON
                )
            ),
            mark(9, V8ChapterMarkState.NORMAL).copy(
                reasons = listOf(
                    V8TailBoundarySelector.DUAL_BIGRAM_BAD_TAIL_REASON,
                    V8TailBoundarySelector.DUAL_SALIENT_BAD_TAIL_REASON
                )
            ),
            mark(10, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true")),
            mark(11, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true")),
            mark(12, V8ChapterMarkState.INCONCLUSIVE),
            mark(13, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true")),
            mark(14, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true"))
        )
        val stableSlice = V8TailBoundarySelector.stabilize(sliceMarks)
        assertEquals(V8ChapterMarkState.NORMAL, stableSlice.single { it.chapterIndex == 7 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, stableSlice.single { it.chapterIndex == 8 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, stableSlice.single { it.chapterIndex == 9 }.state)

        // Larger 20-mark sequence with no preceding clean guard before 5..11 and 3 consecutive NORMALs must also NOT bridge.
        val longerNoGuard = sliceMarks + (15..24).map { idx -> mark(idx, V8ChapterMarkState.NORMAL) }
        val stableLonger = V8TailBoundarySelector.stabilize(longerNoGuard)
        assertEquals(V8ChapterMarkState.NORMAL, stableLonger.single { it.chapterIndex == 7 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, stableLonger.single { it.chapterIndex == 8 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, stableLonger.single { it.chapterIndex == 9 }.state)
    }

    @Test
    fun keepsPreTailIsolatedSuspectInconclusiveBeforeConsecutiveNormalsAndStartsTailAtRealWrongRun() {
        val marks = (75..86).map { idx -> mark(idx, V8ChapterMarkState.NORMAL) } +
            listOf(
                tailClusterSuspect(87),
                mark(88, V8ChapterMarkState.NORMAL),
                mark(89, V8ChapterMarkState.NORMAL),
                mark(90, V8ChapterMarkState.NORMAL),
                mark(91, V8ChapterMarkState.NORMAL)
            ) +
            (100..115).map { idx -> mark(idx, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true")) }

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(V8ChapterMarkState.INCONCLUSIVE, stable.single { it.chapterIndex == 87 }.state)
        assertEquals(101, V8TailBoundarySelector.firstBadTailOrdinal(stable))
        assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == 100 }.state)
    }

    @Test
    fun skipsHollowDumbbellInteriorExtrapolationWhilePreservingDenseInteriorBlocks() {
        val chapters = (0 until 50).map { V8ValidationChapter(it, "第${it + 1}章") }
        val baseNormals = (0..5).map { mark(it, V8ChapterMarkState.NORMAL) }
        val hollowMarks = baseNormals + listOf(10, 11, 26, 27).map { idx ->
            mark(idx, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true"))
        }
        val hollowOut = V8TailBoundarySelector.extrapolateInteriorBadBlocks(chapters, hollowMarks)
        val hollowIdxSet = hollowOut.filter { it.state == V8ChapterMarkState.WRONG }.map { it.chapterIndex }.toSet()
        assertEquals(setOf(10, 11, 26, 27), hollowIdxSet)

        val denseMarks = baseNormals + listOf(10, 11, 18, 26, 27).map { idx ->
            mark(idx, V8ChapterMarkState.WRONG).copy(reasons = listOf("v8 dualStrongWrong=true"))
        }
        val denseOut = V8TailBoundarySelector.extrapolateInteriorBadBlocks(chapters, denseMarks)
        val denseWrongSet = denseOut.filter { it.state == V8ChapterMarkState.WRONG }.map { it.chapterIndex }.toSet()
        assertEquals((10..27).toSet(), denseWrongSet)
    }

    @Test
    fun sparseNormalsDoNotFormCleanIslandWhileAdjacentNormalsWithinTwoDo() {
        val chapters = (0 until 120).map { V8ValidationChapter(it, "第${it + 1}章") }
        // Sparse NORMALs at 61 and 111 (gap 50) inside bad tail 50..119 must NOT block tail extrapolation.
        val sparseMarks = (40..49).map { mark(it, V8ChapterMarkState.NORMAL) } +
            (50..55).map { mark(it, V8ChapterMarkState.WRONG) } +
            listOf(
                mark(61, V8ChapterMarkState.NORMAL),
                mark(111, V8ChapterMarkState.NORMAL)
            ) +
            (112..119).map { mark(it, V8ChapterMarkState.WRONG) }
        val sparseOut = V8TailBoundarySelector.extrapolateBadTailSuffix(chapters, sparseMarks, boundaryIndex = 50)
        assertEquals(V8ChapterMarkState.NORMAL, sparseOut.single { it.chapterIndex == 61 }.state)
        assertEquals(V8ChapterMarkState.NORMAL, sparseOut.single { it.chapterIndex == 111 }.state)
        assertTrue(
            "expected unprobed chapters 56..110 to be extrapolated around sparse holes",
            (56..110).filter { it != 61 }.all { idx ->
                sparseOut.firstOrNull { it.chapterIndex == idx }?.state == V8ChapterMarkState.WRONG
            }
        )

        // Real clean island (61 NORMAL, 62 NON_STORY, 63 NORMAL -> gap = 2) MUST be preserved without extrapolating 64..110.
        val realIslandMarks = (40..49).map { mark(it, V8ChapterMarkState.NORMAL) } +
            (50..55).map { mark(it, V8ChapterMarkState.WRONG) } +
            listOf(
                mark(61, V8ChapterMarkState.NORMAL),
                mark(62, V8ChapterMarkState.NON_STORY),
                mark(63, V8ChapterMarkState.NORMAL)
            ) +
            (112..119).map { mark(it, V8ChapterMarkState.WRONG) }
        val islandOut = V8TailBoundarySelector.extrapolateBadTailSuffix(chapters, realIslandMarks, boundaryIndex = 50)
        assertTrue((64..111).none { idx -> islandOut.any { it.chapterIndex == idx } })
        assertTrue((112..119).all { idx -> islandOut.any { it.chapterIndex == idx && it.state == V8ChapterMarkState.WRONG } })
    }

    @Test
    fun promotesPrefixSuffixForeignSuspectInsideCredibleBadTail() {
        val marks = (0..5).map { idx -> mark(idx, V8ChapterMarkState.NORMAL) } +
            (6..9).map { idx ->
                mark(idx, V8ChapterMarkState.INCONCLUSIVE).copy(
                    suggestionState = V8NovelStateOutputType.UNCERTAIN,
                    action = V8CleanAction.KEEP,
                    reasons = listOf(
                        "v8 status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED} " +
                            "type=${V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT} offset=180",
                        "v8 confidence=0.4500 ms=8"
                    )
                )
            }

        val stable = V8TailBoundarySelector.stabilize(marks)

        assertEquals(7, V8TailBoundarySelector.firstBadTailOrdinal(stable))
        (6..9).forEach { idx ->
            assertEquals(V8ChapterMarkState.WRONG, stable.single { it.chapterIndex == idx }.state)
        }
    }

    @Test
    fun cleanGuardSkipsBoundedInconclusiveTransitionBandAndRejectsUnboundedWall() {
        val boundedMarks = (0..5).map { idx -> mark(idx, V8ChapterMarkState.NORMAL) } +
            (6..11).map { idx -> genericInconclusive(idx) } +
            (12..15).map { idx -> mark(idx, V8ChapterMarkState.WRONG) }
        val boundedStable = V8TailBoundarySelector.stabilize(boundedMarks)
        assertEquals(13, V8TailBoundarySelector.firstBadTailOrdinal(boundedStable))
        assertEquals(V8ChapterMarkState.WRONG, boundedStable.single { it.chapterIndex == 12 }.state)

        // 13-chapter inconclusive wall exceeds 8-chapter skip + 1 inside window -> no credible clean guard.
        val wallMarks = (0..5).map { idx -> mark(idx, V8ChapterMarkState.NORMAL) } +
            (6..18).map { idx -> genericInconclusive(idx) } +
            (19..22).map { idx -> mark(idx, V8ChapterMarkState.WRONG) }
        val wallStable = V8TailBoundarySelector.stabilize(wallMarks)
        assertEquals(null, V8TailBoundarySelector.firstBadTailOrdinal(wallStable))
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, wallStable.single { it.chapterIndex == 19 }.state)
    }

    @Test
    fun sustainedBadTailIgnoresNonRiskInconclusiveRatioWithoutOverExtrapolatingSingleBadMark() {
        val chapters = (0 until 40).map { V8ValidationChapter(it, "第${it + 1}章") }
        val sustainedMarks = (0..7).map { idx -> mark(idx, V8ChapterMarkState.NORMAL) } +
            listOf(mark(8, V8ChapterMarkState.WRONG)) +
            (9..14).map { idx -> genericInconclusive(idx) } +
            listOf(mark(15, V8ChapterMarkState.WRONG), mark(16, V8ChapterMarkState.WRONG))
        val sustainedStable = V8TailBoundarySelector.stabilize(sustainedMarks)
        assertEquals(9, V8TailBoundarySelector.firstBadTailOrdinal(sustainedStable))
        val extrapolated = V8TailBoundarySelector.extrapolateBadTailSuffix(chapters, sustainedStable, boundaryIndex = 8)
        assertTrue((17 until 40).all { idx ->
            extrapolated.firstOrNull { it.chapterIndex == idx }?.state == V8ChapterMarkState.WRONG
        })

        // Isolated single WRONG surrounded by INCONCLUSIVEs must NOT trigger boundary or extrapolation.
        val singleBadMarks = (0..7).map { idx -> mark(idx, V8ChapterMarkState.NORMAL) } +
            listOf(mark(8, V8ChapterMarkState.WRONG)) +
            (9..15).map { idx -> genericInconclusive(idx) }
        val singleStable = V8TailBoundarySelector.stabilize(singleBadMarks)
        assertEquals(null, V8TailBoundarySelector.firstBadTailOrdinal(singleStable))
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, singleStable.single { it.chapterIndex == 8 }.state)
        val noExtrap = V8TailBoundarySelector.extrapolateBadTailSuffix(chapters, singleBadMarks, boundaryIndex = 8)
        assertEquals(singleBadMarks.size, noExtrap.size)
    }

    @Test
    fun extrapolateInteriorBadBlocksBridgesSingleSandwichedInconclusiveOnly() {
        val chapters = (0 until 45).map { V8ValidationChapter(it, "第${it + 1}章") }
        val baseNormals = (0..5).map { mark(it, V8ChapterMarkState.NORMAL) }
        val singleInconclusiveMarks = baseNormals + listOf(
            mark(10, V8ChapterMarkState.WRONG),
            mark(14, V8ChapterMarkState.WRONG),
            genericInconclusive(16),
            mark(20, V8ChapterMarkState.WRONG),
            mark(24, V8ChapterMarkState.WRONG)
        ) + (30..35).map { mark(it, V8ChapterMarkState.NORMAL) }

        val bridgedOut = V8TailBoundarySelector.extrapolateInteriorBadBlocks(chapters, singleInconclusiveMarks)
        assertTrue((10..24).filter { it != 16 }.all { idx ->
            bridgedOut.firstOrNull { it.chapterIndex == idx }?.state == V8ChapterMarkState.WRONG
        })
        assertEquals(V8ChapterMarkState.INCONCLUSIVE, bridgedOut.single { it.chapterIndex == 16 }.state)

        // Two consecutive INCONCLUSIVEs inside the run must NOT bridge.
        val doubleInconclusiveMarks = baseNormals + listOf(
            mark(10, V8ChapterMarkState.WRONG),
            mark(14, V8ChapterMarkState.WRONG),
            genericInconclusive(16),
            genericInconclusive(17),
            mark(20, V8ChapterMarkState.WRONG),
            mark(24, V8ChapterMarkState.WRONG)
        ) + (30..35).map { mark(it, V8ChapterMarkState.NORMAL) }
        val doubleOut = V8TailBoundarySelector.extrapolateInteriorBadBlocks(chapters, doubleInconclusiveMarks)
        assertEquals(doubleInconclusiveMarks.size, doubleOut.size)

        // Only 3 bad marks + 1 INCONCLUSIVE (< 4 bad / < 0.80 ratio) must NOT bridge.
        val tooFewBadMarks = baseNormals + listOf(
            mark(10, V8ChapterMarkState.WRONG),
            genericInconclusive(14),
            mark(18, V8ChapterMarkState.WRONG),
            mark(22, V8ChapterMarkState.WRONG)
        ) + (30..35).map { mark(it, V8ChapterMarkState.NORMAL) }
        val tooFewOut = V8TailBoundarySelector.extrapolateInteriorBadBlocks(chapters, tooFewBadMarks)
        assertEquals(tooFewBadMarks.size, tooFewOut.size)
    }

    private fun genericInconclusive(index: Int): V8ChapterMarkResult {
        return mark(index, V8ChapterMarkState.INCONCLUSIVE).copy(
            suggestionState = V8NovelStateOutputType.UNCERTAIN,
            action = V8CleanAction.KEEP,
            reasons = listOf("v8 status=${V8PsbmtStatus.INSUFFICIENT_CONTEXT} type=${V8PsbmtType.INSUFFICIENT_CONTEXT}")
        )
    }
}
