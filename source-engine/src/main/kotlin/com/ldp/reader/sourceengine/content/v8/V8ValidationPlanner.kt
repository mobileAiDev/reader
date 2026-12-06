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

        val skippedByTitle = skippedTitlePositions(chapters)
        val targetPositions = chapters.indices
            .filter { position -> position !in skippedByTitle }
            .toSet()
        val contextPositions = selectContextPositions(chapters.size, skippedByTitle, readContent, chapters)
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
            .filter { mark -> mark.state.isBadForTail }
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

        val mainCluster = clusters
            .filter { cluster ->
                cluster.count >= MIN_EXPAND_BAD_CLUSTER_MARKS
            }
            .maxWithOrNull(compareBy<BadCluster> { cluster -> cluster.count }.thenBy { cluster -> cluster.end })
            ?: return null

        var earliest = mainCluster.start
        val markStateByPosition = marks
            .mapNotNull { mark ->
                chapterPositionByIndex[mark.chapterIndex]?.let { position -> position to mark.state }
            }
            .toMap()
        val earlierPositions = markStateByPosition.keys
            .filter { pos -> pos < mainCluster.start }
            .sortedDescending()
        for (pos in earlierPositions) {
            val state = markStateByPosition[pos]
            if (state == V8ChapterMarkState.NORMAL) {
                break
            }
            if (state != null && state.isBadForTail) {
                earliest = pos
            }
        }
        return earliest
    }

    private fun skippedTitlePositions(chapters: List<V8ValidationChapter>): Set<Int> {
        return chapters
            .withIndex()
            .filter { (_, chapter) ->
                V8CatalogTitleClassifier.shouldSkipBeforeContent(chapter.title)
            }
            .map { (position, _) -> position }
            .toSet()
    }

    private fun selectContextPositions(
        chapterCount: Int,
        skippedByTitle: Set<Int>,
        readContent: (position: Int, chapter: V8ValidationChapter) -> String,
        chapters: List<V8ValidationChapter>
    ): Set<Int> {
        val safeEndExclusive = safeContextEndExclusive(chapterCount)
        val startSkip = if (chapterCount >= 100) FRONT_SKIP_PROLOGUE_CHAPTERS else 0
        val effectiveStart = startSkip.coerceAtMost((safeEndExclusive - MIN_USABLE_CONTEXT_CHAPTERS).coerceAtLeast(0))

        val primaryCandidates = LinkedHashSet<Int>()
        evenlySpacedPositions(effectiveStart, safeEndExclusive, MIN_USABLE_CONTEXT_CHAPTERS).forEach(primaryCandidates::add)
        evenlySpacedPositions(0, safeEndExclusive, DENSE_CONTEXT_FALLBACK_SAMPLES).forEach(primaryCandidates::add)
        for (pos in 0 until safeEndExclusive) {
            if (primaryCandidates.size >= MAX_CONTEXT_CANDIDATES) break
            primaryCandidates.add(pos)
        }

        val selected = LinkedHashSet<Int>()
        fun tryPickFrom(positions: Iterable<Int>) {
            positions.forEach { position ->
                if (selected.size >= MIN_USABLE_CONTEXT_CHAPTERS) return
                if (position !in 0 until chapterCount || position in skippedByTitle || position in selected) {
                    return@forEach
                }
                val chapter = chapters[position]
                val quality = qualityGate.inspect(
                    V8ChapterInput(
                        index = chapter.index,
                        title = chapter.title,
                        content = readContent(position, chapter)
                    )
                )
                if (quality.usableForStory) selected.add(position)
            }
        }

        tryPickFrom(primaryCandidates)
        if (selected.size < MIN_USABLE_CONTEXT_CHAPTERS) {
            // Only enter later chapters when the safe front-middle zone has fewer than MIN_USABLE_CONTEXT_CHAPTERS (e.g. short books).
            tryPickFrom(safeEndExclusive until chapterCount)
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
        private const val FRONT_SKIP_PROLOGUE_CHAPTERS = 2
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

    fun isStoryChapterTitle(title: String): Boolean {
        val spaced = title
            .replace('\u3000', ' ')
            .replace('\u00a0', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (spaced.isBlank()) return false
        val compact = compactTitle(spaced)
        return storyChapterPatterns.any { pattern -> pattern.containsMatchIn(compact) } ||
            spacedStoryChapterPatterns.any { pattern -> pattern.containsMatchIn(spaced) }
    }

    private fun compactTitle(title: String): String {
        return title.replace(Regex("""\s+"""), "").trim()
    }

    private val storyChapterPatterns = listOf(
        Regex("""第[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话卷部节]"""),
        Regex("""^[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话卷部节](?:$|[：:、，,.\-\s].*)"""),
        Regex("""^(?:chapter|chap\.?|ch\.?)[0-9０-９]+""", RegexOption.IGNORE_CASE),
        Regex("""^番(?:外)?[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+"""),
        Regex("""^【[^】]{1,80}】[（(](?:第)?[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+(?:[-~—–至到][0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+)?(?:[章节回篇话卷部节])?[）)](?:$|[：:、，,.\-].*)"""),
        Regex("""^(?:楔子|序章|引子|序幕|终章|尾声)(?:$|[：:、，,.\-].*)""")
    )

    private val spacedStoryChapterPatterns = listOf(
        Regex("""^\s*[0-9０-９]{1,5}\s*[.、]\s*\S+"""),
        Regex("""^\s*[0-9０-９]{1,5}\s+(?![年月日])\S+"""),
        Regex("""^\s*(?:chapter|chap\.?|ch\.?)\s*[0-9０-９]+""", RegexOption.IGNORE_CASE)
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
