package com.ldp.reader.source

import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8DiagnosticSink
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v8.V8SourceRunResult
import com.ldp.reader.sourceengine.content.v9.V9BookMemoryStore
import com.ldp.reader.sourceengine.content.v9.V9CognitiveChapterValidator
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
    private val inferenceSemaphore: Semaphore
) {
    data class InferenceSummary(
        val phase: SourceEngineV8ScanPhase,
        val marks: List<V8ChapterMarkResult>,
        val processedCount: Int,
        val targetCount: Int,
        val wrongCount: Int,
        val usedNetwork: Boolean = false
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
        diagnosticSink: V8DiagnosticSink = V8DiagnosticSink { }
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
            val result = inferenceSemaphore.withPermit {
                coroutineContext.ensureActive()
                runV9Validator(request)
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
                "chunks" to chunkCount,
                "processed" to processedIndexes.size,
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
            wrongCount = finalWrongCount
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
