package com.ldp.reader.source

import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityType
import com.ldp.reader.sourceengine.content.v8.V8CleanAction
import com.ldp.reader.sourceengine.content.v8.V8DiagnosticSink
import com.ldp.reader.sourceengine.content.v8.V8NovelStateOutputType
import com.ldp.reader.sourceengine.content.v8.V8PsbmtStatus
import com.ldp.reader.sourceengine.content.v8.V8PsbmtType
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v8.V8SourceRunResult
import com.ldp.reader.sourceengine.content.v9.V9BookMemorySnapshot
import com.ldp.reader.sourceengine.content.v9.V9BookMemoryStore
import com.ldp.reader.sourceengine.content.v9.V9BranchState
import com.ldp.reader.sourceengine.content.v9.V9ChapterDescriptor
import com.ldp.reader.sourceengine.content.v9.V9CognitiveChapterValidator
import com.ldp.reader.sourceengine.content.v9.V9CognitiveRunResult
import com.ldp.reader.sourceengine.content.v9.V9DynamicProbeConfig
import com.ldp.reader.sourceengine.content.v9.V9DynamicProbePlanner
import com.ldp.reader.sourceengine.content.v9.V9ParagraphDiagnostic
import com.ldp.reader.sourceengine.content.v9.V9ProbeWindow
import com.ldp.reader.sourceengine.model.SourceChapter
import com.ldp.reader.utils.MD5Utils
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * System 2 of the decoupled chapter guard pipeline: 100% network-free local-cache V9 inference
 * engine. Consumes locally cached `.txt` chapters strictly in ascending sequential order, preserves
 * cold/warm `V9BookMemorySnapshot` continuity, and emits V9-native sequential marks.
 */
internal class SourceEngineV9LocalInferenceEngine(
    private val wrongChapterAnalysisEnabled: () -> Boolean,
    private val readCachedChapterText: (List<String>, SourceChapter) -> String?,
    private val runV9Validator: (V8SourceRunRequest) -> V8SourceRunResult,
    private val v9MemoryStoreProvider: () -> V9BookMemoryStore?,
    private val v8MarkCacheProvider: () -> SourceEngineV8MarkCache,
    private val inferenceSemaphore: Semaphore,
    private val runV9CognitiveValidator: (
        (V8SourceRunRequest, V9BookMemorySnapshot?, Boolean?) -> V9CognitiveRunResult
    )? = null,
    private val dynamicProbeConfig: V9DynamicProbeConfig = V9DynamicProbeConfig()
) {
    data class InferenceSummary(
        val phase: SourceEngineV8ScanPhase,
        val marks: List<V8ChapterMarkResult>,
        val processedCount: Int,
        val targetCount: Int,
        val wrongCount: Int,
        val usedNetwork: Boolean = false,
        val earlyStoppedHealthy: Boolean = false,
        val diagnosticsByChapterIndex: Map<Int, V9ParagraphDiagnostic> = emptyMap(),
        val dynamicProbeUsed: Boolean = false,
        val evaluatedChapterCount: Int = processedCount
    )

    suspend fun inferFromLocalCache(
        resolved: ResolvedSourceBook,
        storyChapters: List<SourceChapter>,
        cacheBookIds: List<String>,
        cacheIdentity: SourceEngineV8MarkCache.Identity,
        sourceKey: String,
        memorySourceKey: String,
        wakeChannel: ReceiveChannel<Unit>,
        downloadDone: AtomicBoolean,
        onMarksUpdated: (marks: List<V8ChapterMarkResult>, coveredIndexes: Set<Int>) -> Unit = { _, _ -> },
        onProgress: (SourceEngineV8ScanProgress) -> Unit = {},
        onQualitySummary: (marks: List<V8ChapterMarkResult>, firstBadIndex: Int?) -> Unit = { _, _ -> },
        diagnosticSink: V8DiagnosticSink = V8DiagnosticSink { },
        focusChapterIndex: Int = -1,
        requestPriorityDownload: (Collection<Int>) -> Unit = {},
        failedDownloadPositionsProvider: () -> Set<Int> = { emptySet() },
        onDiagnosticsUpdated: (Map<Int, V9ParagraphDiagnostic>) -> Unit = {}
    ): InferenceSummary {
        if (!wrongChapterAnalysisEnabled()) {
            return InferenceSummary(
                phase = SourceEngineV8ScanPhase.CANCELLED,
                marks = emptyList(),
                processedCount = 0,
                targetCount = storyChapters.size,
                wrongCount = 0
            )
        }
        if (storyChapters.isEmpty()) {
            onProgress(
                SourceEngineV8ScanProgress(
                    phase = SourceEngineV8ScanPhase.COMPLETED,
                    processed = 0,
                    target = 0,
                    wrong = 0,
                    progressPercent = 100
                )
            )
            return InferenceSummary(
                phase = SourceEngineV8ScanPhase.COMPLETED,
                marks = emptyList(),
                processedCount = 0,
                targetCount = 0,
                wrongCount = 0
            )
        }

        val orderedTargetIndexes = storyChapters.map { it.index }
        val allTargetSet = orderedTargetIndexes.toSet()
        val targetCount = orderedTargetIndexes.size

        val existingCached = v8MarkCacheProvider().load(cacheIdentity)
        val marksByIndex = LinkedHashMap<Int, V8ChapterMarkResult>(targetCount)
        val processedIndexes = LinkedHashSet<Int>(targetCount)
        val cumulativeFingerprints = LinkedHashMap<Int, SourceEngineV8MarkCache.InputFingerprint>(targetCount)
        val cumulativeLengths = LinkedHashMap<Int, Int>(targetCount)

        if (existingCached != null) {
            existingCached.marks.forEach { mark ->
                if (mark.chapterIndex in allTargetSet) {
                    marksByIndex[mark.chapterIndex] = mark
                }
            }
            existingCached.targetChapterIndexes.forEach { idx ->
                if (idx in allTargetSet) {
                    processedIndexes.add(idx)
                }
            }
            cumulativeFingerprints.putAll(existingCached.inputFingerprintsByChapterIndex)
            existingCached.inputFingerprintsByChapterIndex.forEach { (idx, fp) ->
                cumulativeLengths[idx] = fp.normalizedLength
            }
        }

        val hasDecisiveCachedMark = marksByIndex.values.any { it.state != V8ChapterMarkState.INCONCLUSIVE }
        if (processedIndexes.size == allTargetSet.size && allTargetSet.isNotEmpty() && hasDecisiveCachedMark) {
            val cachedMarks = orderedTargetIndexes.mapNotNull { marksByIndex[it] }
            val wrongCount = cachedMarks.count { it.state.isBadForTail }
            onMarksUpdated(cachedMarks, processedIndexes.toSet())
            onProgress(
                SourceEngineV8ScanProgress(
                    phase = SourceEngineV8ScanPhase.CACHE_HIT,
                    processed = targetCount,
                    target = targetCount,
                    wrong = wrongCount,
                    progressPercent = 100
                )
            )
            AiBridgeTrace.event(
                "source_v9_local_inference_cache_hit",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceKey,
                    "marks" to cachedMarks.size,
                    "wrong" to wrongCount
                )
            )
            return InferenceSummary(
                phase = SourceEngineV8ScanPhase.CACHE_HIT,
                marks = cachedMarks,
                processedCount = targetCount,
                targetCount = targetCount,
                wrongCount = wrongCount
            )
        }

        val memoryKey = V9CognitiveChapterValidator.buildBookMemoryKey(
            sourceKey = memorySourceKey,
            title = resolved.detail.name,
            author = resolved.detail.author
        )
        var coldAnchorBootstrapped = hasWarmSnapshot(memoryKey)
        val earlyAnchorCount = minOf(EARLY_ANCHOR_COUNT, storyChapters.size)
        val earlyAnchorIndexes = (0 until earlyAnchorCount).map { storyChapters[it].index }.toSet()

        fun cachedTextAt(pos: Int): String? {
            val chapter = storyChapters.getOrNull(pos) ?: return null
            return readCachedChapterText(cacheBookIds, chapter)?.takeIf { it.isNotBlank() }
        }

        val cognitiveRunner = runV9CognitiveValidator
        if (cognitiveRunner != null &&
            V9DynamicProbePlanner.shouldUseDynamicProbe(storyChapters.size, dynamicProbeConfig.shortBookThreshold)
        ) {
            return inferWithDynamicProbe(
                resolved = resolved,
                storyChapters = storyChapters,
                orderedTargetIndexes = orderedTargetIndexes,
                cacheIdentity = cacheIdentity,
                sourceKey = sourceKey,
                memorySourceKey = memorySourceKey,
                wakeChannel = wakeChannel,
                downloadDone = downloadDone,
                focusChapterIndex = focusChapterIndex,
                cachedTextAt = ::cachedTextAt,
                cognitiveRunner = cognitiveRunner,
                requestPriorityDownload = requestPriorityDownload,
                failedDownloadPositionsProvider = failedDownloadPositionsProvider,
                onMarksUpdated = onMarksUpdated,
                onDiagnosticsUpdated = onDiagnosticsUpdated,
                onProgress = onProgress,
                onQualitySummary = onQualitySummary,
                diagnosticSink = diagnosticSink
            )
        }

        val diagnosticsByIndex = LinkedHashMap<Int, V9ParagraphDiagnostic>()

        onProgress(
            SourceEngineV8ScanProgress(
                phase = SourceEngineV8ScanPhase.RUNNING,
                processed = processedIndexes.size.coerceAtMost(targetCount),
                target = targetCount,
                wrong = marksByIndex.values.count { it.state.isBadForTail },
                progressPercent = runningPercent(processedIndexes.size, targetCount)
            )
        )

        var chunkCount = 0
        while (true) {
            coroutineContext.ensureActive()
            if (!wrongChapterAnalysisEnabled()) {
                onProgress(
                    SourceEngineV8ScanProgress(
                        phase = SourceEngineV8ScanPhase.CANCELLED,
                        processed = processedIndexes.size.coerceAtMost(targetCount),
                        target = targetCount,
                        wrong = marksByIndex.values.count { it.state.isBadForTail }
                    )
                )
                return InferenceSummary(
                    phase = SourceEngineV8ScanPhase.CANCELLED,
                    marks = orderedTargetIndexes.mapNotNull { marksByIndex[it] },
                    processedCount = processedIndexes.size,
                    targetCount = targetCount,
                    wrongCount = marksByIndex.values.count { it.state.isBadForTail }
                )
            }

            val firstUnprocessedPos = storyChapters.indices.firstOrNull { pos ->
                storyChapters[pos].index !in processedIndexes
            } ?: break

            if (!coldAnchorBootstrapped) {
                val earlyAnchorsCached = (0 until earlyAnchorCount).all { pos -> cachedTextAt(pos) != null }
                if (!earlyAnchorsCached) {
                    if (!downloadDone.get()) {
                        val recv = wakeChannel.receiveCatching()
                        if (recv.isClosed && !downloadDone.get()) break
                        continue
                    }
                    val totalCached = storyChapters.indices.count { pos -> cachedTextAt(pos) != null }
                    if (totalCached < MIN_COLD_START_CACHED_CHAPTERS) {
                        break
                    }
                }
            }

            val firstCachedText = cachedTextAt(firstUnprocessedPos)
            val startPos = if (firstCachedText != null) {
                firstUnprocessedPos
            } else if (!downloadDone.get()) {
                val recv = wakeChannel.receiveCatching()
                if (recv.isClosed && !downloadDone.get()) break
                continue
            } else {
                (firstUnprocessedPos until storyChapters.size).firstOrNull { pos ->
                    storyChapters[pos].index !in processedIndexes && cachedTextAt(pos) != null
                } ?: break
            }

            val chunkPositions = ArrayList<Int>(CHUNK_SIZE)
            val chunkTexts = ArrayList<String>(CHUNK_SIZE)
            var cursor = startPos
            while (cursor < storyChapters.size && chunkPositions.size < CHUNK_SIZE) {
                val ch = storyChapters[cursor]
                if (ch.index in processedIndexes) break
                val text = cachedTextAt(cursor) ?: break
                chunkPositions.add(cursor)
                chunkTexts.add(text)
                cursor += 1
            }
            if (chunkPositions.isEmpty()) continue

            val prevPos = startPos - 1
            val prevContextInput = if (prevPos >= 0) {
                val prevCh = storyChapters[prevPos]
                val prevMark = marksByIndex[prevCh.index]
                val prevAllowed = prevMark == null || (
                    prevMark.state != V8ChapterMarkState.WRONG &&
                        prevMark.state != V8ChapterMarkState.BAD_EXTRACTION &&
                        prevMark.state != V8ChapterMarkState.NON_STORY
                    )
                if (prevAllowed) {
                    cachedTextAt(prevPos)?.let { prevText ->
                        V8ChapterInput(
                            index = prevCh.index,
                            title = prevCh.name,
                            content = prevText
                        )
                    }
                } else {
                    null
                }
            } else {
                null
            }

            val markableInputs = chunkPositions.mapIndexed { idx, pos ->
                val ch = storyChapters[pos]
                V8ChapterInput(
                    index = ch.index,
                    title = ch.name,
                    content = chunkTexts[idx]
                )
            }
            val markableIndexes = markableInputs.mapTo(LinkedHashSet(markableInputs.size)) { it.index }
            val isColdChunk = !coldAnchorBootstrapped
            val contextIndexes = if (isColdChunk) {
                earlyAnchorIndexes.intersect(markableIndexes).ifEmpty {
                    markableInputs.take(EARLY_ANCHOR_COUNT).mapTo(LinkedHashSet()) { it.index }
                }
            } else {
                emptySet()
            }
            val allChunkInputs = if (prevContextInput != null && prevContextInput.index !in markableIndexes) {
                listOf(prevContextInput) + markableInputs
            } else {
                markableInputs
            }

            val request = V8SourceRunRequest(
                title = resolved.detail.name,
                author = resolved.detail.author,
                sourceKey = sourceKey,
                chapters = allChunkInputs,
                markableChapterIndexes = markableIndexes,
                contextChapterIndexes = contextIndexes,
                diagnosticSink = diagnosticSink,
                memorySourceKey = memorySourceKey
            )
            val (result, windowDiagnostics) = inferenceSemaphore.withPermit {
                coroutineContext.ensureActive()
                if (cognitiveRunner != null) {
                    val cognitiveOut = cognitiveRunner(request, null, null)
                    cognitiveOut.runResult to cognitiveOut.diagnosticsByChapterIndex
                } else {
                    runV9Validator(request) to emptyMap()
                }
            }
            if (windowDiagnostics.isNotEmpty()) {
                diagnosticsByIndex.putAll(windowDiagnostics)
                onDiagnosticsUpdated(windowDiagnostics)
            }

            coldAnchorBootstrapped = true
            chunkCount += 1

            // Keep V9-native sequential marks without V8TailBoundarySelector stabilization interference.
            result.marks.forEach { mark ->
                if (mark.chapterIndex in markableIndexes) {
                    marksByIndex[mark.chapterIndex] = mark
                }
            }
            processedIndexes.addAll(markableIndexes)

            cumulativeFingerprints.putAll(SourceEngineV8ValidationDigest.computeInputFingerprints(markableInputs))
            markableInputs.forEach { input ->
                cumulativeLengths[input.index] = input.content.length
            }

            val currentMarks = orderedTargetIndexes.mapNotNull { marksByIndex[it] }
            val hasDecisive = currentMarks.any { it.state != V8ChapterMarkState.INCONCLUSIVE }
            if (hasDecisive) {
                onMarksUpdated(currentMarks, processedIndexes.toSet())
                val cacheable = SourceEngineV8MarkCachePolicy.cacheableMarks(currentMarks, cumulativeLengths)
                if (cacheable.isNotEmpty()) {
                    v8MarkCacheProvider().save(
                        identity = cacheIdentity,
                        sourceLabel = sourceKey,
                        marks = currentMarks,
                        contentDigest = checkpointDigest(processedIndexes, cumulativeFingerprints),
                        targetChapterIndexes = processedIndexes.sorted(),
                        inputFingerprintsByChapterIndex = cumulativeFingerprints
                    )
                }
            }

            val wrongSoFar = currentMarks.count { it.state.isBadForTail }
            onProgress(
                SourceEngineV8ScanProgress(
                    phase = SourceEngineV8ScanPhase.RUNNING,
                    processed = processedIndexes.size.coerceAtMost(targetCount),
                    target = targetCount,
                    wrong = wrongSoFar,
                    progressPercent = runningPercent(processedIndexes.size, targetCount)
                )
            )
            AiBridgeTrace.event(
                "source_v9_local_inference_chunk",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "chunk" to chunkCount,
                    "chunkSize" to markableInputs.size,
                    "coldStart" to isColdChunk,
                    "prevContext" to (prevContextInput != null),
                    "processed" to processedIndexes.size,
                    "target" to targetCount,
                    "wrong" to wrongSoFar
                )
            )
        }

        if (!wrongChapterAnalysisEnabled()) {
            onProgress(
                SourceEngineV8ScanProgress(
                    phase = SourceEngineV8ScanPhase.CANCELLED,
                    processed = processedIndexes.size.coerceAtMost(targetCount),
                    target = targetCount,
                    wrong = marksByIndex.values.count { it.state.isBadForTail }
                )
            )
            return InferenceSummary(
                phase = SourceEngineV8ScanPhase.CANCELLED,
                marks = orderedTargetIndexes.mapNotNull { marksByIndex[it] },
                processedCount = processedIndexes.size,
                targetCount = targetCount,
                wrongCount = marksByIndex.values.count { it.state.isBadForTail }
            )
        }

        val finalMarks = orderedTargetIndexes.mapNotNull { marksByIndex[it] }
        val hasDecisiveFinal = finalMarks.any { it.state != V8ChapterMarkState.INCONCLUSIVE }
        if (!hasDecisiveFinal) {
            onProgress(
                SourceEngineV8ScanProgress(
                    phase = SourceEngineV8ScanPhase.FAILED,
                    processed = processedIndexes.size.coerceAtMost(targetCount),
                    target = targetCount,
                    wrong = 0
                )
            )
            return InferenceSummary(
                phase = SourceEngineV8ScanPhase.FAILED,
                marks = finalMarks,
                processedCount = processedIndexes.size,
                targetCount = targetCount,
                wrongCount = 0
            )
        }

        onMarksUpdated(finalMarks, processedIndexes.toSet())
        val cacheableFinal = SourceEngineV8MarkCachePolicy.cacheableMarks(finalMarks, cumulativeLengths)
        if (cacheableFinal.isNotEmpty()) {
            v8MarkCacheProvider().save(
                identity = cacheIdentity,
                sourceLabel = sourceKey,
                marks = finalMarks,
                contentDigest = checkpointDigest(processedIndexes, cumulativeFingerprints),
                targetChapterIndexes = processedIndexes.sorted(),
                inputFingerprintsByChapterIndex = cumulativeFingerprints
            )
        }
        val firstBadIndex = finalMarks.firstOrNull { it.state.isBadForTail }?.chapterIndex
        onQualitySummary(finalMarks, firstBadIndex)

        val finalWrongCount = finalMarks.count { it.state.isBadForTail }
        onProgress(
            SourceEngineV8ScanProgress(
                phase = SourceEngineV8ScanPhase.COMPLETED,
                processed = processedIndexes.size.coerceAtMost(targetCount),
                target = targetCount,
                wrong = finalWrongCount,
                progressPercent = 100
            )
        )
        AiBridgeTrace.state(
            "source_v9_local_inference_finished",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "source" to sourceKey,
                "dynamicProbe" to false,
                "earlyStoppedHealthy" to false,
                "chunks" to chunkCount,
                "evaluated" to processedIndexes.size,
                "processed" to processedIndexes.size,
                "total" to targetCount,
                "target" to targetCount,
                "wrong" to finalWrongCount,
                "badTail" to firstBadIndex?.plus(1)
            )
        )
        return InferenceSummary(
            phase = SourceEngineV8ScanPhase.COMPLETED,
            marks = finalMarks,
            processedCount = processedIndexes.size,
            targetCount = targetCount,
            wrongCount = finalWrongCount,
            earlyStoppedHealthy = false,
            diagnosticsByChapterIndex = diagnosticsByIndex,
            dynamicProbeUsed = false,
            evaluatedChapterCount = processedIndexes.size
        )
    }

    private suspend fun inferWithDynamicProbe(
        resolved: ResolvedSourceBook,
        storyChapters: List<SourceChapter>,
        orderedTargetIndexes: List<Int>,
        cacheIdentity: SourceEngineV8MarkCache.Identity,
        sourceKey: String,
        memorySourceKey: String,
        wakeChannel: ReceiveChannel<Unit>,
        downloadDone: AtomicBoolean,
        focusChapterIndex: Int,
        cachedTextAt: (Int) -> String?,
        cognitiveRunner: (V8SourceRunRequest, V9BookMemorySnapshot?, Boolean?) -> V9CognitiveRunResult,
        requestPriorityDownload: (Collection<Int>) -> Unit,
        failedDownloadPositionsProvider: () -> Set<Int>,
        onMarksUpdated: (marks: List<V8ChapterMarkResult>, coveredIndexes: Set<Int>) -> Unit,
        onDiagnosticsUpdated: (Map<Int, V9ParagraphDiagnostic>) -> Unit,
        onProgress: (SourceEngineV8ScanProgress) -> Unit,
        onQualitySummary: (marks: List<V8ChapterMarkResult>, firstBadIndex: Int?) -> Unit,
        diagnosticSink: V8DiagnosticSink
    ): InferenceSummary {
        val targetCount = orderedTargetIndexes.size
        val descriptors = storyChapters.mapIndexed { pos, ch ->
            V9ChapterDescriptor(position = pos, chapterIndex = ch.index, title = ch.name)
        }
        val focusPos = if (focusChapterIndex >= 0) {
            storyChapters.indexOfFirst { it.index == focusChapterIndex }
                .takeIf { it >= 0 }
                ?: focusChapterIndex.takeIf { it in storyChapters.indices }
        } else {
            null
        }
        val planner = V9DynamicProbePlanner(
            chapters = descriptors,
            focusPosition = focusPos,
            config = dynamicProbeConfig
        )
        val marksByIndex = LinkedHashMap<Int, V8ChapterMarkResult>()
        val diagnosticsByIndex = LinkedHashMap<Int, V9ParagraphDiagnostic>()
        val processedIndexes = LinkedHashSet<Int>()
        val cumulativeFingerprints = LinkedHashMap<Int, SourceEngineV8MarkCache.InputFingerprint>()
        val cumulativeLengths = LinkedHashMap<Int, Int>()
        val positionByChapterIndex = storyChapters.mapIndexed { pos, ch -> ch.index to pos }.toMap()

        onProgress(
            SourceEngineV8ScanProgress(
                phase = SourceEngineV8ScanPhase.RUNNING,
                processed = 0,
                target = targetCount,
                wrong = 0,
                progressPercent = 0
            )
        )

        suspend fun waitForPositions(requiredPositions: List<Int>): Boolean {
            if (requiredPositions.isEmpty()) return true
            while (true) {
                coroutineContext.ensureActive()
                if (!wrongChapterAnalysisEnabled()) return false
                val failed = failedDownloadPositionsProvider()
                val missing = requiredPositions.filter { pos ->
                    pos in storyChapters.indices && cachedTextAt(pos) == null && pos !in failed
                }
                if (missing.isEmpty()) return true
                requestPriorityDownload(missing)
                if (downloadDone.get()) return true
                val recv = wakeChannel.receiveCatching()
                if (recv.isClosed && !downloadDone.get()) return true
            }
        }

        // Wait until the P1 probe pack (Phase 0 baseline + Round 1 radar) is fully cached on disk.
        val p1Positions = planner.initialP1RequiredPositions()
        if (!waitForPositions(p1Positions)) {
            onProgress(
                SourceEngineV8ScanProgress(
                    phase = SourceEngineV8ScanPhase.CANCELLED,
                    processed = 0,
                    target = targetCount,
                    wrong = 0
                )
            )
            return InferenceSummary(
                phase = SourceEngineV8ScanPhase.CANCELLED,
                marks = emptyList(),
                processedCount = 0,
                targetCount = targetCount,
                wrongCount = 0,
                dynamicProbeUsed = true,
                evaluatedChapterCount = 0
            )
        }

        var cleanBaselineSnapshot: V9BookMemorySnapshot? = null
        var windowCount = 0
        while (true) {
            coroutineContext.ensureActive()
            if (!wrongChapterAnalysisEnabled()) {
                onProgress(
                    SourceEngineV8ScanProgress(
                        phase = SourceEngineV8ScanPhase.CANCELLED,
                        processed = processedIndexes.size.coerceAtMost(targetCount),
                        target = targetCount,
                        wrong = marksByIndex.values.count { it.state.isBadForTail }
                    )
                )
                return InferenceSummary(
                    phase = SourceEngineV8ScanPhase.CANCELLED,
                    marks = orderedTargetIndexes.mapNotNull { marksByIndex[it] },
                    processedCount = processedIndexes.size,
                    targetCount = targetCount,
                    wrongCount = marksByIndex.values.count { it.state.isBadForTail },
                    diagnosticsByChapterIndex = diagnosticsByIndex,
                    dynamicProbeUsed = true,
                    evaluatedChapterCount = planner.buildSummary().evaluatedChapterCount
                )
            }

            val nextWindows = planner.nextWindows()
            if (nextWindows.isEmpty()) break

            val requiredBatch = nextWindows.flatMapTo(LinkedHashSet()) { it.allRequiredPositions }.toList()
            if (!waitForPositions(requiredBatch)) {
                onProgress(
                    SourceEngineV8ScanProgress(
                        phase = SourceEngineV8ScanPhase.CANCELLED,
                        processed = processedIndexes.size.coerceAtMost(targetCount),
                        target = targetCount,
                        wrong = marksByIndex.values.count { it.state.isBadForTail }
                    )
                )
                return InferenceSummary(
                    phase = SourceEngineV8ScanPhase.CANCELLED,
                    marks = orderedTargetIndexes.mapNotNull { marksByIndex[it] },
                    processedCount = processedIndexes.size,
                    targetCount = targetCount,
                    wrongCount = marksByIndex.values.count { it.state.isBadForTail },
                    diagnosticsByChapterIndex = diagnosticsByIndex,
                    dynamicProbeUsed = true,
                    evaluatedChapterCount = planner.buildSummary().evaluatedChapterCount
                )
            }

            for (window in nextWindows) {
                coroutineContext.ensureActive()
                if (!wrongChapterAnalysisEnabled()) break
                if (window.isBaseline) {
                    val baselinePositions = window.markablePositions.filter { cachedTextAt(it) != null }
                    if (baselinePositions.isEmpty()) {
                        cleanBaselineSnapshot = V9BookMemorySnapshot.empty()
                        continue
                    }
                    val baselineInputs = baselinePositions.map { pos ->
                        val ch = storyChapters[pos]
                        V8ChapterInput(index = ch.index, title = ch.name, content = cachedTextAt(pos)!!)
                    }
                    val contextSet = baselineInputs.mapTo(LinkedHashSet()) { it.index }
                    val baselineRequest = V8SourceRunRequest(
                        title = resolved.detail.name,
                        author = resolved.detail.author,
                        sourceKey = sourceKey,
                        chapters = baselineInputs,
                        markableChapterIndexes = emptySet(),
                        contextChapterIndexes = contextSet,
                        diagnosticSink = diagnosticSink,
                        memorySourceKey = memorySourceKey
                    )
                    val baselineResult = inferenceSemaphore.withPermit {
                        coroutineContext.ensureActive()
                        cognitiveRunner(
                            baselineRequest,
                            V9BookMemorySnapshot.empty(),
                            true
                        )
                    }
                    cleanBaselineSnapshot = baselineResult.memorySnapshot.deepCopy()
                    windowCount += 1
                    baselinePositions.forEach { pos ->
                        planner.recordOutcome(pos, V8ChapterMarkState.NORMAL, V9BranchState.MAIN)
                    }
                    AiBridgeTrace.event(
                        "source_v9_dynamic_probe_baseline",
                        resolved.detail.name,
                        AiBridgeTrace.fields(
                            "source" to sourceKey,
                            "anchors" to baselinePositions.size,
                            "confirmed" to cleanBaselineSnapshot.confirmedChapterCount,
                            "total" to targetCount
                        )
                    )
                    continue
                }

                val availableMarkPositions = window.markablePositions.filter { cachedTextAt(it) != null }
                if (availableMarkPositions.isEmpty()) continue
                val markableInputs = availableMarkPositions.map { pos ->
                    val ch = storyChapters[pos]
                    V8ChapterInput(index = ch.index, title = ch.name, content = cachedTextAt(pos)!!)
                }
                val markableIndexes = markableInputs.mapTo(LinkedHashSet(markableInputs.size)) { it.index }

                val ctxInput = window.contextPosition?.let { ctxPos ->
                    val ctxCh = storyChapters.getOrNull(ctxPos) ?: return@let null
                    if (ctxCh.index in markableIndexes) return@let null
                    val ctxPriorMark = marksByIndex[ctxCh.index]
                    val ctxAllowed = ctxPriorMark == null || (
                        ctxPriorMark.state != V8ChapterMarkState.WRONG &&
                            ctxPriorMark.state != V8ChapterMarkState.BAD_EXTRACTION &&
                            ctxPriorMark.state != V8ChapterMarkState.NON_STORY
                        )
                    if (!ctxAllowed) return@let null
                    cachedTextAt(ctxPos)?.let { ctxText ->
                        V8ChapterInput(index = ctxCh.index, title = ctxCh.name, content = ctxText)
                    }
                }
                val allInputs = if (ctxInput != null) listOf(ctxInput) + markableInputs else markableInputs
                val request = V8SourceRunRequest(
                    title = resolved.detail.name,
                    author = resolved.detail.author,
                    sourceKey = sourceKey,
                    chapters = allInputs,
                    markableChapterIndexes = markableIndexes,
                    contextChapterIndexes = emptySet(),
                    diagnosticSink = diagnosticSink,
                    memorySourceKey = memorySourceKey
                )
                val snapshotForProbe = cleanBaselineSnapshot ?: V9BookMemorySnapshot.empty()
                val probeOut = inferenceSemaphore.withPermit {
                    coroutineContext.ensureActive()
                    cognitiveRunner(request, snapshotForProbe, false)
                }
                windowCount += 1

                probeOut.runResult.marks.forEach { mark ->
                    if (mark.chapterIndex in markableIndexes) {
                        marksByIndex[mark.chapterIndex] = mark
                        val diag = probeOut.diagnosticsByChapterIndex[mark.chapterIndex]
                        positionByChapterIndex[mark.chapterIndex]?.let { pos ->
                            planner.recordOutcome(pos, mark.state, diag?.branchState)
                        }
                    }
                }
                if (probeOut.diagnosticsByChapterIndex.isNotEmpty()) {
                    diagnosticsByIndex.putAll(probeOut.diagnosticsByChapterIndex)
                    onDiagnosticsUpdated(probeOut.diagnosticsByChapterIndex)
                }
                processedIndexes.addAll(markableIndexes)
                cumulativeFingerprints.putAll(SourceEngineV8ValidationDigest.computeInputFingerprints(markableInputs))
                markableInputs.forEach { input ->
                    cumulativeLengths[input.index] = input.content.length
                }

                val currentMarks = orderedTargetIndexes.mapNotNull { marksByIndex[it] }
                if (currentMarks.any { it.state != V8ChapterMarkState.INCONCLUSIVE }) {
                    onMarksUpdated(currentMarks, processedIndexes.toSet())
                }
                val evaluatedSoFar = planner.buildSummary().evaluatedChapterCount
                val probePercent = (evaluatedSoFar * 95 / dynamicProbeConfig.maxEvaluatedChapters).coerceIn(1, 95)
                onProgress(
                    SourceEngineV8ScanProgress(
                        phase = SourceEngineV8ScanPhase.RUNNING,
                        processed = processedIndexes.size.coerceAtMost(targetCount),
                        target = targetCount,
                        wrong = currentMarks.count { it.state.isBadForTail },
                        progressPercent = probePercent
                    )
                )
                AiBridgeTrace.event(
                    "source_v9_dynamic_probe_window",
                    resolved.detail.name,
                    AiBridgeTrace.fields(
                        "stage" to window.stage.name,
                        "window" to windowCount,
                        "size" to markableInputs.size,
                        "ctx" to (ctxInput != null),
                        "evaluated" to evaluatedSoFar,
                        "wrong" to currentMarks.count { it.state.isBadForTail }
                    )
                )
            }
        }

        if (!wrongChapterAnalysisEnabled()) {
            onProgress(
                SourceEngineV8ScanProgress(
                    phase = SourceEngineV8ScanPhase.CANCELLED,
                    processed = processedIndexes.size.coerceAtMost(targetCount),
                    target = targetCount,
                    wrong = marksByIndex.values.count { it.state.isBadForTail }
                )
            )
            return InferenceSummary(
                phase = SourceEngineV8ScanPhase.CANCELLED,
                marks = orderedTargetIndexes.mapNotNull { marksByIndex[it] },
                processedCount = processedIndexes.size,
                targetCount = targetCount,
                wrongCount = marksByIndex.values.count { it.state.isBadForTail },
                diagnosticsByChapterIndex = diagnosticsByIndex,
                dynamicProbeUsed = true,
                evaluatedChapterCount = planner.buildSummary().evaluatedChapterCount
            )
        }

        val probeSummary = planner.buildSummary()
        // Mark unverified interior gaps inside confirmed Strategy B through-tail rot brackets (never over NORMAL).
        for (pos in probeSummary.extrapolatedBadPositions) {
            val ch = storyChapters.getOrNull(pos) ?: continue
            if (ch.index !in marksByIndex) {
                marksByIndex[ch.index] = V8ChapterMarkResult(
                    chapterIndex = ch.index,
                    chapterTitle = ch.name,
                    state = V8ChapterMarkState.WRONG,
                    confidence = 0.85,
                    qualityType = V8ChapterQualityType.CLEAN_STORY,
                    suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
                    action = V8CleanAction.MARK_ONLY,
                    reasons = listOf(
                        "v8 status=${V8PsbmtStatus.WRONG_CONFIRMED} type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT} offset=null",
                        "v9 branch=CIRCUIT_BROKEN reason=dynamic_probe_bracket_extrapolated",
                        "v9 extrapolatedTailRot=true"
                    )
                )
                processedIndexes.add(ch.index)
            }
        }

        val finalMarks = orderedTargetIndexes.mapNotNull { marksByIndex[it] }
        val hasDecisiveFinal = finalMarks.any { it.state != V8ChapterMarkState.INCONCLUSIVE }
        if (!hasDecisiveFinal) {
            onProgress(
                SourceEngineV8ScanProgress(
                    phase = SourceEngineV8ScanPhase.FAILED,
                    processed = processedIndexes.size.coerceAtMost(targetCount),
                    target = targetCount,
                    wrong = 0
                )
            )
            return InferenceSummary(
                phase = SourceEngineV8ScanPhase.FAILED,
                marks = finalMarks,
                processedCount = processedIndexes.size,
                targetCount = targetCount,
                wrongCount = 0,
                earlyStoppedHealthy = false,
                diagnosticsByChapterIndex = diagnosticsByIndex,
                dynamicProbeUsed = true,
                evaluatedChapterCount = probeSummary.evaluatedChapterCount
            )
        }

        onMarksUpdated(finalMarks, processedIndexes.toSet())
        val cacheableFinal = SourceEngineV8MarkCachePolicy.cacheableMarks(finalMarks, cumulativeLengths)
        if (cacheableFinal.isNotEmpty()) {
            v8MarkCacheProvider().save(
                identity = cacheIdentity,
                sourceLabel = sourceKey,
                marks = finalMarks,
                contentDigest = checkpointDigest(processedIndexes, cumulativeFingerprints),
                targetChapterIndexes = orderedTargetIndexes,
                inputFingerprintsByChapterIndex = cumulativeFingerprints
            )
        }
        val firstBadIndex = probeSummary.firstBadPosition
            ?.let { storyChapters.getOrNull(it)?.index }
            ?: finalMarks.firstOrNull { it.state.isBadForTail }?.chapterIndex
        onQualitySummary(finalMarks, firstBadIndex)

        val finalWrongCount = finalMarks.count { it.state.isBadForTail }
        onProgress(
            SourceEngineV8ScanProgress(
                phase = SourceEngineV8ScanPhase.COMPLETED,
                processed = processedIndexes.size.coerceAtMost(targetCount),
                target = targetCount,
                wrong = finalWrongCount,
                progressPercent = 100
            )
        )
        AiBridgeTrace.state(
            "source_v9_local_inference_finished",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "source" to sourceKey,
                "dynamicProbe" to true,
                "earlyStoppedHealthy" to probeSummary.earlyStoppedHealthy,
                "strategies" to probeSummary.strategiesTriggered.joinToString(","),
                "windows" to windowCount,
                "evaluated" to probeSummary.evaluatedChapterCount,
                "processed" to processedIndexes.size,
                "total" to targetCount,
                "target" to targetCount,
                "wrong" to finalWrongCount,
                "extrapolated" to probeSummary.extrapolatedBadPositions.size,
                "badTail" to firstBadIndex?.plus(1),
                "capHit" to probeSummary.maxEvaluatedCapHit
            )
        )
        return InferenceSummary(
            phase = SourceEngineV8ScanPhase.COMPLETED,
            marks = finalMarks,
            processedCount = processedIndexes.size,
            targetCount = targetCount,
            wrongCount = finalWrongCount,
            earlyStoppedHealthy = probeSummary.earlyStoppedHealthy,
            diagnosticsByChapterIndex = diagnosticsByIndex,
            dynamicProbeUsed = true,
            evaluatedChapterCount = probeSummary.evaluatedChapterCount
        )
    }

    private fun hasWarmSnapshot(memoryKey: String): Boolean {
        val snapshot = runCatching { v9MemoryStoreProvider()?.load(memoryKey) }.getOrNull()
        return snapshot != null && snapshot.confirmedChapterCount > 0
    }

    private fun runningPercent(processed: Int, target: Int): Int {
        if (target <= 0) return 0
        return (processed * 99 / target).coerceIn(0, 99)
    }

    private fun checkpointDigest(
        processedIndexes: Set<Int>,
        fingerprints: Map<Int, SourceEngineV8MarkCache.InputFingerprint>
    ): String {
        val value = buildString {
            append("v9-local-cache-v1\n")
            processedIndexes.sorted().forEach { idx -> append(idx).append(',') }
            append('\n')
            fingerprints.toSortedMap().forEach { (idx, fp) ->
                append(idx).append(':').append(fp.inputDigest).append('\n')
            }
        }
        return MD5Utils.strToMd5By32(value).orEmpty()
    }

    private companion object {
        private const val EARLY_ANCHOR_COUNT = 5
        private const val MIN_COLD_START_CACHED_CHAPTERS = 2
        private const val CHUNK_SIZE = 16
    }
}
