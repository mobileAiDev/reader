package com.ldp.reader.sourceengine.content.v8

import kotlin.math.abs

/**
 * Stateful O(log N) boundary-localization state machine exploiting the domain law that
 * wrong/polluted chapters overwhelmingly start clean at the front and turn contiguously wrong
 * toward the catalog tail (with a short-book safeguard below SHORT_BOOK_CHAPTER_THRESHOLD).
 */
class V8TailBoundarySearchSession(
    private val chapters: List<V8ValidationChapter>,
    cachedTargetIndexes: Set<Int> = emptySet(),
    cachedMarks: List<V8ChapterMarkResult> = emptyList(),
    private val titleAnomalyHintPositions: List<Int> = emptyList(),
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val maxProbedChapters: Int = DEFAULT_MAX_PROBED_CHAPTERS
) {
    enum class Phase(val traceName: String) {
        SHORT_BOOK_SCAN("short_book"),
        TAIL_PROBE("tail_probe"),
        ISOLATED_CHECK("isolated_check"),
        EXPONENTIAL_BACKTRACK("exp_backtrack"),
        BINARY_SEARCH("binary_search"),
        BOUNDARY_REFINE("boundary_refine"),
        GAP_VERIFY("gap_verify"),
        DONE("done")
    }

    data class Batch(
        val phase: Phase,
        val targetIndexes: Set<Int>
    )

    private val positionByChapterIndex: Map<Int, Int> = chapters
        .mapIndexed { position, chapter -> chapter.index to position }
        .toMap()
    private val probedPositions = LinkedHashSet<Int>()
    private val marksByPos = LinkedHashMap<Int, V8ChapterMarkResult>()
    private val candidateCleanVerifyPending = LinkedHashSet<Int>()
    private val badSeedPositionsForIsolatedCheck = LinkedHashSet<Int>()
    private var expStep = INITIAL_EXP_STEP
    private var gapVerifyCompleted = false
    private var pendingBatch: Batch? = null

    var currentPhase: Phase = when {
        chapters.isEmpty() -> Phase.DONE
        chapters.size < V8ValidationPlanner.SHORT_BOOK_CHAPTER_THRESHOLD -> Phase.SHORT_BOOK_SCAN
        else -> Phase.TAIL_PROBE
    }
        private set

    var earlyStoppedClean: Boolean = false
        private set

    val isDone: Boolean
        get() = currentPhase == Phase.DONE

    val allTargetIndexes: Set<Int>
        get() = chapters.mapTo(LinkedHashSet()) { chapter -> chapter.index }

    val probedTargetIndexes: Set<Int>
        get() = probedPositions.mapNotNullTo(LinkedHashSet()) { pos -> chapters.getOrNull(pos)?.index }

    val mergedPlanningMarks: List<V8ChapterMarkResult>
        get() = marksByPos.entries
            .sortedBy { (pos, _) -> pos }
            .map { (_, mark) -> mark }

    val hasAnyBadOrSuspectMark: Boolean
        get() = marksByPos.values.any { mark -> isBadOrSuspect(mark) }

    init {
        require(batchSize > 0) { "batchSize must be positive" }
        cachedMarks.forEach { mark ->
            val pos = positionByChapterIndex[mark.chapterIndex] ?: return@forEach
            marksByPos[pos] = mark
            probedPositions.add(pos)
        }
        if (cachedTargetIndexes.containsAll(allTargetIndexes) && cachedMarks.isNotEmpty()) {
            currentPhase = Phase.DONE
            earlyStoppedClean = cachedMarks.none { mark -> isBadOrSuspect(mark) }
        } else if (currentPhase == Phase.SHORT_BOOK_SCAN) {
            if (probedPositions.size == chapters.size) {
                currentPhase = Phase.DONE
            }
        } else if (currentPhase == Phase.TAIL_PROBE && probedPositions.isNotEmpty()) {
            val requiredTail = buildTailProbePositions()
            if (requiredTail.all { pos -> pos in probedPositions }) {
                advanceStateAfterProbe(Phase.TAIL_PROBE)
            }
        }
    }

    fun nextBatch(): Batch? {
        if (currentPhase == Phase.DONE) return null
        pendingBatch?.let { return it }

        val built = when (currentPhase) {
            Phase.SHORT_BOOK_SCAN -> nextShortBookBatch()
            Phase.TAIL_PROBE -> nextTailProbeBatch()
            Phase.ISOLATED_CHECK -> nextIsolatedCheckBatch()
            Phase.EXPONENTIAL_BACKTRACK -> nextExponentialBatch()
            Phase.BINARY_SEARCH -> nextBinarySearchBatch()
            Phase.BOUNDARY_REFINE -> nextBoundaryRefineBatch()
            Phase.GAP_VERIFY -> nextGapVerifyBatch()
            Phase.DONE -> null
        }
        if (built == null) {
            currentPhase = Phase.DONE
            return null
        }
        pendingBatch = built
        return built
    }

    fun acceptBatch(batchTargets: Set<Int>, planningMarks: List<V8ChapterMarkResult>) {
        val current = pendingBatch ?: error("No active batch pending")
        require(batchTargets == current.targetIndexes) {
            "accepted batch targets must match pending batch"
        }
        pendingBatch = null

        batchTargets.forEach { chapterIndex ->
            positionByChapterIndex[chapterIndex]?.let(probedPositions::add)
        }
        planningMarks.forEach { mark ->
            if (mark.chapterIndex in batchTargets) {
                val pos = positionByChapterIndex[mark.chapterIndex] ?: return@forEach
                marksByPos[pos] = mark
            }
        }
        advanceStateAfterProbe(current.phase)
    }

    private fun advanceStateAfterProbe(completedPhase: Phase) {
        if (chapters.isEmpty()) {
            currentPhase = Phase.DONE
            return
        }
        if (completedPhase == Phase.SHORT_BOOK_SCAN) {
            if (probedPositions.size >= chapters.size) {
                currentPhase = Phase.DONE
            }
            return
        }
        if (completedPhase == Phase.GAP_VERIFY) {
            gapVerifyCompleted = true
            currentPhase = Phase.DONE
            return
        }
        if (probedPositions.size >= maxProbedChapters &&
            completedPhase != Phase.BOUNDARY_REFINE
        ) {
            // Still allow one bounded refinement if a clean guard hasn't been filled and hard cap not blown.
            val bracket = computeBracket()
            if (bracket != null &&
                probedPositions.size < maxProbedChapters + GUARD_HARD_BUFFER &&
                unprobedBoundaryGuard(bracket.hi).isNotEmpty()
            ) {
                currentPhase = Phase.BOUNDARY_REFINE
            } else {
                currentPhase = Phase.DONE
            }
            return
        }

        if (completedPhase == Phase.TAIL_PROBE) {
            val allMarks = marksByPos.values
            val hasBad = allMarks.any { mark -> isBadOrSuspect(mark) }
            val normalCount = allMarks.count { mark -> mark.state == V8ChapterMarkState.NORMAL }
            val tailWindowPos = (chapters.size - TAIL_CLEAN_CHECK_COUNT).coerceAtLeast(0)
            val tailProbedMarks = marksByPos.entries
                .filter { (pos, _) -> pos >= tailWindowPos }
                .sortedBy { (pos, _) -> pos }
            if (!hasBad &&
                normalCount >= minOf(MIN_CLEAN_EARLY_STOP_MARKS, chapters.size) &&
                tailProbedMarks.isNotEmpty() &&
                tailProbedMarks.all { (_, mark) -> mark.state == V8ChapterMarkState.NORMAL }
            ) {
                earlyStoppedClean = true
                currentPhase = Phase.DONE
                return
            }

            val tailNearStart = (chapters.size - DENSE_TAIL_CHECK_WINDOW).coerceAtLeast(0)
            val tailHasBad = marksByPos.any { (pos, mark) -> pos >= tailNearStart && isBadOrSuspect(mark) }
            val badPositions = marksByPos.entries
                .filter { (_, mark) -> isBadOrSuspect(mark) }
                .map { (pos, _) -> pos }
            if (!tailHasBad && badPositions.size == 1) {
                badSeedPositionsForIsolatedCheck.add(badPositions.single())
                currentPhase = Phase.ISOLATED_CHECK
                return
            }
        }

        if (completedPhase == Phase.ISOLATED_CHECK) {
            val confirmedIsolated = badSeedPositionsForIsolatedCheck.isNotEmpty() &&
                badSeedPositionsForIsolatedCheck.all { seed ->
                    (-2..2).all { delta ->
                        delta == 0 || !isBadPos(seed + delta)
                    }
                } &&
                marksByPos.keys.none { pos -> isBadPos(pos) && pos !in badSeedPositionsForIsolatedCheck }
            if (confirmedIsolated) {
                currentPhase = Phase.DONE
                return
            }
            val stillHasTailCluster = computeBracket() != null
            if (!stillHasTailCluster) {
                currentPhase = Phase.DONE
                return
            }
        }

        val bracket = computeBracket()
        if (bracket == null) {
            currentPhase = Phase.DONE
            return
        }

        if (completedPhase == Phase.BOUNDARY_REFINE && unprobedBoundaryGuard(bracket.hi).isEmpty()) {
            currentPhase = if (!gapVerifyCompleted && hasLargeProbedGap(bracket.hi)) {
                Phase.GAP_VERIFY
            } else {
                Phase.DONE
            }
            return
        }

        val (verifiedLo, hi, unverifiedCleanCandidate) = bracket
        if (verifiedLo == null) {
            if (hi == 0) {
                currentPhase = if (unprobedBoundaryGuard(0).isNotEmpty()) {
                    Phase.BOUNDARY_REFINE
                } else {
                    Phase.DONE
                }
            } else {
                if (unverifiedCleanCandidate != null && (unverifiedCleanCandidate - 1) !in probedPositions) {
                    candidateCleanVerifyPending.add(unverifiedCleanCandidate - 1)
                }
                if (completedPhase == Phase.EXPONENTIAL_BACKTRACK) {
                    expStep = (expStep * 2).coerceAtMost(chapters.size)
                }
                currentPhase = Phase.EXPONENTIAL_BACKTRACK
            }
            return
        }

        if (hi - verifiedLo > BINARY_STOP_GAP) {
            currentPhase = Phase.BINARY_SEARCH
            return
        }

        val guardRemaining = unprobedBoundaryGuard(hi)
        if (guardRemaining.isNotEmpty() && probedPositions.size < maxProbedChapters + GUARD_HARD_BUFFER) {
            currentPhase = Phase.BOUNDARY_REFINE
            return
        }

        currentPhase = if (!gapVerifyCompleted && hasLargeProbedGap(hi)) {
            Phase.GAP_VERIFY
        } else {
            Phase.DONE
        }
    }

    private fun computeBracket(): Bracket? {
        val sortedBad = marksByPos.entries
            .filter { (_, mark) -> isBadOrSuspect(mark) }
            .map { (pos, _) -> pos }
            .sorted()
        if (sortedBad.isEmpty()) return null

        // Walk backward from the latest bad cluster; stop if we cross a verified 2-chapter clean guard
        // that sits at least CLEAN_GUARD_STOP_SPAN chapters below hi.
        var hi = sortedBad.last()
        val sortedProbed = probedPositions.sorted()
        var verifiedLo: Int? = null
        var unverifiedClean: Int? = null

        val lastBadIdx = sortedProbed.indexOf(hi)
        var cursor = lastBadIdx - 1
        while (cursor >= 0) {
            val pos = sortedProbed[cursor]
            if (isBadPos(pos)) {
                hi = pos
            } else if (isNormalPos(pos)) {
                val prevAdjClean = pos == 0 || isNormalPos(pos - 1)
                val nextAdjClean = isNormalPos(pos + 1)
                val nearbyEarlierBad = sortedProbed.any { candidate ->
                    candidate < pos && pos - candidate <= HOLE_SKIP_LOOKBACK_CHAPTERS && isBadPos(candidate)
                }
                if ((prevAdjClean || nextAdjClean) && !nearbyEarlierBad) {
                    verifiedLo = pos
                    break
                } else if (unverifiedClean == null) {
                    unverifiedClean = pos
                }
            }
            cursor -= 1
        }

        if (hi == 0) {
            verifiedLo = 0
        }
        return Bracket(verifiedLo = verifiedLo, hi = hi, unverifiedCleanCandidate = unverifiedClean)
    }

    private fun nextShortBookBatch(): Batch? {
        val targets = chapters.indices
            .asSequence()
            .map { pos -> chapters.lastIndex - pos }
            .filter { pos -> pos !in probedPositions }
            .take(batchSize)
            .map { pos -> chapters[pos].index }
            .toCollection(LinkedHashSet())
        return targets.takeIf { it.isNotEmpty() }?.let { Batch(Phase.SHORT_BOOK_SCAN, it) }
    }

    private fun nextTailProbeBatch(): Batch? {
        val positions = buildTailProbePositions()
            .filter { pos -> pos !in probedPositions }
            .take(batchSize)
        return toBatch(Phase.TAIL_PROBE, positions)
    }

    private fun buildTailProbePositions(): List<Int> {
        val selected = LinkedHashSet<Int>()
        val denseStart = (chapters.size - INITIAL_DENSE_TAIL).coerceAtLeast(0)
        for (pos in denseStart..chapters.lastIndex) {
            selected.add(pos)
        }
        INITIAL_SPARSE_TAIL_OFFSETS.forEach { offset ->
            val pos = chapters.size - offset
            if (pos in chapters.indices) selected.add(pos)
        }
        val maxHintPositions = batchSize - selected.size
        if (maxHintPositions > 0) {
            var remaining = maxHintPositions
            for (hint in titleAnomalyHintPositions) {
                if (remaining <= 0) break
                if (hint in chapters.indices && selected.add(hint)) remaining -= 1
                if (remaining > 0 && (hint - 1) in chapters.indices && selected.add(hint - 1)) remaining -= 1
            }
        }
        return selected.sorted()
    }

    private fun nextIsolatedCheckBatch(): Batch? {
        val positions = LinkedHashSet<Int>()
        badSeedPositionsForIsolatedCheck.forEach { badPos ->
            for (delta in intArrayOf(-2, -1, 1, 2)) {
                val neighbor = badPos + delta
                if (neighbor in chapters.indices && neighbor !in probedPositions) {
                    positions.add(neighbor)
                }
            }
        }
        return toBatch(Phase.ISOLATED_CHECK, positions.take(batchSize))
    }

    private fun nextExponentialBatch(): Batch? {
        val bracket = computeBracket() ?: return null
        val positions = LinkedHashSet<Int>()
        candidateCleanVerifyPending
            .filter { pos -> pos in chapters.indices && pos !in probedPositions }
            .take(2)
            .forEach(positions::add)
        candidateCleanVerifyPending.clear()

        val probePos = (bracket.hi - expStep).coerceAtLeast(0)
        addUnprobedPair(probePos, positions)
        if (positions.isEmpty() && probePos > 0) {
            // Walk further back until an unprobed position is found.
            var nextStep = expStep * 2
            while (nextStep <= chapters.size && positions.isEmpty()) {
                val candidate = (bracket.hi - nextStep).coerceAtLeast(0)
                addUnprobedPair(candidate, positions)
                if (candidate == 0) break
                nextStep *= 2
            }
        }
        if (positions.isEmpty()) {
            return nextBoundaryRefineBatch()
        }
        return toBatch(Phase.EXPONENTIAL_BACKTRACK, positions.take(batchSize))
    }

    private fun nextBinarySearchBatch(): Batch? {
        val bracket = computeBracket() ?: return null
        val lo = bracket.verifiedLo ?: return nextExponentialBatch()
        val hi = bracket.hi
        val span = hi - lo
        if (span <= BINARY_STOP_GAP) return nextBoundaryRefineBatch()

        val positions = LinkedHashSet<Int>()
        if (spansUnverifiedShortcut(lo, hi, bracket.unverifiedCleanCandidate)) {
            val shortcut = requireNotNull(bracket.unverifiedCleanCandidate)
            val verifyPrev = (shortcut - 1).coerceAtLeast(0)
            if (verifyPrev !in probedPositions) positions.add(verifyPrev)
            val shortcutMid = (shortcut + hi) / 2
            if (shortcutMid in (shortcut + 1) until hi && shortcutMid !in probedPositions) {
                positions.add(shortcutMid)
            }
        }
        val mid = (lo + hi) / 2
        if (span >= PAIR_BINARY_THRESHOLD) {
            addUnprobedPair(mid, positions)
        } else if (mid in (lo + 1) until hi && mid !in probedPositions) {
            positions.add(mid)
        }
        if (positions.isEmpty()) {
            // Pick nearest unprobed position inside (lo, hi) near mid.
            val fallback = (1 until span)
                .asSequence()
                .flatMap { delta -> sequenceOf(mid - delta, mid + delta) }
                .firstOrNull { candidate -> candidate in (lo + 1) until hi && candidate !in probedPositions }
            if (fallback != null) {
                positions.add(fallback)
            }
        }
        if (positions.isEmpty()) {
            return nextBoundaryRefineBatch()
        }
        return toBatch(Phase.BINARY_SEARCH, positions.take(batchSize))
    }

    private fun spansUnverifiedShortcut(lo: Int, hi: Int, unverifiedClean: Int?): Boolean {
        return unverifiedClean != null &&
            unverifiedClean > lo &&
            (hi - unverifiedClean) * 2 < (hi - lo)
    }

    private fun nextBoundaryRefineBatch(): Batch? {
        val bracket = computeBracket() ?: return null
        val remaining = unprobedBoundaryGuard(bracket.hi)
        if (remaining.isEmpty()) {
            return if (!gapVerifyCompleted && hasLargeProbedGap(bracket.hi)) {
                nextGapVerifyBatch()
            } else {
                null
            }
        }
        return toBatch(Phase.BOUNDARY_REFINE, remaining.take(batchSize))
    }

    private fun nextGapVerifyBatch(): Batch? {
        val bracket = computeBracket() ?: return null
        val midpoints = largeGapMidpoints(bracket.hi)
        if (midpoints.isEmpty()) return null
        return toBatch(Phase.GAP_VERIFY, midpoints.take(MAX_GAP_VERIFY_PROBES))
    }

    private fun unprobedBoundaryGuard(hi: Int): List<Int> {
        val start = (hi - BOUNDARY_GUARD_BEFORE).coerceAtLeast(0)
        val end = (hi + BOUNDARY_REFINE_AFTER).coerceAtMost(chapters.lastIndex)
        return (start..end).filter { pos -> pos !in probedPositions }
    }

    private fun hasLargeProbedGap(boundaryPos: Int): Boolean {
        return largeGapMidpoints(boundaryPos).isNotEmpty()
    }

    private fun largeGapMidpoints(boundaryPos: Int): List<Int> {
        val tailProbed = probedPositions
            .filter { pos -> pos >= boundaryPos }
            .sorted()
        if (tailProbed.size < 2) return emptyList()
        val gaps = ArrayList<Pair<Int, Int>>()
        for (i in 0 until tailProbed.lastIndex) {
            val left = tailProbed[i]
            val right = tailProbed[i + 1]
            val span = right - left
            if (span > GAP_VERIFY_THRESHOLD) {
                val mid = (left + right) / 2
                if (mid !in probedPositions) {
                    gaps.add(span to mid)
                }
            }
        }
        return gaps
            .sortedByDescending { (span, _) -> span }
            .take(MAX_GAP_VERIFY_PROBES)
            .map { (_, mid) -> mid }
            .sorted()
    }

    private fun addUnprobedPair(anchorPos: Int, out: LinkedHashSet<Int>) {
        if (anchorPos in chapters.indices && anchorPos !in probedPositions) out.add(anchorPos)
        val prevPos = anchorPos - 1
        if (prevPos in chapters.indices && prevPos !in probedPositions) out.add(prevPos)
    }

    private fun toBatch(phase: Phase, positions: List<Int>): Batch? {
        if (positions.isEmpty()) return null
        val targetIndexes = positions
            .sorted()
            .mapNotNull { pos -> chapters.getOrNull(pos)?.index }
            .toCollection(LinkedHashSet())
        return targetIndexes.takeIf { it.isNotEmpty() }?.let { Batch(phase, it) }
    }

    private fun isBadPos(pos: Int): Boolean {
        val mark = marksByPos[pos] ?: return false
        return isBadOrSuspect(mark)
    }

    private fun isNormalPos(pos: Int): Boolean {
        return marksByPos[pos]?.state == V8ChapterMarkState.NORMAL
    }

    private fun isBadOrSuspect(mark: V8ChapterMarkResult): Boolean {
        if (mark.state.isBadForTail) return true
        return mark.state == V8ChapterMarkState.INCONCLUSIVE &&
            mark.reasons.any { reason ->
                reason.contains("status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED}") &&
                    (reason.contains("type=${V8PsbmtType.POSSIBLE_TAIL_CLUSTER}") ||
                        reason.contains("type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT}") ||
                        reason.contains("type=${V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT}"))
            }
    }

    private data class Bracket(
        val verifiedLo: Int?,
        val hi: Int,
        val unverifiedCleanCandidate: Int?
    )

    companion object {
        const val DEFAULT_BATCH_SIZE = 16
        const val DEFAULT_MAX_PROBED_CHAPTERS = 64
        private const val GUARD_HARD_BUFFER = 8
        private const val INITIAL_DENSE_TAIL = 6
        private val INITIAL_SPARSE_TAIL_OFFSETS = intArrayOf(9, 12, 16, 24, 32, 64)
        private const val TAIL_CLEAN_CHECK_COUNT = 4
        private const val MIN_CLEAN_EARLY_STOP_MARKS = 6
        private const val DENSE_TAIL_CHECK_WINDOW = 16
        private const val INITIAL_EXP_STEP = 64
        private const val BINARY_STOP_GAP = 6
        private const val HOLE_SKIP_LOOKBACK_CHAPTERS = 48
        private const val PAIR_BINARY_THRESHOLD = 16
        private const val BOUNDARY_GUARD_BEFORE = 8
        private const val BOUNDARY_REFINE_AFTER = 3
        private const val GAP_VERIFY_THRESHOLD = 48
        private const val MAX_GAP_VERIFY_PROBES = 4
    }
}
