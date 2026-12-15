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
        PATCHY_EXPAND("patchy_expand"),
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
    private val chapterLengthsByPos = HashMap<Int, Int>()
    private val lengthCliffCheckedPositions = HashSet<Int>()
    private val patchyPendingPositions = LinkedHashSet<Int>()
    private var refMedianLength: Int? = null
    private var deepSparseCheckDone = false
    private var patchyBackStep = PATCHY_INITIAL_BACK_STEP
    private var effectiveMaxProbedChapters = maxProbedChapters
    private var maxEmittedPercent = 0
    private var expStep = INITIAL_EXP_STEP
    private var gapVerifyRounds = 0
    private var inconclusiveTailExpanded = false
    private var tailDiscoveryPatchyPending = false
    private var isolatedCleanConfirmed = false
    private var lastBinaryLo: Int? = null
    private var lastBinaryHi: Int? = null
    private var binaryNoProgressRounds = 0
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

    fun recordChapterLengths(lengthsByChapterIndex: Map<Int, Int>, referenceMedianLength: Int? = null) {
        if (referenceMedianLength != null && referenceMedianLength > 0) {
            refMedianLength = referenceMedianLength
        }
        lengthsByChapterIndex.forEach { (chapterIndex, length) ->
            val pos = positionByChapterIndex[chapterIndex] ?: return@forEach
            if (length > 0) chapterLengthsByPos[pos] = length
        }
    }

    fun estimatedProgressPercent(): Int {
        if (chapters.isEmpty()) return 0
        if (currentPhase == Phase.DONE) {
            maxEmittedPercent = 100
            return 100
        }
        if (probedPositions.isEmpty()) return 0
        val rawPct = if (chapters.size < V8ValidationPlanner.SHORT_BOOK_CHAPTER_THRESHOLD) {
            (probedPositions.size * 98 / chapters.size.coerceAtLeast(1)).coerceIn(1, 98)
        } else {
            val denom = maxOf(effectiveMaxProbedChapters, probedPositions.size + 4).coerceAtLeast(1)
            val probeFrac = (probedPositions.size.toDouble() / denom.toDouble()).coerceIn(0.0, 0.96)
            val phaseFloor = when (currentPhase) {
                Phase.TAIL_PROBE -> 12
                Phase.ISOLATED_CHECK -> 28
                Phase.EXPONENTIAL_BACKTRACK -> 44
                Phase.BINARY_SEARCH -> 62
                Phase.BOUNDARY_REFINE -> 78
                Phase.GAP_VERIFY -> 88
                Phase.PATCHY_EXPAND -> 85
                Phase.SHORT_BOOK_SCAN -> 50
                Phase.DONE -> 100
            }
            maxOf(phaseFloor, (probeFrac * 96.0).toInt()).coerceIn(1, 98)
        }
        if (rawPct > maxEmittedPercent) {
            maxEmittedPercent = rawPct
        }
        return maxEmittedPercent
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
            Phase.PATCHY_EXPAND -> nextPatchyExpandBatch()
            Phase.DONE -> null
        }
        if (built == null) {
            currentPhase = Phase.DONE
            return null
        }
        pendingBatch = built
        return built
    }

    fun acceptBatch(
        batchTargets: Set<Int>,
        planningMarks: List<V8ChapterMarkResult>,
        updatedPriorMarks: List<V8ChapterMarkResult> = emptyList()
    ) {
        val current = pendingBatch ?: error("No active batch pending")
        require(batchTargets == current.targetIndexes) {
            "accepted batch targets must match pending batch"
        }
        pendingBatch = null

        batchTargets.forEach { chapterIndex ->
            positionByChapterIndex[chapterIndex]?.let(probedPositions::add)
        }
        updatedPriorMarks.forEach { mark ->
            val pos = positionByChapterIndex[mark.chapterIndex] ?: return@forEach
            if (pos in probedPositions) {
                marksByPos[pos] = mark
            }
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
            gapVerifyRounds += 1
            updateEffectiveBudgetForPatchy()
            val bracket = computeBracket()
            if (bracket != null &&
                gapVerifyRounds < MAX_GAP_VERIFY_ROUNDS &&
                probedPositions.size < effectiveMaxProbedChapters &&
                hasLargeProbedGap(bracket.hi)
            ) {
                currentPhase = Phase.GAP_VERIFY
                return
            }
            transitionAfterTailOrPatchy()
            return
        }
        updateEffectiveBudgetForPatchy()
        if (probedPositions.size >= effectiveMaxProbedChapters) {
            // Still allow one bounded refinement if a clean guard hasn't been filled and hard cap not blown.
            val bracket = computeBracket()
            if (completedPhase != Phase.BOUNDARY_REFINE &&
                bracket != null &&
                probedPositions.size < effectiveMaxProbedChapters + GUARD_HARD_BUFFER &&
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
                if (scheduleLengthCliffPatchyProbeIfAny()) {
                    tailDiscoveryPatchyPending = true
                    currentPhase = Phase.PATCHY_EXPAND
                    return
                }
                earlyStoppedClean = true
                currentPhase = Phase.DONE
                return
            }

            if (!hasBad) {
                if (scheduleLengthCliffPatchyProbeIfAny()) {
                    tailDiscoveryPatchyPending = true
                    currentPhase = Phase.PATCHY_EXPAND
                    return
                }
                if (scheduleInconclusiveTailExpansionIfNeeded()) {
                    tailDiscoveryPatchyPending = true
                    currentPhase = Phase.PATCHY_EXPAND
                    return
                }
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
                        if (delta == 0) {
                            true
                        } else {
                            val neighbor = seed + delta
                            neighbor !in chapters.indices ||
                                isNormalPos(neighbor) ||
                                isTransparentNonStoryPos(neighbor)
                        }
                    }
                } &&
                marksByPos.keys.none { pos -> isBadPos(pos) && pos !in badSeedPositionsForIsolatedCheck }
            if (confirmedIsolated) {
                isolatedCleanConfirmed = true
                if (scheduleDeepSparseProbeIfNeeded(null)) {
                    currentPhase = Phase.PATCHY_EXPAND
                    return
                }
                currentPhase = Phase.DONE
                return
            }
            val stillHasTailCluster = computeBracket() != null
            if (!stillHasTailCluster) {
                transitionAfterTailOrPatchy()
                return
            }
        }

        if (completedPhase == Phase.PATCHY_EXPAND) {
            updateEffectiveBudgetForPatchy()
            if (patchyPendingPositions.isNotEmpty() &&
                probedPositions.size < effectiveMaxProbedChapters + GUARD_HARD_BUFFER
            ) {
                currentPhase = Phase.PATCHY_EXPAND
                return
            }
            val fromTailDiscovery = tailDiscoveryPatchyPending
            tailDiscoveryPatchyPending = false
            if (!fromTailDiscovery || computeBracket() == null) {
                transitionAfterTailOrPatchy()
                return
            }
        }

        val bracket = computeBracket()
        if (bracket == null) {
            binaryNoProgressRounds = 0
            lastBinaryLo = null
            lastBinaryHi = null
            transitionAfterTailOrPatchy()
            return
        }

        if (completedPhase == Phase.BINARY_SEARCH) {
            if (bracket.verifiedLo == lastBinaryLo && bracket.hi == lastBinaryHi) {
                binaryNoProgressRounds += 1
            } else {
                binaryNoProgressRounds = 0
            }
            lastBinaryLo = bracket.verifiedLo
            lastBinaryHi = bracket.hi
        } else {
            binaryNoProgressRounds = 0
            lastBinaryLo = null
            lastBinaryHi = null
        }

        if (completedPhase == Phase.BOUNDARY_REFINE && unprobedBoundaryGuard(bracket.hi).isEmpty()) {
            if (gapVerifyRounds < MAX_GAP_VERIFY_ROUNDS && hasLargeProbedGap(bracket.hi)) {
                currentPhase = Phase.GAP_VERIFY
            } else {
                transitionAfterTailOrPatchy()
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

        if (hi - verifiedLo > BINARY_STOP_GAP &&
            binaryNoProgressRounds < MAX_BINARY_INCONCLUSIVE_STALL_ROUNDS
        ) {
            currentPhase = Phase.BINARY_SEARCH
            return
        }

        val guardRemaining = unprobedBoundaryGuard(hi)
        if (guardRemaining.isNotEmpty() && probedPositions.size < effectiveMaxProbedChapters + GUARD_HARD_BUFFER) {
            currentPhase = Phase.BOUNDARY_REFINE
            return
        }

        if (gapVerifyRounds < MAX_GAP_VERIFY_ROUNDS && hasLargeProbedGap(hi)) {
            currentPhase = Phase.GAP_VERIFY
        } else {
            transitionAfterTailOrPatchy()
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

    private fun isStoryNormalPos(pos: Int): Boolean {
        val mark = marksByPos[pos] ?: return false
        return mark.state == V8ChapterMarkState.NORMAL
    }

    private fun isTransparentNonStoryPos(pos: Int): Boolean {
        val mark = marksByPos[pos] ?: return false
        return mark.state == V8ChapterMarkState.NON_STORY
    }

    private fun hasDisjointEarlierBadBlock(tailBracket: Bracket? = computeBracket()): Boolean {
        val tailBoundary = tailBracket?.verifiedLo ?: return false
        return marksByPos.entries.any { (pos, mark) ->
            pos < tailBoundary && isBadOrSuspect(mark)
        }
    }

    private fun updateEffectiveBudgetForPatchy() {
        val bracket = computeBracket()
        val tailLo = bracket?.verifiedLo
        val hasBadAdjacentNormalAboveTailLo = tailLo != null && marksByPos.any { (pos, mark) ->
            pos > tailLo &&
                mark.state == V8ChapterMarkState.NORMAL &&
                (isBadPos(pos - 1) || isBadPos(pos + 1))
        }
        if (hasDisjointEarlierBadBlock(bracket) || hasBadAdjacentNormalAboveTailLo) {
            effectiveMaxProbedChapters = maxOf(effectiveMaxProbedChapters, maxProbedChapters + PATCHY_EXTRA_BUDGET)
        }
    }

    private fun scheduleInconclusiveTailExpansionIfNeeded(): Boolean {
        if (inconclusiveTailExpanded) return false
        if (earlyStoppedClean || hasAnyBadOrSuspectMark) return false
        val hasInconclusiveTail = marksByPos.values.any { mark -> mark.state == V8ChapterMarkState.INCONCLUSIVE }
        if (!hasInconclusiveTail) return false
        inconclusiveTailExpanded = true
        val remainingBudget = (effectiveMaxProbedChapters - probedPositions.size).coerceAtLeast(0)
        if (remainingBudget == 0) return false
        val additions = LinkedHashSet<Int>()
        for (offset in INCONCLUSIVE_TAIL_EXPAND_OFFSETS) {
            val pos = (chapters.size - offset).coerceIn(0, chapters.lastIndex)
            if (pos !in probedPositions && !isTransparentNonStoryPos(pos)) {
                additions.add(pos)
                if (additions.size >= minOf(PATCHY_MAX_BATCH_SIZE, remainingBudget)) break
            }
        }
        if (additions.isEmpty()) return false
        patchyPendingPositions.addAll(additions)
        return true
    }

    private fun scheduleLengthCliffPatchyProbeIfAny(): Boolean {
        val refLen = refMedianLength ?: return false
        if (refLen < PATCHY_CLIFF_MIN_REF_LEN) return false
        val maxCliffLen = (refLen * PATCHY_CLIFF_RATIO_NUM) / 100
        val cliffPositions = probedPositions
            .filter { pos ->
                pos !in lengthCliffCheckedPositions &&
                    !V8FragmentCoherenceAnalyzer.isPaginatedOrPartTitle(chapters[pos].title) &&
                    (chapterLengthsByPos[pos] ?: Int.MAX_VALUE) in PATCHY_CLIFF_MIN_LEN..maxCliffLen
            }
            .sorted()
        if (cliffPositions.isEmpty()) return false
        lengthCliffCheckedPositions.addAll(cliffPositions)
        val additions = LinkedHashSet<Int>()
        for (cliffPos in cliffPositions) {
            for (delta in intArrayOf(-2, -1, 1, 2)) {
                val cand = cliffPos + delta
                if (cand in chapters.indices && cand !in probedPositions) {
                    additions.add(cand)
                    if (additions.size >= 4) break
                }
            }
            if (additions.size >= 4) break
        }
        if (additions.isEmpty()) return false
        patchyPendingPositions.addAll(additions)
        return true
    }

    private fun scheduleDeepSparseProbeIfNeeded(tailBracket: Bracket?): Boolean {
        if (deepSparseCheckDone) return false
        if (!hasAnyBadOrSuspectMark) return false
        if (probedPositions.size + 3 > effectiveMaxProbedChapters) return false
        deepSparseCheckDone = true
        val cutoff = tailBracket?.verifiedLo ?: chapters.size
        val tailRef = chapters.lastIndex
        val additions = LinkedHashSet<Int>()
        for (offset in PATCHY_DEEP_SPARSE_OFFSETS) {
            val pos = tailRef - offset
            if (pos in chapters.indices &&
                pos < cutoff &&
                pos !in probedPositions &&
                probedPositions.none { existing -> abs(existing - pos) <= 8 }
            ) {
                additions.add(pos)
            }
        }
        if (additions.isEmpty()) return false
        patchyPendingPositions.addAll(additions)
        return true
    }

    private fun scheduleEarlierBlockExpansion(tailBracket: Bracket?): Boolean {
        updateEffectiveBudgetForPatchy()
        val tailLo = tailBracket?.verifiedLo ?: Int.MAX_VALUE
        val allBad = marksByPos.entries
            .filter { (pos, _) -> isBadPos(pos) && !isTransparentNonStoryPos(pos) }
            .map { (pos, _) -> pos }
            .sorted()

        val sortedStoryNormal = marksByPos.entries
            .filter { (_, mark) -> mark.state == V8ChapterMarkState.NORMAL }
            .map { (pos, _) -> pos }
            .sorted()

        val additions = LinkedHashSet<Int>()
        // Group disjoint bad runs (split by any intervening NORMAL mark, or gap > 160 strictly before tailLo)
        val runs = ArrayList<MutableList<Int>>()
        allBad.forEach { badPos ->
            val prevRun = runs.lastOrNull()
            val prevBad = prevRun?.lastOrNull()
            val interveningNormal = prevBad != null && sortedStoryNormal.any { it in (prevBad + 1) until badPos }
            val gapAllowed = prevBad != null && (badPos >= tailLo || badPos - prevBad <= 160)
            if (prevBad != null && !interveningNormal && gapAllowed) {
                prevRun.add(badPos)
            } else {
                runs.add(mutableListOf(badPos))
            }
        }

        // Process most recent runs first; bounded interior runs refine both edges + narrow gaps,
        // while runs at or above tailLo require a multi-chapter clean island so single interior holes do not blow probe budget.
        val hasInternalCleanIslandAboveTailLo = sortedStoryNormal.any { n ->
            n > tailLo && (isNormalPos(n - 1) || isNormalPos(n + 1))
        }
        for (run in runs.asReversed()) {
            val leftBad = run.first()
            val rightBad = run.last()
            val rightNormal = sortedStoryNormal.firstOrNull { it > rightBad }
            if (rightNormal == null && rightBad < chapters.lastIndex) {
                val rightEdgeEnd = minOf(chapters.lastIndex, rightBad + PATCHY_RIGHT_EDGE_LOOKAHEAD)
                var addedRight = 0
                for (p in (rightBad + 1)..rightEdgeEnd) {
                    if (p !in probedPositions && !isTransparentNonStoryPos(p)) {
                        additions.add(p)
                        addedRight += 1
                        if (addedRight >= PATCHY_RIGHT_EDGE_PROBE_CAP) break
                    }
                }
            }
            if (leftBad >= tailLo && (rightNormal == null || !hasInternalCleanIslandAboveTailLo)) continue
            val leftNormal = sortedStoryNormal.lastOrNull { it < leftBad }

            // 1. Expand right edge of bad run toward first NORMAL above rightBad
            if (rightNormal != null) {
                val gap = rightNormal - rightBad
                if (gap > 1) {
                    if (gap <= 6) {
                        for (p in (rightBad + 1) until rightNormal) {
                            if (p !in probedPositions && !isTransparentNonStoryPos(p)) additions.add(p)
                        }
                    } else {
                        nearestUnprobedInOpenRange(rightBad, rightNormal)?.let(additions::add)
                    }
                } else if (rightNormal + 1 < chapters.size) {
                    // Verify clean guard above rightNormal (symmetric 2-chapter right guard)
                    val guardNext = rightNormal + 1
                    if (guardNext !in probedPositions && !isTransparentNonStoryPos(guardNext)) {
                        additions.add(guardNext)
                    }
                }
            }

            // 2. Expand left edge of bad run toward highest NORMAL below leftBad (or backtrack if strictly earlier)
            if (leftNormal != null) {
                if (leftBad - leftNormal > 1) {
                    val gap = leftBad - leftNormal
                    if (gap <= 6) {
                        for (p in (leftNormal + 1) until leftBad) {
                            if (p !in probedPositions && !isTransparentNonStoryPos(p)) additions.add(p)
                        }
                    } else {
                        nearestUnprobedInOpenRange(leftNormal, leftBad)?.let(additions::add)
                    }
                } else if (leftNormal > 0) {
                    // Verify clean guard below leftNormal (at least 2 adjacent NORMALs below boundary)
                    val guardPrev = (leftNormal - 1).coerceAtLeast(0)
                    if (guardPrev !in probedPositions) additions.add(guardPrev)
                }
            } else if (leftBad < tailLo && leftBad > 0) {
                val step = patchyBackStep.coerceAtMost(leftBad)
                var target = (leftBad - step).coerceAtLeast(0)
                while (target in probedPositions && target > 0) {
                    target -= 1
                }
                if (target !in probedPositions) additions.add(target)
                patchyBackStep = (patchyBackStep * 2).coerceAtMost(chapters.size)
            }

            // 3. For bounded interior runs (below a NORMAL mark), fill narrow gaps (2..6) inside short runs
            //    that extrapolateInteriorBadBlocks (< 4 bad anchors) will not fill, and wide interior gaps (> 26).
            if (rightNormal != null) {
                if (run.size in 2..3) {
                    for (k in 0 until run.lastIndex) {
                        val a = run[k]
                        val b = run[k + 1]
                        if (b - a in 2..6) {
                            for (p in (a + 1) until b) {
                                if (p !in probedPositions && !isTransparentNonStoryPos(p)) additions.add(p)
                            }
                        }
                    }
                }
                if (run.size >= 4) {
                    val runSpan = rightBad - leftBad
                    for (k in 0 until run.lastIndex) {
                        val a = run[k]
                        val b = run[k + 1]
                        val gap = b - a
                        if (gap >= HOLLOW_INTERIOR_GAP_MIN && gap * 2 > runSpan) {
                            nearestUnprobedInOpenRange(a, b)?.let(additions::add)
                        }
                    }
                }
                if (rightBad < tailLo && rightBad - leftBad > PATCHY_INTERIOR_GAP_MAX) {
                    for (k in 0 until run.lastIndex) {
                        val a = run[k]
                        val b = run[k + 1]
                        if (b - a > PATCHY_INTERIOR_GAP_MAX) {
                            nearestUnprobedInOpenRange(a, b)?.let(additions::add)
                        }
                    }
                }
            }
        }

        // Disambiguate bad-adjacent isolated NORMALs and bad-bracketed blind spans strictly above tailLo.
        if (tailLo < Int.MAX_VALUE) {
            val normalsAboveTailLo = sortedStoryNormal.filter { it > tailLo }
            for (n in normalsAboveTailLo) {
                val hasBadAdjacent = isBadPos(n - 1) || isBadPos(n + 1)
                val sandwichedByBad = allBad.any { it < n } && allBad.any { it > n }
                if (!isNormalPos(n - 1) && !isNormalPos(n + 1) && (hasBadAdjacent || sandwichedByBad)) {
                    val rightNeighbor = n + 1
                    if (rightNeighbor in chapters.indices &&
                        rightNeighbor !in probedPositions &&
                        !isTransparentNonStoryPos(rightNeighbor)
                    ) {
                        additions.add(rightNeighbor)
                    }
                    val leftNeighbor = n - 1
                    if (leftNeighbor in chapters.indices &&
                        leftNeighbor !in probedPositions &&
                        !isTransparentNonStoryPos(leftNeighbor)
                    ) {
                        additions.add(leftNeighbor)
                    }
                }
            }
            for (k in 0 until normalsAboveTailLo.lastIndex) {
                val n1 = normalsAboveTailLo[k]
                val n2 = normalsAboveTailLo[k + 1]
                val edgeBadAdjacent = isBadPos(n1 - 1) || isBadPos(n1 + 1) || isBadPos(n2 - 1) || isBadPos(n2 + 1)
                val bracketedByBad = allBad.any { it < n1 } && allBad.any { it > n2 }
                if (n2 - n1 > 2 &&
                    (bracketedByBad || edgeBadAdjacent) &&
                    probedPositions.none { pos -> pos in (n1 + 1) until n2 }
                ) {
                    nearestUnprobedInOpenRange(n1, n2)?.let(additions::add)
                }
            }
        }

        // Also refine unprobed narrow gap (2..6) at the start of the final trailing bad cluster if computeBracket
        // skipped past an internal clean guard due to HOLE_SKIP_LOOKBACK_CHAPTERS.
        val highestNormal = sortedStoryNormal.lastOrNull()
        if (highestNormal != null) {
            val firstTrailingBad = marksByPos.entries
                .asSequence()
                .filter { (pos, mark) -> pos > highestNormal && isBadOrSuspect(mark) && mark.state != V8ChapterMarkState.NON_STORY }
                .map { (pos, _) -> pos }
                .minOrNull()
            if (firstTrailingBad != null &&
                firstTrailingBad - highestNormal in 2..6 &&
                probedPositions.size + (firstTrailingBad - highestNormal - 1) <= effectiveMaxProbedChapters
            ) {
                for (p in (highestNormal + 1) until firstTrailingBad) {
                    if (p !in probedPositions && !isTransparentNonStoryPos(p)) additions.add(p)
                }
            }
        }

        if (additions.isEmpty()) return false
        patchyPendingPositions.addAll(additions)
        return true
    }

    private fun transitionAfterTailOrPatchy() {
        updateEffectiveBudgetForPatchy()
        val hardCap = effectiveMaxProbedChapters + GUARD_HARD_BUFFER
        if (probedPositions.size >= hardCap) {
            currentPhase = Phase.DONE
            return
        }
        if (isolatedCleanConfirmed) {
            val foundAdditionalBad = marksByPos.keys.any { pos ->
                isBadPos(pos) && pos !in badSeedPositionsForIsolatedCheck
            }
            if (!foundAdditionalBad) {
                currentPhase = Phase.DONE
                return
            }
            isolatedCleanConfirmed = false
        }
        val bracket = computeBracket()
        if (scheduleEarlierBlockExpansion(bracket)) {
            currentPhase = Phase.PATCHY_EXPAND
            return
        }
        if (scheduleDeepSparseProbeIfNeeded(bracket)) {
            currentPhase = Phase.PATCHY_EXPAND
            return
        }
        currentPhase = Phase.DONE
    }

    private fun nearestUnprobedInOpenRange(leftExclusive: Int, rightExclusive: Int): Int? {
        if (rightExclusive - leftExclusive <= 1) return null
        val mid = (leftExclusive + rightExclusive) / 2
        if (mid !in probedPositions) return mid
        for (delta in 1..((rightExclusive - leftExclusive) / 2)) {
            val rightCand = mid + delta
            if (rightCand < rightExclusive && rightCand !in probedPositions) return rightCand
            val leftCand = mid - delta
            if (leftCand > leftExclusive && leftCand !in probedPositions) return leftCand
        }
        return null
    }

    private fun nextPatchyExpandBatch(): Batch? {
        if (patchyPendingPositions.isEmpty()) return null
        val remainingBudget = (effectiveMaxProbedChapters + GUARD_HARD_BUFFER - probedPositions.size).coerceAtLeast(0)
        if (remainingBudget == 0) {
            patchyPendingPositions.clear()
            return null
        }
        val maxNow = minOf(batchSize, PATCHY_MAX_BATCH_SIZE, remainingBudget)
        val picked = LinkedHashSet<Int>(maxNow)
        val iter = patchyPendingPositions.iterator()
        while (iter.hasNext() && picked.size < maxNow) {
            val pos = iter.next()
            iter.remove()
            if (pos in chapters.indices && pos !in probedPositions) {
                chapters.getOrNull(pos)?.index?.let(picked::add)
            }
        }
        return picked.takeIf { it.isNotEmpty() }?.let { Batch(Phase.PATCHY_EXPAND, it) }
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
        if (span <= BINARY_STOP_GAP || binaryNoProgressRounds >= MAX_BINARY_INCONCLUSIVE_STALL_ROUNDS) {
            return nextBoundaryRefineBatch()
        }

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
        val midLandedOnInconclusive = mid in probedPositions && isNonSuspectInconclusivePos(mid)
        if (!midLandedOnInconclusive) {
            if (span >= PAIR_BINARY_THRESHOLD) {
                addUnprobedPair(mid, positions)
            } else if (mid in (lo + 1) until hi && mid !in probedPositions) {
                positions.add(mid)
            }
        }
        if (positions.isEmpty() || midLandedOnInconclusive) {
            addStridedInteriorProbes(lo, hi, positions)
        }
        if (positions.isEmpty()) {
            return nextBoundaryRefineBatch()
        }
        return toBatch(Phase.BINARY_SEARCH, positions.take(batchSize))
    }

    private fun isNonSuspectInconclusivePos(pos: Int): Boolean {
        val mark = marksByPos[pos] ?: return false
        return mark.state == V8ChapterMarkState.INCONCLUSIVE && !isBadOrSuspect(mark)
    }

    private fun addStridedInteriorProbes(lo: Int, hi: Int, out: LinkedHashSet<Int>) {
        val remainingBudget = (effectiveMaxProbedChapters - probedPositions.size).coerceAtLeast(0)
        val cap = minOf(BINARY_STALL_STRIDE_PROBES, batchSize - out.size, remainingBudget - out.size)
            .coerceAtLeast(0)
        if (cap <= 0) return
        val interiorProbed = LinkedHashSet<Int>().apply {
            probedPositions.filterTo(this) { it in (lo + 1) until hi }
            out.filterTo(this) { it in (lo + 1) until hi }
        }
        val anchors = ArrayList<Int>(interiorProbed.size + 2).apply {
            add(lo)
            addAll(interiorProbed.sorted())
            add(hi)
        }
        val exhaustedGaps = HashSet<Long>()
        repeat(cap) {
            var chosenIdx = -1
            var chosenCandidate: Int? = null
            var bestSpan = 1
            for (i in 0 until anchors.lastIndex) {
                val left = anchors[i]
                val right = anchors[i + 1]
                val span = right - left
                if (span <= bestSpan) continue
                val key = (left.toLong() shl 32) or (right.toLong() and 0xFFFF_FFFFL)
                if (key in exhaustedGaps) continue
                val cand = findNearestUnprobedStoryInOpenRange(
                    lo = left,
                    hi = right,
                    anchor = (left + right) / 2,
                    exclude = out
                )
                if (cand == null) {
                    exhaustedGaps.add(key)
                } else {
                    bestSpan = span
                    chosenIdx = i
                    chosenCandidate = cand
                }
            }
            val candidate = chosenCandidate ?: return
            out.add(candidate)
            anchors.add(chosenIdx + 1, candidate)
        }
    }

    private fun findNearestUnprobedStoryInOpenRange(
        lo: Int,
        hi: Int,
        anchor: Int,
        exclude: Set<Int>
    ): Int? {
        val clamped = anchor.coerceIn(lo + 1, hi - 1)
        if (clamped !in probedPositions && !isTransparentNonStoryPos(clamped) && clamped !in exclude) {
            return clamped
        }
        val maxDelta = maxOf(clamped - (lo + 1), (hi - 1) - clamped)
        for (delta in 1..maxDelta) {
            val left = clamped - delta
            if (left in (lo + 1) until hi &&
                left !in probedPositions &&
                !isTransparentNonStoryPos(left) &&
                left !in exclude
            ) {
                return left
            }
            val right = clamped + delta
            if (right in (lo + 1) until hi &&
                right !in probedPositions &&
                !isTransparentNonStoryPos(right) &&
                right !in exclude
            ) {
                return right
            }
        }
        return null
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
            return if (gapVerifyRounds < MAX_GAP_VERIFY_ROUNDS && hasLargeProbedGap(bracket.hi)) {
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
        private const val MAX_GAP_VERIFY_ROUNDS = 2
        private const val BINARY_STALL_STRIDE_PROBES = 4
        private const val MAX_BINARY_INCONCLUSIVE_STALL_ROUNDS = 3
        private val INCONCLUSIVE_TAIL_EXPAND_OFFSETS = intArrayOf(7, 8, 10, 11, 14, 18, 20, 40)
        private const val PATCHY_RIGHT_EDGE_LOOKAHEAD = 4
        private const val PATCHY_RIGHT_EDGE_PROBE_CAP = 4
        private const val PATCHY_EXTRA_BUDGET = 24
        private const val PATCHY_CLIFF_MIN_REF_LEN = 2_400
        private const val PATCHY_CLIFF_RATIO_NUM = 55
        private const val PATCHY_CLIFF_MIN_LEN = 600
        private val PATCHY_DEEP_SPARSE_OFFSETS = intArrayOf(96, 144, 208)
        private const val PATCHY_INITIAL_BACK_STEP = 32
        private const val PATCHY_INTERIOR_GAP_MAX = 26
        private const val HOLLOW_INTERIOR_GAP_MIN = 8
        private const val PATCHY_MAX_BATCH_SIZE = 8
    }
}
