package com.ldp.reader.source

import com.ldp.reader.sourceengine.model.SourceChapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * System 1 of the decoupled chapter guard pipeline: single-source tiered P0/P1/P2 background
 * chapter downloader.
 *
 * - **P0 (`P0_READING_FOCUS`)**: Immediate active reading cushion (`focusPos - 1 .. focusPos + 2`)
 *   prioritized ahead of background probing whenever the user is actively reading (`focusChapterIndex >= 0`).
 * - **P1 (`P1_ACTIVE_PROBE`)**: Baseline anchors + dynamic tail/binary-search probe windows at
 *   `BACKGROUND` priority.
 * - **P2 (`P2_SILENT_FULL_CACHE`)**: Detached back-to-front full-book silent cache automatically
 *   demoted to `BACKGROUND_LOW` (`concurrency <= 2`, yielding to both foreground and normal
 *   background work) the moment P1 active probing finishes.
 */
internal class SourceEngineLocalChapterDownloader(
    private val wrongChapterAnalysisEnabled: () -> Boolean,
    private val isChapterCachedOnDisk: (List<String>, SourceChapter) -> Boolean,
    private val writeChapterToDisk: (String, SourceChapter, String) -> Boolean,
    private val isChapterRepairedOrProtected: (String) -> Boolean,
    private val fetchCleanChapterText: suspend (SourceChapter, ResolvedSourceBook) -> String?,
    private val waitForForegroundNetworkIdle: suspend (String, String) -> Unit,
    private val recommendedConcurrency: (String) -> Int,
    private val waitForHigherPriorityNetworkIdle: (suspend (String, String, SourceRequestPriority) -> Unit)? = null
) {
    enum class DownloadTier {
        P0_READING_FOCUS,
        P1_ACTIVE_PROBE,
        P2_SILENT_FULL_CACHE
    }

    data class DownloadSummary(
        val totalChapters: Int,
        val alreadyCached: Int,
        val downloaded: Int,
        val failed: Int,
        val skippedProtected: Int,
        val disabled: Boolean = false
    )

    fun resolveFocusPosition(storyChapters: List<SourceChapter>, focusChapterIndex: Int): Int? {
        if (focusChapterIndex < 0 || storyChapters.isEmpty()) return null
        return storyChapters.indexOfFirst { it.index == focusChapterIndex }
            .takeIf { it >= 0 }
            ?: focusChapterIndex.takeIf { it in storyChapters.indices }
    }

    fun buildP0ImmediateCushionPositions(
        storyChapters: List<SourceChapter>,
        focusChapterIndex: Int
    ): Set<Int> {
        val focusPos = resolveFocusPosition(storyChapters, focusChapterIndex) ?: return emptySet()
        val out = LinkedHashSet<Int>(4)
        for (pos in (focusPos - 1)..(focusPos + P0_IMMEDIATE_FORWARD_CUSHION)) {
            if (pos in storyChapters.indices) {
                out.add(pos)
            }
        }
        return out
    }

    fun buildPriorityOrder(
        storyChapters: List<SourceChapter>,
        focusChapterIndex: Int,
        p1ProbePositions: List<Int> = emptyList(),
        urgentPositions: Collection<Int> = emptyList()
    ): List<Int> {
        if (storyChapters.isEmpty()) return emptyList()
        val ordered = LinkedHashSet<Int>(storyChapters.size)
        val useDynamicLayout = p1ProbePositions.isNotEmpty() || urgentPositions.isNotEmpty()
        if (!useDynamicLayout) {
            // Short-book sequential layout: Wave 1 early anchors (0..4), Wave 2 focus window, Wave 3 ascending.
            for (pos in 0 until minOf(EARLY_ANCHOR_COUNT, storyChapters.size)) {
                ordered.add(pos)
            }
            addFocusWindow(ordered, storyChapters, focusChapterIndex)
            for (pos in storyChapters.indices) {
                ordered.add(pos)
            }
            return ordered.toList()
        }

        // Dynamic long-book P0 -> P1 -> P2 tiered order:
        // 1) P0 immediate reading cushion (`focusPos - 1 .. focusPos + 2`) when actively reading
        ordered.addAll(buildP0ImmediateCushionPositions(storyChapters, focusChapterIndex))
        // 2) P1 urgent probe expansions & initial P1 radar positions
        for (pos in urgentPositions) {
            if (pos in storyChapters.indices) {
                ordered.add(pos)
            }
        }
        for (pos in p1ProbePositions) {
            if (pos in storyChapters.indices) {
                ordered.add(pos)
            }
        }
        // 3) Extended reading focus lookahead window (`focusPos .. focusPos + 8`, `focusPos - 2`)
        addFocusWindow(ordered, storyChapters, focusChapterIndex)
        // 4) P2 silent back-to-front full-book cache
        for (pos in storyChapters.lastIndex downTo 0) {
            ordered.add(pos)
        }
        return ordered.toList()
    }

    fun classifyBatchTier(
        batchPositions: Collection<Int>,
        p0Positions: Set<Int>,
        p1Positions: Set<Int>,
        urgentPositions: Set<Int>,
        isP1ProbeActive: Boolean
    ): DownloadTier {
        if (batchPositions.any { it in p0Positions }) {
            return DownloadTier.P0_READING_FOCUS
        }
        if (isP1ProbeActive || batchPositions.any { it in urgentPositions || it in p1Positions }) {
            return DownloadTier.P1_ACTIVE_PROBE
        }
        return DownloadTier.P2_SILENT_FULL_CACHE
    }

    private fun addFocusWindow(
        ordered: LinkedHashSet<Int>,
        storyChapters: List<SourceChapter>,
        focusChapterIndex: Int
    ) {
        val focusPos = resolveFocusPosition(storyChapters, focusChapterIndex)
        if (focusPos != null) {
            if (focusPos - 1 in storyChapters.indices) {
                ordered.add(focusPos - 1)
            }
            val forwardEnd = minOf(storyChapters.lastIndex, focusPos + FOCUS_FORWARD_WINDOW)
            for (pos in focusPos..forwardEnd) {
                ordered.add(pos)
            }
            if (focusPos - 2 in storyChapters.indices) {
                ordered.add(focusPos - 2)
            }
        }
    }

    suspend fun downloadBookChapters(
        resolved: ResolvedSourceBook,
        storyChapters: List<SourceChapter>,
        cacheBookIds: List<String>,
        focusChapterIndexProvider: () -> Int,
        onChaptersAvailableOnDisk: () -> Unit,
        p1ProbePositions: List<Int> = emptyList(),
        urgentPositionsProvider: () -> Collection<Int> = { emptyList() },
        onPositionsFailed: (Collection<Int>) -> Unit = {},
        onPositionsSkippedProtected: (Collection<Int>) -> Unit = {},
        isP1ProbeActiveProvider: () -> Boolean = { true },
        batchExecutionContextProvider: (DownloadTier) -> CoroutineContext = { EmptyCoroutineContext }
    ): DownloadSummary {
        if (!wrongChapterAnalysisEnabled()) {
            return DownloadSummary(
                totalChapters = storyChapters.size,
                alreadyCached = 0,
                downloaded = 0,
                failed = 0,
                skippedProtected = 0,
                disabled = true
            )
        }
        if (storyChapters.isEmpty() || cacheBookIds.isEmpty()) {
            return DownloadSummary(
                totalChapters = storyChapters.size,
                alreadyCached = 0,
                downloaded = 0,
                failed = 0,
                skippedProtected = 0,
                disabled = false
            )
        }

        val primaryCacheBookId = cacheBookIds.first()
        var alreadyCached = 0
        var downloaded = 0
        var failed = 0
        var skippedProtected = 0
        var disabledMidRun = false
        val pendingPositions = LinkedHashSet<Int>(storyChapters.size)
        val initialSkippedProtectedPositions = ArrayList<Int>()
        val p1Set = p1ProbePositions.toHashSet()

        for (pos in storyChapters.indices) {
            val chapter = storyChapters[pos]
            val link = SourceEngineBookRoute.chapterId(chapter)
            when {
                isChapterRepairedOrProtected(link) -> {
                    skippedProtected += 1
                    initialSkippedProtectedPositions.add(pos)
                }
                isChapterCachedOnDisk(cacheBookIds, chapter) -> alreadyCached += 1
                else -> pendingPositions.add(pos)
            }
        }

        if (initialSkippedProtectedPositions.isNotEmpty()) {
            onPositionsSkippedProtected(initialSkippedProtectedPositions)
        }
        if (alreadyCached > 0 || initialSkippedProtectedPositions.isNotEmpty()) {
            onChaptersAvailableOnDisk()
        }

        AiBridgeTrace.event(
            "source_v9_local_download_started",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "source" to "${resolved.book.source.sourceName}@${resolved.book.source.sourceUrl}",
                "chapters" to storyChapters.size,
                "alreadyCached" to alreadyCached,
                "pending" to pendingPositions.size,
                "protected" to skippedProtected,
                "focus" to focusChapterIndexProvider()
            )
        )

        var batchNumber = 0
        val baseConcurrency = recommendedConcurrency(resolved.book.source.sourceUrl).coerceIn(1, MAX_BATCH_CONCURRENCY)

        while (pendingPositions.isNotEmpty()) {
            coroutineContext.ensureActive()
            if (!wrongChapterAnalysisEnabled()) {
                disabledMidRun = true
                break
            }

            val focusIndex = focusChapterIndexProvider()
            val urgentPositions = urgentPositionsProvider()
            val urgentSet = urgentPositions.toHashSet()
            val p0Set = buildP0ImmediateCushionPositions(storyChapters, focusIndex)
            val priorityOrder = buildPriorityOrder(
                storyChapters = storyChapters,
                focusChapterIndex = focusIndex,
                p1ProbePositions = p1ProbePositions,
                urgentPositions = urgentPositions
            )
            val batchPositions = ArrayList<Int>(BATCH_SIZE)
            var discoveredOnDisk = false
            val skippedProtectedInScan = ArrayList<Int>()

            for (pos in priorityOrder) {
                if (pos !in pendingPositions) continue
                val chapter = storyChapters[pos]
                val link = SourceEngineBookRoute.chapterId(chapter)
                if (isChapterRepairedOrProtected(link)) {
                    pendingPositions.remove(pos)
                    skippedProtected += 1
                    skippedProtectedInScan.add(pos)
                    continue
                }
                if (isChapterCachedOnDisk(cacheBookIds, chapter)) {
                    pendingPositions.remove(pos)
                    alreadyCached += 1
                    discoveredOnDisk = true
                    continue
                }
                batchPositions.add(pos)
                if (batchPositions.size >= BATCH_SIZE) break
            }

            if (skippedProtectedInScan.isNotEmpty()) {
                onPositionsSkippedProtected(skippedProtectedInScan)
            }
            if (discoveredOnDisk || skippedProtectedInScan.isNotEmpty()) {
                onChaptersAvailableOnDisk()
            }
            if (batchPositions.isEmpty()) {
                if (pendingPositions.isEmpty()) break
                continue
            }

            val batchTier = classifyBatchTier(
                batchPositions = batchPositions,
                p0Positions = p0Set,
                p1Positions = p1Set,
                urgentPositions = urgentSet,
                isP1ProbeActive = isP1ProbeActiveProvider()
            )
            val effectivePriority = if (batchTier == DownloadTier.P2_SILENT_FULL_CACHE) {
                SourceRequestPriority.BACKGROUND_LOW
            } else {
                SourceRequestPriority.BACKGROUND
            }
            val effectiveConcurrency = if (batchTier == DownloadTier.P2_SILENT_FULL_CACHE) {
                minOf(baseConcurrency, MAX_P2_LOW_CONCURRENCY)
            } else {
                baseConcurrency
            }

            if (waitForHigherPriorityNetworkIdle != null) {
                waitForHigherPriorityNetworkIdle.invoke("v9-local-download", resolved.detail.name, effectivePriority)
            } else {
                waitForForegroundNetworkIdle("v9-local-download", resolved.detail.name)
            }
            coroutineContext.ensureActive()
            if (!wrongChapterAnalysisEnabled()) {
                disabledMidRun = true
                break
            }

            batchNumber += 1
            val tierContext = batchExecutionContextProvider(batchTier)
            val fetchedByPos = if (tierContext === EmptyCoroutineContext) {
                fetchBatchWithRetry(
                    resolved = resolved,
                    storyChapters = storyChapters,
                    batchPositions = batchPositions,
                    concurrency = effectiveConcurrency
                )
            } else {
                withContext(tierContext) {
                    fetchBatchWithRetry(
                        resolved = resolved,
                        storyChapters = storyChapters,
                        batchPositions = batchPositions,
                        concurrency = effectiveConcurrency
                    )
                }
            }
            coroutineContext.ensureActive()
            if (!wrongChapterAnalysisEnabled()) {
                disabledMidRun = true
                break
            }

            var batchSaved = 0
            var batchFailed = 0
            val batchFailedPositions = ArrayList<Int>()
            val batchSkippedProtectedPositions = ArrayList<Int>()
            for (pos in batchPositions) {
                pendingPositions.remove(pos)
                val chapter = storyChapters[pos]
                val link = SourceEngineBookRoute.chapterId(chapter)
                val text = fetchedByPos[pos]
                when {
                    isChapterRepairedOrProtected(link) -> {
                        skippedProtected += 1
                        batchSkippedProtectedPositions.add(pos)
                    }
                    isChapterCachedOnDisk(cacheBookIds, chapter) -> {
                        alreadyCached += 1
                        batchSaved += 1
                    }
                    !text.isNullOrBlank() -> {
                        if (writeChapterToDisk(primaryCacheBookId, chapter, text)) {
                            downloaded += 1
                            batchSaved += 1
                        } else {
                            failed += 1
                            batchFailed += 1
                            batchFailedPositions.add(pos)
                        }
                    }
                    else -> {
                        failed += 1
                        batchFailed += 1
                        batchFailedPositions.add(pos)
                    }
                }
            }

            if (batchSkippedProtectedPositions.isNotEmpty()) {
                onPositionsSkippedProtected(batchSkippedProtectedPositions)
            }
            if (batchFailedPositions.isNotEmpty()) {
                onPositionsFailed(batchFailedPositions)
            }
            if (batchSaved > 0 || batchFailedPositions.isNotEmpty() || batchSkippedProtectedPositions.isNotEmpty()) {
                onChaptersAvailableOnDisk()
            }

            AiBridgeTrace.event(
                "source_v9_local_download_batch",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "batch" to batchNumber,
                    "tier" to batchTier.name.lowercase(),
                    "priority" to effectivePriority.name.lowercase(),
                    "concurrency" to effectiveConcurrency,
                    "size" to batchPositions.size,
                    "saved" to batchSaved,
                    "failed" to batchFailed,
                    "pending" to pendingPositions.size,
                    "focus" to focusIndex
                )
            )
        }

        val summary = DownloadSummary(
            totalChapters = storyChapters.size,
            alreadyCached = alreadyCached,
            downloaded = downloaded,
            failed = failed,
            skippedProtected = skippedProtected,
            disabled = disabledMidRun || !wrongChapterAnalysisEnabled()
        )
        AiBridgeTrace.event(
            "source_v9_local_download_finished",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "chapters" to summary.totalChapters,
                "alreadyCached" to summary.alreadyCached,
                "downloaded" to summary.downloaded,
                "failed" to summary.failed,
                "protected" to summary.skippedProtected,
                "disabled" to summary.disabled
            )
        )
        return summary
    }

    private suspend fun fetchBatchWithRetry(
        resolved: ResolvedSourceBook,
        storyChapters: List<SourceChapter>,
        batchPositions: List<Int>,
        concurrency: Int
    ): Map<Int, String?> {
        val semaphore = Semaphore(concurrency)
        val firstPass = coroutineScope {
            batchPositions.map { pos ->
                async {
                    semaphore.withPermit {
                        coroutineContext.ensureActive()
                        pos to safeFetch(storyChapters[pos], resolved)
                    }
                }
            }.awaitAll().toMap()
        }
        val retryPositions = batchPositions.filter { pos -> firstPass[pos].isNullOrBlank() }
        if (retryPositions.isEmpty() || !wrongChapterAnalysisEnabled()) {
            return firstPass
        }
        coroutineContext.ensureActive()
        val retryPass = coroutineScope {
            retryPositions.map { pos ->
                async {
                    semaphore.withPermit {
                        coroutineContext.ensureActive()
                        if (!wrongChapterAnalysisEnabled()) {
                            pos to null
                        } else {
                            pos to safeFetch(storyChapters[pos], resolved)
                        }
                    }
                }
            }.awaitAll().toMap()
        }
        val merged = LinkedHashMap<Int, String?>(firstPass)
        retryPass.forEach { (pos, text) ->
            if (!text.isNullOrBlank()) {
                merged[pos] = text
            }
        }
        return merged
    }

    private suspend fun safeFetch(chapter: SourceChapter, resolved: ResolvedSourceBook): String? {
        return try {
            fetchCleanChapterText(chapter, resolved)?.takeIf { it.isNotBlank() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
    }

    private companion object {
        private const val EARLY_ANCHOR_COUNT = 5
        private const val P0_IMMEDIATE_FORWARD_CUSHION = 2
        private const val FOCUS_FORWARD_WINDOW = 8
        private const val BATCH_SIZE = 8
        private const val MAX_BATCH_CONCURRENCY = 4
        private const val MAX_P2_LOW_CONCURRENCY = 2
    }
}
