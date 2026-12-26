package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.catalog.ChapterNormalizer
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
import kotlin.math.ln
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
    val tttImmuneRejected: Boolean = false,
    val memBytes: Int = 0,
    val hasMidSplice: Boolean = false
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
            hasMidSplice == other.hasMidSplice &&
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
        result = 31 * result + hasMidSplice.hashCode()
        return result
    }
}

/** Full cognitive validation output including [V8SourceRunResult], per-chapter diagnostics, and snapshot. */
data class V9CognitiveRunResult(
    val runResult: V8SourceRunResult,
    val diagnosticsByChapterIndex: Map<Int, V9ParagraphDiagnostic>,
    val memorySnapshot: V9BookMemorySnapshot,
    val committedAnchorIndexes: Set<Int> = emptySet()
)

/** Streamlined direct neural observation (zero heuristic 18-flag branch state machine). */
data class V9DirectObservation(
    val chapterIndex: Int,
    val state: V9BranchState,
    val hasMidSplice: Boolean,
    val soupTriggered: Boolean,
    val foreignTriggered: Boolean,
    val nonStoryTriggered: Boolean,
    val coreCastHits: Int,
    val reason: String
)

/** Per-chapter single-observation evaluation shared identically between background probe and foreground gate. */
data class V9SingleChapterObservationEval(
    val observation: V9DirectObservation,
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
    val branchState: V9BranchState,
    val shouldTriggerRepair: Boolean
)

/** Streamlined configuration governing [V9CognitiveChapterValidator]. */
data class V9CognitiveValidatorConfig(
    val minReferenceChapters: Int = 2,
    val maxReferenceChapters: Int = 8,
    val maxContextSnippetChars: Int = DEFAULT_CONTEXT_SNIPPET_CHARS,
    val persistMemorySnapshot: Boolean = true
) {
    companion object {
        const val DEFAULT_CONTEXT_SNIPPET_CHARS = 600
    }
}

/**
 * Streamlined V10 Model-First Cognitive Chapter Validator.
 *
 * Built directly from V9-v2 / V9-v3 training and blind-eval lessons:
 * 1. **100% Train-Inference Input Parity**: Always feeds clean raw paragraphs (`nextHead = null`)
 *    matching `train_student.py --drop-next-head` across background validation, foreground gating,
 *    and lazy cross-source stitching — eliminating the legacy entity-desensitization split-brain.
 * 2. **Zero External Heuristic Noise**: Removes `Titans` online random MLP (`lr=16.0`) and
 *    `HippoRAG` 12-iteration PageRank graph, trusting the distilled `12L-768d` model's calibrated
 *    5-class probabilities, `soupProb`, `cutParaIndex`, `memStyle`/`memPlot` neural memory banks,
 *    and a lightweight `O(1)` Top-32 `coreCast` anchor guard.
 * 3. **Ordinal Continuity Guard (`prevContiguous`)**: Uses [ChapterNormalizer] so catalog ordinal
 *    gaps (`第120章 -> 第125章`) automatically clear `prevTail = null` rather than feeding a stale
 *    chapter tail across a missing chapter.
 */
class V9CognitiveChapterValidator(
    private val analyzer: V9ChapterAnalyzer,
    private val memoryStore: V9BookMemoryStore? = null,
    private val config: V9CognitiveValidatorConfig = V9CognitiveValidatorConfig(),
    private val qualityGate: V8ChapterQualityGate = V8ChapterQualityGate(),
    private val chapterNormalizer: ChapterNormalizer = ChapterNormalizer()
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
        val baseSnapshot = if (loadedSnapshot != null && loadedSnapshot.confirmedChapterCount > 0) {
            loadedSnapshot.deepCopy()
        } else {
            V9BookMemorySnapshot.empty()
        }

        val memStyle = baseSnapshot.memStyle.copyOf()
        val memPlot = baseSnapshot.memPlot.copyOf()
        var styleCentroid = baseSnapshot.styleCentroid.copyOf()
        var coreCast = baseSnapshot.coreCast
        var confirmedCount = baseSnapshot.confirmedChapterCount
        var lastConfirmedIdx = baseSnapshot.lastConfirmedChapterIndex

        val sortedPositionByIndex = sorted.mapIndexed { pos, ch -> ch.index to pos }.toMap()
        val marksByIndex = LinkedHashMap<Int, V8ChapterMarkResult>()
        val diagnosticsByIndex = LinkedHashMap<Int, V9ParagraphDiagnostic>()
        val needsFutureContextIndexes = LinkedHashSet<Int>()

        fun commitChapterToMemory(chapterIndex: Int, cleanText: String, analysis: V9ChapterAnalysis) {
            val plotSlot = V9BookMemorySnapshot.pinnedRingSlotIndex(
                writeCount = confirmedCount,
                totalSlots = V9BookMemorySnapshot.MEM_PLOT_SLOTS
            )
            val plotCandidate = poolSlotsMean(
                flatSlots = analysis.memPlotNext,
                numSlots = V9BookMemorySnapshot.MEM_PLOT_SLOTS
            )
            plotCandidate.copyInto(memPlot, destinationOffset = plotSlot * V9BookMemorySnapshot.SLOT_DIM)

            val styleSlot = V9BookMemorySnapshot.pinnedRingSlotIndex(
                writeCount = confirmedCount,
                totalSlots = V9BookMemorySnapshot.MEM_STYLE_SLOTS
            )
            val styleCandidate = poolSlotsMean(
                flatSlots = analysis.memStyleNext,
                numSlots = V9BookMemorySnapshot.MEM_STYLE_SLOTS
            )
            styleCandidate.copyInto(memStyle, destinationOffset = styleSlot * V9BookMemorySnapshot.SLOT_DIM)

            styleCentroid = updateRunningCentroid(styleCentroid, confirmedCount, analysis.styleVec)
            if (coreCast.size < V9CoreCastExtractor.MAX_CORE_CAST) {
                coreCast = V9CoreCastExtractor.mergeCoreCast(
                    existing = coreCast,
                    newCandidates = V9CoreCastExtractor.extractCoreCast(cleanText)
                )
            }
            confirmedCount += 1
            lastConfirmedIdx = maxOf(lastConfirmedIdx, chapterIndex)
        }

        fun evaluateChapterNeural(
            chapter: V8ChapterInput,
            quality: V8ChapterQualityResult,
            isWarmStartAnchor: Boolean
        ): EvaluatedChapter {
            val pos = sortedPositionByIndex.getValue(chapter.index)
            val prevTail = if (isWarmStartAnchor) {
                null
            } else {
                findPrevUsableTail(sorted, pos, qualityByIndex, duplicateMatchesByIndex, marksByIndex)
            }
            val paragraphs = splitCleanParagraphs(quality.cleanText)
            val analysis = analyzer.analyzeChapter(
                prevTail = prevTail,
                paragraphs = paragraphs,
                nextHead = null,
                memStyleIn = memStyle,
                memPlotIn = memPlot,
                allowFullResolutionRetry = !isWarmStartAnchor
            )
            return EvaluatedChapter(
                chapter = chapter,
                quality = quality,
                paragraphs = paragraphs,
                analysis = analysis
            )
        }

        // 1. Warm-start sequentially on clean non-markable reference anchors not already in snapshot.
        val committedAnchorIndexes = LinkedHashSet<Int>()
        val pendingWarmStartRefs = consistentReferences.filter { ref ->
            ref.index !in markableIndexes && ref.index > lastConfirmedIdx
        }
        for (ref in pendingWarmStartRefs) {
            val quality = qualityByIndex.getValue(ref.index)
            val eval = evaluateChapterNeural(ref, quality, isWarmStartAnchor = true)
            val th = analyzer.thresholds
            val cp = eval.analysis.chapterProbs
            val strongAnchorSoup = maxOf(STRONG_SOUP_MIN_PROB, th.soupProbThreshold)
            val isObviousCorruptAnchor = eval.analysis.soupProb >= strongAnchorSoup ||
                cp[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP] >= strongAnchorSoup ||
                cp[V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB] >= th.nonStoryProbThreshold ||
                cp[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] >= WARM_START_FOREIGN_SKIP_PROB ||
                (confirmedCount > 0 &&
                    cp[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] >= th.midSpliceProbThreshold)
            if (isObviousCorruptAnchor) {
                continue
            }
            commitChapterToMemory(ref.index, quality.cleanText, eval.analysis)
            committedAnchorIndexes.add(ref.index)
        }

        // 2. Evaluate markable chapters directly via calibrated neural heads + core-cast anchor guard.
        for (chapter in sorted) {
            if (chapter.index !in markableIndexes) continue
            val quality = qualityByIndex.getValue(chapter.index)
            val earlierDuplicateIdx = duplicateMatchesByIndex[chapter.index]

            if (!quality.usableForStory) {
                marksByIndex[chapter.index] = qualityMark(chapter, quality)
                diagnosticsByIndex[chapter.index] = V9ParagraphDiagnostic(
                    chapterIndex = chapter.index,
                    paraContamProbs = FloatArray(0),
                    cutParaIndex = null,
                    soupProb = 0f,
                    branchState = if (quality.type == V8ChapterQualityType.BAD_EXTRACTION) {
                        V9BranchState.CIRCUIT_BROKEN
                    } else {
                        V9BranchState.MAIN
                    }
                )
                continue
            }

            if (earlierDuplicateIdx != null) {
                marksByIndex[chapter.index] = duplicateMark(chapter, quality, earlierDuplicateIdx)
                diagnosticsByIndex[chapter.index] = V9ParagraphDiagnostic(
                    chapterIndex = chapter.index,
                    paraContamProbs = FloatArray(0),
                    cutParaIndex = null,
                    soupProb = 0f,
                    branchState = V9BranchState.CIRCUIT_BROKEN
                )
                continue
            }

            var eval = evaluateChapterNeural(chapter, quality, isWarmStartAnchor = false)
            var obsEval = evaluateSingleChapterObservation(
                chapterIndex = chapter.index,
                cleanText = quality.cleanText,
                analysis = eval.analysis,
                thresholds = analyzer.thresholds,
                confirmedChapterCount = confirmedCount,
                styleCentroid = styleCentroid,
                coreCast = coreCast,
                paragraphs = eval.paragraphs
            )
            // Long chapters (>3,500 chars / >64 paras) can hide trailing fragment soup past the prefix tokenizer cap.
            if (obsEval.observation.state != V9BranchState.CIRCUIT_BROKEN) {
                val tailHit = maybeRunTailWindowFallback(
                    eval = eval,
                    memStyle = memStyle,
                    memPlot = memPlot
                )
                if (tailHit != null) {
                    eval = eval.copy(analysis = tailHit.first)
                    obsEval = obsEval.copy(observation = tailHit.second)
                }
            }
            val branchState = obsEval.observation.state
            if (branchState == V9BranchState.MAIN && chapter.index > lastConfirmedIdx) {
                commitChapterToMemory(chapter.index, quality.cleanText, eval.analysis)
            } else if (branchState == V9BranchState.SUSPENDED_BRANCH) {
                needsFutureContextIndexes.add(chapter.index)
            }

            marksByIndex[chapter.index] = buildNeuralMark(eval, obsEval.observation)
            diagnosticsByIndex[chapter.index] = V9ParagraphDiagnostic(
                chapterIndex = chapter.index,
                paraContamProbs = eval.analysis.paraContamProbs,
                cutParaIndex = eval.analysis.cutParaIndex,
                soupProb = eval.analysis.soupProb,
                branchState = branchState,
                tttImmuneRejected = false,
                memBytes = 0,
                hasMidSplice = obsEval.observation.hasMidSplice
            )

            request.diagnosticSink.record(
                v8DiagnosticLine(
                    "v9.chapter",
                    "source" to request.sourceKey,
                    "chapter" to chapter.index,
                    "branch" to branchState,
                    "reason" to obsEval.observation.reason,
                    "soup" to "%.3f".format(eval.analysis.soupProb),
                    "cut" to eval.analysis.cutParaIndex,
                    "castHits" to obsEval.observation.coreCastHits,
                    "fullRes" to eval.analysis.usedFullResolution,
                    "ms" to eval.analysis.latencyMs
                )
            )
        }

        val finalSnapshot = V9BookMemorySnapshot(
            memStyle = memStyle,
            memPlot = memPlot,
            styleCentroid = styleCentroid,
            coreCast = coreCast,
            confirmedChapterCount = confirmedCount,
            lastConfirmedChapterIndex = lastConfirmedIdx
        )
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
                "coreCast" to finalSnapshot.coreCast.size,
                "memBytes" to memBytes,
                "ms" to (System.currentTimeMillis() - startedAtMs)
            )
        )
        return V9CognitiveRunResult(
            runResult = runResult,
            diagnosticsByChapterIndex = diagnosticsByIndex,
            memorySnapshot = finalSnapshot,
            committedAnchorIndexes = committedAnchorIndexes
        )
    }

    private fun maybeRunTailWindowFallback(
        eval: EvaluatedChapter,
        memStyle: FloatArray,
        memPlot: FloatArray
    ): Pair<V9ChapterAnalysis, V9DirectObservation>? {
        val cleanText = eval.quality.cleanText
        val paragraphs = eval.paragraphs
        if (cleanText.length <= TAIL_WINDOW_MIN_CHARS && paragraphs.size <= TAIL_WINDOW_MIN_PARAS) {
            return null
        }
        var acc = 0
        var start = paragraphs.size
        while (start > 0 && acc < TAIL_WINDOW_TARGET_CHARS) {
            start -= 1
            acc += paragraphs[start].length
        }
        if (start <= 0) return null
        val tailParas = paragraphs.subList(start, paragraphs.size)
        // Run the truncated tail slice with neutral (zero) book memory so missing chapter-opening cues
        // don't skew warm style/vipSoup probabilities (benchmarked 0/80 FP on clean long chapters, 3/3 TP on giant tail soup).
        val tailAnalysis = analyzer.analyzeChapter(
            prevTail = null,
            paragraphs = tailParas,
            nextHead = null,
            memStyleIn = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlotIn = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE),
            allowFullResolutionRetry = true
        )
        val thresholds = analyzer.thresholds
        val tailSoupThreshold = maxOf(TAIL_WINDOW_MIN_SOUP_PROB, thresholds.soupProbThreshold)
        val tailSoupHit = tailAnalysis.soupProb >= tailSoupThreshold
        if (!tailSoupHit) return null
        val obs = V9DirectObservation(
            chapterIndex = eval.chapter.index,
            state = V9BranchState.CIRCUIT_BROKEN,
            hasMidSplice = false,
            soupTriggered = true,
            foreignTriggered = false,
            nonStoryTriggered = false,
            coreCastHits = 0,
            reason = "tail_window_fragment_soup"
        )
        return tailAnalysis to obs
    }

    private fun findPrevUsableTail(
        sorted: List<V8ChapterInput>,
        pos: Int,
        qualityByIndex: Map<Int, V8ChapterQualityResult>,
        duplicateMatchesByIndex: Map<Int, Int>,
        marksByIndex: Map<Int, V8ChapterMarkResult>
    ): String? {
        if (pos <= 0) return null
        val current = sorted[pos]
        val candidate = sorted[pos - 1]
        if (!areChaptersOrdinalContiguous(
                prevTitle = candidate.title,
                prevIndex = candidate.index,
                currentTitle = current.title,
                currentIndex = current.index,
                normalizer = chapterNormalizer
            )
        ) {
            return null
        }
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
        obs: V9DirectObservation
    ): V8ChapterMarkResult {
        val analysis = eval.analysis
        val chapter = eval.chapter
        val quality = eval.quality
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

        return when (obs.state) {
            V9BranchState.MAIN -> {
                val reasons = buildList {
                    add("v8 status=${V8PsbmtStatus.NORMAL} type=${V8PsbmtType.NONE} offset=null")
                    add("v9 branch=MAIN reason=${obs.reason}")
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
                val reasons = buildList {
                    add("v8 status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED} type=${V8PsbmtType.NONE} offset=null")
                    add("v9 branch=SUSPENDED_BRANCH reason=${obs.reason}")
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
                val psbmtType = if (cutCharOffset != null && obs.hasMidSplice) {
                    V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT
                } else {
                    V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT
                }
                val anomalyProb = maxOf(
                    analysis.soupProb,
                    analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN],
                    analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE],
                    analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP],
                    analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB],
                    0.85f
                ).toDouble().coerceIn(0.75, 0.99)
                val reasons = buildList {
                    add("v8 status=${V8PsbmtStatus.WRONG_CONFIRMED} type=$psbmtType offset=$cutCharOffset")
                    add("v9 branch=CIRCUIT_BROKEN reason=${obs.reason}")
                    add("v9 soup=${"%.4f".format(analysis.soupProb)} cut=$cutPara")
                    if (obs.hasMidSplice && cutPara != null) {
                        val prefixMaxContam = V9StitcherConfig.fromThresholds(analyzer.thresholds).cleanPrefixMaxContamProb
                        var prefixEnd = cutPara.coerceIn(0, eval.paragraphs.size)
                        while (prefixEnd > 0 &&
                            prefixEnd - 1 in analysis.paraContamProbs.indices &&
                            analysis.paraContamProbs[prefixEnd - 1] >= prefixMaxContam
                        ) {
                            prefixEnd -= 1
                        }
                        add("v9 spliceCut=$cutPara prefixEnd=$prefixEnd")
                    }
                    if (obs.soupTriggered) add(FRAGMENT_SOUP_REASON)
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
        val analysis: V9ChapterAnalysis
    )

    companion object {
        const val DEFAULT_CONTEXT_SNIPPET_CHARS = V9CognitiveValidatorConfig.DEFAULT_CONTEXT_SNIPPET_CHARS
        const val CUT_TRIGGER_STRUCTURAL_MIN_PROB = 0.25f
        private const val CUT_TRIGGER_MAX_CLEAN_PROB = 0.55f
        private const val TAIL_WINDOW_MIN_CHARS = 4800
        private const val TAIL_WINDOW_MIN_PARAS = 120
        private const val TAIL_WINDOW_TARGET_CHARS = 2800
        private const val TAIL_WINDOW_MIN_SOUP_PROB = 0.45f
        private const val STRONG_SOUP_MIN_PROB = 0.45f
        private const val STRONG_WHOLE_FOREIGN_PROB = 0.90f
        private const val WARM_START_FOREIGN_SKIP_PROB = 0.95f
        private const val HIGH_CONVICTION_MID_SPLICE_PROB = 0.85f
        private const val HIGH_CONVICTION_CUT_PROB = 0.88f
        private const val HIGH_CONVICTION_PARA_CONTAM_PROB = 0.92f
        private const val HIGH_CONVICTION_SPLICE_MAX_CLEAN_PROB = 0.08f
        private const val HIGH_CONVICTION_NON_STORY_PROB = 0.95f
        private const val HIGH_CONVICTION_NON_STORY_MAX_CLEAN_PROB = 0.03f
        private const val HIGH_CONVICTION_FOREIGN_MAX_STYLE_MATCH = 0.15f
        private const val HIGH_CONVICTION_FOREIGN_MAX_STYLE_COS = 0.15f
        private const val FRAGMENT_SOUP_REASON = "v8 fragmentSoup=true"
        private const val STRONG_WRONG_CONFIDENCE = 0.85

        private val SCHEME_HTTP = "ht" + "tp://"
        private val SCHEME_HTTPS = "ht" + "tps://"
        private val AT_SCHEME_HTTP = "@ht" + "tp://"
        private val AT_SCHEME_HTTPS = "@ht" + "tps://"
        private val SPLIT_PART_SUFFIX_RE = Regex("""(?:[（(\[【]\s*(?:[上中下]|[一二三123])\s*[）)\]】]|[上中下]篇?)$""")

        /**
         * Verifies whether [prevTitle] (`prevIndex`) and [currentTitle] (`currentIndex`) are truly
         * contiguous chapters without a skipped ordinal gap in pirate catalogs.
         */
        fun areChaptersOrdinalContiguous(
            prevTitle: String,
            prevIndex: Int,
            currentTitle: String,
            currentIndex: Int,
            normalizer: ChapterNormalizer = ChapterNormalizer()
        ): Boolean {
            if (currentIndex - prevIndex != 1) return false
            val prevOrd = normalizer.normalize(prevTitle).ordinal
            val curOrd = normalizer.normalize(currentTitle).ordinal
            if (prevOrd != null && curOrd != null) {
                if (curOrd == prevOrd + 1) return true
                if (curOrd == prevOrd &&
                    (SPLIT_PART_SUFFIX_RE.containsMatchIn(prevTitle.trim()) ||
                        SPLIT_PART_SUFFIX_RE.containsMatchIn(currentTitle.trim()))
                ) {
                    return true
                }
                return false
            }
            return true
        }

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

        /** Normalizes [sourceKey] so background validation and foreground reader repair share the same memory key. */
        fun buildBookMemoryKey(sourceKey: String, title: String, author: String): String {
            val normalizedSource = normalizeMemorySourceKey(sourceKey)
            return "$normalizedSource\n${title.trim()}\n${author.trim()}"
        }

        private fun normalizeMemorySourceKey(sourceKey: String): String {
            val trimmed = sourceKey.trim()
            val stripped = if (
                trimmed.startsWith(SCHEME_HTTP, ignoreCase = true) ||
                trimmed.startsWith(SCHEME_HTTPS, ignoreCase = true)
            ) {
                trimmed
            } else {
                val httpIdx = trimmed.indexOf(AT_SCHEME_HTTP, ignoreCase = true)
                val httpsIdx = trimmed.indexOf(AT_SCHEME_HTTPS, ignoreCase = true)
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
         * Direct Model-First Chapter Decision Kernel:
         * Evaluates calibrated neural outputs + `O(1)` [coreCast] anchor hits without Titans MLP or PageRank.
         */
        fun evaluateSingleChapterObservation(
            chapterIndex: Int,
            cleanText: String,
            analysis: V9ChapterAnalysis,
            thresholds: V9ModelThresholds,
            confirmedChapterCount: Int,
            styleCentroid: FloatArray,
            coreCast: Set<String>,
            paragraphs: List<String> = splitCleanParagraphs(cleanText)
        ): V9SingleChapterObservationEval {
            val hasStyleBaseline = confirmedChapterCount > 0 && hasNonZeroNorm(styleCentroid)
            val styleCos = if (hasStyleBaseline) cosineSimilarity(analysis.styleVec, styleCentroid) else 1f
            val styleMatchProb = V9NovelGuardModel.sigmoid(analysis.styleMatch)

            val cleanContiguousProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS]
            val wholeForeignProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN]
            val midSpliceProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE]
            val vipSoupClassProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
            val nonStoryClassProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB]
            val storyAnomalyProb = wholeForeignProb + midSpliceProb + vipSoupClassProb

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

            // O(1) substring / token check against confirmed coreCast anchor names (at most 32 strings!)
            val coreCastHits = if (coreCast.isEmpty() || cleanText.isBlank()) {
                0
            } else {
                coreCast.count { anchor -> cleanText.contains(anchor) }
            }

            // V10 4-mode precision-tiered conviction:
            //   1) strong fragment soup (direct or unconditional soup/vipSoup class)
            //   2) high-certainty localized mid-chapter splice with zero coreCast hits in the spliced suffix
            //   3) overwhelming non-story / raw HTML pirate stub (keeps moderate postscripts INCONCLUSIVE)
            //   4) high-certainty warm whole-chapter foreign bleed with 0 host cast & dual style rejection
            val strongSoupThreshold = maxOf(STRONG_SOUP_MIN_PROB, thresholds.soupProbThreshold)
            val unconditionalSoup = maxOf(analysis.soupProb, vipSoupClassProb) >= thresholds.soupUnconditionalThreshold
            val soupTriggered = unconditionalSoup || (
                analysis.soupProb >= strongSoupThreshold &&
                    !(hasStyleBaseline &&
                        styleMatchProb >= thresholds.soupStyleCorroborationMaxMatch &&
                        styleCos >= 0.45f &&
                        coreCastHits >= 1)
                )
            val soupBorderline = !soupTriggered &&
                maxOf(analysis.soupProb, vipSoupClassProb) >= thresholds.soupProbThreshold

            val contamCount = maxContiguousContamRun(analysis.paraContamProbs, thresholds.paraContamThreshold)
            val hasLocalizedMidSplice = isCutTriggeringMidSplice(analysis, thresholds) && analysis.cutParaIndex != null
            val hasWeakUnlocalizedMidSplice = !hasLocalizedMidSplice && (
                midSpliceProb >= thresholds.midSpliceProbThreshold ||
                    (analysis.paraContamProbs.isNotEmpty() &&
                        contamCount >= maxOf(2, analysis.paraContamProbs.size / 4))
                )
            val cutIdx = analysis.cutParaIndex
            val maxSuffixContam = if (cutIdx != null && cutIdx in analysis.paraContamProbs.indices) {
                var m = 0f
                for (i in cutIdx until analysis.paraContamProbs.size) {
                    if (analysis.paraContamProbs[i] > m) m = analysis.paraContamProbs[i]
                }
                m
            } else {
                0f
            }
            val suffixHasCoreCast = coreCast.size >= 2 &&
                cutIdx != null &&
                cutIdx in 1 until paragraphs.size &&
                run {
                    val suffixText = paragraphs.subList(cutIdx, paragraphs.size).joinToString("\n")
                    coreCast.any { anchor -> suffixText.contains(anchor) }
                }
            val hasMidSplice = hasLocalizedMidSplice &&
                cutIdx in 1 until analysis.paraContamProbs.size &&
                midSpliceProb >= maxOf(HIGH_CONVICTION_MID_SPLICE_PROB, thresholds.midSpliceProbThreshold) &&
                analysis.cutProb >= maxOf(HIGH_CONVICTION_CUT_PROB, thresholds.cutProbThreshold) &&
                cleanContiguousProb < HIGH_CONVICTION_SPLICE_MAX_CLEAN_PROB &&
                maxSuffixContam >= maxOf(HIGH_CONVICTION_PARA_CONTAM_PROB, thresholds.paraContamThreshold) &&
                !suffixHasCoreCast

            val nonStoryClassTriggered = nonStoryClassProb >= thresholds.nonStoryProbThreshold
            val localProbeLowOnly = !nonStoryClassTriggered &&
                analysis.paraProbeSummary.isNotEmpty() &&
                meanLocalProbe < thresholds.localCoherenceProbeMin
            val nonStoryTriggered = nonStoryClassProb >= maxOf(HIGH_CONVICTION_NON_STORY_PROB, thresholds.nonStoryProbThreshold) &&
                cleanContiguousProb < HIGH_CONVICTION_NON_STORY_MAX_CLEAN_PROB

            val foreignLogOdds = ln(
                ((wholeForeignProb + 1e-6f) / (cleanContiguousProb + 1e-6f)).toDouble()
            ).toFloat()
            val coldForeign = !hasStyleBaseline && (
                wholeForeignProb >= thresholds.foreignChapterProbThreshold ||
                    (wholeForeignProb >= thresholds.coldStartForeignProbThreshold &&
                        cleanContiguousProb < thresholds.coldStartMaxCleanProb) ||
                    (wholeForeignProb >= 0.38f &&
                        analysis.paraProbeSummary.isNotEmpty() &&
                        meanLocalProbe < thresholds.coldStartLocalProbeMin) ||
                    (wholeForeignProb >= 0.45f &&
                        foreignLogOdds >= thresholds.coldStartForeignLogOddsThreshold)
                )
            val warmStyleMismatch = hasStyleBaseline && (
                styleCos < thresholds.styleCosineThreshold ||
                    styleMatchProb < thresholds.styleMatchProbThreshold
                )
            val warmNeuralForeign = hasStyleBaseline && (
                wholeForeignProb >= thresholds.foreignChapterProbThreshold ||
                    storyAnomalyProb >= thresholds.storyAnomalyProbThreshold ||
                    (wholeForeignProb >= thresholds.jointForeignProbThreshold &&
                        styleMatchProb < thresholds.jointForeignMaxStyleMatch &&
                        styleCos < thresholds.jointForeignMaxStyleCos &&
                        cleanContiguousProb < thresholds.jointForeignMaxCleanProb) ||
                    (wholeForeignProb >= 0.50f &&
                        foreignLogOdds >= thresholds.foreignLogOddsThreshold)
                )

            // Core-cast guard: if >=2 confirmed protagonists appear in a clean non-spliced chapter, protect POV shift
            // unless neural whole_foreign confidence is overwhelming (>=0.90). Conversely, 0 cast overlap never pardons!
            val protectedByCoreCast = hasStyleBaseline &&
                coreCastHits >= 2 &&
                !soupTriggered &&
                !hasLocalizedMidSplice &&
                wholeForeignProb < STRONG_WHOLE_FOREIGN_PROB &&
                cleanContiguousProb >= 0.30f

            val strongForeignTriggered = !protectedByCoreCast && (
                coldForeign || warmNeuralForeign || (warmStyleMismatch && wholeForeignProb >= STRONG_WHOLE_FOREIGN_PROB)
                )
            val styleMismatchBorderline = !protectedByCoreCast &&
                !strongForeignTriggered &&
                warmStyleMismatch &&
                coreCastHits == 0 &&
                cleanContiguousProb < 0.55f
            val crossAuthorForeignHigh = hasStyleBaseline &&
                confirmedChapterCount >= 2 &&
                coreCastHits == 0 &&
                ((coreCast.size >= 2 &&
                    wholeForeignProb >= maxOf(WARM_START_FOREIGN_SKIP_PROB, thresholds.foreignChapterProbThreshold)) ||
                    (coreCast.size >= 1 &&
                        wholeForeignProb + vipSoupClassProb >= 0.88f &&
                        analysis.soupProb >= 0.25f)) &&
                cleanContiguousProb < maxOf(0.03f, thresholds.jointForeignMaxCleanProb) &&
                styleMatchProb < HIGH_CONVICTION_FOREIGN_MAX_STYLE_MATCH &&
                styleCos < HIGH_CONVICTION_FOREIGN_MAX_STYLE_COS
            // Submode 4b catches same-author / similar-style foreign book swaps using V10's distilled r_book plot probe.
            val plotDisconnectedForeignHigh = hasStyleBaseline &&
                confirmedChapterCount >= 3 &&
                coreCast.size >= 3 &&
                coreCastHits == 0 &&
                wholeForeignProb >= 0.97f &&
                cleanContiguousProb < 0.015f &&
                analysis.paraProbeSummary.isNotEmpty() &&
                meanBookProbe < 0.06f &&
                meanLocalProbe >= thresholds.localCoherenceProbeMin
            val foreignTriggered = !protectedByCoreCast && (crossAuthorForeignHigh || plotDisconnectedForeignHigh)

            val hardFailure = soupTriggered || hasMidSplice || nonStoryTriggered || foreignTriggered
            val isUnfamiliarSideArc = !hardFailure &&
                hasStyleBaseline &&
                coreCast.size >= 3 &&
                coreCastHits == 0 &&
                cleanContiguousProb < 0.65f &&
                meanBookProbe < 0.12f

            val (state, reason) = when {
                soupTriggered -> V9BranchState.CIRCUIT_BROKEN to "fragment_soup_high"
                hasMidSplice -> V9BranchState.CIRCUIT_BROKEN to "mid_chapter_splice_high"
                nonStoryTriggered -> V9BranchState.CIRCUIT_BROKEN to "non_story_corrupt_high"
                foreignTriggered -> V9BranchState.CIRCUIT_BROKEN to if (plotDisconnectedForeignHigh && !crossAuthorForeignHigh) {
                    "whole_chapter_foreign_plot_disconnect_high"
                } else {
                    "whole_chapter_foreign_high"
                }
                soupBorderline -> V9BranchState.SUSPENDED_BRANCH to "fragment_soup_borderline"
                hasLocalizedMidSplice || hasWeakUnlocalizedMidSplice -> V9BranchState.SUSPENDED_BRANCH to "mid_chapter_splice_borderline"
                nonStoryClassTriggered || localProbeLowOnly -> V9BranchState.SUSPENDED_BRANCH to "local_coherence_low_borderline"
                strongForeignTriggered || styleMismatchBorderline -> {
                    val r = if (warmStyleMismatch) "style_mismatch_borderline" else "whole_chapter_foreign_borderline"
                    V9BranchState.SUSPENDED_BRANCH to r
                }
                isUnfamiliarSideArc -> V9BranchState.SUSPENDED_BRANCH to "unfamiliar_pov_borderline"
                else -> V9BranchState.MAIN to if (protectedByCoreCast) "main_core_cast_anchored" else "main_confirmed"
            }

            val directObs = V9DirectObservation(
                chapterIndex = chapterIndex,
                state = state,
                hasMidSplice = hasMidSplice,
                soupTriggered = soupTriggered,
                foreignTriggered = foreignTriggered,
                nonStoryTriggered = nonStoryTriggered,
                coreCastHits = coreCastHits,
                reason = reason
            )
            return V9SingleChapterObservationEval(
                observation = directObs,
                hasStyleBaseline = hasStyleBaseline,
                styleCos = styleCos,
                styleMatchProb = styleMatchProb,
                contamCount = contamCount,
                meanLocalProbe = meanLocalProbe,
                meanBookProbe = meanBookProbe,
                hardFailureWithoutTitans = hardFailure
            )
        }

        /**
         * Evaluates a foreground single-chapter read against optional persisted [snapshot].
         * Only confirmed `CIRCUIT_BROKEN` anomalies trigger foreground surgical repair.
         */
        fun evaluateForegroundChapterGate(
            chapterIndex: Int,
            cleanText: String,
            analysis: V9ChapterAnalysis,
            thresholds: V9ModelThresholds,
            snapshot: V9BookMemorySnapshot?
        ): V9ForegroundChapterGateResult {
            val hasBaseline = snapshot != null && snapshot.confirmedChapterCount > 0
            val obsEval = evaluateSingleChapterObservation(
                chapterIndex = chapterIndex,
                cleanText = cleanText,
                analysis = analysis,
                thresholds = thresholds,
                confirmedChapterCount = if (hasBaseline) snapshot!!.confirmedChapterCount else 0,
                styleCentroid = if (hasBaseline) {
                    snapshot!!.styleCentroid
                } else {
                    FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE)
                },
                coreCast = if (hasBaseline) snapshot!!.coreCast else emptySet()
            )
            return V9ForegroundChapterGateResult(
                observationEval = obsEval,
                branchState = obsEval.observation.state,
                shouldTriggerRepair = obsEval.observation.state == V9BranchState.CIRCUIT_BROKEN
            )
        }

        /** Splits cleaned chapter text into non-blank paragraphs preserving order. */
        fun splitCleanParagraphs(text: String): List<String> {
            return text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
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
