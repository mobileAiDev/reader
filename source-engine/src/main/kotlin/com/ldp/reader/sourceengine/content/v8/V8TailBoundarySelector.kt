package com.ldp.reader.sourceengine.content.v8

object V8TailBoundarySelector {
    fun stabilize(marks: List<V8ChapterMarkResult>): List<V8ChapterMarkResult> {
        val boundary = firstCredibleBadTailIndex(marks)
        val boundaryStable = marks.map { mark ->
            val beforeBoundary = boundary == null || mark.chapterIndex < boundary
            if (beforeBoundary && mark.state == V8ChapterMarkState.WRONG && !mark.isStrongConfirmedWrong()) {
                mark.downgradeIsolatedWrong()
            } else {
                mark
            }
        }
        val interiorRanges = findInteriorWrongClusterRanges(boundaryStable)
        if (boundary == null && interiorRanges.isEmpty()) return boundaryStable
        return stabilizeCredibleBadTail(boundaryStable, boundary, interiorRanges)
    }

    fun refreshCachedStableMarks(marks: List<V8ChapterMarkResult>): List<V8ChapterMarkResult> {
        val boundary = firstCredibleBadTailIndex(marks)
        val interiorRanges = findInteriorWrongClusterRanges(marks)
        if (boundary == null && interiorRanges.isEmpty()) return marks
        return stabilizeCredibleBadTail(marks, boundary, interiorRanges)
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
        val allPrevious = sorted.filter { mark -> mark.chapterIndex < candidateIndex }
        val rawWindow = allPrevious.takeLast(CLEAN_GUARD_CHAPTERS)
        if (matchesCleanGuardWindow(rawWindow, allowOneRisk = true)) return true

        var endExclusive = allPrevious.size
        var skipped = 0
        while (endExclusive > 0 && skipped < MAX_GUARD_LEADING_INCONCLUSIVE_SKIP) {
            val tailMark = allPrevious[endExclusive - 1]
            if (tailMark.state == V8ChapterMarkState.INCONCLUSIVE && !tailMark.isTailBoundaryRisk()) {
                endExclusive -= 1
                skipped += 1
            } else {
                break
            }
        }
        if (skipped == 0) return false
        val shiftedWindow = allPrevious.subList(
            (endExclusive - CLEAN_GUARD_CHAPTERS).coerceAtLeast(0),
            endExclusive
        )
        return matchesCleanGuardWindow(shiftedWindow, allowOneRisk = false)
    }

    private fun matchesCleanGuardWindow(
        window: List<V8ChapterMarkResult>,
        allowOneRisk: Boolean
    ): Boolean {
        if (window.size < MIN_CLEAN_GUARD_MARKS) return false
        val riskCount = window.count { mark -> mark.isTailBoundaryRisk() }
        val normalCount = window.count { mark -> mark.state == V8ChapterMarkState.NORMAL }
        val nonRiskInconclusiveCount = window.count { mark ->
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
        if (!allowOneRisk) return false
        return riskCount == 1 &&
            window.size >= MIN_CLEAN_GUARD_MARKS &&
            window.takeLast(2).all { mark -> mark.state == V8ChapterMarkState.NORMAL } &&
            !window[window.lastIndex - 1].isTailBoundaryRisk() &&
            normalCount >= (if (window.size >= CLEAN_GUARD_CHAPTERS) 6 else 5)
    }

    private fun hasSustainedBadTail(
        sorted: List<V8ChapterMarkResult>,
        candidateIndex: Int,
        lastIndex: Int
    ): Boolean {
        val tailMarks = sorted.filter { mark -> mark.chapterIndex >= candidateIndex }
        if (tailMarks.isEmpty()) return false
        val candidate = tailMarks.firstOrNull { mark -> mark.chapterIndex == candidateIndex }
        if (candidate != null && candidate.isTailClusterSuspect()) {
            val followingStory = tailMarks
                .asSequence()
                .drop(1)
                .filter { mark -> mark.state != V8ChapterMarkState.NON_STORY }
                .take(2)
                .toList()
            if (followingStory.size >= 2 &&
                followingStory.all { mark -> mark.state == V8ChapterMarkState.NORMAL && !mark.hasDualTailHoleReason() }
            ) {
                return false
            }
        }
        val decisiveMarks = tailMarks.filter { mark ->
            mark.state != V8ChapterMarkState.NON_STORY &&
                (mark.isTailBoundaryRisk() || mark.state == V8ChapterMarkState.NORMAL)
        }
        if (decisiveMarks.isEmpty()) return false
        val badCount = decisiveMarks.count { mark -> mark.isTailBoundaryRisk() }
        val markedBadRatio = badCount.toDouble() / decisiveMarks.size.toDouble()
        val nearObservedTail = lastIndex - candidateIndex + 1 <= NEAR_TAIL_CHAPTERS
        val minBadCount = if (nearObservedTail) MIN_NEAR_TAIL_BAD_MARKS else MIN_SUSTAINED_BAD_MARKS
        val minBadRatio = if (nearObservedTail) NEAR_TAIL_BAD_RATIO else SUSTAINED_BAD_RATIO
        if (badCount < minBadCount || markedBadRatio < minBadRatio) return false
        if (nearObservedTail && decisiveMarks.takeLast(2).none { mark -> mark.isTailBoundaryRisk() }) {
            return false
        }
        val trailingCleanWindow = decisiveMarks.takeLast(minOf(3, decisiveMarks.size))
        if (trailingCleanWindow.size == 3 &&
            trailingCleanWindow.all { mark -> mark.state == V8ChapterMarkState.NORMAL && !mark.hasDualTailHoleReason() }
        ) {
            return false
        }
        return true
    }

    private fun V8ChapterMarkResult.hasDualTailHoleReason(): Boolean {
        return hasReason(DUAL_CAST_BAD_TAIL_REASON) ||
            hasReason(DUAL_SEMANTIC_BAD_TAIL_REASON) ||
            hasReason(DUAL_BIGRAM_BAD_TAIL_REASON) ||
            hasReason(DUAL_SALIENT_BAD_TAIL_REASON) ||
            hasReason(DUAL_CLIFF_SOUP_BAD_TAIL_REASON)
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

    private fun findInteriorWrongClusterRanges(marks: List<V8ChapterMarkResult>): List<IntRange> {
        val story = marks
            .filter { mark -> mark.state != V8ChapterMarkState.NON_STORY }
            .sortedBy { mark -> mark.chapterIndex }
        if (story.size < MIN_INTERIOR_CLUSTER_TOTAL_MARKS) return emptyList()
        val runs = ArrayList<List<V8ChapterMarkResult>>()
        var currentRun = ArrayList<V8ChapterMarkResult>()
        var cleanNormalStreak = 0
        story.forEach { mark ->
            when {
                mark.state == V8ChapterMarkState.WRONG -> {
                    val gapOk = currentRun.isEmpty() ||
                        (mark.chapterIndex - currentRun.last().chapterIndex <= MAX_INTERIOR_BLOCK_GAP &&
                            cleanNormalStreak < MIN_CLEAN_ISLAND_NORMALS)
                    if (gapOk) {
                        currentRun.add(mark)
                    } else {
                        if (currentRun.size >= MIN_INTERIOR_CLUSTER_WRONG_ANCHORS) runs.add(currentRun)
                        currentRun = arrayListOf(mark)
                    }
                    cleanNormalStreak = 0
                }
                mark.state == V8ChapterMarkState.NORMAL && !mark.hasReason(DUAL_CLIFF_SOUP_BAD_TAIL_REASON) -> {
                    cleanNormalStreak += 1
                    if (cleanNormalStreak >= MIN_CLEAN_ISLAND_NORMALS && currentRun.isNotEmpty()) {
                        if (currentRun.size >= MIN_INTERIOR_CLUSTER_WRONG_ANCHORS) runs.add(currentRun)
                        currentRun = ArrayList()
                    }
                }
            }
        }
        if (currentRun.size >= MIN_INTERIOR_CLUSTER_WRONG_ANCHORS) runs.add(currentRun)
        return runs.mapNotNull { run ->
            val startIndex = run.first().chapterIndex
            val preceding = story.filter { mark -> mark.chapterIndex < startIndex }
            val hasPrecedingCleanGuard =
                preceding.count { mark -> mark.state == V8ChapterMarkState.NORMAL } >= MIN_INTERIOR_CLUSTER_PRECEDING_NORMALS &&
                    preceding.size >= MIN_INTERIOR_CLUSTER_PRECEDING_TAIL_NORMALS &&
                    preceding.takeLast(MIN_INTERIOR_CLUSTER_PRECEDING_TAIL_NORMALS)
                        .all { mark -> mark.state == V8ChapterMarkState.NORMAL }
            if (hasPrecedingCleanGuard) startIndex..run.last().chapterIndex else null
        }
    }

    private fun stabilizeCredibleBadTail(
        marks: List<V8ChapterMarkResult>,
        boundary: Int?,
        interiorRanges: List<IntRange>
    ): List<V8ChapterMarkResult> {
        fun inBadZone(chapterIndex: Int): Boolean {
            return (boundary != null && chapterIndex >= boundary) ||
                interiorRanges.any { range -> chapterIndex in range }
        }

        val pass1 = marks.map { mark ->
            if (!inBadZone(mark.chapterIndex)) return@map mark
            if (mark.state == V8ChapterMarkState.NON_STORY || mark.state == V8ChapterMarkState.BAD_EXTRACTION) {
                return@map mark
            }
            if (mark.isTailClusterSuspect()) return@map mark.promoteTailClusterSuspect()
            val ownCastClean = mark.hasReason(OWN_CAST_CLEAN_REASON)
            if (mark.state != V8ChapterMarkState.WRONG && !ownCastClean) {
                val suspectDualWorld = mark.state == V8ChapterMarkState.INCONCLUSIVE &&
                    mark.hasReason(DUAL_WORLD_BAD_TAIL_REASON)
                if (mark.hasReason(DUAL_CAST_BAD_TAIL_REASON) ||
                    mark.hasReason(DUAL_SEMANTIC_BAD_TAIL_REASON) ||
                    mark.hasReason(DUAL_BIGRAM_BAD_TAIL_REASON) ||
                    mark.hasReason(DUAL_SALIENT_BAD_TAIL_REASON) ||
                    mark.hasReason(DUAL_CLIFF_SOUP_BAD_TAIL_REASON) ||
                    suspectDualWorld
                ) {
                    return@map mark.promoteBadTailHole(
                        confidence = maxOf(mark.confidence, 0.74),
                        reason = "v8 promoted bad-tail hole via dual-cluster evidence"
                    )
                }
            }
            mark
        }
        val sortedStory = pass1
            .filter { mark -> mark.state != V8ChapterMarkState.NON_STORY }
            .sortedBy { mark -> mark.chapterIndex }
        val sortedPositionByIndex = sortedStory
            .mapIndexed { position, mark -> mark.chapterIndex to position }
            .toMap()
        return pass1.map { mark ->
            if (!inBadZone(mark.chapterIndex)) return@map mark
            val ownCastClean = mark.hasReason(OWN_CAST_CLEAN_REASON)
            if (mark.state == V8ChapterMarkState.NORMAL &&
                !ownCastClean &&
                mark.hasReason(OWN_CAST_ZERO_REASON)
            ) {
                val position = sortedPositionByIndex[mark.chapterIndex]
                if (position != null && position > 0 && position < sortedStory.lastIndex) {
                    val prev = sortedStory[position - 1]
                    val next = sortedStory[position + 1]
                    val prevIsBad = inBadZone(prev.chapterIndex) &&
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

        val storyTail = probedTail.filter { mark -> mark.state != V8ChapterMarkState.NON_STORY }
        val hasCleanIsland = hasConsecutiveNormals(storyTail, MIN_CLEAN_ISLAND_NORMALS)
        if (hasCleanIsland) {
            val lastNormalPos = storyTail.indexOfLast { mark -> mark.state == V8ChapterMarkState.NORMAL }
            val trailingRun = if (lastNormalPos >= 0 && lastNormalPos < storyTail.lastIndex) {
                storyTail.subList(lastNormalPos + 1, storyTail.size)
            } else {
                emptyList()
            }
            val trailingBad = trailingRun.takeWhile { mark -> mark.state.isBadForTail }
            if (trailingRun.isEmpty() ||
                trailingBad.size != trailingRun.size ||
                trailingBad.size < MIN_TRAILING_AFTER_ISLAND_BAD_MARKS
            ) {
                return marks
            }
            val trailingStart = trailingBad.first().chapterIndex
            val existingByIndex = marks.associateBy { mark -> mark.chapterIndex }
            val merged = ArrayList<V8ChapterMarkResult>(allChapters.size)
            merged.addAll(marks)
            allChapters.forEach { chapter ->
                if (chapter.index > trailingStart && chapter.index !in existingByIndex) {
                    merged.add(
                        V8ChapterMarkResult(
                            chapterIndex = chapter.index,
                            chapterTitle = chapter.title,
                            state = V8ChapterMarkState.WRONG,
                            confidence = 0.78,
                            qualityType = null,
                            suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
                            action = V8CleanAction.MARK_ONLY,
                            reasons = listOf("v8 extrapolated contiguous bad tail suffix boundary=${trailingStart + 1}")
                        )
                    )
                }
            }
            return merged.sortedBy { mark -> mark.chapterIndex }
        }

        val decisiveTail = probedTail.filter { mark ->
            mark.state != V8ChapterMarkState.NON_STORY &&
                (mark.state.isBadForTail || mark.state == V8ChapterMarkState.NORMAL)
        }
        val badCount = decisiveTail.count { mark -> mark.state.isBadForTail }
        if (badCount < MIN_NEAR_TAIL_BAD_MARKS || decisiveTail.isEmpty()) return marks
        val badRatio = badCount.toDouble() / decisiveTail.size.toDouble()
        if (badRatio < MIN_EXTRAPOLATE_BAD_RATIO) return marks
        val recentTail = decisiveTail.takeLast(minOf(4, decisiveTail.size))
        val recentBad = recentTail.count { mark -> mark.state.isBadForTail }
        if (recentBad < maxOf(2, (recentTail.size + 1) / 2)) return marks
        if (decisiveTail.takeLast(2).none { mark -> mark.state.isBadForTail }) return marks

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

    fun extrapolateInteriorBadBlocks(
        allChapters: List<V8ValidationChapter>,
        marks: List<V8ChapterMarkResult>,
        minCatalogSize: Int = V8ValidationPlanner.SHORT_BOOK_CHAPTER_THRESHOLD
    ): List<V8ChapterMarkResult> {
        if (allChapters.size < minCatalogSize || marks.isEmpty()) return marks
        val sortedAllMarks = marks.sortedBy { mark -> mark.chapterIndex }
        val existingByIndex = sortedAllMarks.associateBy { mark -> mark.chapterIndex }
        val storyMarks = sortedAllMarks.filter { mark -> mark.state != V8ChapterMarkState.NON_STORY }
        if (storyMarks.size < MIN_INTERIOR_BLOCK_BAD_MARKS) return marks

        val runs = ArrayList<List<V8ChapterMarkResult>>()
        var currentRun = ArrayList<V8ChapterMarkResult>()
        var bridgedInconclusiveInRun = 0
        for (idx in storyMarks.indices) {
            val mark = storyMarks[idx]
            if (mark.state.isBadForTail) {
                if (currentRun.isEmpty() ||
                    mark.chapterIndex - currentRun.last().chapterIndex <= MAX_INTERIOR_BLOCK_GAP
                ) {
                    currentRun.add(mark)
                } else {
                    if (currentRun.size >= MIN_INTERIOR_BLOCK_BAD_MARKS) runs.add(currentRun)
                    currentRun = arrayListOf(mark)
                    bridgedInconclusiveInRun = 0
                }
            } else {
                val nextMark = storyMarks.getOrNull(idx + 1)
                val canBridgeSingleInconclusive = mark.state == V8ChapterMarkState.INCONCLUSIVE &&
                    !mark.isTailBoundaryRisk() &&
                    bridgedInconclusiveInRun == 0 &&
                    currentRun.isNotEmpty() &&
                    nextMark != null &&
                    nextMark.state.isBadForTail &&
                    nextMark.chapterIndex - currentRun.last().chapterIndex <= MAX_INTERIOR_BLOCK_GAP
                if (canBridgeSingleInconclusive) {
                    bridgedInconclusiveInRun += 1
                } else {
                    if (currentRun.size >= MIN_INTERIOR_BLOCK_BAD_MARKS) runs.add(currentRun)
                    currentRun = ArrayList()
                    bridgedInconclusiveInRun = 0
                }
            }
        }
        if (currentRun.size >= MIN_INTERIOR_BLOCK_BAD_MARKS) runs.add(currentRun)
        if (runs.isEmpty()) return marks

        val additions = ArrayList<V8ChapterMarkResult>()
        for (run in runs) {
            val left = run.first().chapterIndex
            val right = run.last().chapterIndex
            if (right - left < MIN_INTERIOR_BLOCK_BAD_MARKS) continue
            val storyInside = storyMarks.filter { mark -> mark.chapterIndex in left..right }
            if (storyInside.any { mark -> mark.state == V8ChapterMarkState.NORMAL }) continue
            val nonBadInside = storyInside.filter { mark -> !mark.state.isBadForTail }
            if (nonBadInside.size > 1 ||
                nonBadInside.any { mark -> mark.state != V8ChapterMarkState.INCONCLUSIVE || mark.isTailBoundaryRisk() }
            ) {
                continue
            }
            val badCount = storyInside.count { mark -> mark.state.isBadForTail }
            if (badCount < MIN_INTERIOR_BLOCK_BAD_MARKS) continue
            val badRatio = badCount.toDouble() / storyInside.size.coerceAtLeast(1)
            if (badRatio < MIN_INTERIOR_BLOCK_BAD_RATIO) continue

            val span = right - left
            val hollowRanges = ArrayList<IntRange>()
            for (k in 0 until run.lastIndex) {
                val a = run[k].chapterIndex
                val b = run[k + 1].chapterIndex
                val gap = b - a
                if (gap >= HOLLOW_INTERIOR_GAP_MIN && gap * 2 > span && a + 1 < b) {
                    hollowRanges.add((a + 1) until b)
                }
            }

            allChapters.forEach { chapter ->
                if (chapter.index in (left + 1) until right &&
                    chapter.index !in existingByIndex &&
                    hollowRanges.none { range -> chapter.index in range }
                ) {
                    additions.add(
                        V8ChapterMarkResult(
                            chapterIndex = chapter.index,
                            chapterTitle = chapter.title,
                            state = V8ChapterMarkState.WRONG,
                            confidence = 0.78,
                            qualityType = null,
                            suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
                            action = V8CleanAction.MARK_ONLY,
                            reasons = listOf("v8 extrapolated interior bad block ${left + 1}..${right + 1}")
                        )
                    )
                }
            }
        }
        if (additions.isEmpty()) return marks
        return (marks + additions).sortedBy { mark -> mark.chapterIndex }
    }

    private fun hasConsecutiveNormals(storyMarks: List<V8ChapterMarkResult>, countNeeded: Int): Boolean {
        if (countNeeded <= 0) return true
        var streak = 0
        var prevNormalIndex: Int? = null
        storyMarks.forEach { mark ->
            if (mark.state == V8ChapterMarkState.NORMAL) {
                val prev = prevNormalIndex
                streak = if (prev != null && mark.chapterIndex - prev in 1..2) {
                    streak + 1
                } else {
                    1
                }
                prevNormalIndex = mark.chapterIndex
                if (streak >= countNeeded) return true
            } else {
                streak = 0
                prevNormalIndex = null
            }
        }
        return false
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
                        reason.contains("type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT}") ||
                        reason.contains("type=${V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT}"))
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
    internal const val DUAL_CLIFF_SOUP_BAD_TAIL_REASON = "v8 dualCliffSoupBadTail=true"
    internal const val FRAGMENT_SOUP_REASON = "v8 fragmentSoup=true"

    private const val CLEAN_GUARD_CHAPTERS = 8
    private const val MAX_GUARD_LEADING_INCONCLUSIVE_SKIP = 8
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
    private const val MIN_CLEAN_ISLAND_NORMALS = 2
    private const val MIN_TRAILING_AFTER_ISLAND_BAD_MARKS = 2
    private const val MIN_INTERIOR_CLUSTER_TOTAL_MARKS = 14
    private const val MIN_INTERIOR_CLUSTER_PRECEDING_NORMALS = 3
    private const val MIN_INTERIOR_CLUSTER_PRECEDING_TAIL_NORMALS = 2
    private const val MIN_INTERIOR_CLUSTER_WRONG_ANCHORS = 3
    private const val MIN_INTERIOR_BLOCK_BAD_MARKS = 4
    private const val MAX_INTERIOR_BLOCK_GAP = 32
    private const val MIN_INTERIOR_BLOCK_BAD_RATIO = 0.80
    private const val HOLLOW_INTERIOR_GAP_MIN = 8
}
