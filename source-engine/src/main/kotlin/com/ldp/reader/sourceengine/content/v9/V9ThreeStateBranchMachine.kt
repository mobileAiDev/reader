package com.ldp.reader.sourceengine.content.v9

/** 3-state cognitive verification FSM state for a chapter progression. */
enum class V9BranchState {
    MAIN,
    SUSPENDED_BRANCH,
    CIRCUIT_BROKEN
}

/** Configuration for [V9ThreeStateBranchMachine]. */
data class V9BranchMachineConfig(
    val creditWindow: Int = DEFAULT_CREDIT_WINDOW,
    val minTttLossDrop: Float = 0.05f,
    val alreadyConvergedLoss: Float = 0.020f
) {
    init {
        require(creditWindow >= 1) { "creditWindow must be >= 1, got $creditWindow" }
    }

    companion object {
        const val DEFAULT_CREDIT_WINDOW = 5
    }
}

/** Deferred cognitive record held in bounded `M_pending` while awaiting HippoRAG bridge convergence. */
data class V9PendingChapterRecord(
    val chapterIndex: Int,
    val tttEmbed: FloatArray,
    val memPlotCandidate: FloatArray,
    val entities: Set<String>,
    val branchId: String,
    val tttTarget: FloatArray = tttEmbed,
    val age: Int = 1
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is V9PendingChapterRecord) return false
        return chapterIndex == other.chapterIndex &&
            branchId == other.branchId &&
            age == other.age &&
            entities == other.entities &&
            tttEmbed.contentEquals(other.tttEmbed) &&
            tttTarget.contentEquals(other.tttTarget) &&
            memPlotCandidate.contentEquals(other.memPlotCandidate)
    }

    override fun hashCode(): Int {
        var result = chapterIndex
        result = 31 * result + branchId.hashCode()
        result = 31 * result + age
        result = 31 * result + entities.hashCode()
        result = 31 * result + tttEmbed.contentHashCode()
        result = 31 * result + tttTarget.contentHashCode()
        result = 31 * result + memPlotCandidate.contentHashCode()
        return result
    }
}

/** Per-chapter cognitive observation consumed by [V9ThreeStateBranchMachine.step]. */
data class V9BranchObservation(
    val chapterIndex: Int,
    val stylePasses: Boolean,
    val soupLow: Boolean,
    val localCoherenceHealthy: Boolean,
    val plotFamiliar: Boolean,
    val hasMidSplice: Boolean = false,
    val tttEmbed: FloatArray,
    val tttTarget: FloatArray = tttEmbed,
    val memPlotCandidate: FloatArray = FloatArray(V9BookMemorySnapshot.SLOT_DIM),
    val memStyleCandidate: FloatArray? = null,
    val entities: Set<String> = emptySet(),
    val branchIdHint: String? = null,
    val forceCommitMain: Boolean = false,
    val blockHippoBridge: Boolean = false,
    val cleanSideArcEligible: Boolean = false,
    val strongTailAnomaly: Boolean = false,
    val styleMatchOk: Boolean = false,
    val neuralClearlyClean: Boolean = false
) {
    init {
        require(tttEmbed.size == V9TitansFastWeightMemory.IN_DIM) {
            "Expected tttEmbed size ${V9TitansFastWeightMemory.IN_DIM}, got ${tttEmbed.size}"
        }
        require(tttTarget.size == V9TitansFastWeightMemory.OUT_DIM) {
            "Expected tttTarget size ${V9TitansFastWeightMemory.OUT_DIM}, got ${tttTarget.size}"
        }
        require(memPlotCandidate.size == V9BookMemorySnapshot.SLOT_DIM) {
            "Expected memPlotCandidate size ${V9BookMemorySnapshot.SLOT_DIM}, got ${memPlotCandidate.size}"
        }
        if (memStyleCandidate != null) {
            require(memStyleCandidate.size == V9BookMemorySnapshot.SLOT_DIM) {
                "Expected memStyleCandidate size ${V9BookMemorySnapshot.SLOT_DIM}, got ${memStyleCandidate.size}"
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is V9BranchObservation) return false
        return chapterIndex == other.chapterIndex &&
            stylePasses == other.stylePasses &&
            soupLow == other.soupLow &&
            localCoherenceHealthy == other.localCoherenceHealthy &&
            plotFamiliar == other.plotFamiliar &&
            hasMidSplice == other.hasMidSplice &&
            entities == other.entities &&
            branchIdHint == other.branchIdHint &&
            forceCommitMain == other.forceCommitMain &&
            blockHippoBridge == other.blockHippoBridge &&
            cleanSideArcEligible == other.cleanSideArcEligible &&
            strongTailAnomaly == other.strongTailAnomaly &&
            styleMatchOk == other.styleMatchOk &&
            neuralClearlyClean == other.neuralClearlyClean &&
            tttEmbed.contentEquals(other.tttEmbed) &&
            tttTarget.contentEquals(other.tttTarget) &&
            memPlotCandidate.contentEquals(other.memPlotCandidate) &&
            ((memStyleCandidate == null && other.memStyleCandidate == null) ||
                (memStyleCandidate != null && other.memStyleCandidate != null &&
                    memStyleCandidate.contentEquals(other.memStyleCandidate)))
    }

    override fun hashCode(): Int {
        var result = chapterIndex
        result = 31 * result + stylePasses.hashCode()
        result = 31 * result + soupLow.hashCode()
        result = 31 * result + localCoherenceHealthy.hashCode()
        result = 31 * result + plotFamiliar.hashCode()
        result = 31 * result + hasMidSplice.hashCode()
        result = 31 * result + entities.hashCode()
        result = 31 * result + (branchIdHint?.hashCode() ?: 0)
        result = 31 * result + forceCommitMain.hashCode()
        result = 31 * result + blockHippoBridge.hashCode()
        result = 31 * result + cleanSideArcEligible.hashCode()
        result = 31 * result + strongTailAnomaly.hashCode()
        result = 31 * result + styleMatchOk.hashCode()
        result = 31 * result + neuralClearlyClean.hashCode()
        result = 31 * result + tttEmbed.contentHashCode()
        result = 31 * result + tttTarget.contentHashCode()
        result = 31 * result + memPlotCandidate.contentHashCode()
        result = 31 * result + (memStyleCandidate?.contentHashCode() ?: 0)
        return result
    }
}

/** Result emitted by a single [V9ThreeStateBranchMachine.step]. */
data class V9BranchStepResult(
    val state: V9BranchState,
    val probeResult: V9TitansProbeResult,
    val promotedChapterIndexes: List<Int>,
    val trippedChapterIndexes: List<Int>,
    val activePendingCount: Int,
    val activeBranchId: String?,
    val pprResult: V9HippoPprResult?,
    val reason: String
)

/**
 * 3-state cognitive verification state machine (`MAIN`, `SUSPENDED_BRANCH`, `CIRCUIT_BROKEN`).
 *
 * Coordinates [V9TitansFastWeightMemory], [V9HippoRagGraph], `M_plot`/`M_style` slot banks,
 * and bounded `M_pending` deferral queue so legitimate authorial POV switches suspend safely
 * until HippoRAG PPR bridges back into `MAIN`, while foreign/same-author bleeds expire
 * and trip `CIRCUIT_BROKEN` without polluting book memory.
 */
class V9ThreeStateBranchMachine(
    val titansMemory: V9TitansFastWeightMemory = V9TitansFastWeightMemory(),
    val hippoGraph: V9HippoRagGraph = V9HippoRagGraph(),
    private val config: V9BranchMachineConfig = V9BranchMachineConfig(),
    initialMemStyle: FloatArray = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
    initialMemPlot: FloatArray = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE),
    initialStyleCentroid: FloatArray = FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE),
    initialConfirmedCount: Int = 0,
    initialLastConfirmedIndex: Int = -1
) {
    private val memStyle = initialMemStyle.copyOf()
    private val memPlot = initialMemPlot.copyOf()
    private val styleCentroid = initialStyleCentroid.copyOf()
    private var memStyleWriteCount = initialConfirmedCount
    private var memPlotWriteCount = initialConfirmedCount
    private var confirmedChapterCount = initialConfirmedCount
    private var lastConfirmedChapterIndex = initialLastConfirmedIndex
    private var lastHardFailureChapterIndex = -1

    private val pendingQueue = ArrayDeque<MutablePendingRecord>()
    private var currentState: V9BranchState = V9BranchState.MAIN

    init {
        require(memStyle.size == V9BookMemorySnapshot.MEM_STYLE_SIZE) {
            "Expected memStyle size ${V9BookMemorySnapshot.MEM_STYLE_SIZE}, got ${memStyle.size}"
        }
        require(memPlot.size == V9BookMemorySnapshot.MEM_PLOT_SIZE) {
            "Expected memPlot size ${V9BookMemorySnapshot.MEM_PLOT_SIZE}, got ${memPlot.size}"
        }
        require(styleCentroid.size == V9BookMemorySnapshot.STYLE_CENTROID_SIZE) {
            "Expected styleCentroid size ${V9BookMemorySnapshot.STYLE_CENTROID_SIZE}, got ${styleCentroid.size}"
        }
    }

    /** Current state of the state machine. */
    val state: V9BranchState
        get() = currentState

    /** Immutable snapshot of the current deferred `M_pending` queue. */
    fun pendingRecords(): List<V9PendingChapterRecord> {
        return pendingQueue.map { it.toImmutable() }
    }

    /** Updates the running 128-dim book style centroid. */
    fun updateStyleCentroid(centroid: FloatArray) {
        require(centroid.size == V9BookMemorySnapshot.STYLE_CENTROID_SIZE) {
            "Expected centroid size ${V9BookMemorySnapshot.STYLE_CENTROID_SIZE}, got ${centroid.size}"
        }
        centroid.copyInto(styleCentroid)
    }

    /**
     * Advances the state machine by one chapter [observation], running Titans probe,
     * updating or deferring memory/graph updates, executing HippoRAG PPR convergence,
     * and retroactively promoting converged branches or tripping expired ones.
     */
    fun step(observation: V9BranchObservation): V9BranchStepResult {
        val probe = titansMemory.probe(observation.tttEmbed, observation.tttTarget)
        val effectiveTitansReject = probe.immuneRejected && !observation.neuralClearlyClean
        val tttHealthy = observation.forceCommitMain || (
            !effectiveTitansReject && (
                titansMemory.steps == 0 ||
                    probe.lossBefore <= config.alreadyConvergedLoss ||
                    probe.oneStepLossDrop >= config.minTttLossDrop
                )
            )

        val hardFailure = !observation.forceCommitMain && (
            !observation.stylePasses ||
                !observation.soupLow ||
                !observation.localCoherenceHealthy ||
                observation.hasMidSplice ||
                effectiveTitansReject
            )

        if (hardFailure) {
            val tripped = (pendingQueue
                .filter { !it.cleanSideArcEligible && (it.blockHippoBridge || it.strongTailAnomaly) }
                .map { it.chapterIndex } + observation.chapterIndex)
                .distinct()
                .sorted()
            purgeAllPending()
            currentState = V9BranchState.CIRCUIT_BROKEN
            lastHardFailureChapterIndex = maxOf(lastHardFailureChapterIndex, observation.chapterIndex)
            val failReason = when {
                !observation.stylePasses -> "style_mismatch"
                observation.hasMidSplice -> "mid_chapter_splice"
                !observation.soupLow -> "fragment_soup_high"
                !observation.localCoherenceHealthy -> "local_coherence_low"
                else -> "titans_immune_rejected"
            }
            return V9BranchStepResult(
                state = currentState,
                probeResult = probe,
                promotedChapterIndexes = emptyList(),
                trippedChapterIndexes = tripped,
                activePendingCount = 0,
                activeBranchId = null,
                pprResult = null,
                reason = failReason
            )
        }

        val isDirectMain = observation.forceCommitMain || (observation.plotFamiliar && tttHealthy)
        if (isDirectMain) {
            lastHardFailureChapterIndex = -1
            val mainEntities = hippoGraph.mainEntities()
            val directBridgeBranchIds = pendingQueue
                .filter { rec ->
                    !rec.blockHippoBridge &&
                        rec.entities.any { entity -> entity in observation.entities || entity in mainEntities }
                }
                .mapTo(LinkedHashSet()) { it.branchId }
            commitToMainMemory(
                chapterIndex = observation.chapterIndex,
                tttEmbed = observation.tttEmbed,
                tttTarget = observation.tttTarget,
                memPlotCandidate = observation.memPlotCandidate,
                memStyleCandidate = observation.memStyleCandidate
            )
            hippoGraph.ingestChapter(
                chapterIndex = observation.chapterIndex,
                entities = observation.entities,
                isMain = true,
                branchId = null
            )

            // Age any existing pending items before evaluating PPR convergence.
            pendingQueue.forEach { it.age += 1 }
            val ppr = hippoGraph.runPersonalizedPageRank()
            val resolution = resolvePendingAfterPpr(
                ppr = ppr,
                directConvergedBranchIds = directBridgeBranchIds,
                returningToMain = true
            )
            val promoted = resolution.promoted
            val tripped = resolution.tripped

            // Current chapter was confirmed & committed to MAIN memory even if older unrelated pending branches expired.
            currentState = V9BranchState.MAIN
            return V9BranchStepResult(
                state = currentState,
                probeResult = probe,
                promotedChapterIndexes = promoted,
                trippedChapterIndexes = tripped,
                activePendingCount = pendingQueue.size,
                activeBranchId = pendingQueue.lastOrNull()?.branchId,
                pprResult = ppr,
                reason = if (promoted.isNotEmpty()) "main_and_promoted_branch" else "main_confirmed"
            )
        }

        val inPostBreakWindow = lastHardFailureChapterIndex >= 0 &&
            (observation.chapterIndex - lastHardFailureChapterIndex) in 1..2
        if (inPostBreakWindow && observation.strongTailAnomaly && !observation.cleanSideArcEligible) {
            val tripped = (pendingQueue
                .filter { !it.cleanSideArcEligible && (it.blockHippoBridge || it.strongTailAnomaly) }
                .map { it.chapterIndex } + observation.chapterIndex)
                .distinct()
                .sorted()
            purgeAllPending()
            currentState = V9BranchState.CIRCUIT_BROKEN
            lastHardFailureChapterIndex = maxOf(lastHardFailureChapterIndex, observation.chapterIndex)
            return V9BranchStepResult(
                state = currentState,
                probeResult = probe,
                promotedChapterIndexes = emptyList(),
                trippedChapterIndexes = tripped,
                activePendingCount = 0,
                activeBranchId = null,
                pprResult = null,
                reason = "post_circuit_break_fast_trip"
            )
        }

        // Style passes, soup low, local coherence healthy, no immune rejection, but plot/TTT unfamiliar -> suspend.
        val prevRec = pendingQueue.lastOrNull()
        val branchId = if (prevRec != null && prevRec.blockHippoBridge == observation.blockHippoBridge) {
            prevRec.branchId
        } else {
            observation.branchIdHint?.takeIf { it.isNotBlank() } ?: "branch-${observation.chapterIndex}"
        }

        pendingQueue.forEach { it.age += 1 }
        pendingQueue.addLast(
            MutablePendingRecord(
                chapterIndex = observation.chapterIndex,
                tttEmbed = observation.tttEmbed.copyOf(),
                tttTarget = observation.tttTarget.copyOf(),
                memPlotCandidate = observation.memPlotCandidate.copyOf(),
                memStyleCandidate = observation.memStyleCandidate?.copyOf(),
                entities = observation.entities.toSet(),
                branchId = branchId,
                age = 1,
                blockHippoBridge = observation.blockHippoBridge,
                cleanSideArcEligible = observation.cleanSideArcEligible,
                strongTailAnomaly = observation.strongTailAnomaly,
                styleMatchOk = observation.styleMatchOk
            )
        )
        if (!observation.blockHippoBridge) {
            hippoGraph.ingestChapter(
                chapterIndex = observation.chapterIndex,
                entities = observation.entities,
                isMain = false,
                branchId = branchId
            )
        }

        val branchRecs = pendingQueue.filter { it.branchId == branchId }
        if (branchRecs.size >= 2 && branchRecs.takeLast(2).all { it.strongTailAnomaly && it.blockHippoBridge }) {
            hippoGraph.purgeBranch(branchId)
            pendingQueue.removeAll { it.branchId == branchId }
            currentState = V9BranchState.CIRCUIT_BROKEN
            lastHardFailureChapterIndex = maxOf(lastHardFailureChapterIndex, observation.chapterIndex)
            val tripped = branchRecs
                .filterNot { it.cleanSideArcEligible }
                .map { it.chapterIndex }
                .distinct()
                .sorted()
            return V9BranchStepResult(
                state = currentState,
                probeResult = probe,
                promotedChapterIndexes = emptyList(),
                trippedChapterIndexes = tripped,
                activePendingCount = pendingQueue.size,
                activeBranchId = pendingQueue.lastOrNull()?.branchId,
                pprResult = null,
                reason = "consecutive_anomaly_fast_trip"
            )
        }

        val ppr = hippoGraph.runPersonalizedPageRank()
        val resolution = resolvePendingAfterPpr(ppr)
        val promoted = resolution.promoted
        val tripped = resolution.tripped
        if (tripped.isNotEmpty()) {
            lastHardFailureChapterIndex = maxOf(lastHardFailureChapterIndex, tripped.maxOrNull() ?: observation.chapterIndex)
        }

        currentState = when {
            tripped.isNotEmpty() -> V9BranchState.CIRCUIT_BROKEN
            pendingQueue.isEmpty() -> V9BranchState.MAIN
            else -> V9BranchState.SUSPENDED_BRANCH
        }
        val reason = when {
            tripped.isNotEmpty() -> "credit_window_expired"
            resolution.promotedByCleanExpiry -> "clean_side_arc_exempted"
            promoted.isNotEmpty() -> "suspended_branch_promoted"
            else -> "suspended_branch_pending"
        }
        return V9BranchStepResult(
            state = currentState,
            probeResult = probe,
            promotedChapterIndexes = promoted,
            trippedChapterIndexes = tripped,
            activePendingCount = pendingQueue.size,
            activeBranchId = pendingQueue.lastOrNull()?.branchId,
            pprResult = ppr,
            reason = reason
        )
    }

    /** Exports the committed book memory state (never including uncommitted pending records) as a snapshot. */
    fun toSnapshot(): V9BookMemorySnapshot {
        return V9BookMemorySnapshot(
            memStyle = memStyle.copyOf(),
            memPlot = memPlot.copyOf(),
            styleCentroid = styleCentroid.copyOf(),
            tttState = titansMemory.snapshotState(),
            hippoGraph = hippoGraph.toSnapshot(),
            confirmedChapterCount = confirmedChapterCount,
            lastConfirmedChapterIndex = lastConfirmedChapterIndex
        )
    }

    private fun resolvePendingAfterPpr(
        ppr: V9HippoPprResult,
        directConvergedBranchIds: Set<String> = emptySet(),
        returningToMain: Boolean = false
    ): PendingResolution {
        if (pendingQueue.isEmpty()) {
            return PendingResolution(emptyList(), emptyList(), promotedByCleanExpiry = false)
        }

        val promoted = ArrayList<Int>()
        val tripped = ArrayList<Int>()
        var promotedByCleanExpiry = false

        val convergedBranches = pendingQueue
            .map { it.branchId }
            .distinct()
            .filter { it in ppr.convergedBranchIds || it in directConvergedBranchIds }

        for (branchId in convergedBranches) {
            promotePendingBranch(branchId, promoted)
        }

        // Check credit window expiration on remaining unconverged branches.
        val expiredBranches = pendingQueue
            .groupBy { it.branchId }
            .filterValues { recs -> recs.maxOf { it.age } >= config.creditWindow }
            .keys
            .toList()

        for (branchId in expiredBranches) {
            val recs = pendingQueue.filter { it.branchId == branchId }.sortedBy { it.chapterIndex }
            val exemptCleanSideArc = recs.isNotEmpty() && recs.all { it.cleanSideArcEligible }
            val exemptBenignReturn = returningToMain && recs.isNotEmpty() && recs.all {
                !it.blockHippoBridge && it.styleMatchOk
            }
            if (exemptCleanSideArc || exemptBenignReturn) {
                promotePendingBranch(branchId, promoted)
                promotedByCleanExpiry = true
            } else {
                hippoGraph.purgeBranch(branchId)
                recs.forEach { rec ->
                    tripped.add(rec.chapterIndex)
                }
                pendingQueue.removeAll { it.branchId == branchId }
            }
        }

        return PendingResolution(
            promoted = promoted.distinct().sorted(),
            tripped = tripped.distinct().sorted(),
            promotedByCleanExpiry = promotedByCleanExpiry
        )
    }

    private fun promotePendingBranch(branchId: String, promoted: MutableList<Int>) {
        hippoGraph.promoteBranch(branchId)
        val records = pendingQueue.filter { it.branchId == branchId }.sortedBy { it.chapterIndex }
        records.forEach { rec ->
            commitToMainMemory(
                chapterIndex = rec.chapterIndex,
                tttEmbed = rec.tttEmbed,
                tttTarget = rec.tttTarget,
                memPlotCandidate = rec.memPlotCandidate,
                memStyleCandidate = rec.memStyleCandidate?.copyOf()
            )
            promoted.add(rec.chapterIndex)
        }
        pendingQueue.removeAll { it.branchId == branchId }
    }

    private fun purgeAllPending() {
        val branchIds = pendingQueue.map { it.branchId }.distinct()
        branchIds.forEach { hippoGraph.purgeBranch(it) }
        pendingQueue.clear()
    }

    private fun commitToMainMemory(
        chapterIndex: Int,
        tttEmbed: FloatArray,
        tttTarget: FloatArray,
        memPlotCandidate: FloatArray,
        memStyleCandidate: FloatArray?
    ) {
        titansMemory.commitUpdate(tttEmbed, tttTarget)
        val plotSlot = V9BookMemorySnapshot.pinnedRingSlotIndex(
            writeCount = memPlotWriteCount,
            totalSlots = V9BookMemorySnapshot.MEM_PLOT_SLOTS
        )
        val plotOffset = plotSlot * V9BookMemorySnapshot.SLOT_DIM
        memPlotCandidate.copyInto(memPlot, destinationOffset = plotOffset)
        memPlotWriteCount += 1

        if (memStyleCandidate != null) {
            val styleSlot = V9BookMemorySnapshot.pinnedRingSlotIndex(
                writeCount = memStyleWriteCount,
                totalSlots = V9BookMemorySnapshot.MEM_STYLE_SLOTS
            )
            val styleOffset = styleSlot * V9BookMemorySnapshot.SLOT_DIM
            memStyleCandidate.copyInto(memStyle, destinationOffset = styleOffset)
            memStyleWriteCount += 1
        }

        confirmedChapterCount += 1
        lastConfirmedChapterIndex = maxOf(lastConfirmedChapterIndex, chapterIndex)
    }

    private data class PendingResolution(
        val promoted: List<Int>,
        val tripped: List<Int>,
        val promotedByCleanExpiry: Boolean
    )

    private class MutablePendingRecord(
        val chapterIndex: Int,
        val tttEmbed: FloatArray,
        val tttTarget: FloatArray,
        val memPlotCandidate: FloatArray,
        val memStyleCandidate: FloatArray?,
        val entities: Set<String>,
        val branchId: String,
        var age: Int,
        val blockHippoBridge: Boolean,
        val cleanSideArcEligible: Boolean,
        val strongTailAnomaly: Boolean,
        val styleMatchOk: Boolean
    ) {
        fun toImmutable(): V9PendingChapterRecord {
            return V9PendingChapterRecord(
                chapterIndex = chapterIndex,
                tttEmbed = tttEmbed.copyOf(),
                memPlotCandidate = memPlotCandidate.copyOf(),
                entities = entities,
                branchId = branchId,
                tttTarget = tttTarget.copyOf(),
                age = age
            )
        }
    }

    companion object {
        /** Restores a [V9ThreeStateBranchMachine] from a persisted [V9BookMemorySnapshot]. */
        fun fromSnapshot(
            snapshot: V9BookMemorySnapshot,
            config: V9BranchMachineConfig = V9BranchMachineConfig(),
            titansConfig: V9TitansConfig = V9TitansConfig()
        ): V9ThreeStateBranchMachine {
            return V9ThreeStateBranchMachine(
                titansMemory = V9TitansFastWeightMemory.fromState(snapshot.tttState, titansConfig),
                hippoGraph = V9HippoRagGraph.fromSnapshot(snapshot.hippoGraph),
                config = config,
                initialMemStyle = snapshot.memStyle,
                initialMemPlot = snapshot.memPlot,
                initialStyleCentroid = snapshot.styleCentroid,
                initialConfirmedCount = snapshot.confirmedChapterCount,
                initialLastConfirmedIndex = snapshot.lastConfirmedChapterIndex
            )
        }
    }
}
