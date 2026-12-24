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
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

/**
 * Single-permit priority gate shared between foreground reading books and low-priority background
 * maintenance sweeps so an active reader book always acquires the next ONNX slot ahead of queued
 * maintenance chapters without relying on internal coroutines APIs or leaking permits on cancel.
 */
internal class V9InferencePriorityGate {
    private class Waiter(
        val cont: CancellableContinuation<Unit>,
        var granted: Boolean = false,
        var cancelled: Boolean = false
    )

    private val lock = Any()
    private var permitHeld = false
    private val highQueue = ArrayDeque<Waiter>()
    private val lowQueue = ArrayDeque<Waiter>()

    suspend fun <T> withPermit(highPriority: Boolean, block: suspend () -> T): T {
        acquire(highPriority)
        try {
            return block()
        } finally {
            release()
        }
    }

    private suspend fun acquire(highPriority: Boolean) {
        coroutineContext.ensureActive()
        val fastAcquired = synchronized(lock) {
            if (!permitHeld) {
                permitHeld = true
                true
            } else {
                false
            }
        }
        if (fastAcquired) return

        var waiterRef: Waiter? = null
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                val waiter = Waiter(cont)
                waiterRef = waiter
                val acquiredNow = synchronized(lock) {
                    if (!permitHeld) {
                        permitHeld = true
                        waiter.granted = true
                        true
                    } else {
                        if (highPriority) highQueue.addLast(waiter) else lowQueue.addLast(waiter)
                        false
                    }
                }
                cont.invokeOnCancellation {
                    val shouldRelease = synchronized(lock) {
                        waiter.cancelled = true
                        if (waiter.granted) {
                            waiter.granted = false
                            true
                        } else {
                            highQueue.remove(waiter)
                            lowQueue.remove(waiter)
                            false
                        }
                    }
                    if (shouldRelease) release()
                }
                if (acquiredNow) {
                    cont.resume(Unit)
                }
            }
        } catch (err: Throwable) {
            val waiter = waiterRef
            if (waiter != null) {
                val shouldRelease = synchronized(lock) {
                    waiter.cancelled = true
                    if (waiter.granted) {
                        waiter.granted = false
                        true
                    } else {
                        highQueue.remove(waiter)
                        lowQueue.remove(waiter)
                        false
                    }
                }
                if (shouldRelease) release()
            }
            throw err
        }
    }

    private fun release() {
        while (true) {
            val next = synchronized(lock) {
                val candidate = pollNextLocked()
                if (candidate == null) {
                    permitHeld = false
                    null
                } else {
                    candidate.granted = true
                    candidate
                }
            } ?: return
            val resumed = runCatching {
                next.cont.resume(Unit)
                true
            }.getOrDefault(false)
            if (resumed) return
            val retry = synchronized(lock) {
                if (next.granted) {
                    next.granted = false
                    true
                } else {
                    false
                }
            }
            if (!retry) return
        }
    }

    private fun pollNextLocked(): Waiter? {
        while (highQueue.isNotEmpty()) {
            val waiter = highQueue.removeFirst()
            if (!waiter.cancelled && waiter.cont.isActive) return waiter
        }
        while (lowQueue.isNotEmpty()) {
            val waiter = lowQueue.removeFirst()
            if (!waiter.cancelled && waiter.cont.isActive) return waiter
        }
        return null
    }
}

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
    private val dynamicProbeConfig: V9DynamicProbeConfig = V9DynamicProbeConfig(),
    private val inferenceGate: V9InferencePriorityGate? = null
) {
    private suspend fun <T> withInferencePermit(highPriority: Boolean, block: suspend () -> T): T {
        val gate = inferenceGate
        return if (gate != null) {
            gate.withPermit(highPriority = highPriority, block = block)
        } else {
            inferenceSemaphore.withPermit { block() }
        }
    }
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
        onDiagnosticsUpdated: (Map<Int, V9ParagraphDiagnostic>) -> Unit = {},
        allowIncrementalSweep: Boolean = false,
        isHighPriorityProvider: () -> Boolean = { false }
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

        val exactCached = v8MarkCacheProvider().load(cacheIdentity)
        val marksByIndex = LinkedHashMap<Int, V8ChapterMarkResult>(targetCount)
        val processedIndexes = LinkedHashSet<Int>(targetCount)
        val cumulativeFingerprints = LinkedHashMap<Int, SourceEngineV8MarkCache.InputFingerprint>(targetCount)
        val cumulativeLengths = LinkedHashMap<Int, Int>(targetCount)

        fun cachedTextAt(pos: Int): String? {
            val chapter = storyChapters.getOrNull(pos) ?: return null
            return readCachedChapterText(cacheBookIds, chapter)?.takeIf { it.isNotBlank() }
        }

        val migratedFromSameSource = if (exactCached == null && !allowIncrementalSweep) {
            migrateSameSourceMarks(
                rawMigrated = v8MarkCacheProvider().loadLatestCompatibleSameSource(cacheIdentity),
                cacheIdentity = cacheIdentity,
                storyChapters = storyChapters,
                cachedTextAt = ::cachedTextAt
            )
        } else {
            null
        }
        val existingCached = exactCached ?: migratedFromSameSource
        val migratedCompleted = migratedFromSameSource != null && migratedFromSameSource.probeCompleted == true
        if (migratedFromSameSource != null) {
            AiBridgeTrace.event(
                "source_v9_local_marks_migrated_same_source",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceKey,
                    "inherited" to migratedFromSameSource.marks.size,
                    "probeCompleted" to (migratedFromSameSource.probeCompleted == true),
                    "total" to targetCount
                )
            )
        }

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

        val memoryKey = V9CognitiveChapterValidator.buildBookMemoryKey(
            sourceKey = memorySourceKey,
            title = resolved.detail.name,
            author = resolved.detail.author
        )

        val cognitiveRunner = runV9CognitiveValidator
        if (allowIncrementalSweep && exactCached == null) {
            AiBridgeTrace.event(
                "source_v9_local_incremental_skipped_no_cache",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceKey,
                    "total" to targetCount
                )
            )
            return InferenceSummary(
                phase = SourceEngineV8ScanPhase.CANCELLED,
                marks = emptyList(),
                processedCount = 0,
                targetCount = targetCount,
                wrongCount = 0
            )
        }
        val hasDirtyEvaluatedOnDisk = !allowIncrementalSweep && exactCached != null &&
            storyChapters.indices.any { pos ->
                val ch = storyChapters[pos]
                val prevFp = exactCached.inputFingerprintsByChapterIndex[ch.index] ?: return@any false
                val text = cachedTextAt(pos) ?: return@any false
                val input = V8ChapterInput(index = ch.index, title = ch.name, content = text)
                val curDigest = SourceEngineV8ValidationDigest.computeInputFingerprints(listOf(input))[ch.index]?.inputDigest
                curDigest != prevFp.inputDigest
            }
        if ((allowIncrementalSweep || hasDirtyEvaluatedOnDisk || migratedCompleted) && existingCached != null) {
            return inferIncrementalFromLocalCache(
                resolved = resolved,
                storyChapters = storyChapters,
                orderedTargetIndexes = orderedTargetIndexes,
                cacheIdentity = cacheIdentity,
                sourceKey = sourceKey,
                memorySourceKey = memorySourceKey,
                memoryKey = memoryKey,
                existingCached = existingCached,
                cachedTextAt = ::cachedTextAt,
                cognitiveRunner = cognitiveRunner,
                onMarksUpdated = onMarksUpdated,
                onDiagnosticsUpdated = onDiagnosticsUpdated,
                onProgress = onProgress,
                onQualitySummary = onQualitySummary,
                diagnosticSink = diagnosticSink,
                includeNewlyCachedChapters = allowIncrementalSweep || migratedCompleted,
                isHighPriorityProvider = isHighPriorityProvider
            )
        }

        val hasDecisiveCachedMark = marksByIndex.values.any { it.state != V8ChapterMarkState.INCONCLUSIVE }
        val dynamicProbeSatisfied = existingCached?.probeCompleted == true && hasDecisiveCachedMark
        if ((processedIndexes.size == allTargetSet.size || dynamicProbeSatisfied) &&
            allTargetSet.isNotEmpty() &&
            hasDecisiveCachedMark
        ) {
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
                wrongCount = wrongCount,
                earlyStoppedHealthy = existingCached?.earlyStoppedHealthy == true
            )
        }

        // Fresh full re-scan of a short book (<80) must start clean instead of reusing a tail snapshot
        // from an earlier catalog run (which drifted styleCentroid and double-committed chapters).
        val resetWarmSnapshotForShortRescan = processedIndexes.isEmpty() && existingCached == null
        var coldAnchorBootstrapped = if (resetWarmSnapshotForShortRescan) false else hasWarmSnapshot(memoryKey)
        val earlyAnchorCount = minOf(EARLY_ANCHOR_COUNT, storyChapters.size)
        val earlyAnchorIndexes = (0 until earlyAnchorCount).map { storyChapters[it].index }.toSet()

        if (cognitiveRunner != null &&
            V9DynamicProbePlanner.shouldUseDynamicProbe(storyChapters.size, dynamicProbeConfig.shortBookThreshold)
        ) {
            // Canonicalize strictly descending catalogs (e.g. yunqi.qq.com) into ascending story order
            // while preserving original chapter.index values on every emitted mark.
            val canonicalStoryChapters = if (storyChapters.size >= 2 &&
                storyChapters.first().index > storyChapters.last().index &&
                storyChapters.zipWithNext().count { (a, b) -> a.index > b.index } >= storyChapters.size / 2
            ) {
                storyChapters.sortedBy { it.index }
            } else {
                storyChapters
            }
            return inferWithDynamicProbe(
                resolved = resolved,
                storyChapters = canonicalStoryChapters,
                orderedTargetIndexes = canonicalStoryChapters.map { it.index },
                cacheIdentity = cacheIdentity,
                sourceKey = sourceKey,
                memorySourceKey = memorySourceKey,
                wakeChannel = wakeChannel,
                downloadDone = downloadDone,
                focusChapterIndex = focusChapterIndex,
                cachedTextAt = { pos ->
                    val chapter = canonicalStoryChapters.getOrNull(pos) ?: return@inferWithDynamicProbe null
                    readCachedChapterText(cacheBookIds, chapter)?.takeIf { it.isNotBlank() }
                },
                cognitiveRunner = cognitiveRunner,
                requestPriorityDownload = requestPriorityDownload,
                failedDownloadPositionsProvider = failedDownloadPositionsProvider,
                onMarksUpdated = onMarksUpdated,
                onDiagnosticsUpdated = onDiagnosticsUpdated,
                onProgress = onProgress,
                onQualitySummary = onQualitySummary,
                diagnosticSink = diagnosticSink,
                isHighPriorityProvider = isHighPriorityProvider,
                existingCached = existingCached
            )
        }

        val diagnosticsByIndex = LinkedHashMap<Int, V9ParagraphDiagnostic>()

        // Strict trigger gate for short books: wait until P0 reading window + initial chunk + headroom
        // are cached on disk before emitting RUNNING or starting offline inference.
        if (processedIndexes.isEmpty() && !coldAnchorBootstrapped) {
            val p0Positions = focusWindowPositions(storyChapters, focusChapterIndex)
            val bootEnd = minOf(storyChapters.size, SHORT_BOOK_BOOT_WINDOW_WITH_HEADROOM)
            val bootRequired = LinkedHashSet<Int>(p0Positions.size + bootEnd).apply {
                addAll(p0Positions)
                for (pos in 0 until bootEnd) add(pos)
            }
            while (true) {
                coroutineContext.ensureActive()
                if (!wrongChapterAnalysisEnabled()) {
                    return InferenceSummary(
                        phase = SourceEngineV8ScanPhase.CANCELLED,
                        marks = emptyList(),
                        processedCount = 0,
                        targetCount = targetCount,
                        wrongCount = 0
                    )
                }
                val failed = failedDownloadPositionsProvider()
                val missing = bootRequired.filter { pos ->
                    pos in storyChapters.indices && cachedTextAt(pos) == null && pos !in failed
                }
                if (missing.isEmpty()) break
                requestPriorityDownload(missing)
                if (downloadDone.get()) break
                val recv = wakeChannel.receiveCatching()
                if (recv.isClosed && !downloadDone.get()) break
            }
            val totalCached = storyChapters.indices.count { pos -> cachedTextAt(pos) != null }
            val minTriggerCached = minOf(storyChapters.size, MIN_SHORT_BOOK_TRIGGER_CACHED_CHAPTERS)
            if (totalCached < minTriggerCached) {
                AiBridgeTrace.event(
                    "source_v9_local_inference_gate_skipped",
                    resolved.detail.name,
                    AiBridgeTrace.fields(
                        "source" to sourceKey,
                        "dynamicProbe" to false,
                        "cached" to totalCached,
                        "minRequired" to minTriggerCached,
                        "total" to targetCount
                    )
                )
                return InferenceSummary(
                    phase = SourceEngineV8ScanPhase.CANCELLED,
                    marks = emptyList(),
                    processedCount = 0,
                    targetCount = targetCount,
                    wrongCount = 0
                )
            }
        }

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
                    if (totalCached < minOf(storyChapters.size, MIN_SHORT_BOOK_TRIGGER_CACHED_CHAPTERS)) {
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
                val curCh = storyChapters[startPos]
                val prevMark = marksByIndex[prevCh.index]
                val prevAllowed = (prevMark == null || prevMark.state == V8ChapterMarkState.NORMAL) &&
                    V9CognitiveChapterValidator.areChaptersOrdinalContiguous(
                        prevTitle = prevCh.name,
                        prevIndex = prevCh.index,
                        currentTitle = curCh.name,
                        currentIndex = curCh.index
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
            val (result, windowDiagnostics) = withInferencePermit(isHighPriorityProvider()) {
                coroutineContext.ensureActive()
                if (cognitiveRunner != null) {
                    val overrideSnapshot = if (isColdChunk && resetWarmSnapshotForShortRescan) {
                        V9BookMemorySnapshot.empty()
                    } else {
                        null
                    }
                    val cognitiveOut = cognitiveRunner(request, overrideSnapshot, null)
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
        diagnosticSink: V8DiagnosticSink,
        isHighPriorityProvider: () -> Boolean = { false },
        existingCached: SourceEngineV8MarkCache.CachedMarks? = null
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
        // Seed prior marks/fingerprints so a resumed partial dynamic probe never shrinks existing cache coverage.
        if (existingCached != null) {
            val allTargetSet = orderedTargetIndexes.toSet()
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
            existingCached.inputFingerprintsByChapterIndex.forEach { (idx, fp) ->
                if (idx in allTargetSet) {
                    cumulativeFingerprints[idx] = fp
                    cumulativeLengths[idx] = fp.normalizedLength
                }
            }
        }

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

        // Strict trigger gate ("缓存不够压根不触发"): wait until P0 reading window + P1 probe bundle
        // + headroom (`豁余`) are cached on disk BEFORE emitting RUNNING or invoking the model.
        val p0FocusPositions = focusWindowPositions(storyChapters, focusChapterIndex)
        val p1Positions = planner.initialP1RequiredPositionsWithHeadroom(p0FocusPositions)
        if (!waitForPositions(p1Positions)) {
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
        val baselineAnchors = planner.baselineWindow().markablePositions
        val cachedBaselineAnchors = baselineAnchors.count { pos -> cachedTextAt(pos) != null }
        val minRequiredAnchors = minOf(baselineAnchors.size, MIN_DYNAMIC_BOOT_CACHED_ANCHORS)
        val cachedBootCount = p1Positions.count { pos -> cachedTextAt(pos) != null }
        val minRequiredBoot = minOf(p1Positions.size, MIN_DYNAMIC_BOOT_REQUIRED_CHAPTERS)
        if (cachedBaselineAnchors < minRequiredAnchors || cachedBootCount < minRequiredBoot) {
            AiBridgeTrace.event(
                "source_v9_local_inference_gate_skipped",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceKey,
                    "dynamicProbe" to true,
                    "cachedAnchors" to cachedBaselineAnchors,
                    "minAnchors" to minRequiredAnchors,
                    "cachedBoot" to cachedBootCount,
                    "minBoot" to minRequiredBoot,
                    "total" to targetCount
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

        onProgress(
            SourceEngineV8ScanProgress(
                phase = SourceEngineV8ScanPhase.RUNNING,
                processed = 0,
                target = targetCount,
                wrong = 0,
                progressPercent = 0
            )
        )

        val memoryKey = V9CognitiveChapterValidator.buildBookMemoryKey(
            sourceKey = memorySourceKey,
            title = resolved.detail.name,
            author = resolved.detail.author
        )
        var cleanBaselineSnapshot: V9BookMemorySnapshot? = null
        var evolvingSnapshot: V9BookMemorySnapshot? = null
        var windowCount = 0
        var exitedIncompleteDownload = false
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
                exitedIncompleteDownload = true
                break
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
                    val baselineResult = withInferencePermit(isHighPriorityProvider()) {
                        coroutineContext.ensureActive()
                        cognitiveRunner(
                            baselineRequest,
                            V9BookMemorySnapshot.empty(),
                            false
                        )
                    }
                    cleanBaselineSnapshot = baselineResult.memorySnapshot.deepCopy()
                    evolvingSnapshot = baselineResult.memorySnapshot.deepCopy()
                    if (cleanBaselineSnapshot.confirmedChapterCount > 0) {
                        runCatching { v9MemoryStoreProvider()?.save(memoryKey, cleanBaselineSnapshot) }
                    }
                    windowCount += 1
                    val committedIndexes = baselineResult.committedAnchorIndexes
                    for (pos in window.markablePositions) {
                        val ch = storyChapters.getOrNull(pos) ?: continue
                        if (pos !in baselinePositions) {
                            planner.markUnavailable(pos)
                        } else if (committedIndexes.isNotEmpty() && ch.index !in committedIndexes) {
                            // Corrupt or unusable anchor skipped by validator: do not report as clean NORMAL.
                            planner.markUnavailable(pos)
                        } else if (committedIndexes.isEmpty() && cleanBaselineSnapshot.confirmedChapterCount == 0) {
                            planner.markUnavailable(pos)
                        } else {
                            planner.recordOutcome(pos, V8ChapterMarkState.NORMAL, V9BranchState.MAIN)
                        }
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
                window.markablePositions
                    .filter { it !in availableMarkPositions }
                    .forEach { planner.markUnavailable(it) }
                if (availableMarkPositions.isEmpty()) continue
                val markableInputs = availableMarkPositions.map { pos ->
                    val ch = storyChapters[pos]
                    V8ChapterInput(index = ch.index, title = ch.name, content = cachedTextAt(pos)!!)
                }
                val markableIndexes = markableInputs.mapTo(LinkedHashSet(markableInputs.size)) { it.index }

                val ctxInput = window.contextPosition?.let { ctxPos ->
                    val ctxCh = storyChapters.getOrNull(ctxPos) ?: return@let null
                    val firstMarkableCh = storyChapters.getOrNull(availableMarkPositions.first()) ?: return@let null
                    if (ctxCh.index in markableIndexes) return@let null
                    if (!V9CognitiveChapterValidator.areChaptersOrdinalContiguous(
                            prevTitle = ctxCh.name,
                            prevIndex = ctxCh.index,
                            currentTitle = firstMarkableCh.name,
                            currentIndex = firstMarkableCh.index
                        )
                    ) {
                        return@let null
                    }
                    val ctxPriorMark = marksByIndex[ctxCh.index]
                    val ctxAllowed = ctxPriorMark == null || ctxPriorMark.state == V8ChapterMarkState.NORMAL
                    if (!ctxAllowed) return@let null
                    cachedTextAt(ctxPos)?.let { ctxText ->
                        planner.recordContextPosition(ctxPos)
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
                val currentEvolving = evolvingSnapshot ?: cleanBaselineSnapshot ?: V9BookMemorySnapshot.empty()
                val isForwardWindow = markableInputs.first().index > currentEvolving.lastConfirmedChapterIndex
                val snapshotForProbe = if (isForwardWindow) {
                    currentEvolving
                } else {
                    cleanBaselineSnapshot ?: currentEvolving
                }
                val probeOut = withInferencePermit(isHighPriorityProvider()) {
                    coroutineContext.ensureActive()
                    cognitiveRunner(request, snapshotForProbe, false)
                }
                if (isForwardWindow && probeOut.memorySnapshot.confirmedChapterCount > currentEvolving.confirmedChapterCount) {
                    evolvingSnapshot = probeOut.memorySnapshot.deepCopy()
                }
                windowCount += 1

                probeOut.runResult.marks.forEach { mark ->
                    if (mark.chapterIndex in markableIndexes) {
                        marksByIndex[mark.chapterIndex] = mark
                        val diag = probeOut.diagnosticsByChapterIndex[mark.chapterIndex]
                        positionByChapterIndex[mark.chapterIndex]?.let { pos ->
                            planner.recordOutcome(pos, mark.state, diag?.branchState, mark.qualityType)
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
                    val cacheableMid = SourceEngineV8MarkCachePolicy.cacheableMarks(currentMarks, cumulativeLengths)
                    if (cacheableMid.isNotEmpty()) {
                        v8MarkCacheProvider().save(
                            identity = cacheIdentity,
                            sourceLabel = sourceKey,
                            marks = currentMarks,
                            contentDigest = checkpointDigest(processedIndexes, cumulativeFingerprints),
                            targetChapterIndexes = processedIndexes.sorted(),
                            inputFingerprintsByChapterIndex = cumulativeFingerprints,
                            probeCompleted = false
                        )
                    }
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
        // Never synthesize unverified extrapolatedTailRot WRONG marks; persist only actually evaluated chapters.
        val finalMarks = orderedTargetIndexes.mapNotNull { marksByIndex[it] }
        val hasDecisiveFinal = finalMarks.any { it.state != V8ChapterMarkState.INCONCLUSIVE }
        if (!hasDecisiveFinal) {
            if (exitedIncompleteDownload) {
                return InferenceSummary(
                    phase = SourceEngineV8ScanPhase.CANCELLED,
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

        evolvingSnapshot?.takeIf { it.confirmedChapterCount > 0 }?.let { finalSnap ->
            runCatching { v9MemoryStoreProvider()?.save(memoryKey, finalSnap) }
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
                inputFingerprintsByChapterIndex = cumulativeFingerprints,
                probeCompleted = !exitedIncompleteDownload,
                earlyStoppedHealthy = if (!exitedIncompleteDownload) probeSummary.earlyStoppedHealthy else null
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

    private suspend fun inferIncrementalFromLocalCache(
        resolved: ResolvedSourceBook,
        storyChapters: List<SourceChapter>,
        orderedTargetIndexes: List<Int>,
        cacheIdentity: SourceEngineV8MarkCache.Identity,
        sourceKey: String,
        memorySourceKey: String,
        memoryKey: String,
        existingCached: SourceEngineV8MarkCache.CachedMarks,
        cachedTextAt: (Int) -> String?,
        cognitiveRunner: ((V8SourceRunRequest, V9BookMemorySnapshot?, Boolean?) -> V9CognitiveRunResult)?,
        onMarksUpdated: (marks: List<V8ChapterMarkResult>, coveredIndexes: Set<Int>) -> Unit,
        onDiagnosticsUpdated: (Map<Int, V9ParagraphDiagnostic>) -> Unit,
        onProgress: (SourceEngineV8ScanProgress) -> Unit,
        onQualitySummary: (marks: List<V8ChapterMarkResult>, firstBadIndex: Int?) -> Unit,
        diagnosticSink: V8DiagnosticSink,
        includeNewlyCachedChapters: Boolean = true,
        isHighPriorityProvider: () -> Boolean = { false }
    ): InferenceSummary {
        val targetCount = orderedTargetIndexes.size
        val allTargetSet = orderedTargetIndexes.toSet()
        val marksByIndex = LinkedHashMap<Int, V8ChapterMarkResult>(targetCount)
        val processedIndexes = LinkedHashSet<Int>(targetCount)
        val cumulativeFingerprints = LinkedHashMap<Int, SourceEngineV8MarkCache.InputFingerprint>(targetCount)
        val cumulativeLengths = LinkedHashMap<Int, Int>(targetCount)
        existingCached.marks.forEach { mark ->
            if (mark.chapterIndex in allTargetSet) marksByIndex[mark.chapterIndex] = mark
        }
        existingCached.targetChapterIndexes.forEach { idx ->
            if (idx in allTargetSet) processedIndexes.add(idx)
        }
        cumulativeFingerprints.putAll(existingCached.inputFingerprintsByChapterIndex)
        existingCached.inputFingerprintsByChapterIndex.forEach { (idx, fp) ->
            cumulativeLengths[idx] = fp.normalizedLength
        }

        // Identify locally cached chapters that are either newly cached (P2 full cache) or content-changed
        // (single-chapter manual source switch).
        val dirtyPositions = ArrayList<Int>()
        val cachedTextsByPos = HashMap<Int, String>()
        for (pos in storyChapters.indices) {
            val ch = storyChapters[pos]
            val text = cachedTextAt(pos) ?: continue
            cachedTextsByPos[pos] = text
            val prevFp = cumulativeFingerprints[ch.index]
            if (prevFp == null) {
                if (includeNewlyCachedChapters) {
                    dirtyPositions.add(pos)
                }
            } else {
                val input = V8ChapterInput(index = ch.index, title = ch.name, content = text)
                val curDigest = SourceEngineV8ValidationDigest.computeInputFingerprints(listOf(input))[ch.index]?.inputDigest
                if (curDigest != prevFp.inputDigest) {
                    dirtyPositions.add(pos)
                }
            }
        }
        if (dirtyPositions.isEmpty()) {
            val cachedMarks = orderedTargetIndexes.mapNotNull { marksByIndex[it] }
            val wrongCount = cachedMarks.count { it.state.isBadForTail }
            if (v8MarkCacheProvider().load(cacheIdentity) == null && cachedMarks.any { it.state != V8ChapterMarkState.INCONCLUSIVE }) {
                val cacheableMigrated = SourceEngineV8MarkCachePolicy.cacheableMarks(cachedMarks, cumulativeLengths)
                if (cacheableMigrated.isNotEmpty()) {
                    v8MarkCacheProvider().save(
                        identity = cacheIdentity,
                        sourceLabel = sourceKey,
                        marks = cachedMarks,
                        contentDigest = checkpointDigest(processedIndexes, cumulativeFingerprints),
                        targetChapterIndexes = processedIndexes.sorted(),
                        inputFingerprintsByChapterIndex = cumulativeFingerprints,
                        probeCompleted = false
                    )
                }
            }
            onMarksUpdated(cachedMarks, processedIndexes.toSet())
            return InferenceSummary(
                phase = SourceEngineV8ScanPhase.CACHE_HIT,
                marks = cachedMarks,
                processedCount = processedIndexes.size,
                targetCount = targetCount,
                wrongCount = wrongCount
            )
        }

        var currentSnapshot = runCatching { v9MemoryStoreProvider()?.load(memoryKey) }.getOrNull()
        if ((currentSnapshot == null || currentSnapshot.confirmedChapterCount <= 0) && cognitiveRunner != null) {
            val baselinePositions = storyChapters.indices.filter { it in cachedTextsByPos }.take(8)
            val minBootstrap = minOf(storyChapters.size, MIN_INCREMENTAL_BOOTSTRAP_CHAPTERS)
            if (baselinePositions.size < minBootstrap) {
                return InferenceSummary(
                    phase = SourceEngineV8ScanPhase.CANCELLED,
                    marks = orderedTargetIndexes.mapNotNull { marksByIndex[it] },
                    processedCount = processedIndexes.size,
                    targetCount = targetCount,
                    wrongCount = marksByIndex.values.count { it.state.isBadForTail }
                )
            }
            val baseInputs = baselinePositions.map { pos ->
                val ch = storyChapters[pos]
                V8ChapterInput(index = ch.index, title = ch.name, content = cachedTextsByPos.getValue(pos))
            }
            val baseReq = V8SourceRunRequest(
                title = resolved.detail.name,
                author = resolved.detail.author,
                sourceKey = sourceKey,
                chapters = baseInputs,
                markableChapterIndexes = emptySet(),
                contextChapterIndexes = baseInputs.mapTo(LinkedHashSet()) { it.index },
                diagnosticSink = diagnosticSink,
                memorySourceKey = memorySourceKey
            )
            val baseOut = withInferencePermit(isHighPriorityProvider()) {
                coroutineContext.ensureActive()
                cognitiveRunner(baseReq, V9BookMemorySnapshot.empty(), false)
            }
            currentSnapshot = baseOut.memorySnapshot.deepCopy()
            if (currentSnapshot.confirmedChapterCount > 0) {
                runCatching { v9MemoryStoreProvider()?.save(memoryKey, currentSnapshot) }
            }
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

        val dirtyChunks = ArrayList<List<Int>>()
        var cursor = 0
        while (cursor < dirtyPositions.size) {
            val chunk = ArrayList<Int>(CHUNK_SIZE)
            chunk.add(dirtyPositions[cursor])
            cursor += 1
            while (cursor < dirtyPositions.size &&
                chunk.size < CHUNK_SIZE &&
                dirtyPositions[cursor] == chunk.last() + 1
            ) {
                chunk.add(dirtyPositions[cursor])
                cursor += 1
            }
            dirtyChunks.add(chunk)
        }

        var updatedCount = 0
        for (chunkPositions in dirtyChunks) {
            coroutineContext.ensureActive()
            if (!wrongChapterAnalysisEnabled()) break
            val markableInputs = chunkPositions.map { pos ->
                val ch = storyChapters[pos]
                V8ChapterInput(index = ch.index, title = ch.name, content = cachedTextsByPos.getValue(pos))
            }
            val markableIndexes = markableInputs.mapTo(LinkedHashSet(markableInputs.size)) { it.index }
            val prevPos = chunkPositions.first() - 1
            val prevContextInput = if (prevPos >= 0) {
                val prevCh = storyChapters[prevPos]
                val curCh = storyChapters[chunkPositions.first()]
                val prevMark = marksByIndex[prevCh.index]
                val prevAllowed = (prevMark == null || prevMark.state == V8ChapterMarkState.NORMAL) &&
                    V9CognitiveChapterValidator.areChaptersOrdinalContiguous(
                        prevTitle = prevCh.name,
                        prevIndex = prevCh.index,
                        currentTitle = curCh.name,
                        currentIndex = curCh.index
                    )
                if (prevAllowed) {
                    cachedTextsByPos[prevPos]?.let { prevText ->
                        V8ChapterInput(index = prevCh.index, title = prevCh.name, content = prevText)
                    }
                } else null
            } else null

            val allInputs = if (prevContextInput != null && prevContextInput.index !in markableIndexes) {
                listOf(prevContextInput) + markableInputs
            } else {
                markableInputs
            }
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
            val snapBeforeChunk = currentSnapshot?.confirmedChapterCount ?: 0
            val (result, windowDiagnostics) = withInferencePermit(isHighPriorityProvider()) {
                coroutineContext.ensureActive()
                if (cognitiveRunner != null) {
                    val snapIn = currentSnapshot ?: V9BookMemorySnapshot.empty()
                    val isForward = markableInputs.first().index > snapIn.lastConfirmedChapterIndex
                    val cognitiveOut = cognitiveRunner(request, snapIn, false)
                    if (isForward && cognitiveOut.memorySnapshot.confirmedChapterCount > snapIn.confirmedChapterCount) {
                        currentSnapshot = cognitiveOut.memorySnapshot.deepCopy()
                    }
                    cognitiveOut.runResult to cognitiveOut.diagnosticsByChapterIndex
                } else {
                    runV9Validator(request) to emptyMap()
                }
            }
            if (windowDiagnostics.isNotEmpty()) {
                diagnosticsByIndex.putAll(windowDiagnostics)
                onDiagnosticsUpdated(windowDiagnostics)
            }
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
            updatedCount += markableInputs.size
            // Persist incremental P2 progress after every chunk so an epoch timeout never discards evaluated marks.
            currentSnapshot?.takeIf { it.confirmedChapterCount > snapBeforeChunk }?.let { snapToSave ->
                runCatching { v9MemoryStoreProvider()?.save(memoryKey, snapToSave) }
            }
            val chunkMarks = orderedTargetIndexes.mapNotNull { marksByIndex[it] }
            if (chunkMarks.any { it.state != V8ChapterMarkState.INCONCLUSIVE }) {
                onMarksUpdated(chunkMarks, processedIndexes.toSet())
                val cacheableChunk = SourceEngineV8MarkCachePolicy.cacheableMarks(chunkMarks, cumulativeLengths)
                if (cacheableChunk.isNotEmpty()) {
                    v8MarkCacheProvider().save(
                        identity = cacheIdentity,
                        sourceLabel = sourceKey,
                        marks = chunkMarks,
                        contentDigest = checkpointDigest(processedIndexes, cumulativeFingerprints),
                        targetChapterIndexes = processedIndexes.sorted(),
                        inputFingerprintsByChapterIndex = cumulativeFingerprints,
                        probeCompleted = existingCached.probeCompleted ?: false,
                        earlyStoppedHealthy = if (chunkMarks.any { it.state.isBadForTail }) {
                            false
                        } else {
                            existingCached.earlyStoppedHealthy
                        }
                    )
                }
                onProgress(
                    SourceEngineV8ScanProgress(
                        phase = SourceEngineV8ScanPhase.RUNNING,
                        processed = processedIndexes.size.coerceAtMost(targetCount),
                        target = targetCount,
                        wrong = chunkMarks.count { it.state.isBadForTail },
                        progressPercent = runningPercent(processedIndexes.size, targetCount)
                    )
                )
            }
        }

        currentSnapshot?.takeIf { it.confirmedChapterCount > 0 }?.let { finalSnap ->
            runCatching { v9MemoryStoreProvider()?.save(memoryKey, finalSnap) }
        }
        val finalMarks = orderedTargetIndexes.mapNotNull { marksByIndex[it] }
        if (finalMarks.any { it.state != V8ChapterMarkState.INCONCLUSIVE }) {
            onMarksUpdated(finalMarks, processedIndexes.toSet())
            val cacheableFinal = SourceEngineV8MarkCachePolicy.cacheableMarks(finalMarks, cumulativeLengths)
            if (cacheableFinal.isNotEmpty()) {
                v8MarkCacheProvider().save(
                    identity = cacheIdentity,
                    sourceLabel = sourceKey,
                    marks = finalMarks,
                    contentDigest = checkpointDigest(processedIndexes, cumulativeFingerprints),
                    targetChapterIndexes = processedIndexes.sorted(),
                    inputFingerprintsByChapterIndex = cumulativeFingerprints,
                    probeCompleted = if (includeNewlyCachedChapters) true else (existingCached.probeCompleted ?: false),
                    earlyStoppedHealthy = if (finalMarks.any { it.state.isBadForTail }) {
                        false
                    } else {
                        existingCached.earlyStoppedHealthy
                    }
                )
            }
        }
        val finalWrongCount = finalMarks.count { it.state.isBadForTail }
        val firstBadIndex = finalMarks.firstOrNull { it.state.isBadForTail }?.chapterIndex
        onQualitySummary(finalMarks, firstBadIndex)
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
            "source_v9_local_incremental_finished",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "source" to sourceKey,
                "updated" to updatedCount,
                "processed" to processedIndexes.size,
                "total" to targetCount,
                "wrong" to finalWrongCount
            )
        )
        return InferenceSummary(
            phase = SourceEngineV8ScanPhase.COMPLETED,
            marks = finalMarks,
            processedCount = processedIndexes.size,
            targetCount = targetCount,
            wrongCount = finalWrongCount,
            diagnosticsByChapterIndex = diagnosticsByIndex,
            dynamicProbeUsed = existingCached.probeCompleted == true,
            evaluatedChapterCount = updatedCount
        )
    }

    private fun migrateSameSourceMarks(
        rawMigrated: SourceEngineV8MarkCache.CachedMarks?,
        cacheIdentity: SourceEngineV8MarkCache.Identity,
        storyChapters: List<SourceChapter>,
        cachedTextAt: (Int) -> String?
    ): SourceEngineV8MarkCache.CachedMarks? {
        if (rawMigrated == null || rawMigrated.identity == cacheIdentity) return null
        val posByIndex = HashMap<Int, Int>(storyChapters.size)
        storyChapters.forEachIndexed { pos, ch -> posByIndex[ch.index] = pos }
        val keptMarks = ArrayList<V8ChapterMarkResult>()
        val keptProcessed = LinkedHashSet<Int>()
        val keptFingerprints = LinkedHashMap<Int, SourceEngineV8MarkCache.InputFingerprint>()
        for (mark in rawMigrated.marks) {
            val pos = posByIndex[mark.chapterIndex] ?: continue
            val ch = storyChapters[pos]
            val prevFp = rawMigrated.inputFingerprintsByChapterIndex[mark.chapterIndex] ?: continue
            val text = cachedTextAt(pos) ?: continue
            val input = V8ChapterInput(index = ch.index, title = ch.name, content = text)
            val curDigest = SourceEngineV8ValidationDigest.computeInputFingerprints(listOf(input))[ch.index]?.inputDigest
            if (curDigest != prevFp.inputDigest) continue
            keptMarks.add(mark)
            keptProcessed.add(mark.chapterIndex)
            keptFingerprints[mark.chapterIndex] = prevFp
        }
        if (keptMarks.none { it.state != V8ChapterMarkState.INCONCLUSIVE }) return null
        return SourceEngineV8MarkCache.CachedMarks(
            identity = cacheIdentity,
            sourceLabel = rawMigrated.sourceLabel,
            marks = keptMarks,
            contentDigest = checkpointDigest(keptProcessed, keptFingerprints),
            targetChapterIndexes = keptProcessed.sorted(),
            inputFingerprintsByChapterIndex = keptFingerprints,
            createdAtMs = rawMigrated.createdAtMs,
            probeCompleted = rawMigrated.probeCompleted
        )
    }

    private fun focusWindowPositions(
        storyChapters: List<SourceChapter>,
        focusChapterIndex: Int
    ): List<Int> {
        if (focusChapterIndex < 0 || storyChapters.isEmpty()) return emptyList()
        val focusPos = storyChapters.indexOfFirst { it.index == focusChapterIndex }
            .takeIf { it >= 0 }
            ?: focusChapterIndex.takeIf { it in storyChapters.indices }
            ?: return emptyList()
        val out = LinkedHashSet<Int>(FOCUS_WINDOW_FORWARD + 3)
        for (pos in (focusPos - FOCUS_WINDOW_BACKWARD)..(focusPos + FOCUS_WINDOW_FORWARD)) {
            if (pos in storyChapters.indices) out.add(pos)
        }
        return out.toList()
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
        private const val SHORT_BOOK_BOOT_WINDOW_WITH_HEADROOM = 24
        private const val MIN_SHORT_BOOK_TRIGGER_CACHED_CHAPTERS = 8
        private const val MIN_DYNAMIC_BOOT_CACHED_ANCHORS = 4
        private const val MIN_DYNAMIC_BOOT_REQUIRED_CHAPTERS = 12
        private const val MIN_INCREMENTAL_BOOTSTRAP_CHAPTERS = 4
        private const val FOCUS_WINDOW_BACKWARD = 2
        private const val FOCUS_WINDOW_FORWARD = 8
        private const val CHUNK_SIZE = 16
    }
}
