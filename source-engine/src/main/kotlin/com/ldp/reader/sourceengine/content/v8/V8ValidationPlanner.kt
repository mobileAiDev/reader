package com.ldp.reader.sourceengine.content.v8

import com.ldp.reader.sourceengine.catalog.ChapterNormalizer

class V8ValidationPlanner(
    private val qualityGate: V8ChapterQualityGate = V8ChapterQualityGate(),
    private val chapterNormalizer: ChapterNormalizer = ChapterNormalizer()
) {
    fun selectChapters(
        chapters: List<V8ValidationChapter>,
        diagnosticSink: V8DiagnosticSink = V8DiagnosticSink.None,
        readContent: (position: Int, chapter: V8ValidationChapter) -> String
    ): V8ValidationPlan {
        if (chapters.isEmpty()) {
            diagnosticSink.record(v8DiagnosticLine("v8.plan.empty"))
            return V8ValidationPlan.EMPTY
        }

        val keepStoryFlags = V8CatalogTitleClassifier.filterStoryChaptersWithFallback(
            chapters.map { chapter -> chapter.title }
        )
        val fallbackActive = chapters.indices.any { position ->
            keepStoryFlags[position] && !V8CatalogTitleClassifier.isStoryChapterTitle(chapters[position].title)
        }
        val skippedByTitle = skippedTitlePositions(chapters, keepStoryFlags)
        val targetPositions = chapters.indices
            .filter { position -> position !in skippedByTitle }
            .toSet()
        val contextPositions = selectContextPositions(
            chapterCount = chapters.size,
            skippedByTitle = skippedByTitle,
            fallbackActive = fallbackActive,
            readContent = readContent,
            chapters = chapters
        )
        val rolesByPosition = LinkedHashMap<Int, String>()
        contextPositions.forEach { position -> rolesByPosition[position] = ROLE_CONTEXT }
        targetPositions.forEach { position -> rolesByPosition.putIfAbsent(position, ROLE_TARGET) }

        diagnosticSink.record(
            v8DiagnosticLine(
                "v8.plan.finish",
                "chapters" to chapters.size,
                "target" to targetPositions.size,
                "context" to contextPositions.size,
                "usableContext" to contextPositions.size,
                "skipped" to skippedByTitle.size
            )
        )

        return V8ValidationPlan(
            analysisPositions = rolesByPosition.keys.sorted(),
            targetPositions = targetPositions,
            contextPositions = contextPositions,
            targetIndexes = targetPositions.map { position -> chapters[position].index }.toSet(),
            contextIndexes = contextPositions.map { position -> chapters[position].index }.toSet(),
            rolesByPosition = rolesByPosition.toMap(),
            rolesByChapterIndex = rolesByPosition.mapKeys { (position, _) -> chapters[position].index },
            usableContext = contextPositions.size
        )
    }

    fun initialTargetIndexes(
        plan: V8ValidationPlan,
        chapters: List<V8ValidationChapter>
    ): Set<Int> {
        if (chapters.isEmpty() || plan.targetIndexes.isEmpty()) return emptySet()
        val selected = LinkedHashSet<Int>()
        val denseStart = (chapters.size - DENSE_TAIL_CHAPTERS).coerceAtLeast(0)
        chapters.drop(denseStart).forEach { chapter ->
            if (chapter.index in plan.targetIndexes) selected.add(chapter.index)
        }
        TAIL_OFFSETS.forEach { oneBasedOffset ->
            val position = chapters.size - oneBasedOffset
            if (position in chapters.indices) {
                val chapterIndex = chapters[position].index
                if (chapterIndex in plan.targetIndexes) selected.add(chapterIndex)
            }
        }
        return selected
    }

    fun expandedTargetIndexes(
        chapters: List<V8ValidationChapter>,
        currentTargetIndexes: Set<Int>,
        marks: List<V8ChapterMarkResult>
    ): Set<Int> {
        if (chapters.isEmpty() || currentTargetIndexes.isEmpty()) return currentTargetIndexes
        val chapterPositionByIndex = chapters
            .mapIndexed { position, chapter -> chapter.index to position }
            .toMap()
        val earliestBadPosition = expansionClusterStartPosition(chapterPositionByIndex, marks)
            ?: return currentTargetIndexes

        val cleanGuardStart = (earliestBadPosition - CLEAN_BOUNDARY_GUARD_CHAPTERS).coerceAtLeast(0)
        val markedStatesByPosition = marks
            .mapNotNull { mark ->
                chapterPositionByIndex[mark.chapterIndex]?.let { position -> position to mark.state }
            }
            .toMap()
        val guardPositions = (cleanGuardStart until earliestBadPosition).toList()
        val hasCleanGuardBeforeBad = guardPositions.isNotEmpty() &&
            guardPositions.all { position -> markedStatesByPosition[position] == V8ChapterMarkState.NORMAL }
        if (hasCleanGuardBeforeBad) return currentTargetIndexes

        val selected = LinkedHashSet<Int>(currentTargetIndexes)
        fun addPosition(position: Int) {
            if (position in chapters.indices) {
                selected.add(chapters[position].index)
            }
        }

        val precedingNormal = markedStatesByPosition.entries
            .filter { (pos, state) -> pos < earliestBadPosition && state == V8ChapterMarkState.NORMAL }
            .map { (pos, _) -> pos }
            .maxOrNull()

        if (precedingNormal == null) {
            // Unbracketed: take 1-2 exponential leap pairs per round so 400+ bad tails resolve in O(log N) without over-probing toward front.
            val tailDistance = (chapters.size - earliestBadPosition).coerceAtLeast(MIN_BACKTRACK_CHAPTERS)
            var step = maxOf(MIN_BACKTRACK_CHAPTERS, tailDistance)
            var hops = 0
            while (hops < MAX_EXP_EXPANSION_HOPS) {
                val pos = (earliestBadPosition - step).coerceAtLeast(0)
                addPosition(pos)
                if (pos > 0) addPosition(pos - 1)
                if (pos == 0) break
                step *= 2
                hops += 1
            }
        } else {
            val gap = earliestBadPosition - precedingNormal
            val hasConfirmedCleanPair = markedStatesByPosition[precedingNormal - 1] == V8ChapterMarkState.NORMAL ||
                markedStatesByPosition.count { (pos, state) ->
                    pos in (precedingNormal - 3)..precedingNormal && state == V8ChapterMarkState.NORMAL
                } >= 2

            if (gap <= BINARY_NARROW_FILL_THRESHOLD) {
                val fillStart = (earliestBadPosition - CLEAN_BOUNDARY_GUARD_CHAPTERS).coerceAtLeast(0)
                for (pos in fillStart..earliestBadPosition) {
                    addPosition(pos)
                }
            } else {
                // Bracketed wide gap: binary search midpoints (+ quarter points if > 48) and verify clean guard edge.
                val mid = (precedingNormal + earliestBadPosition) / 2
                addPosition(mid)
                if (hasConfirmedCleanPair && gap <= 24) {
                    addPosition((earliestBadPosition - 1).coerceAtLeast(0))
                } else {
                    addPosition((mid - 1).coerceAtLeast(0))
                    if (gap > 48) {
                        addPosition(precedingNormal + gap / 4)
                        addPosition(precedingNormal + (gap * 3) / 4)
                    }
                    if (!hasConfirmedCleanPair) {
                        addPosition((earliestBadPosition - 1).coerceAtLeast(0))
                        addPosition((earliestBadPosition - 2).coerceAtLeast(0))
                        addPosition((precedingNormal - 1).coerceAtLeast(0))
                        val tailDistance = (chapters.size - earliestBadPosition).coerceAtLeast(MIN_BACKTRACK_CHAPTERS)
                        val stepBack = (earliestBadPosition - maxOf(MIN_BACKTRACK_CHAPTERS, tailDistance)).coerceAtLeast(0)
                        addPosition(stepBack)
                    }
                }
            }
        }
        return selected
    }

    fun findCatalogTitleAnomalyPositions(
        chapters: List<V8ValidationChapter>,
        maxHints: Int = DEFAULT_MAX_TITLE_HINTS
    ): List<Int> {
        if (chapters.size < MIN_CHAPTERS_FOR_TITLE_HINTS || maxHints <= 0) return emptyList()
        val normalized = chapters.map { chapter -> chapterNormalizer.normalize(chapter.title) }
        val firstSeenByTitleKey = HashMap<String, Int>(chapters.size)
        val scanStart = (chapters.size / 2).coerceAtLeast(1)
        for (pos in 0 until scanStart) {
            val key = normalized[pos].displayTitle.trim()
            if (key.length >= MIN_DUPLICATE_TITLE_LEN) {
                firstSeenByTitleKey.putIfAbsent(key, pos)
            }
        }

        val anomalies = ArrayList<Int>()
        for (pos in scanStart until chapters.size) {
            val prevOrd = normalized[pos - 1].ordinal
            val currOrd = normalized[pos].ordinal
            val displayKey = normalized[pos].displayTitle.trim()
            val earlierPos = if (displayKey.length >= MIN_DUPLICATE_TITLE_LEN) {
                firstSeenByTitleKey.putIfAbsent(displayKey, pos)
            } else {
                null
            }

            val prev2Ord = if (pos >= 2) normalized[pos - 2].ordinal else null
            val restoredAfterSingleJump = prev2Ord != null &&
                currOrd != null &&
                kotlin.math.abs(currOrd - (prev2Ord + 2)) <= 1
            val backwardOrdinalReset = prevOrd != null &&
                currOrd != null &&
                !restoredAfterSingleJump &&
                prevOrd >= MIN_PREV_ORDINAL_FOR_RESET &&
                currOrd in 1 until (prevOrd - ORDINAL_RESET_MIN_DROP)
            val hugeOrdinalJump = prevOrd != null &&
                currOrd != null &&
                currOrd - prevOrd > ORDINAL_HUGE_FORWARD_JUMP
            val duplicateTitle = earlierPos != null && (pos - earlierPos) >= MIN_TITLE_DUPLICATE_GAP

            if (backwardOrdinalReset || hugeOrdinalJump || duplicateTitle) {
                anomalies.add(pos)
            }
        }
        return anomalies.asReversed().distinct().take(maxHints)
    }

    private fun expansionClusterStartPosition(
        chapterPositionByIndex: Map<Int, Int>,
        marks: List<V8ChapterMarkResult>
    ): Int? {
        val badPositions = marks
            .asSequence()
            .filter { mark -> mark.isTailExpansionBadMark() }
            .mapNotNull { mark -> chapterPositionByIndex[mark.chapterIndex] }
            .sorted()
            .toList()
        if (badPositions.isEmpty()) return null

        val clusters = ArrayList<BadCluster>()
        var start = badPositions.first()
        var end = start
        var count = 1
        badPositions.drop(1).forEach { position ->
            if (position - end <= BAD_CLUSTER_MAX_GAP) {
                end = position
                count += 1
            } else {
                clusters += BadCluster(start, end, count)
                start = position
                end = position
                count = 1
            }
        }
        clusters += BadCluster(start, end, count)

        val markByPosition = marks
            .mapNotNull { mark ->
                chapterPositionByIndex[mark.chapterIndex]?.let { position -> position to mark }
            }
            .toMap()

        val mainCluster = clusters
            .filter { cluster ->
                cluster.count >= MIN_EXPAND_BAD_CLUSTER_MARKS
            }
            .maxWithOrNull(compareBy<BadCluster> { cluster -> cluster.count }.thenBy { cluster -> cluster.end })
            ?: clusters.lastOrNull { cluster ->
                val hasFollowingNormal = markByPosition.any { (pos, mark) ->
                    pos > cluster.end && mark.state == V8ChapterMarkState.NORMAL
                }
                val hasRecentCleanPreceding = markByPosition.any { (pos, mark) ->
                    pos in (cluster.start - CLEAN_BOUNDARY_GUARD_CHAPTERS) until cluster.start &&
                        mark.state == V8ChapterMarkState.NORMAL
                }
                !hasFollowingNormal && !hasRecentCleanPreceding
            }
            ?: return null

        var earliest = mainCluster.start
        val earlierPositions = markByPosition.keys
            .filter { pos -> pos < mainCluster.start }
            .sortedDescending()
        for (pos in earlierPositions) {
            val mark = markByPosition[pos] ?: continue
            if (mark.state == V8ChapterMarkState.NORMAL) {
                break
            }
            if (mark.isTailExpansionBadMark()) {
                earliest = pos
            }
        }
        return earliest
    }

    private fun V8ChapterMarkResult.isTailExpansionBadMark(): Boolean {
        if (state.isBadForTail) return true
        return state == V8ChapterMarkState.INCONCLUSIVE &&
            reasons.any { reason -> reason.contains(V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED.name) }
    }

    private fun skippedTitlePositions(
        chapters: List<V8ValidationChapter>,
        keepStoryFlags: List<Boolean> = V8CatalogTitleClassifier.filterStoryChaptersWithFallback(
            chapters.map { chapter -> chapter.title }
        )
    ): Set<Int> {
        val lastTwoStart = (chapters.size - 2).coerceAtLeast(0)
        return chapters
            .withIndex()
            .filter { (position, chapter) ->
                if (position >= lastTwoStart && !V8CatalogTitleClassifier.isExplicitNonStoryTitle(chapter.title)) {
                    false
                } else {
                    !keepStoryFlags[position]
                }
            }
            .map { (position, _) -> position }
            .toSet()
    }

    fun primaryContextCandidatePositions(chapters: List<V8ValidationChapter>): List<Int> {
        if (chapters.isEmpty()) return emptyList()
        val desiredCount = targetContextCount(chapters.size)
        val keepStoryFlags = V8CatalogTitleClassifier.filterStoryChaptersWithFallback(
            chapters.map { chapter -> chapter.title }
        )
        val fallbackActive = chapters.indices.any { position ->
            keepStoryFlags[position] && !V8CatalogTitleClassifier.isStoryChapterTitle(chapters[position].title)
        }
        val skippedByTitle = skippedTitlePositions(chapters, keepStoryFlags)
        return buildAnchorSafePrimary(chapters, skippedByTitle, desiredCount, fallbackActive).take(desiredCount)
    }

    private fun buildAnchorSafePrimary(
        chapters: List<V8ValidationChapter>,
        skippedByTitle: Set<Int>,
        desiredCount: Int,
        fallbackActive: Boolean = false
    ): LinkedHashSet<Int> {
        val chapterCount = chapters.size
        val safeEndExclusive = safeContextEndExclusive(chapterCount)
        val startSkip = prologueSkipCount(chapterCount)
        val effectiveStart = startSkip.coerceAtMost((safeEndExclusive - desiredCount).coerceAtLeast(0))

        val anchorSafePrimary = LinkedHashSet<Int>()
        fun addIfAnchorSafe(pos: Int) {
            if (pos in 0 until safeEndExclusive &&
                pos !in skippedByTitle &&
                V8CatalogTitleClassifier.isAnchorSafeCandidate(chapters[pos].title, fallbackActive)
            ) {
                anchorSafePrimary.add(pos)
            }
        }
        evenlySpacedPositions(effectiveStart, safeEndExclusive, desiredCount).forEach(::addIfAnchorSafe)
        evenlySpacedPositions(effectiveStart, safeEndExclusive, DENSE_CONTEXT_FALLBACK_SAMPLES).forEach(::addIfAnchorSafe)
        for (pos in effectiveStart until safeEndExclusive) {
            if (anchorSafePrimary.size >= MAX_CONTEXT_CANDIDATES) break
            addIfAnchorSafe(pos)
        }
        for (pos in 0 until effectiveStart) {
            if (anchorSafePrimary.size >= MAX_CONTEXT_CANDIDATES) break
            addIfAnchorSafe(pos)
        }
        return anchorSafePrimary
    }

    private fun selectContextPositions(
        chapterCount: Int,
        skippedByTitle: Set<Int>,
        fallbackActive: Boolean,
        readContent: (position: Int, chapter: V8ValidationChapter) -> String,
        chapters: List<V8ValidationChapter>
    ): Set<Int> {
        val desiredCount = targetContextCount(chapterCount)
        val safeEndExclusive = safeContextEndExclusive(chapterCount)
        val anchorSafePrimary = buildAnchorSafePrimary(chapters, skippedByTitle, desiredCount, fallbackActive)

        val selected = LinkedHashSet<Int>()
        val fallbackUsable = LinkedHashSet<Int>()
        val qualityCache = HashMap<Int, Pair<Boolean, Int>>(MAX_CONTEXT_CANDIDATES)
        var probes = 0

        fun tryPickFrom(positions: Iterable<Int>, limit: Int) {
            for (position in positions) {
                if (selected.size >= limit) return
                if (position !in 0 until chapterCount || position in skippedByTitle || position in selected) {
                    continue
                }
                val (usable, cleanedChars) = qualityCache[position] ?: run {
                    if (probes >= MAX_CONTEXT_CANDIDATES) return
                    probes += 1
                    val chapter = chapters[position]
                    val quality = qualityGate.inspect(
                        V8ChapterInput(
                            index = chapter.index,
                            title = chapter.title,
                            content = readContent(position, chapter)
                        )
                    )
                    (quality.usableForStory to quality.metrics.cleanedChars).also { result ->
                        qualityCache[position] = result
                    }
                }
                if (usable) {
                    if (cleanedChars >= PREFERRED_CONTEXT_MIN_CHARS) {
                        selected.add(position)
                    } else {
                        fallbackUsable.add(position)
                    }
                }
            }
        }

        tryPickFrom(anchorSafePrimary, desiredCount)
        if (selected.size < MIN_USABLE_CONTEXT_CHAPTERS) {
            // Fall back to non-anchor-safe story chapters (e.g. prologue/epilogue) only when anchor-safe count < 8.
            tryPickFrom(0 until safeEndExclusive, MIN_USABLE_CONTEXT_CHAPTERS)
        }
        if (selected.size < MIN_USABLE_CONTEXT_CHAPTERS) {
            // Only enter later chapters when the safe front-middle zone has fewer than MIN_USABLE_CONTEXT_CHAPTERS (e.g. short books).
            val tailSafe = (safeEndExclusive until chapterCount).filter { pos ->
                pos !in skippedByTitle &&
                    V8CatalogTitleClassifier.isAnchorSafeCandidate(chapters[pos].title, fallbackActive)
            }
            tryPickFrom(tailSafe, MIN_USABLE_CONTEXT_CHAPTERS)
            if (selected.size < MIN_USABLE_CONTEXT_CHAPTERS) {
                tryPickFrom(safeEndExclusive until chapterCount, MIN_USABLE_CONTEXT_CHAPTERS)
            }
        }
        if (selected.size < MIN_USABLE_CONTEXT_CHAPTERS) {
            for (position in fallbackUsable) {
                if (selected.size >= MIN_USABLE_CONTEXT_CHAPTERS) break
                selected.add(position)
            }
        }
        return selected
    }

    private fun safeContextEndExclusive(chapterCount: Int): Int {
        return when {
            chapterCount >= 800 -> minOf(chapterCount - DEEP_TAIL_SAFE_MARGIN_CHAPTERS, (chapterCount * 55) / 100)
            chapterCount >= 200 -> (chapterCount * 55) / 100
            chapterCount >= 40 -> (chapterCount * 60) / 100
            else -> ((chapterCount * 65) / 100).coerceAtLeast(1)
        }.coerceIn(1, chapterCount)
    }

    private fun evenlySpacedPositions(startInclusive: Int, endExclusive: Int, count: Int): List<Int> {
        val size = endExclusive - startInclusive
        if (size <= 0) return emptyList()
        if (size <= count) return (startInclusive until endExclusive).toList()
        return (0 until count).map { index ->
            startInclusive + ((size - 1).toLong() * index / (count - 1).coerceAtLeast(1)).toInt()
        }.distinct()
    }

    companion object {
        const val SHORT_BOOK_CHAPTER_THRESHOLD = 20
        const val TAIL_RISK_WINDOW_CHAPTERS = 160
        const val MIN_USABLE_CONTEXT_CHAPTERS = 8
        const val ROLE_CONTEXT = "CONTEXT"
        const val ROLE_TARGET = "TARGET"

        fun targetContextCount(chapterCount: Int): Int {
            return when {
                chapterCount >= 200 -> 12
                chapterCount >= 60 -> 10
                else -> MIN_USABLE_CONTEXT_CHAPTERS
            }
        }

        fun prologueSkipCount(chapterCount: Int): Int {
            return when {
                chapterCount >= 150 -> 5
                chapterCount >= 60 -> 2
                else -> 0
            }
        }

        private const val DEEP_TAIL_SAFE_MARGIN_CHAPTERS = 400
        private const val DENSE_CONTEXT_FALLBACK_SAMPLES = 24
        private const val DENSE_TAIL_CHAPTERS = 16
        private val TAIL_OFFSETS = intArrayOf(24, 32, 48, 64)
        private const val MIN_BACKTRACK_CHAPTERS = 32
        private const val MAX_EXP_EXPANSION_HOPS = 2
        private const val BINARY_NARROW_FILL_THRESHOLD = 12
        private const val CLEAN_BOUNDARY_GUARD_CHAPTERS = 8
        private const val MIN_EXPAND_BAD_CLUSTER_MARKS = 2
        private const val BAD_CLUSTER_MAX_GAP = 24
        private const val MAX_CONTEXT_CANDIDATES = 64
        private const val PREFERRED_CONTEXT_MIN_CHARS = 300
        private const val MIN_CHAPTERS_FOR_TITLE_HINTS = 30
        private const val DEFAULT_MAX_TITLE_HINTS = 2
        private const val MIN_PREV_ORDINAL_FOR_RESET = 50
        private const val ORDINAL_RESET_MIN_DROP = 20
        private const val ORDINAL_HUGE_FORWARD_JUMP = 80
        private const val MIN_DUPLICATE_TITLE_LEN = 6
        private const val MIN_TITLE_DUPLICATE_GAP = 20
    }
}

private data class BadCluster(
    val start: Int,
    val end: Int,
    val count: Int
)

object V8CatalogTitleClassifier {
    fun shouldSkipBeforeContent(title: String): Boolean {
        val compact = compactTitle(title)
        if (compact.isBlank()) return true
        return !isStoryChapterTitle(title)
    }

    fun isExplicitNonStoryTitle(title: String): Boolean {
        val spaced = normalizeSpaced(title)
        if (spaced.isBlank()) return true
        val compact = compactTitle(spaced)
        if (explicitNumberedBonusRegex.containsMatchIn(compact) ||
            explicitNumberedBonusRegex.containsMatchIn(spaced)
        ) {
            return true
        }
        val hasNumberedChapter = numberedChapterOrSectionRegex.containsMatchIn(compact) ||
            bareChineseOrdinalRegex.containsMatchIn(compact) ||
            leadingNumberedChapterRegex.containsMatchIn(compact) ||
            englishChapterRegex.containsMatchIn(spaced) ||
            bracketedChapterRegex.containsMatchIn(compact) ||
            spacedStoryChapterPatterns.any { pattern -> pattern.containsMatchIn(spaced) }
        return !hasNumberedChapter && (
            nonStoryTitleExcludeRegex.containsMatchIn(compact) ||
                bareNonStoryTitleExcludeRegex.containsMatchIn(spaced)
            )
    }

    fun isStoryChapterTitle(title: String): Boolean {
        val spaced = normalizeSpaced(title)
        if (spaced.isBlank()) return false
        val compact = compactTitle(spaced)

        if (explicitNumberedBonusRegex.containsMatchIn(compact) ||
            explicitNumberedBonusRegex.containsMatchIn(spaced)
        ) {
            return false
        }

        val hasNumberedChapter = numberedChapterOrSectionRegex.containsMatchIn(compact) ||
            bareChineseOrdinalRegex.containsMatchIn(compact) ||
            leadingNumberedChapterRegex.containsMatchIn(compact) ||
            englishChapterRegex.containsMatchIn(spaced) ||
            bracketedChapterRegex.containsMatchIn(compact) ||
            spacedStoryChapterPatterns.any { pattern -> pattern.containsMatchIn(spaced) }

        if (!hasNumberedChapter && (
                nonStoryTitleExcludeRegex.containsMatchIn(compact) ||
                    bareNonStoryTitleExcludeRegex.containsMatchIn(spaced)
                )
        ) {
            return false
        }

        return storyChapterPatterns.any { pattern -> pattern.containsMatchIn(compact) } ||
            spacedStoryChapterPatterns.any { pattern -> pattern.containsMatchIn(spaced) }
    }

    fun filterStoryChaptersWithFallback(titles: List<String>): List<Boolean> {
        if (titles.isEmpty()) return emptyList()
        val storyFlags = titles.map { title -> isStoryChapterTitle(title) }
        val explicitNonStoryFlags = titles.map { title -> isExplicitNonStoryTitle(title) }
        val frontHalfEnd = titles.size / 2
        val frontHalfNonExcludedDropped = (0 until frontHalfEnd).count { index ->
            !storyFlags[index] && !explicitNonStoryFlags[index]
        }
        val frontScanEnd = minOf(titles.size, maxOf(16, frontHalfEnd))
        var maxConsecutiveFrontDropped = 0
        var currentStreak = 0
        for (index in 0 until frontScanEnd) {
            if (!storyFlags[index] && !explicitNonStoryFlags[index]) {
                currentStreak += 1
                if (currentStreak > maxConsecutiveFrontDropped) {
                    maxConsecutiveFrontDropped = currentStreak
                }
            } else {
                currentStreak = 0
            }
        }
        val largePrefixDropped = (frontHalfEnd >= 8 && frontHalfNonExcludedDropped * 10 > frontHalfEnd * 3) ||
            maxConsecutiveFrontDropped >= 8
        return if (largePrefixDropped) {
            explicitNonStoryFlags.map { isExplicitNonStory -> !isExplicitNonStory }
        } else {
            storyFlags
        }
    }

    fun isAnchorSafeTitle(title: String): Boolean {
        return isAnchorSafeCandidate(title, fallbackNonExcluded = false)
    }

    internal fun isAnchorSafeCandidate(title: String, fallbackNonExcluded: Boolean): Boolean {
        if (fallbackNonExcluded) {
            if (isExplicitNonStoryTitle(title)) return false
        } else if (!isStoryChapterTitle(title)) {
            return false
        }
        val spaced = normalizeSpaced(title)
        val compact = compactTitle(spaced)
        if (anchorUnsafeUnnumberedRegex.matches(compact)) return false
        if (anchorUnsafeSubtitleRegex.containsMatchIn(spaced)) return false
        return true
    }

    private fun normalizeSpaced(title: String): String {
        return title
            .replace('\u3000', ' ')
            .replace('\u00a0', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun compactTitle(title: String): String {
        return title.replace(Regex("""\s+"""), "").trim()
    }

    private val numberedChapterOrSectionRegex =
        Regex("""第[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话节]""")
    private val bareChineseOrdinalRegex =
        Regex("""^第[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]{1,8}$""")
    private val leadingNumberedChapterRegex =
        Regex("""^[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话卷部节](?:$|[：:、，,.\-\s].*)""")
    private val englishChapterRegex =
        Regex("""^(?:chapter|chap\.?|ch\.?)\s*[0-9０-９]+""", RegexOption.IGNORE_CASE)
    private val bracketedChapterRegex =
        Regex("""^【[^】]{1,80}】[（(](?:第)?[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+(?:[-~—–至到][0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+)?(?:[章节回篇话卷部节])?[）)](?:$|[：:、，,.\-].*)""")

    private val explicitNumberedBonusRegex = Regex(
        """[【(（]\s*(?:番外|外传|外篇|请假|单章|感言|通知|公告|致谢|后记|作者的话|作者有话要说|修改进度|修改说明|修文进度|修文说明|修订进度|修订说明|作品相关)\s*[】)）]|""" +
            """(?:第[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话卷部节]|^[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话卷部节]|^\s*[0-9０-９]{1,5}\s*(?:\.(?![0-9０-９])|[、:：]|\s)|^(?:chapter|chap\.?|ch\.?)\s*[0-9０-９]+)\s*(?:[：:\-—·]\s*)?(?:番外(?:[：:篇传一二两三四五六七八九十百0-9０-９（(【\s]|$)|请假(?:条|一天)?(?:[：:\s]|$)|单章(?:[：:\s]|$)|感言(?:[：:\s]|$)|求月票(?:[：:\s]|$)|上架感言|完本感言|完结感言|作者有话要说|作者的话)|""" +
            """^\s*[0-9０-９]{1,5}\s*(?:\.(?![0-9０-９])|[、:：]|\s)\s*(?:外篇|外传|简介|作者说|通知|公告|致谢|后记|前言|序言|自序|代序|停更|更新说明|修改进度|修改说明|修文进度|修文说明|修订进度|修订说明|完结说明|人物设定|主角档案|人物档案|角色档案|作品相关)(?:$|[：:、，,.\-\s])|""" +
            """(?:写不完|码不完|更不了|来不及|晚点|推迟|今天|今日|今晚|明天).{0,6}请假(?:一天|条)?(?:[：:\s]|$)|[，,、]\s*请假(?:一天|条)?$"""
    )

    private val nonStoryTitleExcludeRegex = Regex(
        """(?:番外|外篇|外传|特别篇|彩蛋|小剧场|主角档案|人物档案|角色档案|人物介绍|角色介绍|人物设定|作品相关|行会相关|国器信息|世界观|境界划分|等级划分|势力划分|势力分布|装备介绍|功法介绍|背景介绍|内容简介|转贴|作者的话|作者说|作者有话要说|上架感言|完本感言|完结感言|请假条?|求票|求月票|致谢|后记|前言|序言|自序|代序|题外话|通知|公告|卷末总结|新书发布|新书预告|停更|更新说明|修改进度|修改说明|修文进度|修文说明|修订进度|修订说明|完结说明|致读者|写作计划)"""
    )

    private val bareNonStoryTitleExcludeRegex = Regex(
        """(?:^|[\s：:、，,.\-【(（])(?:简介|感言|单章|推书)(?:$|[\s：:、，,.\-】)）])"""
    )

    private val anchorUnsafeUnnumberedRegex = Regex(
        """^(?:引子|楔子|序章|序幕|序曲|序|尾声|终章|前传|后传)(?:$|[：:、，,.\-].*)"""
    )
    private val anchorUnsafeSubtitleRegex = Regex(
        """(?:^|[：:、，,.\-\s])(?:引子|楔子|序章|序幕|序曲|序|尾声|终章|前传|后传)$"""
    )

    private val storyChapterPatterns = listOf(
        Regex("""第[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话卷部节]"""),
        bareChineseOrdinalRegex,
        leadingNumberedChapterRegex,
        Regex("""^(?:chapter|chap\.?|ch\.?)[0-9０-９]+""", RegexOption.IGNORE_CASE),
        bracketedChapterRegex,
        Regex("""^(?:楔子|序章|引子|序幕|序曲|终章|尾声)(?:$|[：:、，,.\-].*)""")
    )

    private val spacedStoryChapterPatterns = listOf(
        Regex("""^\s*[0-9０-９]{1,5}\s*(?:\.(?![0-9０-９])|、)\s*\S+"""),
        Regex("""^\s*[0-9０-９]{1,5}\s+(?![年月日])\S+"""),
        Regex("""^\s*[0-9０-９]{1,5}\s*[:：]\s*\S+"""),
        Regex("""^\s*(?![0０]+\s*$)[0-9０-９]{1,5}\s*$"""),
        englishChapterRegex
    )
}

data class V8ValidationChapter(
    val index: Int,
    val title: String
)

data class V8ValidationPlan(
    val analysisPositions: List<Int>,
    val targetPositions: Set<Int>,
    val contextPositions: Set<Int>,
    val targetIndexes: Set<Int>,
    val contextIndexes: Set<Int>,
    val rolesByPosition: Map<Int, String>,
    val rolesByChapterIndex: Map<Int, String>,
    val usableContext: Int
) {
    companion object {
        val EMPTY = V8ValidationPlan(
            analysisPositions = emptyList(),
            targetPositions = emptySet(),
            contextPositions = emptySet(),
            targetIndexes = emptySet(),
            contextIndexes = emptySet(),
            rolesByPosition = emptyMap(),
            rolesByChapterIndex = emptyMap(),
            usableContext = 0
        )
    }
}
