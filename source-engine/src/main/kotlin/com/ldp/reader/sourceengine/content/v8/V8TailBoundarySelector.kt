package com.ldp.reader.sourceengine.content.v8

object V8TailBoundarySelector {
    fun stabilize(marks: List<V8ChapterMarkResult>): List<V8ChapterMarkResult> {
        val boundary = firstCredibleBadTailIndex(marks) ?: return marks.map { mark ->
            if (mark.state == V8ChapterMarkState.WRONG && !mark.isStrongConfirmedWrong()) {
                mark.downgradeIsolatedWrong()
            } else {
                mark
            }
        }
        val boundaryStable = marks.map { mark ->
            if (mark.chapterIndex < boundary && mark.state == V8ChapterMarkState.WRONG && !mark.isStrongConfirmedWrong()) {
                mark.downgradeIsolatedWrong()
            } else {
                mark
            }
        }
        return stabilizeCredibleBadTail(boundaryStable, boundary)
    }

    fun refreshCachedStableMarks(marks: List<V8ChapterMarkResult>): List<V8ChapterMarkResult> {
        val boundary = firstCredibleBadTailIndex(marks) ?: return marks
        return stabilizeCredibleBadTail(marks, boundary)
    }

    fun firstBadTailOrdinal(marks: List<V8ChapterMarkResult>): Int? {
        return firstCredibleBadTailIndex(marks)?.let { index -> index + 1 }
    }

    fun firstCredibleBadTailIndex(marks: List<V8ChapterMarkResult>): Int? {
        val sorted = marks.sortedBy { mark -> mark.chapterIndex }
        val lastIndex = sorted.lastOrNull()?.chapterIndex ?: return null
        return sorted
            .asSequence()
            .filter { mark -> mark.isTailBoundaryRisk() }
            .map { mark -> mark.chapterIndex }
            .firstOrNull { index ->
                hasCleanGuard(sorted, index) && hasSustainedBadTail(sorted, index, lastIndex)
            }
    }

    private fun hasCleanGuard(sorted: List<V8ChapterMarkResult>, candidateIndex: Int): Boolean {
        val previous = sorted
            .asSequence()
            .filter { mark -> mark.chapterIndex < candidateIndex }
            .toList()
            .takeLast(CLEAN_GUARD_CHAPTERS)
        if (previous.size < MIN_CLEAN_GUARD_MARKS) return false
        val riskCount = previous.count { mark -> mark.isTailBoundaryRisk() }
        val normalCount = previous.count { mark -> mark.state == V8ChapterMarkState.NORMAL }
        val nonRiskInconclusiveCount = previous.count { mark ->
            mark.state == V8ChapterMarkState.INCONCLUSIVE && !mark.isTailBoundaryRisk()
        }
        if (riskCount == 0 && (
                normalCount >= MIN_CLEAN_GUARD_NORMALS ||
                    (normalCount >= MIN_CLEAN_GUARD_NORMALS_WITH_ONE_INCONCLUSIVE &&
                        nonRiskInconclusiveCount <= 1 &&
                        normalCount + nonRiskInconclusiveCount >= MIN_CLEAN_GUARD_MARKS)
                )
        ) {
            return true
        }
        return riskCount == 1 &&
            previous.size >= MIN_CLEAN_GUARD_MARKS &&
            previous.takeLast(2).all { mark -> mark.state == V8ChapterMarkState.NORMAL } &&
            !previous[previous.lastIndex - 1].isTailBoundaryRisk() &&
            normalCount >= (if (previous.size >= CLEAN_GUARD_CHAPTERS) 6 else 5)
    }

    private fun hasSustainedBadTail(
        sorted: List<V8ChapterMarkResult>,
        candidateIndex: Int,
        lastIndex: Int
    ): Boolean {
        val tailMarks = sorted.filter { mark -> mark.chapterIndex >= candidateIndex }
        if (tailMarks.isEmpty()) return false
        val badCount = tailMarks.count { mark -> mark.isTailBoundaryRisk() }
        val markedBadRatio = badCount.toDouble() / tailMarks.size
        val nearObservedTail = lastIndex - candidateIndex + 1 <= NEAR_TAIL_CHAPTERS
        val minBadCount = if (nearObservedTail) MIN_NEAR_TAIL_BAD_MARKS else MIN_SUSTAINED_BAD_MARKS
        val minBadRatio = if (nearObservedTail) NEAR_TAIL_BAD_RATIO else SUSTAINED_BAD_RATIO
        return badCount >= minBadCount && markedBadRatio >= minBadRatio
    }

    private fun V8ChapterMarkResult.downgradeIsolatedWrong(): V8ChapterMarkResult {
        return copy(
            state = V8ChapterMarkState.INCONCLUSIVE,
            confidence = confidence.coerceAtMost(0.49),
            suggestionState = V8NovelStateOutputType.UNCERTAIN,
            action = V8CleanAction.KEEP,
            reasons = (reasons + "v8 isolated before credible bad-tail boundary").take(12)
        )
    }

    private fun stabilizeCredibleBadTail(
        marks: List<V8ChapterMarkResult>,
        boundary: Int
    ): List<V8ChapterMarkResult> {
        val pass1 = marks.map { mark ->
            if (mark.chapterIndex < boundary) return@map mark
            if (mark.isTailClusterSuspect()) return@map mark.promoteTailClusterSuspect()
            val ownCastClean = mark.hasReason(OWN_CAST_CLEAN_REASON)
            if (mark.state != V8ChapterMarkState.WRONG && !ownCastClean) {
                if (mark.hasReason(DUAL_CAST_BAD_TAIL_REASON) ||
                    mark.hasReason(DUAL_SEMANTIC_BAD_TAIL_REASON) ||
                    mark.hasReason(DUAL_BIGRAM_BAD_TAIL_REASON) ||
                    mark.hasReason(DUAL_SALIENT_BAD_TAIL_REASON)
                ) {
                    return@map mark.promoteBadTailHole(
                        confidence = maxOf(mark.confidence, 0.74),
                        reason = "v8 promoted bad-tail hole via dual-cluster evidence"
                    )
                }
            }
            mark
        }
        val sorted = pass1.sortedBy { mark -> mark.chapterIndex }
        val sortedPositionByIndex = sorted
            .mapIndexed { position, mark -> mark.chapterIndex to position }
            .toMap()
        return pass1.map { mark ->
            if (mark.chapterIndex < boundary) return@map mark
            val ownCastClean = mark.hasReason(OWN_CAST_CLEAN_REASON)
            if (mark.state == V8ChapterMarkState.NORMAL &&
                !ownCastClean &&
                mark.hasReason(OWN_CAST_ZERO_REASON)
            ) {
                val position = sortedPositionByIndex[mark.chapterIndex]
                if (position != null && position > 0 && position < sorted.lastIndex) {
                    val prev = sorted[position - 1]
                    val next = sorted[position + 1]
                    val prevIsBad = prev.chapterIndex >= boundary &&
                        (prev.state.isBadForTail || prev.isTailClusterSuspect())
                    val nextIsBad = next.state.isBadForTail || next.isTailClusterSuspect()
                    if (prevIsBad && nextIsBad) {
                        return@map mark.promoteBadTailHole(
                            confidence = 0.70,
                            reason = "v8 promoted sandwiched zero-cast hole inside bad tail"
                        )
                    }
                }
            }
            mark
        }
    }

    fun extrapolateBadTailSuffix(
        allChapters: List<V8ValidationChapter>,
        marks: List<V8ChapterMarkResult>,
        boundaryIndex: Int? = firstCredibleBadTailIndex(marks),
        minCatalogSize: Int = V8ValidationPlanner.SHORT_BOOK_CHAPTER_THRESHOLD
    ): List<V8ChapterMarkResult> {
        if (allChapters.size < minCatalogSize || boundaryIndex == null) return marks
        val probedTail = marks
            .filter { mark -> mark.chapterIndex >= boundaryIndex }
            .sortedBy { mark -> mark.chapterIndex }
        if (probedTail.size < MIN_EXTRAPOLATE_TAIL_MARKS) return marks
        val badCount = probedTail.count { mark -> mark.state.isBadForTail }
        val badRatio = badCount.toDouble() / probedTail.size.toDouble()
        if (badRatio < MIN_EXTRAPOLATE_BAD_RATIO) return marks
        val recentTail = probedTail.takeLast(minOf(4, probedTail.size))
        val recentBad = recentTail.count { mark -> mark.state.isBadForTail }
        if (recentBad < maxOf(2, (recentTail.size + 1) / 2)) return marks

        val existingByIndex = marks.associateBy { mark -> mark.chapterIndex }
        val merged = ArrayList<V8ChapterMarkResult>(allChapters.size)
        merged.addAll(marks)
        allChapters.forEach { chapter ->
            if (chapter.index > boundaryIndex && chapter.index !in existingByIndex) {
                merged.add(
                    V8ChapterMarkResult(
                        chapterIndex = chapter.index,
                        chapterTitle = chapter.title,
                        state = V8ChapterMarkState.WRONG,
                        confidence = 0.78,
                        qualityType = null,
                        suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
                        action = V8CleanAction.MARK_ONLY,
                        reasons = listOf("v8 extrapolated contiguous bad tail suffix boundary=${boundaryIndex + 1}")
                    )
                )
            }
        }
        return merged.sortedBy { mark -> mark.chapterIndex }
    }

    private fun V8ChapterMarkResult.isTailBoundaryRisk(): Boolean {
        return state.isBadForTail || isTailClusterSuspect()
    }

    private fun V8ChapterMarkResult.isStrongConfirmedWrong(): Boolean {
        return state == V8ChapterMarkState.WRONG &&
            reasons.any { reason ->
                val trimmed = reason.trim()
                trimmed == DUAL_STRONG_WRONG_REASON ||
                    trimmed.startsWith(CROSS_SOURCE_CONFIRMED_WRONG_PREFIX)
            }
    }

    private fun V8ChapterMarkResult.isTailClusterSuspect(): Boolean {
        return state == V8ChapterMarkState.INCONCLUSIVE &&
            reasons.any { reason ->
                reason.contains("status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED}") &&
                    (reason.contains("type=${V8PsbmtType.POSSIBLE_TAIL_CLUSTER}") ||
                        reason.contains("type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT}"))
            }
    }

    private fun V8ChapterMarkResult.promoteTailClusterSuspect(): V8ChapterMarkResult {
        return copy(
            state = V8ChapterMarkState.WRONG,
            suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
            action = V8CleanAction.MARK_ONLY,
            reasons = (reasons + "v8 sustained possible tail cluster after clean guard").take(12)
        )
    }

    private fun V8ChapterMarkResult.promoteBadTailHole(
        confidence: Double,
        reason: String
    ): V8ChapterMarkResult {
        return copy(
            state = V8ChapterMarkState.WRONG,
            confidence = confidence,
            suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
            action = V8CleanAction.MARK_ONLY,
            reasons = (reasons + reason).take(12)
        )
    }

    private fun V8ChapterMarkResult.hasReason(exactReason: String): Boolean {
        return reasons.any { reason -> reason.trim() == exactReason }
    }

    internal const val OWN_CAST_ZERO_REASON = "v8 ownCastZero=true"
    internal const val OWN_CAST_CLEAN_REASON = "v8 ownCastClean=true"
    internal const val DUAL_CAST_BAD_TAIL_REASON = "v8 dualCastBadTail=true"
    internal const val DUAL_SEMANTIC_BAD_TAIL_REASON = "v8 dualSemanticBadTail=true"
    internal const val DUAL_BIGRAM_BAD_TAIL_REASON = "v8 dualBigramBadTail=true"
    internal const val DUAL_SALIENT_BAD_TAIL_REASON = "v8 dualSalientBadTail=true"
    internal const val DUAL_WORLD_BAD_TAIL_REASON = "v8 dualWorldBadTail=true"

    private const val CLEAN_GUARD_CHAPTERS = 8
    private const val DUAL_STRONG_WRONG_REASON = "v8 dualStrongWrong=true"
    private const val CROSS_SOURCE_CONFIRMED_WRONG_PREFIX = "cross_source=CONFIRMED_WRONG("
    private const val MIN_CLEAN_GUARD_MARKS = 6
    private const val MIN_CLEAN_GUARD_NORMALS = 6
    private const val MIN_CLEAN_GUARD_NORMALS_WITH_ONE_INCONCLUSIVE = 5
    private const val MIN_NEAR_TAIL_BAD_MARKS = 2
    private const val MIN_SUSTAINED_BAD_MARKS = 3
    private const val SUSTAINED_BAD_RATIO = 0.55
    private const val NEAR_TAIL_CHAPTERS = 16
    private const val NEAR_TAIL_BAD_RATIO = 0.34
    private const val MIN_EXTRAPOLATE_TAIL_MARKS = 4
    private const val MIN_EXTRAPOLATE_BAD_RATIO = 0.70
}
