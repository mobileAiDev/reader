package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.catalog.ChapterNormalizer
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityType
import kotlin.math.max
import kotlin.math.min

/** Lightweight catalog entry descriptor consumed by [V9DynamicProbePlanner]. */
data class V9ChapterDescriptor(
    val position: Int,
    val chapterIndex: Int,
    val title: String
)

/** Logical execution stage of a [V9ProbeWindow]. */
enum class V9ProbeStage {
    BASELINE,
    ROUND1_TITLE_ANOMALY,
    ROUND1_FOCUS,
    ROUND1_MID,
    ROUND1_MID_TAIL,
    ROUND1_TAIL_DENSE,
    ROUND2_TAIL_EXTEND,
    EXPAND_TAIL_CUSHION,
    EXPAND_BACK_JUMP,
    EXPAND_BINARY_SEARCH,
    EXPAND_LOCAL_SWEEP,
    EXPAND_TAIL_GAP_SWEEP,
    EXPAND_INTERIOR_LEFT,
    EXPAND_INTERIOR_RIGHT
}

/** Dynamic expansion strategy activated after an alarm is observed. */
enum class V9ProbeStrategy {
    INTERIOR_TAIL_ROT,
    THROUGH_TAIL_ROT,
    INTERIOR_SANDWICH
}

/** Configuration parameters for [V9DynamicProbePlanner]. */
data class V9DynamicProbeConfig(
    val shortBookThreshold: Int = DEFAULT_SHORT_BOOK_THRESHOLD,
    val baselineMaxAnchors: Int = 8,
    val focusForwardCount: Int = 3,
    val tailDenseSize: Int = 24,
    val round2TailExtendSize: Int = 24,
    val tailCushionSize: Int = 8,
    val binarySearchStopSpan: Int = 16,
    val interiorCleanStopRun: Int = 4,
    val interiorExpandInitialStep: Int = 8,
    val interiorExpandFollowupStep: Int = 16,
    val interiorExpandMaxPerSide: Int = 32,
    val maxTitleAnomalyWindows: Int = 2,
    val maxEvaluatedChapters: Int = 240,
    val tailRotSweepWindow: Int = 160,
    val maxBracketExtrapolationGap: Int = 120,
    val backJumpInitialStep: Int = 80,
    val backJumpMaxStep: Int = 640
) {
    init {
        require(shortBookThreshold >= 1) { "shortBookThreshold must be >= 1" }
        require(baselineMaxAnchors >= 2) { "baselineMaxAnchors must be >= 2" }
        require(tailDenseSize >= 2) { "tailDenseSize must be >= 2" }
        require(round2TailExtendSize >= 0) { "round2TailExtendSize must be >= 0" }
        require(tailCushionSize >= 1) { "tailCushionSize must be >= 1" }
        require(binarySearchStopSpan >= 2) { "binarySearchStopSpan must be >= 2" }
        require(interiorCleanStopRun >= 1) { "interiorCleanStopRun must be >= 1" }
        require(maxEvaluatedChapters >= 16) { "maxEvaluatedChapters must be >= 16" }
        require(tailRotSweepWindow >= 0) { "tailRotSweepWindow must be >= 0" }
        require(maxBracketExtrapolationGap >= 0) { "maxBracketExtrapolationGap must be >= 0" }
        require(backJumpInitialStep >= 1) { "backJumpInitialStep must be >= 1" }
        require(backJumpMaxStep >= backJumpInitialStep) { "backJumpMaxStep must be >= backJumpInitialStep" }
    }

    companion object {
        const val DEFAULT_SHORT_BOOK_THRESHOLD = 80
    }
}

/** A single probe execution unit containing an optional non-markable `prevTail` context chapter. */
data class V9ProbeWindow(
    val stage: V9ProbeStage,
    val contextPosition: Int?,
    val markablePositions: List<Int>,
    val isBaseline: Boolean = false
) {
    /** All chapter positions that must be present on disk before executing this window. */
    val allRequiredPositions: List<Int> = buildList(markablePositions.size + 1) {
        if (contextPosition != null && contextPosition !in markablePositions) {
            add(contextPosition)
        }
        markablePositions.forEach { pos ->
            if (pos !in this) add(pos)
        }
    }
}

/** Final planning summary emitted after [V9DynamicProbePlanner.nextWindows] returns empty. */
data class V9ProbeSummary(
    val evaluatedChapterCount: Int,
    val earlyStoppedHealthy: Boolean,
    val strategiesTriggered: Set<V9ProbeStrategy>,
    val verifiedNormalPositions: Set<Int>,
    val verifiedBadPositions: Set<Int>,
    val extrapolatedBadPositions: Set<Int>,
    val firstBadPosition: Int?,
    val maxEvaluatedCapHit: Boolean
)

/**
 * Pure-Kotlin adaptive long-book probe planner for the V9 cognitive wrong-chapter engine.
 *
 * Books shorter than [V9DynamicProbeConfig.shortBookThreshold] bypass probing and keep full
 * sequential scanning. For long books, it executes:
 * - Phase 0: Safe-zone baseline anchors (`<= 8` chapters) to build an immutable clean snapshot.
 * - Round 1: Optional title anomalies, focus window, mid sentinel, mid-tail outposts, and dense tail.
 * - Round 2 (only if Round 1 is clean): Extends dense tail check backwards and early-stops healthy.
 * - Targeted expansion (A: interior tail rot + cushion, B: through-tail back-jump -> binary search
 *   -> local sequential sweep, C: interior sandwich bidirectional expand stopping at 4 clean chapters).
 */
class V9DynamicProbePlanner(
    private val chapters: List<V9ChapterDescriptor>,
    private val focusPosition: Int? = null,
    private val config: V9DynamicProbeConfig = V9DynamicProbeConfig(),
    private val normalizer: ChapterNormalizer = ChapterNormalizer()
) {
    private enum class OutcomeKind {
        NORMAL,
        HARD_BAD,
        SOFT_SUSPICIOUS,
        NEUTRAL
    }

    private val total = chapters.size
    private val validFocusPos = focusPosition?.takeIf { it in chapters.indices }

    private val baselinePositions: List<Int>
    private val safeZoneEnd: Int
    private val tailDenseStart: Int
    private val round1Plan: List<V9ProbeWindow>
    private val round2Plan: List<V9ProbeWindow>

    private val outcomes = HashMap<Int, OutcomeKind>()
    private val recordedMarkStates = HashMap<Int, V8ChapterMarkState>()
    private val unavailablePositions = HashSet<Int>()
    private val seenPositions = LinkedHashSet<Int>()
    private val triggeredStrategies = LinkedHashSet<V9ProbeStrategy>()

    private var baselineDispatched = false
    private var round1Dispatched = false
    private var round2Dispatched = false
    private var done = false
    private var capHit = false

    // Strategy A state (interior tail rot cushion + honest tail-gap sweep).
    private var tailCushionDispatched = false
    private var tailCushionDone = false
    private var tailCushionStartPos = 0
    private var tailCushionEndExclusive = 0
    private var tailGapSweepActive = false
    private var tailGapSweepDone = false

    // Strategy B state (through-tail back-jump + binary search + local sweep).
    private var tailThroughActive = false
    private var tailRotKnownBadPos: Int? = null
    private var tailRotKnownCleanPos: Int? = null
    private var backJumpStep = config.backJumpInitialStep
    private var localSweepDone = false
    private var activeBackJumpRange: Pair<Int, Int>? = null
    private var activeBinaryRange: Pair<Int, Int>? = null
    private var activeLocalSweepRange: IntRange? = null

    // Strategy C state (interior sandwich bidirectional expansion).
    private var sandwichActive = false
    private var sandwichAnchorLeft = -1
    private var sandwichAnchorRight = -1
    private var sandwichExpandedLeft = 0
    private var sandwichExpandedRight = 0
    private var sandwichLeftSteps = 0
    private var sandwichRightSteps = 0
    private var sandwichLeftCursor = -1
    private var sandwichRightCursor = -1
    private var sandwichLeftDone = false
    private var sandwichRightDone = false

    init {
        val (anchors, safeEnd) = computeBaselineAnchors()
        baselinePositions = anchors
        safeZoneEnd = safeEnd
        tailDenseStart = max(0, total - config.tailDenseSize)
        round1Plan = buildRound1Windows()
        round2Plan = buildRound2Windows()
    }

    /** Returns true when this book meets the threshold for dynamic probing. */
    fun shouldUseDynamicProbe(): Boolean = shouldUseDynamicProbe(total, config.shortBookThreshold)

    /** Returns the Phase 0 baseline anchor window. */
    fun baselineWindow(): V9ProbeWindow = V9ProbeWindow(
        stage = V9ProbeStage.BASELINE,
        contextPosition = null,
        markablePositions = baselinePositions,
        isBaseline = true
    )

    /** Returns all unique positions needed on disk before Phase 0 + Round 1 can execute offline. */
    fun initialP1RequiredPositions(): List<Int> {
        if (!shouldUseDynamicProbe()) {
            return chapters.indices.toList()
        }
        val required = LinkedHashSet<Int>()
        baselinePositions.forEach { required.add(it) }
        round1Plan.forEach { window ->
            window.allRequiredPositions.forEach { required.add(it) }
        }
        return required.toList()
    }

    /**
     * Returns the full offline marking bootstrap set with headroom (`豁余`):
     * active focus window, baseline anchors + backup safe-zone headroom, Round 1 radar windows,
     * active focus neighborhood headroom, Round 2 tail extend headroom, and tail cushion headroom.
     */
    fun initialP1RequiredPositionsWithHeadroom(
        focusWindowPositions: Collection<Int> = emptyList()
    ): List<Int> {
        if (!shouldUseDynamicProbe()) {
            return chapters.indices.toList()
        }
        val required = LinkedHashSet<Int>()
        focusWindowPositions.forEach { pos ->
            if (pos in chapters.indices) required.add(pos)
        }
        // Baseline anchors + up to 2 backup safe-zone anchors as headroom.
        baselinePositions.forEach { required.add(it) }
        val baselineSet = baselinePositions.toHashSet()
        var backupAdded = 0
        for (pos in baselinePositions) {
            val backupPos = pos + 1
            if (backupPos in 0..safeZoneEnd && backupPos in chapters.indices && backupPos !in baselineSet) {
                required.add(backupPos)
                backupAdded += 1
                if (backupAdded >= BASELINE_HEADROOM_BACKUP_ANCHORS) break
            }
        }
        // Round 1 radar windows.
        round1Plan.forEach { window ->
            window.allRequiredPositions.forEach { pos ->
                if (pos in chapters.indices) required.add(pos)
            }
        }
        // Active focus neighborhood headroom.
        if (validFocusPos != null) {
            val start = max(0, validFocusPos - 2)
            val end = min(total - 1, validFocusPos + config.focusForwardCount + 1)
            for (pos in start..end) {
                required.add(pos)
            }
        }
        // Round 2 tail extension headroom.
        round2Plan.forEach { window ->
            window.allRequiredPositions.forEach { pos ->
                if (pos in chapters.indices) required.add(pos)
            }
        }
        // Tail cushion headroom strictly left of Round 2 / Round 1 tail edge (plus 1 prevTail context).
        val tailLeft = min(tailDenseStart, max(0, tailDenseStart - config.round2TailExtendSize))
        val cushionStart = max(0, tailLeft - config.tailCushionSize)
        val cushionWithCtxStart = (cushionStart - 1).coerceAtLeast(0)
        for (pos in cushionWithCtxStart until tailLeft) {
            if (pos in chapters.indices) required.add(pos)
        }
        return required.toList()
    }

    /** Records the validation outcome for a single chapter position (baseline or markable). */
    fun recordOutcome(
        position: Int,
        markState: V8ChapterMarkState,
        branchState: V9BranchState? = null,
        qualityType: V8ChapterQualityType? = null
    ) {
        if (position !in chapters.indices) return
        seenPositions.add(position)
        recordedMarkStates[position] = markState
        outcomes[position] = classifyOutcome(markState, branchState, qualityType)
    }

    /** Records that a position could not be read/downloaded so it is not retried or billed to the cap. */
    fun markUnavailable(position: Int) {
        if (position in chapters.indices) {
            unavailablePositions.add(position)
        }
    }

    /** Records that a non-markable context chapter position was actually read and consumed during inference. */
    fun recordContextPosition(position: Int) {
        if (position in chapters.indices) {
            seenPositions.add(position)
        }
    }

    private fun refreshWindowContexts(windows: List<V9ProbeWindow>): List<V9ProbeWindow> {
        return windows.mapNotNull { window ->
            if (window.isBaseline) return@mapNotNull window
            val markable = window.markablePositions.filter { it !in outcomes && it !in unavailablePositions }
            if (markable.isEmpty()) return@mapNotNull null
            val ctx = usableContextBefore(markable.first(), requireNonAlarm = true)
            window.copy(contextPosition = ctx, markablePositions = markable)
        }
    }

    /**
     * Returns the next batch of windows to evaluate, or an empty list when probing is complete.
     * Callers should evaluate each returned window, invoke [recordOutcome] for its markable
     * positions, and loop until this method returns empty.
     */
    fun nextWindows(): List<V9ProbeWindow> {
        if (done || !shouldUseDynamicProbe()) return emptyList()
        if (total == 0) {
            done = true
            return emptyList()
        }

        if (!baselineDispatched) {
            baselineDispatched = true
            return listOf(baselineWindow())
        }

        if (!round1Dispatched) {
            round1Dispatched = true
            val capped = capWindows(refreshWindowContexts(round1Plan))
            if (capped.isNotEmpty()) return capped
        }

        if (tailThroughActive) {
            val next = nextThroughTailWindows()
            if (next.isNotEmpty()) {
                val capped = capWindows(next)
                if (capped.isNotEmpty()) return capped
                done = true
                return emptyList()
            }
            val gapNext = nextTailGapSweepWindows()
            if (gapNext.isNotEmpty()) {
                val capped = capWindows(gapNext)
                if (capped.isNotEmpty()) return capped
            }
            done = true
            return emptyList()
        }

        if (tailGapSweepActive) {
            val gapNext = nextTailGapSweepWindows()
            if (gapNext.isNotEmpty()) {
                val capped = capWindows(gapNext)
                if (capped.isNotEmpty()) return capped
            }
            done = true
            return emptyList()
        }

        if (tailCushionDispatched && !tailCushionDone) {
            tailCushionDone = true
            val cushionAlarms = (tailCushionStartPos until tailCushionEndExclusive).filter { isAlarmPosition(it) }
            if (cushionAlarms.isNotEmpty()) {
                activateThroughTailRot(cushionAlarms.min())
                val next = nextThroughTailWindows()
                if (next.isNotEmpty()) {
                    val capped = capWindows(next)
                    if (capped.isNotEmpty()) return capped
                    done = true
                    return emptyList()
                }
            }
            val gapNext = nextTailGapSweepWindows()
            if (gapNext.isNotEmpty()) {
                val capped = capWindows(gapNext)
                if (capped.isNotEmpty()) return capped
            }
            done = true
            return emptyList()
        }

        if (sandwichActive) {
            val next = nextSandwichWindows()
            val capped = capWindows(next)
            if (capped.isNotEmpty()) return capped
            done = true
            return emptyList()
        }

        // Inspect Round 1 (and Round 2 if dispatched) results for confirmed alarms.
        val tailAlarmPositions = (tailDenseStart until total).filter { isAlarmPosition(it) }
        val round2ExtendStart = max(0, tailDenseStart - config.round2TailExtendSize)
        val round2TailAlarms = if (round2Dispatched) {
            (round2ExtendStart until tailDenseStart).filter { isAlarmPosition(it) }
        } else {
            emptyList()
        }
        val combinedTailAlarms = (tailAlarmPositions + round2TailAlarms).distinct().sorted()

        val allAlarms = chapters.indices.filter { isAlarmPosition(it) }
        val interiorAlarms = allAlarms.filter { pos ->
            pos < (if (round2Dispatched) round2ExtendStart else tailDenseStart) &&
                pos !in baselinePositions
        }

        if (combinedTailAlarms.isNotEmpty()) {
            val earliestTailAlarm = combinedTailAlarms.first()
            val tailWindowLeftEdge = if (round2Dispatched && round2TailAlarms.isNotEmpty()) {
                round2ExtendStart
            } else {
                tailDenseStart
            }
            val leftEdgeIsAlarm = isAlarmPosition(tailWindowLeftEdge)
            val outpostAlarms = interiorAlarms.filter { it >= max(0, total - 220) }

            if (leftEdgeIsAlarm || outpostAlarms.isNotEmpty()) {
                val seedBad = (outpostAlarms + earliestTailAlarm).min()
                activateThroughTailRot(seedBad)
                val next = nextThroughTailWindows()
                if (next.isNotEmpty()) {
                    val capped = capWindows(next)
                    if (capped.isNotEmpty()) return capped
                    done = true
                    return emptyList()
                }
                val gapNext = nextTailGapSweepWindows()
                if (gapNext.isNotEmpty()) {
                    val capped = capWindows(gapNext)
                    if (capped.isNotEmpty()) return capped
                }
                done = true
                return emptyList()
            }

            // Strategy A: interior tail rot — inspect a short cushion strictly left of the active tail edge.
            triggeredStrategies.add(V9ProbeStrategy.INTERIOR_TAIL_ROT)
            tailCushionDispatched = true
            tailCushionEndExclusive = tailWindowLeftEdge
            tailCushionStartPos = max(0, tailWindowLeftEdge - config.tailCushionSize)
            val cushionPositions = (tailCushionStartPos until tailCushionEndExclusive)
                .filter { it !in outcomes && it !in unavailablePositions }
            if (cushionPositions.isEmpty()) {
                tailCushionDone = true
                val gapNext = nextTailGapSweepWindows()
                if (gapNext.isNotEmpty()) {
                    val capped = capWindows(gapNext)
                    if (capped.isNotEmpty()) return capped
                }
                done = true
                return emptyList()
            }
            val cushionCtx = usableContextBefore(cushionPositions.first(), requireNonAlarm = true)
            val window = V9ProbeWindow(
                stage = V9ProbeStage.EXPAND_TAIL_CUSHION,
                contextPosition = cushionCtx,
                markablePositions = cushionPositions
            )
            val capped = capWindows(listOf(window))
            if (capped.isNotEmpty()) return capped
            done = true
            return emptyList()
        }

        if (interiorAlarms.isNotEmpty()) {
            // Strategy C: tail is clean, expand bidirectionally around the interior alarm cluster.
            activateSandwich(interiorAlarms)
            val next = nextSandwichWindows()
            val capped = capWindows(next)
            if (capped.isNotEmpty()) return capped
            done = true
            return emptyList()
        }

        if (!round2Dispatched && round2Plan.isNotEmpty()) {
            round2Dispatched = true
            val capped = capWindows(refreshWindowContexts(round2Plan))
            if (capped.isNotEmpty()) return capped
        }

        done = true
        return emptyList()
    }

    /** Produces the final summary strictly from actually evaluated chapters (never extrapolating unprobed gaps). */
    fun buildSummary(): V9ProbeSummary {
        val verifiedNormal = LinkedHashSet<Int>()
        val verifiedBad = LinkedHashSet<Int>()
        for (pos in 0 until total) {
            when {
                outcomes[pos] == OutcomeKind.NORMAL -> verifiedNormal.add(pos)
                outcomes[pos] == OutcomeKind.HARD_BAD -> verifiedBad.add(pos)
            }
        }

        // Unverified bracket extrapolation is disabled: on real devices it produced ~95% of all FPs
        // (e.g. turning VIP previews and legitimate late arcs into hundreds of WRONG badges).
        val extrapolatedBad = emptySet<Int>()
        val earlyStoppedHealthy = triggeredStrategies.isEmpty() && verifiedBad.isEmpty()
        return V9ProbeSummary(
            evaluatedChapterCount = seenPositions.size,
            earlyStoppedHealthy = earlyStoppedHealthy,
            strategiesTriggered = triggeredStrategies.toSet(),
            verifiedNormalPositions = verifiedNormal,
            verifiedBadPositions = verifiedBad,
            extrapolatedBadPositions = extrapolatedBad,
            firstBadPosition = verifiedBad.minOrNull(),
            maxEvaluatedCapHit = capHit
        )
    }

    private fun activateThroughTailRot(seedBadPos: Int) {
        tailThroughActive = true
        triggeredStrategies.add(V9ProbeStrategy.THROUGH_TAIL_ROT)
        tailRotKnownBadPos = min(tailRotKnownBadPos ?: seedBadPos, seedBadPos)
        // Pick the closest verified NORMAL strictly before seedBadPos as initial clean bound if present.
        val priorNormal = outcomes.entries
            .filter { (pos, kind) -> pos < seedBadPos && kind == OutcomeKind.NORMAL }
            .maxByOrNull { it.key }
            ?.key
        if (priorNormal != null && (tailRotKnownCleanPos == null || priorNormal > tailRotKnownCleanPos!!)) {
            tailRotKnownCleanPos = priorNormal
        }
    }

    private fun nextThroughTailWindows(): List<V9ProbeWindow> {
        // Absorb results from the previous step if any.
        activeBackJumpRange?.let { (start, end) ->
            activeBackJumpRange = null
            val range = start..end
            val jumpAlarms = range.filter { isAlarmPosition(it) }
            val evaluated = range.filter { it in outcomes }
            val allClean = evaluated.isNotEmpty() && evaluated.all { outcomes[it] == OutcomeKind.NORMAL }
            if (jumpAlarms.isNotEmpty()) {
                val earliest = jumpAlarms.min()
                tailRotKnownBadPos = min(tailRotKnownBadPos ?: earliest, earliest)
            } else if (allClean) {
                val cleanRight = evaluated.max()
                tailRotKnownCleanPos = max(tailRotKnownCleanPos ?: cleanRight, cleanRight)
            }
        }
        activeBinaryRange?.let { (start, end) ->
            activeBinaryRange = null
            val range = start..end
            val alarms = range.filter { isAlarmPosition(it) }
            val evaluated = range.filter { it in outcomes }
            val allClean = evaluated.isNotEmpty() && evaluated.all { outcomes[it] == OutcomeKind.NORMAL }
            if (alarms.isNotEmpty()) {
                val earliest = alarms.min()
                tailRotKnownBadPos = min(tailRotKnownBadPos ?: earliest, earliest)
            } else if (allClean) {
                val cleanRight = evaluated.max()
                tailRotKnownCleanPos = max(tailRotKnownCleanPos ?: cleanRight, cleanRight)
            }
        }
        activeLocalSweepRange?.let { _ ->
            activeLocalSweepRange = null
            localSweepDone = true
        }

        if (localSweepDone) return emptyList()

        val badPos = tailRotKnownBadPos ?: return emptyList()
        val cleanPos = tailRotKnownCleanPos

        // Tighten known bracket if any newly discovered verified NORMAL lies inside [cleanPos, badPos).
        val closerNormal = outcomes.entries
            .filter { (pos, kind) -> pos < badPos && kind == OutcomeKind.NORMAL }
            .maxByOrNull { it.key }
            ?.key
        if (closerNormal != null && (cleanPos == null || closerNormal > cleanPos)) {
            tailRotKnownCleanPos = closerNormal
        }
        val effectiveClean = tailRotKnownCleanPos

        // Phase B1: Exponential back-jump until we have a clean lower bound, or we hit index 0.
        val hasBracket = effectiveClean != null &&
            (badPos - effectiveClean) <= (config.backJumpMaxStep * 2)
        // Always jump if cleanPos is too far away (e.g. only safe-zone baseline exists at 750 while badPos=1320).
        val needBackJump = effectiveClean == null ||
            (badPos - effectiveClean > config.backJumpInitialStep * 2 &&
                backJumpStep <= config.backJumpMaxStep &&
                shouldContinueBackJump(effectiveClean, badPos))

        if (needBackJump && badPos > 0) {
            val target = max(0, badPos - backJumpStep)
            if (effectiveClean != null && target <= effectiveClean) {
                // Next jump crosses the known clean bound — switch straight to binary search.
                backJumpStep = config.backJumpMaxStep + 1
            } else {
                val markable = (target..min(total - 1, target + 1))
                    .filter { it !in outcomes && it !in unavailablePositions }
                backJumpStep = min(backJumpStep * 2, config.backJumpMaxStep + 1)
                if (markable.isNotEmpty()) {
                    val ctx = usableContextBefore(markable.first(), requireNonAlarm = true)
                    activeBackJumpRange = markable.first() to markable.last()
                    return listOf(
                        V9ProbeWindow(
                            stage = V9ProbeStage.EXPAND_BACK_JUMP,
                            contextPosition = ctx,
                            markablePositions = markable
                        )
                    )
                }
            }
        }

        val finalClean = tailRotKnownCleanPos
        val finalBad = tailRotKnownBadPos ?: return emptyList()

        // If back-jump hit 0 without finding any clean chapter, sweep a bounded prefix near 0.
        if (finalClean == null) {
            val sweepEnd = min(finalBad - 1, config.binarySearchStopSpan - 1)
            val sweepPositions = (0..max(0, sweepEnd))
                .filter { it !in outcomes && it !in unavailablePositions }
            if (sweepPositions.isEmpty()) {
                localSweepDone = true
                return emptyList()
            }
            activeLocalSweepRange = sweepPositions.first()..sweepPositions.last()
            return listOf(
                V9ProbeWindow(
                    stage = V9ProbeStage.EXPAND_LOCAL_SWEEP,
                    contextPosition = null,
                    markablePositions = sweepPositions
                )
            )
        }

        // Phase B2: Binary search until (finalBad - finalClean) <= binarySearchStopSpan.
        val span = finalBad - finalClean
        if (span > config.binarySearchStopSpan) {
            val mid = finalClean + (span / 2)
            val rawMid = listOf(mid, mid + 1).filter {
                it in (finalClean + 1) until finalBad && it !in outcomes && it !in unavailablePositions
            }
            if (rawMid.isNotEmpty()) {
                val ctx = usableContextBefore(rawMid.first(), requireNonAlarm = true)
                activeBinaryRange = rawMid.first() to rawMid.last()
                return listOf(
                    V9ProbeWindow(
                        stage = V9ProbeStage.EXPAND_BINARY_SEARCH,
                        contextPosition = ctx,
                        markablePositions = rawMid
                    )
                )
            }
        }

        // Phase B3: Local sequential sweep across the narrow bracket (finalClean + 1 .. finalBad - 1).
        val sweepPositions = ((finalClean + 1) until finalBad)
            .filter { it !in outcomes && it !in unavailablePositions }
        if (sweepPositions.isEmpty()) {
            localSweepDone = true
            return emptyList()
        }
        val sweepCtx = usableContextBefore(sweepPositions.first(), requireNonAlarm = true)
        activeLocalSweepRange = sweepPositions.first()..sweepPositions.last()
        return listOf(
            V9ProbeWindow(
                stage = V9ProbeStage.EXPAND_LOCAL_SWEEP,
                contextPosition = sweepCtx,
                markablePositions = sweepPositions
            )
        )
    }

    private fun nextTailGapSweepWindows(): List<V9ProbeWindow> {
        // Without blind extrapolation, once tail rot is confirmed we honestly evaluate unprobed holes
        // inside the tail-rot window (prioritizing the last tailRotSweepWindow chapters first) so
        // consecutive wrong clusters have no unprobed gaps and scattered tail rot is caught.
        if (tailGapSweepDone || config.tailRotSweepWindow <= 0) return emptyList()
        tailGapSweepActive = true
        val tailStart = max(0, total - config.tailRotSweepWindow)
        var chunk = firstContiguousUnprobedChunk(tailStart until total, maxChunkSize = 32)
        if (chunk.isEmpty() && tailThroughActive) {
            val bracketStart = (tailRotKnownCleanPos ?: -1) + 1
            if (bracketStart in 0 until tailStart) {
                chunk = firstContiguousUnprobedChunk(bracketStart until tailStart, maxChunkSize = 32)
            }
        }
        if (chunk.isEmpty()) {
            tailGapSweepDone = true
            return emptyList()
        }
        val ctx = usableContextBefore(chunk.first(), requireNonAlarm = true)
        return listOf(
            V9ProbeWindow(
                stage = V9ProbeStage.EXPAND_TAIL_GAP_SWEEP,
                contextPosition = ctx,
                markablePositions = chunk
            )
        )
    }

    private fun firstContiguousUnprobedChunk(range: IntRange, maxChunkSize: Int): List<Int> {
        val chunk = ArrayList<Int>(maxChunkSize)
        var prev = -1
        for (pos in range) {
            if (pos in outcomes || pos in unavailablePositions) {
                if (chunk.isNotEmpty()) break
                continue
            }
            if (chunk.isNotEmpty() && pos != prev + 1) break
            chunk.add(pos)
            prev = pos
            if (chunk.size >= maxChunkSize) break
        }
        return chunk
    }

    private fun shouldContinueBackJump(cleanPos: Int, badPos: Int): Boolean {
        // Keep jumping back only if the jump target still lands strictly above the known clean bound
        // and we haven't already narrowed into binary-search territory via a non-baseline clean anchor.
        val target = badPos - backJumpStep
        return target > cleanPos && (cleanPos in baselinePositions || backJumpStep <= config.backJumpInitialStep * 2)
    }

    private fun activateSandwich(interiorAlarms: List<Int>) {
        sandwichActive = true
        triggeredStrategies.add(V9ProbeStrategy.INTERIOR_SANDWICH)
        sandwichAnchorLeft = interiorAlarms.first()
        sandwichAnchorRight = interiorAlarms.last()
        sandwichLeftCursor = sandwichAnchorLeft - 1
        sandwichRightCursor = sandwichAnchorRight + 1
    }

    private fun nextSandwichWindows(): List<V9ProbeWindow> {
        updateSandwichSideCompletion()
        val windows = ArrayList<V9ProbeWindow>(2)

        if (!sandwichLeftDone) {
            val step = if (sandwichLeftSteps == 0) {
                config.interiorExpandInitialStep
            } else {
                config.interiorExpandFollowupStep
            }
            val remainingBudget = config.interiorExpandMaxPerSide - sandwichExpandedLeft
            val actualStep = min(step, remainingBudget)
            if (actualStep <= 0 || sandwichLeftCursor < 0) {
                sandwichLeftDone = true
            } else {
                val start = max(0, sandwichLeftCursor - actualStep + 1)
                val end = sandwichLeftCursor
                val positions = (start..end).filter { it !in outcomes && it !in unavailablePositions }
                sandwichLeftCursor = start - 1
                sandwichLeftSteps += 1
                sandwichExpandedLeft += (end - start + 1)
                if (positions.isNotEmpty()) {
                    val ctx = usableContextBefore(positions.first(), requireNonAlarm = true)
                    windows.add(
                        V9ProbeWindow(
                            stage = V9ProbeStage.EXPAND_INTERIOR_LEFT,
                            contextPosition = ctx,
                            markablePositions = positions
                        )
                    )
                } else {
                    sandwichLeftDone = true
                }
            }
        }

        if (!sandwichRightDone) {
            val step = if (sandwichRightSteps == 0) {
                config.interiorExpandInitialStep
            } else {
                config.interiorExpandFollowupStep
            }
            val remainingBudget = config.interiorExpandMaxPerSide - sandwichExpandedRight
            val actualStep = min(step, remainingBudget)
            if (actualStep <= 0 || sandwichRightCursor >= total) {
                sandwichRightDone = true
            } else {
                val start = sandwichRightCursor
                val end = min(total - 1, sandwichRightCursor + actualStep - 1)
                val positions = (start..end).filter { it !in outcomes && it !in unavailablePositions }
                sandwichRightCursor = end + 1
                sandwichRightSteps += 1
                sandwichExpandedRight += (end - start + 1)
                if (positions.isNotEmpty()) {
                    // Never pass a known bad or ordinal-discontinuous chapter as prevTail.
                    val ctx = usableContextBefore(positions.first(), requireNonAlarm = true)
                    windows.add(
                        V9ProbeWindow(
                            stage = V9ProbeStage.EXPAND_INTERIOR_RIGHT,
                            contextPosition = ctx,
                            markablePositions = positions
                        )
                    )
                } else {
                    sandwichRightDone = true
                }
            }
        }

        return windows
    }

    private fun updateSandwichSideCompletion() {
        // Re-check left side: stop if >= interiorCleanStopRun consecutive NORMAL strictly left of leftmost bad.
        val leftmostBad = ((sandwichLeftCursor + 1)..sandwichAnchorRight)
            .filter { isAlarmPosition(it) }
            .minOrNull() ?: sandwichAnchorLeft
        var cleanRunLeft = 0
        var p = leftmostBad - 1
        while (p >= 0) {
            if (outcomes[p] == OutcomeKind.NORMAL) {
                cleanRunLeft += 1
                if (cleanRunLeft >= config.interiorCleanStopRun) {
                    sandwichLeftDone = true
                    break
                }
                p -= 1
            } else if (outcomes[p] == OutcomeKind.NEUTRAL) {
                p -= 1
            } else {
                break
            }
        }
        if (sandwichLeftCursor < 0 || sandwichExpandedLeft >= config.interiorExpandMaxPerSide) {
            sandwichLeftDone = true
        }

        // Re-check right side: stop if >= interiorCleanStopRun consecutive NORMAL strictly right of rightmost bad.
        val rightmostBad = (sandwichAnchorLeft until sandwichRightCursor)
            .filter { isAlarmPosition(it) }
            .maxOrNull() ?: sandwichAnchorRight
        var cleanRunRight = 0
        var q = rightmostBad + 1
        while (q < total) {
            if (outcomes[q] == OutcomeKind.NORMAL) {
                cleanRunRight += 1
                if (cleanRunRight >= config.interiorCleanStopRun) {
                    sandwichRightDone = true
                    break
                }
                q += 1
            } else if (outcomes[q] == OutcomeKind.NEUTRAL) {
                q += 1
            } else {
                break
            }
        }
        if (sandwichRightCursor >= total || sandwichExpandedRight >= config.interiorExpandMaxPerSide) {
            sandwichRightDone = true
        }
    }

    private fun computeBaselineAnchors(): Pair<List<Int>, Int> {
        if (total <= 0) return emptyList<Int>() to 0
        val anchors = LinkedHashSet<Int>()

        // Skip leading prologue/notice-like titles when selecting the 2-3 opening anchors.
        var openingStart = 0
        while (openingStart < min(3, total - 1) && isLikelyPrologueTitle(chapters[openingStart].title)) {
            openingStart += 1
        }
        val openingCount = if (total >= 300) 3 else 2
        var addedOpening = 0
        var idx = openingStart
        while (idx < total && addedOpening < openingCount) {
            anchors.add(idx)
            idx += 1
            addedOpening += 1
        }

        val lastOpening = anchors.maxOrNull() ?: 0
        val safeStart = max(lastOpening + 1, (total * 0.05).toInt())
        val tailReserve = config.tailDenseSize + config.round2TailExtendSize + 6
        val safeEnd = if (total - 300 > safeStart + 10) {
            min((total * 0.50).toInt(), total - 300)
        } else {
            // Keep baseline anchors strictly in the early portion of medium books (80..315 chs)
            // so a 50-150 ch bad tail cannot contaminate baseline memory.
            max(safeStart, minOf((total * 0.25).toInt(), 80, max(safeStart, total - tailReserve)))
        }

        val remainingSlots = config.baselineMaxAnchors - anchors.size
        if (remainingSlots > 0 && safeEnd >= safeStart) {
            if (remainingSlots == 1 || safeEnd == safeStart) {
                anchors.add(safeStart)
            } else {
                val span = safeEnd - safeStart
                for (i in 0 until remainingSlots) {
                    val pos = safeStart + ((span.toLong() * i) / (remainingSlots - 1)).toInt()
                    anchors.add(pos.coerceIn(0, total - 1))
                }
            }
        }
        return anchors.sorted() to safeEnd
    }

    private fun buildRound1Windows(): List<V9ProbeWindow> {
        if (!shouldUseDynamicProbe()) return emptyList()
        val windows = ArrayList<V9ProbeWindow>()
        val scheduled = LinkedHashSet<Int>(baselinePositions)

        fun addMicroWindow(stage: V9ProbeStage, startPos: Int, count: Int) {
            val clampedStart = startPos.coerceIn(0, max(0, total - count))
            val markable = (clampedStart until min(total, clampedStart + count))
                .filter { it !in scheduled }
            if (markable.isEmpty()) return
            val ctx = usableContextBefore(markable.first(), requireNonAlarm = false)
            scheduled.addAll(markable)
            windows.add(V9ProbeWindow(stage = stage, contextPosition = ctx, markablePositions = markable))
        }

        // 1) Optional catalog title anomaly windows (0..2).
        detectTitleAnomalyPositions().forEach { pos ->
            addMicroWindow(V9ProbeStage.ROUND1_TITLE_ANOMALY, pos, count = 2)
        }

        // 2) Optional active reading focus window (only when outside baseline/tail).
        if (validFocusPos != null && validFocusPos !in scheduled && validFocusPos < tailDenseStart) {
            addMicroWindow(V9ProbeStage.ROUND1_FOCUS, validFocusPos, count = config.focusForwardCount)
        }

        // 3) Mid sentinel (55%N).
        val midPos = (total * 0.55).toInt()
        if (midPos > safeZoneEnd && midPos + 1 < tailDenseStart) {
            addMicroWindow(V9ProbeStage.ROUND1_MID, midPos, count = 2)
        }

        // 4) Mid-tail outposts (N-180, N-110, N-65) kept strictly between safeZoneEnd and tailDenseStart.
        val outposts = listOf(total - 180, total - 110, total - 65)
        for (pos in outposts) {
            if (pos > safeZoneEnd && pos + 1 < tailDenseStart && pos !in scheduled) {
                addMicroWindow(V9ProbeStage.ROUND1_MID_TAIL, pos, count = 2)
            }
        }

        // 5) Tail dense block [N - tailDenseSize .. N - 1] with single prevTail context chapter.
        val tailMarkable = (tailDenseStart until total).filter { it !in scheduled }
        if (tailMarkable.isNotEmpty()) {
            val tailCtx = usableContextBefore(tailMarkable.first(), requireNonAlarm = false)
            scheduled.addAll(tailMarkable)
            windows.add(
                V9ProbeWindow(
                    stage = V9ProbeStage.ROUND1_TAIL_DENSE,
                    contextPosition = tailCtx,
                    markablePositions = tailMarkable
                )
            )
        }

        return windows
    }

    private fun buildRound2Windows(): List<V9ProbeWindow> {
        if (!shouldUseDynamicProbe() || config.round2TailExtendSize <= 0) return emptyList()
        val extendStart = max(0, tailDenseStart - config.round2TailExtendSize)
        val round1Markables = round1Plan.flatMapTo(HashSet()) { it.markablePositions }
        val markable = (extendStart until tailDenseStart).filter {
            it !in baselinePositions && it !in round1Markables
        }
        if (markable.isEmpty()) return emptyList()
        val ctx = usableContextBefore(markable.first(), requireNonAlarm = false)
        return listOf(
            V9ProbeWindow(
                stage = V9ProbeStage.ROUND2_TAIL_EXTEND,
                contextPosition = ctx,
                markablePositions = markable
            )
        )
    }

    private fun detectTitleAnomalyPositions(): List<Int> {
        if (config.maxTitleAnomalyWindows <= 0 || total < 10) return emptyList()
        val baselineMax = baselinePositions.maxOrNull() ?: 0
        val ordinals = chapters.map { normalizer.normalize(it.title).ordinal }
        // Detect descending catalogs (e.g. yunqi.qq.com) so every chapter isn't flagged as a regression.
        var ascSteps = 0
        var descSteps = 0
        var lastOrd: Int? = null
        for (ord in ordinals) {
            if (ord == null) continue
            val prev = lastOrd
            if (prev != null) {
                when {
                    ord > prev -> ascSteps += 1
                    ord < prev -> descSteps += 1
                }
            }
            lastOrd = ord
        }
        val descendingCatalog = descSteps > ascSteps && descSteps >= 5
        val candidates = ArrayList<Int>()
        var prevOrd: Int? = null
        for (pos in chapters.indices) {
            val ord = ordinals[pos] ?: continue
            val previous = prevOrd
            if (previous != null) {
                val isRegression = if (descendingCatalog) ord > previous else ord < previous
                val isDuplicate = ord == previous
                val isLargeJump = if (descendingCatalog) previous - ord > 5 else ord - previous > 5
                val inSafeMiddle = pos > baselineMax + 2 && pos + 1 < tailDenseStart
                if ((isRegression || isDuplicate || isLargeJump) && inSafeMiddle) {
                    if (candidates.none { kotlin.math.abs(it - pos) < 16 }) {
                        candidates.add(pos)
                        if (candidates.size >= config.maxTitleAnomalyWindows) break
                    }
                }
            }
            prevOrd = ord
        }
        return candidates
    }

    private fun isLikelyPrologueTitle(rawTitle: String): Boolean {
        val trimmed = rawTitle.trim()
        if (trimmed.isEmpty()) return true
        val norm = normalizer.normalize(trimmed)
        if (norm.ordinal != null) return false
        return PROLOGUE_KEYWORDS.any { trimmed.contains(it) }
    }

    private fun capWindows(windows: List<V9ProbeWindow>): List<V9ProbeWindow> {
        if (windows.isEmpty()) return emptyList()
        val remaining = config.maxEvaluatedChapters - seenPositions.size
        if (remaining <= 0) {
            capHit = true
            return emptyList()
        }
        val accepted = ArrayList<V9ProbeWindow>(windows.size)
        var projected = 0
        for (window in windows) {
            val newUnique = window.allRequiredPositions.count { it !in seenPositions }
            if (projected + newUnique <= remaining) {
                accepted.add(window)
                projected += newUnique
            } else if (accepted.isEmpty() && window.markablePositions.isNotEmpty()) {
                // Allow a partial slice of the first expansion window down to the remaining cap.
                val reserveCtx = if (window.contextPosition != null && window.contextPosition !in seenPositions) 1 else 0
                val maxMarkable = remaining - reserveCtx
                if (maxMarkable > 0) {
                    val sliced = window.markablePositions.filter { it !in seenPositions }.take(maxMarkable)
                    if (sliced.isNotEmpty()) {
                        accepted.add(window.copy(markablePositions = sliced))
                    }
                }
                capHit = true
                break
            } else {
                capHit = true
                break
            }
        }
        return accepted
    }

    private fun classifyOutcome(
        markState: V8ChapterMarkState,
        branchState: V9BranchState?,
        qualityType: V8ChapterQualityType?
    ): OutcomeKind {
        return when {
            markState == V8ChapterMarkState.WRONG || markState == V8ChapterMarkState.BAD_EXTRACTION -> {
                OutcomeKind.HARD_BAD
            }
            qualityType == V8ChapterQualityType.TOO_SHORT_UNCERTAIN ||
                qualityType == V8ChapterQualityType.MIXED_EXTRACTION_UNCERTAIN ||
                markState == V8ChapterMarkState.NON_STORY -> {
                OutcomeKind.NEUTRAL
            }
            markState == V8ChapterMarkState.INCONCLUSIVE || branchState == V9BranchState.SUSPENDED_BRANCH -> {
                OutcomeKind.SOFT_SUSPICIOUS
            }
            else -> OutcomeKind.NORMAL
        }
    }

    private fun usableContextBefore(firstMarkablePos: Int, requireNonAlarm: Boolean): Int? {
        val ctxPos = firstMarkablePos - 1
        if (ctxPos !in chapters.indices || firstMarkablePos !in chapters.indices) return null
        if (ctxPos in unavailablePositions) return null
        if (requireNonAlarm) {
            val existing = outcomes[ctxPos]
            if (existing != null && existing != OutcomeKind.NORMAL) return null
            if (isAlarmPosition(ctxPos)) return null
        }
        val prevDesc = chapters[ctxPos]
        val curDesc = chapters[firstMarkablePos]
        return if (
            V9CognitiveChapterValidator.areChaptersOrdinalContiguous(
                prevTitle = prevDesc.title,
                prevIndex = prevDesc.chapterIndex,
                currentTitle = curDesc.title,
                currentIndex = curDesc.chapterIndex,
                normalizer = normalizer
            )
        ) {
            ctxPos
        } else {
            null
        }
    }

    private fun isAlarmPosition(pos: Int): Boolean {
        // Only confirmed HARD_BAD outcomes trigger escalation; INCONCLUSIVE / VIP previews / SUSPENDED_BRANCH
        // must never be promoted into wrong-chapter alarms.
        return outcomes[pos] == OutcomeKind.HARD_BAD
    }

    companion object {
        private const val BASELINE_HEADROOM_BACKUP_ANCHORS = 2
        private val PROLOGUE_KEYWORDS = listOf("序章", "楔子", "前言", "引子", "简介", "公告", "感言", "说明")

        /** Returns true when [totalChapters] meets the dynamic long-book probing threshold. */
        fun shouldUseDynamicProbe(
            totalChapters: Int,
            threshold: Int = V9DynamicProbeConfig.DEFAULT_SHORT_BOOK_THRESHOLD
        ): Boolean = totalChapters >= threshold
    }
}
