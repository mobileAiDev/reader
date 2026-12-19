package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityGate
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityType
import com.ldp.reader.sourceengine.content.v8.V8CleanAction
import com.ldp.reader.sourceengine.content.v8.V8NovelStateOutputType
import com.ldp.reader.sourceengine.content.v8.V8PsbmtStatus
import com.ldp.reader.sourceengine.content.v8.V8PsbmtType
import com.ldp.reader.sourceengine.content.v8.V8SourceChapterValidator
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v8.V8SourceRunResult
import com.ldp.reader.sourceengine.content.v8.V8SparseSemanticModel
import com.ldp.reader.sourceengine.content.v8.v8DiagnosticLine
import kotlin.math.abs
import kotlin.math.sqrt

/** Optional persistence hook for per-book [V9BookMemorySnapshot] binary state. */
interface V9BookMemoryStore {
    fun load(bookKey: String): V9BookMemorySnapshot?
    fun save(bookKey: String, snapshot: V9BookMemorySnapshot)
}

/** Per-chapter cognitive and paragraph-level diagnostics produced by [V9CognitiveChapterValidator]. */
data class V9ParagraphDiagnostic(
    val chapterIndex: Int,
    val paraContamProbs: FloatArray,
    val cutParaIndex: Int?,
    val soupProb: Float,
    val branchState: V9BranchState,
    val tttImmuneRejected: Boolean,
    val memBytes: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is V9ParagraphDiagnostic) return false
        return chapterIndex == other.chapterIndex &&
            cutParaIndex == other.cutParaIndex &&
            soupProb == other.soupProb &&
            branchState == other.branchState &&
            tttImmuneRejected == other.tttImmuneRejected &&
            memBytes == other.memBytes &&
            paraContamProbs.contentEquals(other.paraContamProbs)
    }

    override fun hashCode(): Int {
        var result = chapterIndex
        result = 31 * result + paraContamProbs.contentHashCode()
        result = 31 * result + (cutParaIndex ?: -1)
        result = 31 * result + soupProb.hashCode()
        result = 31 * result + branchState.hashCode()
        result = 31 * result + tttImmuneRejected.hashCode()
        result = 31 * result + memBytes
        return result
    }
}

/** Full cognitive validation output including [V8SourceRunResult], per-chapter diagnostics, and snapshot. */
data class V9CognitiveRunResult(
    val runResult: V8SourceRunResult,
    val diagnosticsByChapterIndex: Map<Int, V9ParagraphDiagnostic>,
    val memorySnapshot: V9BookMemorySnapshot
)

/** Per-chapter single-observation evaluation extracted for validator and foreground parity. */
data class V9SingleChapterObservationEval(
    val observation: V9BranchObservation,
    val hasStyleBaseline: Boolean,
    val styleCos: Float,
    val styleMatchProb: Float,
    val contamCount: Int,
    val meanLocalProbe: Float,
    val meanBookProbe: Float,
    val hardFailureWithoutTitans: Boolean
)

/** Result of evaluating a foreground chapter read against persisted book memory. */
data class V9ForegroundChapterGateResult(
    val observationEval: V9SingleChapterObservationEval,
    val stepResult: V9BranchStepResult,
    val branchState: V9BranchState,
    val shouldTriggerRepair: Boolean
)

/** Configuration governing [V9CognitiveChapterValidator] orchestration. */
data class V9CognitiveValidatorConfig(
    val branchConfig: V9BranchMachineConfig = V9BranchMachineConfig(),
    val titansConfig: V9TitansConfig = V9TitansConfig(),
    val minReferenceChapters: Int = 2,
    val maxReferenceChapters: Int = 8,
    val maxContextSnippetChars: Int = 600,
    val persistMemorySnapshot: Boolean = true
)

/**
 * End-to-end V9 cognitive chapter validator.
 *
 * Orchestrates [V8ChapterQualityGate], [V9ChapterAnalyzer],
 * [V9TitansFastWeightMemory], [V9HippoRagGraph], [V9ThreeStateBranchMachine], and exact duplicate detection.
 * Emits V9-native sequential [V8SourceRunResult] + [V8ChapterMarkResult] alongside
 * [V9ParagraphDiagnostic] metadata so `V8TailBoundarySearchSession`,
 * `SourceEngineCatalogMarkRegistry`, and `SourceQualityRouter` operate seamlessly.
 */
class V9CognitiveChapterValidator(
    private val analyzer: V9ChapterAnalyzer,
    private val memoryStore: V9BookMemoryStore? = null,
    private val config: V9CognitiveValidatorConfig = V9CognitiveValidatorConfig(),
    private val qualityGate: V8ChapterQualityGate = V8ChapterQualityGate()
) {
    private val duplicateDetector = V8SourceChapterValidator(V8SparseSemanticModel())

    /** Validates [request] and returns the standard [V8SourceRunResult]. */
    fun validate(request: V8SourceRunRequest): V8SourceRunResult {
        return validateCognitive(request).runResult
    }

    /** Validates [request] and returns full cognitive results, diagnostics, and updated book memory snapshot. */
    fun validateCognitive(
        request: V8SourceRunRequest,
        initialSnapshotOverride: V9BookMemorySnapshot? = null,
        persistSnapshotOverride: Boolean? = null
    ): V9CognitiveRunResult {
        val startedAtMs = System.currentTimeMillis()
        request.diagnosticSink.record(
            v8DiagnosticLine(
                "v9.run.start",
                "title" to request.title,
                "author" to request.author,
                "source" to request.sourceKey,
                "chapters" to request.chapters.size,
                "markable" to request.markableChapterIndexes.orEmpty().size
            )
        )

        val sorted = request.chapters.sortedBy { it.index }
        val qualityByIndex = sorted.associate { ch -> ch.index to qualityGate.inspect(ch) }
        val markableIndexes = request.markableChapterIndexes ?: sorted.map { it.index }.toSet()
        val duplicateMatchesByIndex = synchronized(duplicateDetector) {
            duplicateDetector.findExactDuplicateMatches(sorted, markableIndexes)
        }

        val rawReferences = sorted.filter { ch ->
            ch.index in request.contextChapterIndexes &&
                qualityByIndex.getValue(ch.index).usableForStory &&
                ch.index !in duplicateMatchesByIndex
        }
        val consistentReferences = selectEvenlySpaced(rawReferences, config.maxReferenceChapters)

        val memoryKey = bookMemoryKey(request)
        val loadedSnapshot = initialSnapshotOverride?.deepCopy() ?: memoryStore?.load(memoryKey)
        val branchMachine = if (loadedSnapshot != null && loadedSnapshot.confirmedChapterCount > 0) {
            V9ThreeStateBranchMachine.fromSnapshot(
                snapshot = loadedSnapshot,
                config = config.branchConfig,
                titansConfig = config.titansConfig
            )
        } else {
            V9ThreeStateBranchMachine(
                titansMemory = V9TitansFastWeightMemory(config.titansConfig),
                hippoGraph = V9HippoRagGraph(),
                config = config.branchConfig
            )
        }

        var workingSnapshot = branchMachine.toSnapshot()
        var runningStyleCentroid = workingSnapshot.styleCentroid.copyOf()
        var runningConfirmedCount = workingSnapshot.confirmedChapterCount
        val sortedPositionByIndex = sorted.mapIndexed { pos, ch -> ch.index to pos }.toMap()

        val pendingStyleVecsByIndex = HashMap<Int, FloatArray>()
        val marksByIndex = LinkedHashMap<Int, V8ChapterMarkResult>()
        val diagnosticsByIndex = LinkedHashMap<Int, V9ParagraphDiagnostic>()
        val needsFutureContextIndexes = LinkedHashSet<Int>()

        fun evaluateChapterNeural(
            chapter: V8ChapterInput,
            quality: V8ChapterQualityResult,
            isWarmStartAnchor: Boolean = false
        ): EvaluatedChapter {
            val pos = sortedPositionByIndex.getValue(chapter.index)
            val prevTail = if (isWarmStartAnchor) {
                null
            } else {
                findPrevUsableTail(sorted, pos, qualityByIndex, duplicateMatchesByIndex, marksByIndex)
            }
            val nextHead: String? = null
            val paragraphs = splitCleanParagraphs(quality.cleanText)
            val analysis = analyzer.analyzeChapter(
                prevTail = prevTail,
                paragraphs = paragraphs,
                nextHead = nextHead,
                memStyleIn = workingSnapshot.memStyle,
                memPlotIn = workingSnapshot.memPlot,
                allowFullResolutionRetry = !isWarmStartAnchor
            )
            val entities = V9HippoRagGraph.extractChapterEntities(quality.cleanText)
            return EvaluatedChapter(
                chapter = chapter,
                quality = quality,
                paragraphs = paragraphs,
                analysis = analysis,
                entities = entities
            )
        }

        fun applyObservation(eval: EvaluatedChapter, forceWarmStartAnchor: Boolean): V9BranchStepResult {
            val analysis = eval.analysis
            val obsEval = evaluateSingleChapterObservation(
                chapterIndex = eval.chapter.index,
                analysis = analysis,
                thresholds = analyzer.thresholds,
                entities = eval.entities,
                confirmedChapterCount = runningConfirmedCount,
                styleCentroid = runningStyleCentroid,
                mainEntities = branchMachine.hippoGraph.mainEntities(),
                forceWarmStartAnchor = forceWarmStartAnchor
            )
            val stepResult = branchMachine.step(obsEval.observation)

            when (stepResult.state) {
                V9BranchState.MAIN -> {
                    var currentHandled = false
                    stepResult.promotedChapterIndexes.forEach { promotedIdx ->
                        val isCurrent = promotedIdx == eval.chapter.index
                        if (isCurrent) currentHandled = true
                        val styleVec = pendingStyleVecsByIndex.remove(promotedIdx)
                            ?: if (isCurrent) analysis.styleVec else null
                        if (styleVec != null) {
                            runningStyleCentroid = updateRunningCentroid(
                                runningStyleCentroid,
                                runningConfirmedCount,
                                styleVec
                            )
                            runningConfirmedCount += 1
                        }
                    }
                    if (!currentHandled) {
                        runningStyleCentroid = updateRunningCentroid(
                            runningStyleCentroid,
                            runningConfirmedCount,
                            analysis.styleVec
                        )
                        runningConfirmedCount += 1
                    }
                    branchMachine.updateStyleCentroid(runningStyleCentroid)
                    workingSnapshot = branchMachine.toSnapshot()
                }
                V9BranchState.SUSPENDED_BRANCH -> {
                    pendingStyleVecsByIndex[eval.chapter.index] = analysis.styleVec
                    stepResult.promotedChapterIndexes.forEach { promotedIdx ->
                        val styleVec = pendingStyleVecsByIndex.remove(promotedIdx)
                        if (styleVec != null) {
                            runningStyleCentroid = updateRunningCentroid(
                                runningStyleCentroid,
                                runningConfirmedCount,
                                styleVec
                            )
                            runningConfirmedCount += 1
                        }
                    }
                    if (stepResult.promotedChapterIndexes.isNotEmpty()) {
                        branchMachine.updateStyleCentroid(runningStyleCentroid)
                        workingSnapshot = branchMachine.toSnapshot()
                    }
                }
                V9BranchState.CIRCUIT_BROKEN -> {
                    if (stepResult.activePendingCount == 0) {
                        pendingStyleVecsByIndex.clear()
                    } else {
                        stepResult.trippedChapterIndexes.forEach { trippedIdx ->
                            pendingStyleVecsByIndex.remove(trippedIdx)
                        }
                    }
                }
            }
            return stepResult
        }

        // 1. Warm-start sequentially on clean non-markable reference anchors not already in snapshot.
        val pendingWarmStartRefs = consistentReferences.filter { ref ->
            ref.index !in markableIndexes && ref.index > workingSnapshot.lastConfirmedChapterIndex
        }
        for ((refPos, ref) in pendingWarmStartRefs.withIndex()) {
            val quality = qualityByIndex.getValue(ref.index)
            val eval = evaluateChapterNeural(ref, quality, isWarmStartAnchor = true)
            val th = analyzer.thresholds
            val cp = eval.analysis.chapterProbs
            val isObviousCorruptAnchor = eval.analysis.soupProb >= th.soupProbThreshold ||
                cp[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP] >= th.soupProbThreshold ||
                (runningConfirmedCount > 0 && (
                    cp[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] >= th.midSpliceProbThreshold ||
                        cp[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] >= WARM_START_FOREIGN_SKIP_PROB
                    ))
            val canSkipCorruptRef = runningConfirmedCount > 0 || refPos < pendingWarmStartRefs.lastIndex
            if (isObviousCorruptAnchor && canSkipCorruptRef) {
                continue
            }
            applyObservation(eval, forceWarmStartAnchor = true)
        }

        // 2. Evaluate markable chapters sequentially in index order.
        for (chapter in sorted) {
            if (chapter.index !in markableIndexes) continue
            val quality = qualityByIndex.getValue(chapter.index)
            val earlierDuplicateIdx = duplicateMatchesByIndex[chapter.index]

            if (!quality.usableForStory) {
                val mark = qualityMark(chapter, quality)
                marksByIndex[chapter.index] = mark
                diagnosticsByIndex[chapter.index] = V9ParagraphDiagnostic(
                    chapterIndex = chapter.index,
                    paraContamProbs = FloatArray(0),
                    cutParaIndex = null,
                    soupProb = 0f,
                    branchState = branchMachine.state,
                    tttImmuneRejected = false,
                    memBytes = 0
                )
                continue
            }

            if (earlierDuplicateIdx != null) {
                val mark = duplicateMark(chapter, quality, earlierDuplicateIdx)
                marksByIndex[chapter.index] = mark
                diagnosticsByIndex[chapter.index] = V9ParagraphDiagnostic(
                    chapterIndex = chapter.index,
                    paraContamProbs = FloatArray(0),
                    cutParaIndex = null,
                    soupProb = 0f,
                    branchState = V9BranchState.CIRCUIT_BROKEN,
                    tttImmuneRejected = false,
                    memBytes = 0
                )
                continue
            }

            val eval = evaluateChapterNeural(chapter, quality, isWarmStartAnchor = false)
            val stepResult = applyObservation(eval, forceWarmStartAnchor = false)
            val mark = buildNeuralMark(eval, stepResult)
            marksByIndex[chapter.index] = mark
            diagnosticsByIndex[chapter.index] = V9ParagraphDiagnostic(
                chapterIndex = chapter.index,
                paraContamProbs = eval.analysis.paraContamProbs,
                cutParaIndex = eval.analysis.cutParaIndex,
                soupProb = eval.analysis.soupProb,
                branchState = stepResult.state,
                tttImmuneRejected = stepResult.probeResult.immuneRejected,
                memBytes = 0
            )
            if (stepResult.state == V9BranchState.SUSPENDED_BRANCH) {
                needsFutureContextIndexes.add(chapter.index)
            }

            // Apply retroactive HippoRAG promotions and branch expirations within this run.
            for (promotedIdx in stepResult.promotedChapterIndexes) {
                if (promotedIdx == chapter.index) continue
                needsFutureContextIndexes.remove(promotedIdx)
                marksByIndex[promotedIdx]?.let { prevMark ->
                    marksByIndex[promotedIdx] = prevMark.copy(
                        state = V8ChapterMarkState.NORMAL,
                        confidence = 0.85,
                        suggestionState = V8NovelStateOutputType.NORMAL,
                        action = V8CleanAction.KEEP,
                        reasons = (prevMark.reasons.filterNot {
                            it.contains("SUSPECT_RECHECK_REQUIRED")
                        } + listOf("v9 promotedBranch=true", "v8 ownCastClean=true")).distinct().take(12)
                    )
                }
                diagnosticsByIndex[promotedIdx]?.let { prevDiag ->
                    diagnosticsByIndex[promotedIdx] = prevDiag.copy(branchState = V9BranchState.MAIN)
                }
            }

            for (trippedIdx in stepResult.trippedChapterIndexes) {
                if (trippedIdx == chapter.index) continue
                needsFutureContextIndexes.remove(trippedIdx)
                marksByIndex[trippedIdx]?.let { prevMark ->
                    marksByIndex[trippedIdx] = prevMark.copy(
                        state = V8ChapterMarkState.WRONG,
                        confidence = 0.88,
                        suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
                        action = V8CleanAction.MARK_ONLY,
                        reasons = (prevMark.reasons.filterNot {
                            it.contains("SUSPECT_RECHECK_REQUIRED")
                        } + listOf(
                            "v9 trippedBranch=${stepResult.reason}",
                            "v8 dualStrongWrong=true"
                        )).distinct().take(12)
                    )
                }
                diagnosticsByIndex[trippedIdx]?.let { prevDiag ->
                    diagnosticsByIndex[trippedIdx] = prevDiag.copy(branchState = V9BranchState.CIRCUIT_BROKEN)
                }
            }

            request.diagnosticSink.record(
                v8DiagnosticLine(
                    "v9.chapter",
                    "source" to request.sourceKey,
                    "chapter" to chapter.index,
                    "branch" to stepResult.state,
                    "soup" to "%.3f".format(eval.analysis.soupProb),
                    "cut" to eval.analysis.cutParaIndex,
                    "tttReject" to stepResult.probeResult.immuneRejected,
                    "fullRes" to eval.analysis.usedFullResolution,
                    "ms" to eval.analysis.latencyMs
                )
            )
        }

        val finalSnapshot = branchMachine.toSnapshot()
        val snapshotBytes = finalSnapshot.toBytes()
        val memBytes = snapshotBytes.size
        val shouldPersistSnapshot = persistSnapshotOverride ?: config.persistMemorySnapshot
        if (shouldPersistSnapshot && memoryStore != null && finalSnapshot.confirmedChapterCount > 0) {
            memoryStore.save(memoryKey, finalSnapshot)
        }
        diagnosticsByIndex.keys.toList().forEach { idx ->
            diagnosticsByIndex[idx] = diagnosticsByIndex.getValue(idx).copy(memBytes = memBytes)
        }

        val sequentialMarks = sorted
            .filter { it.index in markableIndexes }
            .mapNotNull { marksByIndex[it.index] }

        val counts = sequentialMarks.groupingBy { it.state }.eachCount()
        val runResult = V8SourceRunResult(
            title = request.title,
            author = request.author,
            sourceKey = request.sourceKey,
            marks = sequentialMarks,
            planningMarks = sequentialMarks,
            needsFutureContextIndexes = needsFutureContextIndexes
        )
        request.diagnosticSink.record(
            v8DiagnosticLine(
                "v9.mark.finish",
                "source" to request.sourceKey,
                "normal" to (counts[V8ChapterMarkState.NORMAL] ?: 0),
                "wrong" to (counts[V8ChapterMarkState.WRONG] ?: 0),
                "nonStory" to (counts[V8ChapterMarkState.NON_STORY] ?: 0),
                "badExtraction" to (counts[V8ChapterMarkState.BAD_EXTRACTION] ?: 0),
                "inconclusive" to (counts[V8ChapterMarkState.INCONCLUSIVE] ?: 0),
                "confirmed" to finalSnapshot.confirmedChapterCount,
                "memBytes" to memBytes,
                "ms" to (System.currentTimeMillis() - startedAtMs)
            )
        )
        return V9CognitiveRunResult(
            runResult = runResult,
            diagnosticsByChapterIndex = diagnosticsByIndex,
            memorySnapshot = finalSnapshot
        )
    }

    private fun findPrevUsableTail(
        sorted: List<V8ChapterInput>,
        pos: Int,
        qualityByIndex: Map<Int, V8ChapterQualityResult>,
        duplicateMatchesByIndex: Map<Int, Int>,
        marksByIndex: Map<Int, V8ChapterMarkResult>
    ): String? {
        if (pos <= 0) return null
        val currentIndex = sorted[pos].index
        val candidate = sorted[pos - 1]
        if (currentIndex - candidate.index != 1) return null
        val q = qualityByIndex.getValue(candidate.index)
        val prevMark = marksByIndex[candidate.index]
        val isUnconfirmedOrBad = prevMark != null && prevMark.state != V8ChapterMarkState.NORMAL
        return if (q.usableForStory && candidate.index !in duplicateMatchesByIndex && !isUnconfirmedOrBad) {
            q.cleanText.takeLast(config.maxContextSnippetChars)
        } else {
            null
        }
    }

    private fun buildNeuralMark(
        eval: EvaluatedChapter,
        stepResult: V9BranchStepResult
    ): V8ChapterMarkResult {
        val analysis = eval.analysis
        val chapter = eval.chapter
        val quality = eval.quality
        val thresholds = analyzer.thresholds
        val cutPara = analysis.cutParaIndex
        val cutCharOffset = if (cutPara != null && cutPara in 0..eval.paragraphs.size) {
            var offset = 0
            for (i in 0 until cutPara) {
                offset += eval.paragraphs[i].length + 1
            }
            offset
        } else {
            null
        }
        val soupTriggered = analysis.soupProb >= thresholds.soupProbThreshold ||
            analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP] >= thresholds.soupProbThreshold

        return when (stepResult.state) {
            V9BranchState.MAIN -> {
                val reasons = buildList {
                    add("v8 status=${V8PsbmtStatus.NORMAL} type=${V8PsbmtType.NONE} offset=null")
                    add("v9 branch=MAIN reason=${stepResult.reason}")
                    add("v9 soup=${"%.4f".format(analysis.soupProb)}")
                    add("v8 ownCastClean=true")
                }
                V8ChapterMarkResult(
                    chapterIndex = chapter.index,
                    chapterTitle = chapter.title,
                    state = V8ChapterMarkState.NORMAL,
                    confidence = maxOf(
                        0.80,
                        analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS].toDouble()
                    ),
                    qualityType = quality.type,
                    suggestionState = V8NovelStateOutputType.NORMAL,
                    action = V8CleanAction.KEEP,
                    reasons = reasons
                )
            }
            V9BranchState.SUSPENDED_BRANCH -> {
                val storyAnom = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] +
                    analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] +
                    analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
                val psbmtType = if (storyAnom >= 0.35f || analysis.soupProb >= 0.35f) {
                    V8PsbmtType.POSSIBLE_TAIL_CLUSTER
                } else {
                    V8PsbmtType.NONE
                }
                val reasons = buildList {
                    add("v8 status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED} type=$psbmtType offset=null")
                    add("v9 branch=SUSPENDED_BRANCH branchId=${stepResult.activeBranchId.orEmpty()}")
                    add("v9 soup=${"%.4f".format(analysis.soupProb)}")
                }
                V8ChapterMarkResult(
                    chapterIndex = chapter.index,
                    chapterTitle = chapter.title,
                    state = V8ChapterMarkState.INCONCLUSIVE,
                    confidence = 0.55,
                    qualityType = quality.type,
                    suggestionState = V8NovelStateOutputType.UNCERTAIN,
                    action = V8CleanAction.KEEP,
                    reasons = reasons
                )
            }
            V9BranchState.CIRCUIT_BROKEN -> {
                val psbmtType = if (cutCharOffset != null && stepResult.reason == "mid_chapter_splice") {
                    V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT
                } else {
                    V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT
                }
                val anomalyProb = maxOf(
                    analysis.soupProb,
                    analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN],
                    analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE],
                    analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP],
                    if (stepResult.probeResult.immuneRejected) 0.92f else 0.85f
                ).toDouble().coerceIn(0.75, 0.99)
                val reasons = buildList {
                    add("v8 status=${V8PsbmtStatus.WRONG_CONFIRMED} type=$psbmtType offset=$cutCharOffset")
                    add("v9 branch=CIRCUIT_BROKEN reason=${stepResult.reason}")
                    add("v9 soup=${"%.4f".format(analysis.soupProb)} cut=$cutPara")
                    if (stepResult.probeResult.immuneRejected) add("v9 tttImmuneRejected=true")
                    if (soupTriggered) add(FRAGMENT_SOUP_REASON)
                    if (anomalyProb >= STRONG_WRONG_CONFIDENCE) add("v8 dualStrongWrong=true")
                }
                V8ChapterMarkResult(
                    chapterIndex = chapter.index,
                    chapterTitle = chapter.title,
                    state = V8ChapterMarkState.WRONG,
                    confidence = anomalyProb,
                    qualityType = quality.type,
                    suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
                    action = V8CleanAction.MARK_ONLY,
                    reasons = reasons.take(12)
                )
            }
        }
    }

    private fun qualityMark(chapter: V8ChapterInput, quality: V8ChapterQualityResult): V8ChapterMarkResult {
        val state = when (quality.type) {
            V8ChapterQualityType.NON_STORY -> V8ChapterMarkState.NON_STORY
            V8ChapterQualityType.BAD_EXTRACTION -> V8ChapterMarkState.BAD_EXTRACTION
            V8ChapterQualityType.TOO_SHORT_UNCERTAIN,
            V8ChapterQualityType.MIXED_EXTRACTION_UNCERTAIN -> V8ChapterMarkState.INCONCLUSIVE
            V8ChapterQualityType.CLEAN_STORY,
            V8ChapterQualityType.CLEAN_WITH_TRIM -> V8ChapterMarkState.NORMAL
        }
        return V8ChapterMarkResult(
            chapterIndex = chapter.index,
            chapterTitle = chapter.title,
            state = state,
            confidence = quality.confidence,
            qualityType = quality.type,
            suggestionState = when (state) {
                V8ChapterMarkState.NON_STORY -> V8NovelStateOutputType.NON_STORY
                V8ChapterMarkState.BAD_EXTRACTION -> V8NovelStateOutputType.BAD_EXTRACTION
                V8ChapterMarkState.INCONCLUSIVE -> V8NovelStateOutputType.UNCERTAIN
                else -> V8NovelStateOutputType.NORMAL
            },
            action = if (state == V8ChapterMarkState.NORMAL) V8CleanAction.KEEP else V8CleanAction.MARK_ONLY,
            reasons = quality.reasons.take(12)
        )
    }

    private fun duplicateMark(
        chapter: V8ChapterInput,
        quality: V8ChapterQualityResult,
        earlierIndex: Int
    ): V8ChapterMarkResult {
        return V8ChapterMarkResult(
            chapterIndex = chapter.index,
            chapterTitle = chapter.title,
            state = V8ChapterMarkState.WRONG,
            confidence = 0.95,
            qualityType = quality.type,
            suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
            action = V8CleanAction.MARK_ONLY,
            reasons = listOf(
                "v8 status=${V8PsbmtStatus.WRONG_CONFIRMED} type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT} offset=null",
                "v8 duplicateChapterOf=$earlierIndex",
                "v8 dualStrongWrong=true"
            )
        )
    }

    private fun bookMemoryKey(request: V8SourceRunRequest): String {
        val effectiveSourceKey = request.memorySourceKey?.takeIf { it.isNotBlank() } ?: request.sourceKey
        return buildBookMemoryKey(
            sourceKey = effectiveSourceKey,
            title = request.title,
            author = request.author
        )
    }

    private fun selectEvenlySpaced(items: List<V8ChapterInput>, maxCount: Int): List<V8ChapterInput> {
        if (maxCount <= 0) return emptyList()
        if (items.size <= maxCount) return items
        if (maxCount == 1) return listOf(items.first())
        val last = items.size - 1
        return (0 until maxCount).map { idx ->
            items[((last.toLong() * idx) / (maxCount - 1)).toInt()]
        }
    }

    private data class EvaluatedChapter(
        val chapter: V8ChapterInput,
        val quality: V8ChapterQualityResult,
        val paragraphs: List<String>,
        val analysis: V9ChapterAnalysis,
        val entities: Set<String>
    )

    companion object {
        const val DEFAULT_CONTEXT_SNIPPET_CHARS = 600
        const val CUT_TRIGGER_STRUCTURAL_MIN_PROB = 0.25f
        private const val CUT_TRIGGER_MAX_CLEAN_PROB = 0.55f
        private const val NEURAL_PLOT_FAMILIAR_BOOK_PROBE_THRESHOLD = 0.16f
        private const val NEURAL_PLOT_FAMILIAR_CLEAN_MIN_BOOK_PROBE = 0.08f
        private const val NEURAL_PLOT_FAMILIAR_CLEAN_PROB_THRESHOLD = 0.70f
        private const val WARM_START_FOREIGN_SKIP_PROB = 0.95f
        private const val FRAGMENT_SOUP_REASON = "v8 fragmentSoup=true"
        private const val STRONG_WRONG_CONFIDENCE = 0.85

        fun isCutTriggeringMidSplice(
            analysis: V9ChapterAnalysis,
            thresholds: V9ModelThresholds
        ): Boolean {
            val cutIdx = analysis.cutParaIndex ?: return false
            if (analysis.cutProb < thresholds.cutProbThreshold) return false
            if (analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS] >= CUT_TRIGGER_MAX_CLEAN_PROB) {
                return false
            }
            val structuralProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] +
                analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
            if (structuralProb >= CUT_TRIGGER_STRUCTURAL_MIN_PROB) return true
            if (cutIdx !in analysis.paraContamProbs.indices) return false
            for (i in cutIdx until analysis.paraContamProbs.size) {
                if (analysis.paraContamProbs[i] >= thresholds.paraContamThreshold) return true
            }
            return false
        }

        /** Longest contiguous run of paragraphs whose contamination probability meets [threshold]. */
        fun maxContiguousContamRun(probs: FloatArray, threshold: Float): Int {
            var best = 0
            var cur = 0
            for (p in probs) {
                if (p >= threshold) {
                    cur += 1
                    if (cur > best) best = cur
                } else {
                    cur = 0
                }
            }
            return best
        }

        /**
         * Normalizes [sourceKey] (`"书源名@https://a.example.com/"` -> `"https://a.example.com"`)
         * so background catalog validation and foreground reader repair share the exact same memory key.
         */
        fun buildBookMemoryKey(sourceKey: String, title: String, author: String): String {
            val normalizedSource = normalizeMemorySourceKey(sourceKey)
            return "$normalizedSource\n${title.trim()}\n${author.trim()}"
        }

        private fun normalizeMemorySourceKey(sourceKey: String): String {
            val trimmed = sourceKey.trim()
            val stripped = if (
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                val httpIdx = trimmed.indexOf("@http://", ignoreCase = true)
                val httpsIdx = trimmed.indexOf("@https://", ignoreCase = true)
                val markerIdx = when {
                    httpIdx >= 0 && httpsIdx >= 0 -> minOf(httpIdx, httpsIdx)
                    httpIdx >= 0 -> httpIdx
                    httpsIdx >= 0 -> httpsIdx
                    else -> -1
                }
                if (markerIdx >= 0) trimmed.substring(markerIdx + 1) else trimmed
            }
            return stripped.trim().trimEnd('/').trim()
        }

        /**
         * Evaluates a single chapter's neural [analysis] against book memory baselines into a
         * [V9BranchObservation], ensuring identical decision thresholds across background validation
         * and foreground surgical repair.
         */
        fun evaluateSingleChapterObservation(
            chapterIndex: Int,
            analysis: V9ChapterAnalysis,
            thresholds: V9ModelThresholds,
            entities: Set<String>,
            confirmedChapterCount: Int,
            styleCentroid: FloatArray,
            mainEntities: Set<String>,
            forceWarmStartAnchor: Boolean = false,
            branchIdHint: String? = null
        ): V9SingleChapterObservationEval {
            val hasStyleBaseline = confirmedChapterCount > 0 && hasNonZeroNorm(styleCentroid)
            val styleCos = if (hasStyleBaseline) cosineSimilarity(analysis.styleVec, styleCentroid) else 1f
            val styleMatchProb = V9NovelGuardModel.sigmoid(analysis.styleMatch)
            val wholeForeignProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN]
            val midSpliceProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE]
            val vipSoupClassProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
            val nonStoryClassProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB]
            val cleanContiguousProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS]
            val structuralCorruptProb = midSpliceProb + vipSoupClassProb
            val storyAnomalyProb = wholeForeignProb + structuralCorruptProb

            val meanLocalProbe = if (analysis.paraProbeSummary.isEmpty()) {
                0f
            } else {
                analysis.paraProbeSummary.sumOf { it[1].toDouble() }.toFloat() / analysis.paraProbeSummary.size
            }
            val meanBookProbe = if (analysis.paraProbeSummary.isEmpty()) {
                0f
            } else {
                analysis.paraProbeSummary.sumOf { it[0].toDouble() }.toFloat() / analysis.paraProbeSummary.size
            }

            val foreignLogOdds = kotlin.math.ln(
                ((wholeForeignProb + 1e-6f) / (cleanContiguousProb + 1e-6f)).toDouble()
            ).toFloat()
            val coldStartForeignDiscontinuity = !hasStyleBaseline && !forceWarmStartAnchor && (
                (wholeForeignProb >= 0.38f &&
                    analysis.paraProbeSummary.isNotEmpty() &&
                    meanLocalProbe < thresholds.coldStartLocalProbeMin) ||
                    (wholeForeignProb >= thresholds.coldStartForeignProbThreshold &&
                        cleanContiguousProb < thresholds.coldStartMaxCleanProb) ||
                    (wholeForeignProb >= 0.45f &&
                        foreignLogOdds >= thresholds.coldStartForeignLogOddsThreshold)
                )
            val jointStyleForeignFailure = hasStyleBaseline && !forceWarmStartAnchor &&
                wholeForeignProb >= thresholds.jointForeignProbThreshold &&
                styleMatchProb < thresholds.jointForeignMaxStyleMatch &&
                styleCos < thresholds.jointForeignMaxStyleCos &&
                cleanContiguousProb < thresholds.jointForeignMaxCleanProb
            val foreignLogOddsFailure = hasStyleBaseline && !forceWarmStartAnchor &&
                wholeForeignProb >= 0.50f &&
                foreignLogOdds >= thresholds.foreignLogOddsThreshold
            val stylePasses = if (forceWarmStartAnchor) {
                true
            } else if (!hasStyleBaseline) {
                !coldStartForeignDiscontinuity &&
                    wholeForeignProb < thresholds.foreignChapterProbThreshold &&
                    storyAnomalyProb < thresholds.storyAnomalyProbThreshold
            } else {
                !jointStyleForeignFailure &&
                    !foreignLogOddsFailure &&
                    styleCos >= thresholds.styleCosineThreshold &&
                    styleMatchProb >= thresholds.styleMatchProbThreshold &&
                    wholeForeignProb < thresholds.foreignChapterProbThreshold &&
                    storyAnomalyProb < thresholds.storyAnomalyProbThreshold
            }

            val maxSoupSignal = maxOf(analysis.soupProb, vipSoupClassProb)
            val borderlineSoup = maxSoupSignal >= thresholds.soupProbThreshold &&
                maxSoupSignal < thresholds.soupUnconditionalThreshold
            val strongStyleContradictsBorderlineSoup = hasStyleBaseline &&
                borderlineSoup &&
                styleMatchProb >= thresholds.soupStyleCorroborationMaxMatch &&
                styleCos >= 0.45f &&
                vipSoupClassProb < thresholds.soupUnconditionalThreshold
            val soupLow = if (forceWarmStartAnchor) {
                true
            } else {
                maxSoupSignal < thresholds.soupProbThreshold || strongStyleContradictsBorderlineSoup
            }

            val contamCount = maxContiguousContamRun(analysis.paraContamProbs, thresholds.paraContamThreshold)
            val hasMidSplice = if (forceWarmStartAnchor) {
                false
            } else {
                midSpliceProb >= thresholds.midSpliceProbThreshold ||
                    isCutTriggeringMidSplice(analysis, thresholds) ||
                    (analysis.paraContamProbs.isNotEmpty() &&
                        contamCount >= maxOf(2, analysis.paraContamProbs.size / 4))
            }
            val localCoherenceHealthy = if (forceWarmStartAnchor) {
                true
            } else {
                analysis.paraProbeSummary.isNotEmpty() &&
                    meanLocalProbe >= thresholds.localCoherenceProbeMin &&
                    nonStoryClassProb < thresholds.nonStoryProbThreshold
            }

            val hasMainEntityOverlap = entities.any { it in mainEntities }
            val strongForeignConsensus = hasStyleBaseline && (
                wholeForeignProb >= 0.75f ||
                    (storyAnomalyProb >= 0.78f && styleMatchProb < 0.40f)
                )
            val neuralPlotFamiliar = meanBookProbe >= NEURAL_PLOT_FAMILIAR_BOOK_PROBE_THRESHOLD ||
                (cleanContiguousProb >= NEURAL_PLOT_FAMILIAR_CLEAN_PROB_THRESHOLD &&
                    meanBookProbe >= NEURAL_PLOT_FAMILIAR_CLEAN_MIN_BOOK_PROBE)
            val plotFamiliar = forceWarmStartAnchor ||
                confirmedChapterCount == 0 ||
                (!strongForeignConsensus &&
                    !(strongStyleContradictsBorderlineSoup && !hasMainEntityOverlap) &&
                    (hasMainEntityOverlap || neuralPlotFamiliar))
            val blockHippoBridge = !forceWarmStartAnchor && strongForeignConsensus
            val cleanSideArcEligible = !forceWarmStartAnchor &&
                !blockHippoBridge &&
                cleanContiguousProb >= 0.85f &&
                storyAnomalyProb < 0.15f &&
                analysis.soupProb < 0.15f &&
                (!hasStyleBaseline || styleMatchProb >= 0.55f)
            val styleMatchOk = !forceWarmStartAnchor &&
                !blockHippoBridge &&
                storyAnomalyProb < 0.55f &&
                analysis.soupProb < 0.25f &&
                (!hasStyleBaseline || styleMatchProb >= 0.45f)
            val strongTailAnomaly = !forceWarmStartAnchor && (
                (storyAnomalyProb >= 0.90f &&
                    (!hasStyleBaseline || styleMatchProb < 0.40f || maxSoupSignal >= 0.20f)) ||
                    (hasStyleBaseline && storyAnomalyProb >= 0.80f && styleMatchProb < 0.35f)
                )
            val neuralClearlyClean = !forceWarmStartAnchor &&
                plotFamiliar &&
                !strongForeignConsensus &&
                cleanContiguousProb >= 0.70f &&
                storyAnomalyProb < 0.20f &&
                maxSoupSignal < 0.15f

            val memPlotCandidate = poolSlotsMean(
                flatSlots = analysis.memPlotNext,
                numSlots = V9BookMemorySnapshot.MEM_PLOT_SLOTS
            )
            val memStyleCandidate = poolSlotsMean(
                flatSlots = analysis.memStyleNext,
                numSlots = V9BookMemorySnapshot.MEM_STYLE_SLOTS
            )

            val observation = V9BranchObservation(
                chapterIndex = chapterIndex,
                stylePasses = stylePasses,
                soupLow = soupLow,
                localCoherenceHealthy = localCoherenceHealthy,
                plotFamiliar = plotFamiliar,
                hasMidSplice = hasMidSplice,
                tttEmbed = analysis.styleVec,
                tttTarget = analysis.tttEmbed,
                memPlotCandidate = memPlotCandidate,
                memStyleCandidate = memStyleCandidate,
                entities = entities,
                branchIdHint = branchIdHint,
                forceCommitMain = forceWarmStartAnchor,
                blockHippoBridge = blockHippoBridge,
                cleanSideArcEligible = cleanSideArcEligible,
                strongTailAnomaly = strongTailAnomaly,
                styleMatchOk = styleMatchOk,
                neuralClearlyClean = neuralClearlyClean
            )
            val hardFailureWithoutTitans = !stylePasses || !soupLow || !localCoherenceHealthy || hasMidSplice
            return V9SingleChapterObservationEval(
                observation = observation,
                hasStyleBaseline = hasStyleBaseline,
                styleCos = styleCos,
                styleMatchProb = styleMatchProb,
                contamCount = contamCount,
                meanLocalProbe = meanLocalProbe,
                meanBookProbe = meanBookProbe,
                hardFailureWithoutTitans = hardFailureWithoutTitans
            )
        }

        /**
         * Evaluates a foreground single-chapter read against optional persisted [snapshot].
         * Legitimate unfamiliar POV arcs (`SUSPENDED_BRANCH` without hard anomaly) do not trigger
         * foreground surgical repair; only confirmed `CIRCUIT_BROKEN` anomalies trigger repair.
         */
        fun evaluateForegroundChapterGate(
            chapterIndex: Int,
            cleanText: String,
            analysis: V9ChapterAnalysis,
            thresholds: V9ModelThresholds,
            snapshot: V9BookMemorySnapshot?,
            branchConfig: V9BranchMachineConfig = V9BranchMachineConfig(),
            titansConfig: V9TitansConfig = V9TitansConfig()
        ): V9ForegroundChapterGateResult {
            val hasBaseline = snapshot != null && snapshot.confirmedChapterCount > 0
            val branchMachine = if (hasBaseline) {
                V9ThreeStateBranchMachine.fromSnapshot(
                    snapshot = snapshot!!,
                    config = branchConfig,
                    titansConfig = titansConfig
                )
            } else {
                V9ThreeStateBranchMachine(
                    titansMemory = V9TitansFastWeightMemory(titansConfig),
                    hippoGraph = V9HippoRagGraph(),
                    config = branchConfig
                )
            }
            val entities = V9HippoRagGraph.extractChapterEntities(cleanText)
            val obsEval = evaluateSingleChapterObservation(
                chapterIndex = chapterIndex,
                analysis = analysis,
                thresholds = thresholds,
                entities = entities,
                confirmedChapterCount = if (hasBaseline) snapshot!!.confirmedChapterCount else 0,
                styleCentroid = if (hasBaseline) {
                    snapshot!!.styleCentroid
                } else {
                    FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE)
                },
                mainEntities = branchMachine.hippoGraph.mainEntities(),
                forceWarmStartAnchor = false
            )
            val stepResult = branchMachine.step(obsEval.observation)
            return V9ForegroundChapterGateResult(
                observationEval = obsEval,
                stepResult = stepResult,
                branchState = stepResult.state,
                shouldTriggerRepair = stepResult.state == V9BranchState.CIRCUIT_BROKEN
            )
        }

        /** Splits cleaned chapter text into non-blank paragraphs preserving order. */
        fun splitCleanParagraphs(text: String): List<String> {
            return text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
        }

        /** Desensitizes [paragraphs] and optional flanking context, then runs [analyzer]. */
        fun analyzeParagraphsDesensitized(
            analyzer: V9ChapterAnalyzer,
            paragraphs: List<String>,
            prevTail: String? = null,
            nextHead: String? = null,
            additionalContextTexts: List<String> = emptyList(),
            desensitizer: V9EntityDesensitizer = V9EntityDesensitizer(),
            memStyleIn: FloatArray = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlotIn: FloatArray = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE),
            maxSeqLen: Int = analyzer.thresholds.fastSeqLen,
            allowFullResolutionRetry: Boolean = true
        ): V9ChapterAnalysis {
            if (paragraphs.isEmpty()) {
                return analyzer.analyzeChapter(
                    prevTail = prevTail,
                    paragraphs = emptyList(),
                    nextHead = nextHead,
                    memStyleIn = memStyleIn,
                    memPlotIn = memPlotIn,
                    maxSeqLen = maxSeqLen,
                    allowFullResolutionRetry = allowFullResolutionRetry
                )
            }
            val ctxTexts = ArrayList<String>(additionalContextTexts.size + 2)
            ctxTexts.addAll(additionalContextTexts)
            if (!prevTail.isNullOrBlank()) ctxTexts.add(prevTail)
            if (!nextHead.isNullOrBlank()) ctxTexts.add(nextHead)

            val desensParas = desensitizer.desensitizeParagraphs(
                paragraphs = paragraphs,
                additionalContextTexts = ctxTexts
            )
            val knownTypes = desensParas.entityTypes
            val desensPrev = if (!prevTail.isNullOrBlank()) {
                desensitizer.desensitize(prevTail, knownEntities = knownTypes).text
            } else {
                null
            }
            val desensNext = if (!nextHead.isNullOrBlank()) {
                desensitizer.desensitize(nextHead, knownEntities = knownTypes).text
            } else {
                null
            }
            return analyzer.analyzeChapter(
                prevTail = desensPrev,
                paragraphs = desensParas.paragraphs,
                nextHead = desensNext,
                memStyleIn = memStyleIn,
                memPlotIn = memPlotIn,
                maxSeqLen = maxSeqLen,
                allowFullResolutionRetry = allowFullResolutionRetry
            )
        }

        internal fun poolSlotsMean(flatSlots: FloatArray, numSlots: Int): FloatArray {
            val dim = V9BookMemorySnapshot.SLOT_DIM
            require(flatSlots.size == numSlots * dim) {
                "Expected ${numSlots * dim} floats, got ${flatSlots.size}"
            }
            val out = FloatArray(dim)
            val inv = 1.0f / numSlots.toFloat()
            for (s in 0 until numSlots) {
                val base = s * dim
                for (d in 0 until dim) {
                    out[d] += flatSlots[base + d]
                }
            }
            for (d in 0 until dim) {
                out[d] *= inv
            }
            return out
        }

        internal fun hasNonZeroNorm(vec: FloatArray): Boolean {
            var sumSq = 0.0
            for (v in vec) {
                sumSq += v.toDouble() * v.toDouble()
            }
            return sumSq > 1e-12
        }

        internal fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            require(a.size == b.size) { "Vector size mismatch: ${a.size} vs ${b.size}" }
            var dot = 0.0
            var normA = 0.0
            var normB = 0.0
            for (i in a.indices) {
                val va = a[i].toDouble()
                val vb = b[i].toDouble()
                dot += va * vb
                normA += va * va
                normB += vb * vb
            }
            val denom = sqrt(normA) * sqrt(normB)
            return if (denom <= 1e-12) 0f else (dot / denom).toFloat()
        }

        internal fun updateRunningCentroid(
            currentCentroid: FloatArray,
            previousCount: Int,
            newVec: FloatArray
        ): FloatArray {
            require(currentCentroid.size == newVec.size)
            val out = FloatArray(newVec.size)
            val wOld = previousCount.toDouble()
            var normSq = 0.0
            for (i in out.indices) {
                val v = currentCentroid[i].toDouble() * wOld + newVec[i].toDouble()
                out[i] = v.toFloat()
                normSq += v * v
            }
            val norm = sqrt(normSq)
            if (norm > 1e-12) {
                val inv = (1.0 / norm).toFloat()
                for (i in out.indices) {
                    out[i] *= inv
                }
            }
            return out
        }
    }
}
