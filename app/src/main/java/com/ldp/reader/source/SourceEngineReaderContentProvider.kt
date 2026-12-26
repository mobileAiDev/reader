package com.ldp.reader.source

import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import com.ldp.reader.model.bean.BookChapterBean
import com.ldp.reader.model.bean.BookDetailBeanInOwn
import com.ldp.reader.model.bean.BookSearchResult
import com.ldp.reader.model.bean.CollBookBean
import com.ldp.reader.sourceengine.EngineResult
import com.ldp.reader.sourceengine.catalog.CatalogTitleEnricher
import com.ldp.reader.sourceengine.catalog.ChapterNormalizer
import com.ldp.reader.sourceengine.content.BookContentFingerprint
import com.ldp.reader.sourceengine.content.BookContentFingerprinter
import com.ldp.reader.sourceengine.content.BookContentFingerprintProfile
import com.ldp.reader.sourceengine.legado.LegadoSourceEngine
import com.ldp.reader.sourceengine.content.v8.V8BookCastProfile
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityGate
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityType
import com.ldp.reader.sourceengine.content.v8.V8CleanAction
import com.ldp.reader.sourceengine.content.v8.V8ContentQualitySignal
import com.ldp.reader.sourceengine.content.v8.V8CatalogTitleClassifier
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceCandidate
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceClusterAnchor
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerdict
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerdictResult
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerifier
import com.ldp.reader.sourceengine.content.v8.V8DiagnosticSink
import com.ldp.reader.sourceengine.content.v8.V8NovelStateOutputType
import com.ldp.reader.sourceengine.content.v8.V8PsbmtStatus
import com.ldp.reader.sourceengine.content.v8.V8PsbmtType
import com.ldp.reader.sourceengine.content.v8.V8SalientNgramProfile
import com.ldp.reader.sourceengine.content.v8.V8SourceChapterValidator
import com.ldp.reader.sourceengine.content.v8.V8SourceTextSimilarity
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v8.V8SourceRunResult
import com.ldp.reader.sourceengine.content.v8.V8SparseSemanticModel
import com.ldp.reader.sourceengine.content.v8.V8TailBoundarySearchSession
import com.ldp.reader.sourceengine.content.v8.V8TailBoundarySelector
import com.ldp.reader.sourceengine.content.v8.V8ValidationChapter
import com.ldp.reader.sourceengine.content.v8.V8ValidationPlan
import com.ldp.reader.sourceengine.content.v8.V8ValidationPlanner
import com.ldp.reader.sourceengine.content.v9.V9AlternateChapterCandidate
import com.ldp.reader.sourceengine.content.v9.V9BookMemorySnapshot
import com.ldp.reader.sourceengine.content.v9.V9BookMemoryStore
import com.ldp.reader.sourceengine.content.v9.V9BranchState
import com.ldp.reader.sourceengine.content.v9.V9ChapterAnalysis
import com.ldp.reader.sourceengine.content.v9.V9ChapterAnalyzer
import com.ldp.reader.sourceengine.content.v9.V9ChapterDescriptor
import com.ldp.reader.sourceengine.content.v9.V9CognitiveChapterValidator
import com.ldp.reader.sourceengine.content.v9.V9CognitiveRunResult
import com.ldp.reader.sourceengine.content.v9.V9CrossSourceVerifier
import com.ldp.reader.sourceengine.content.v9.V9DynamicProbePlanner
import com.ldp.reader.sourceengine.content.v9.V9ModelThresholds
import com.ldp.reader.sourceengine.content.v9.V9ParagraphDiagnostic
import com.ldp.reader.sourceengine.content.v9.V9RepairAction
import com.ldp.reader.sourceengine.content.v9.V9RepairPlan
import com.ldp.reader.sourceengine.content.v9.V9SeamVerification
import com.ldp.reader.sourceengine.content.v9.V9StitchResult
import com.ldp.reader.sourceengine.content.v9.V9StitchStatus
import com.ldp.reader.sourceengine.content.v9.V9StitcherConfig
import com.ldp.reader.sourceengine.content.v9.V9SurgicalChapterStitcher
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.BookSourceType
import com.ldp.reader.sourceengine.model.CanonicalChapter
import com.ldp.reader.sourceengine.model.CanonicalChapterList
import com.ldp.reader.sourceengine.model.CleanContent
import com.ldp.reader.sourceengine.model.NormalizedChapterTitle
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceBookDetail
import com.ldp.reader.sourceengine.model.SourceChapter
import com.ldp.reader.sourceengine.search.BookSearchRanker
import com.ldp.reader.sourceengine.search.RankedSearchBook
import com.ldp.reader.sourceengine.search.SearchCandidate
import com.ldp.reader.utils.BookCacheKey
import com.ldp.reader.utils.BookCoverUrl
import com.ldp.reader.utils.BookIdentity
import com.ldp.reader.utils.BookManager
import com.ldp.reader.utils.Constant
import com.ldp.reader.utils.FileUtils
import com.ldp.reader.utils.LogUtils
import com.ldp.reader.utils.MD5Utils
import com.ldp.reader.widget.page.TxtChapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs

internal data class ResolvedSourceBook(
    val book: SourceBook,
    val detail: SourceBookDetail,
    val catalog: CanonicalChapterList,
    val routeId: String,
    val coverCandidates: List<String> = emptyList()
)

internal class SearchProgressRankGate {
    private val mutex = Mutex()

    suspend fun <T> runExclusive(block: suspend () -> T): T {
        mutex.lock()
        return try {
            block()
        } finally {
            mutex.unlock()
        }
    }

    suspend fun tryRun(block: suspend () -> Unit): Boolean {
        if (!mutex.tryLock()) return false
        return try {
            block()
            true
        } finally {
            mutex.unlock()
        }
    }
}

class SourceEngineReaderContentProvider internal constructor(
    private val engineFetcher: OkHttpSourceEngineFetcher = OkHttpSourceEngineFetcher(10_000, 20_000),
    private val searchEngineFetcher: OkHttpSourceEngineFetcher = OkHttpSourceEngineFetcher(10_000, 15_000),
    private val detailProbeEngineFetcher: OkHttpSourceEngineFetcher = OkHttpSourceEngineFetcher(10_000, 15_000),
    private val engine: LegadoSourceEngine = SourceEngineV8BgeModelProvider.createNeuralLegadoEngine(engineFetcher),
    private val searchEngine: LegadoSourceEngine = SourceEngineV8BgeModelProvider.createNeuralLegadoEngine(searchEngineFetcher),
    private val detailProbeEngine: LegadoSourceEngine = SourceEngineV8BgeModelProvider.createNeuralLegadoEngine(detailProbeEngineFetcher),
    private val sourceProvider: () -> List<BookSource> = { SourceEngineRuntime.compatibleSources() },
    private val sourceFinder: (String) -> BookSource = { sourceUrl -> SourceEngineRuntime.findSource(sourceUrl) },
    private val sourceQualityRouter: SourceQualityRouter = SourceQualityRouter(),
    private val bookCacheFolderPath: (String?) -> String = { folderName -> BookManager.cacheFolderPath(folderName) },
    private val cleanIntroEnabled: () -> Boolean = { ReaderFeatureSwitches.isCleanIntroEnabled() },
    private val wrongChapterAnalysisEnabled: () -> Boolean = {
        ReaderFeatureSwitches.isSmartWrongChapterAnalysisEnabled()
    },
    private val v8MarkCacheFactory: () -> SourceEngineV8MarkCache = { SourceEngineV8MarkCache() },
    private val catalogMaterializationLifecycle: (SourceBook, Boolean) -> Unit = { _, _ -> },
    private val canonicalCatalogLoader: ((SourceBookDetail) -> EngineResult<CanonicalChapterList>)? = null,
    private val searchTailContentLoader: (SourceChapter) -> EngineResult<CleanContent> = { chapter ->
        engine.getCleanContent(chapter)
    },
    private val searchProgressGroupsValidationTimeoutMs: Long = SEARCH_PROGRESS_GROUPS_VALIDATION_TOTAL_TIMEOUT_MS,
    private val searchProgressExactValidationBatchTimeoutMs: Long =
        SEARCH_PROGRESS_EXACT_VALIDATION_BATCH_TIMEOUT_MS,
    private val searchVisibleCompletedRankTimeoutMs: Long = SEARCH_VISIBLE_COMPLETED_RANK_TIMEOUT_MS,
    private val searchValidationTimeoutMs: Long = SEARCH_VALIDATION_TIMEOUT_MS,
    private val v8Validator: (V8SourceRunRequest) -> V8SourceRunResult = DEFAULT_V8_VALIDATOR,
    private val searchTierOneSettleTimeoutMs: Long = SEARCH_TIER_ONE_SETTLE_TIMEOUT_MS,
    private val searchProgressPollIntervalMs: Long = SEARCH_PROGRESS_POLL_INTERVAL_MS,
    private val searchRankStageLifecycle: suspend (String, Boolean) -> Unit = { _, _ -> },
    private val searchSourceRequestHardTimeoutMs: Long = SEARCH_SOURCE_REQUEST_HARD_TIMEOUT_MS,
    private val searchHealthTracker: SourceSearchHealthTracker = SourceSearchHealthTracker(),
    private val searchValidationHints: SourceSearchValidationHints = SourceSearchValidationHints(),
    private val enableLegacyTailProbeOnly: Boolean = false,
    private val v8CrossSourceAltBookProvider: (suspend (String, String, BookSource) -> List<SourceBook>)? = null,
    private val v9AnalyzerProvider: (((V9ChapterAnalyzer) -> Any?) -> Any?)? = null,
    private val v9BookMemoryStore: V9BookMemoryStore? = null,
    private val v9ChapterHotReplacedListener: ((SourceChapterHotReplaceEvent) -> Unit)? = null,
    private val enableV9ProgressivePrefixDisplay: Boolean = false,
    private val v9DecoupledPipelineEnabled: () -> Boolean = { SourceEngineV8BgeModelProvider.isV9ModelBundled() },
    private val v9Validator: ((V8SourceRunRequest) -> V8SourceRunResult)? = null,
    private val v8MaintenanceLifecycleListener: SourceEngineMaintenanceLifecycleListener? = null,
    private val strictSingleSourceLock: () -> Boolean = { true },
    private val catalogMarksPersister: (
        sourceBookKey: String,
        bookName: String?,
        author: String?,
        marks: List<V8ChapterMarkResult>,
        catalogIdentity: SourceEngineCatalogMarkRegistry.CatalogIdentity?
    ) -> Unit = { _, _, _, _, _ -> }
) : ReaderContentProvider {
    override val providerName: String = "source-engine"
    private val searchRanker = BookSearchRanker()
    private val chapterNormalizer = ChapterNormalizer()
    private val catalogTitleEnricher = CatalogTitleEnricher(chapterNormalizer)
    private val bookContentFingerprinter = BookContentFingerprinter()
    private val tailBoundaryLocator = CatalogTailBoundaryLocator(MAX_CATALOG_TAIL_BACKTRACK_CHAPTERS)
    private val catalogTailProbeCache = Collections.synchronizedMap(mutableMapOf<String, CatalogTailProbeResult>())
    private val searchCoverCache = Collections.synchronizedMap(mutableMapOf<String, String>())
    private val missingCoverCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, Long>(MAX_MISSING_COVER_CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                size > MAX_MISSING_COVER_CACHE_ENTRIES
        }
    )
    private val searchValidationCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, ValidatedSearchCandidate>(MAX_SEARCH_VALIDATION_CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, ValidatedSearchCandidate>?
            ): Boolean = size > MAX_SEARCH_VALIDATION_CACHE_ENTRIES
        }
    )
    private val searchValidationLocks = Collections.synchronizedMap(mutableMapOf<String, Mutex>())
    private val bookFingerprintCache = Collections.synchronizedMap(mutableMapOf<String, BookContentFingerprintProfile>())
    private val bookFingerprintTrustedUpperCache = Collections.synchronizedMap(mutableMapOf<String, Int>())
    private val bookFingerprintBuildLocks = Collections.synchronizedMap(mutableMapOf<String, Mutex>())
    private val bookContentWaterfallCache = Collections.synchronizedMap(mutableMapOf<String, BookContentWaterfall>())
    private val bookIdentityProfileLock = Any()
    private val bookIdentityProfiles = ArrayList<BookIdentityProfile>()
    private val bookIdentityProfilesBySourceBookKey = Collections.synchronizedMap(mutableMapOf<String, BookIdentityProfile>())
    private val catalogTailProbeLocks = Collections.synchronizedMap(mutableMapOf<String, Mutex>())
    private val v8ValidationPlanner = V8ValidationPlanner()
    private val v8DuplicateValidator by lazy { V8SourceChapterValidator(V8SparseSemanticModel()) }
    private val catalogMaterializationSemaphore = Semaphore(MAX_DETAIL_FALLBACK_CONCURRENT_PROBES)
    private val v8MarkCache by lazy { v8MarkCacheFactory() }
    private val v8BackgroundScope = CoroutineScope(SourceNetworkDispatchers.background + SupervisorJob())
    private val v8ValidationSemaphore = Semaphore(V8_VALIDATION_MAX_CONCURRENT_EPOCHS)
    private val v9InferenceGate = V9InferencePriorityGate()
    private val localInferenceLocks = ConcurrentHashMap<String, Mutex>()
    private val activeMaintenanceHoldCount = AtomicInteger(0)
    private data class ActiveReadingBookPriority(
        val keys: Set<String>,
        val normTitle: String,
        val normAuthor: String
    )
    @Volatile
    private var activeReadingBookPriority: ActiveReadingBookPriority? = null
    private val v8ValidationTracker = SourceEngineV8ValidationTracker()
    private val v8MaintenanceStarted = AtomicBoolean(false)
    private var v8MaintenanceJob: Job? = null
    private val v8ChapterMarks = Collections.synchronizedMap(mutableMapOf<String, Map<Int, V8ChapterMarkResult>>())
    private val v9ParagraphDiagnostics = ConcurrentHashMap<String, ConcurrentHashMap<Int, V9ParagraphDiagnostic>>()
    private data class ActiveP2Download(
        val job: Job,
        val sourceBookKey: String,
        val bookName: String,
        val author: String
    )
    private val activeP2DownloadJobsByBook = ConcurrentHashMap<String, ActiveP2Download>()
    private val activeV9SuspendedArbitrations = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    @Volatile
    private var cachedV9Thresholds: V9ModelThresholds? = null
    private val v8SharedProbeLock = Any()
    private val v8SharedProbeCache = object : LinkedHashMap<String, V8CachedProbeEntry>(256, 0.75f, true) {}
    private var v8SharedProbeChars = 0
    private val v8InFlightProbes = ConcurrentHashMap<String, CompletableDeferred<V8ProbeContent>>()
    private val v8SharedProbeCacheHits = AtomicLong()
    private val v8SharedProbeCoalescedHits = AtomicLong()
    private val contentLoadFailureCounts = Collections.synchronizedMap(mutableMapOf<String, AtomicInteger>())
    private val requestScopeIds = AtomicLong()
    private val readingFocusChapterIndexByBook = ConcurrentHashMap<String, Int>()
    private val activeLocalInferenceWakeChannels = ConcurrentHashMap<String, CopyOnWriteArrayList<Channel<Unit>>>()
    private val localChapterDownloader by lazy {
        SourceEngineLocalChapterDownloader(
            wrongChapterAnalysisEnabled = wrongChapterAnalysisEnabled,
            isChapterCachedOnDisk = ::isDiskChapterCached,
            writeChapterToDisk = ::writeDiskCachedChapterText,
            isChapterRepairedOrProtected = { false },
            fetchCleanChapterText = { chapter, _ ->
                loadCleanContentWithTimeout(
                    chapter = chapter,
                    timeoutMs = V8_VALIDATION_CONTENT_TIMEOUT_MS,
                    fingerprint = null,
                    purpose = "v9_local_download",
                    expectedChapterTitle = chapter.name
                )?.takeIf(::hasDisplayableContent)?.cleanedContent
            },
            waitForForegroundNetworkIdle = { operation, key ->
                waitForForegroundNetworkIdle(operation, key)
            },
            recommendedConcurrency = { sourceUrl ->
                engineFetcher.recommendedProbeConcurrency(sourceUrl, V9_LOCAL_DOWNLOAD_DEFAULT_CONCURRENCY)
            },
            waitForHigherPriorityNetworkIdle = { operation, key, priority ->
                waitForHigherPriorityNetworkIdle(operation, key, priority)
            }
        )
    }
    private val v9LocalInferenceEngine by lazy {
        SourceEngineV9LocalInferenceEngine(
            wrongChapterAnalysisEnabled = wrongChapterAnalysisEnabled,
            readCachedChapterText = { cacheBookIds, chapter ->
                readDiskCachedChapterText(
                    cacheBookIds = cacheBookIds,
                    chapterTitle = chapter.name,
                    chapterLink = SourceEngineBookRoute.chapterId(chapter)
                )
            },
            runV9Validator = ::runV9ValidatorForDecoupledInference,
            v9MemoryStoreProvider = ::resolvedV9MemoryStore,
            v8MarkCacheProvider = { v8MarkCache },
            inferenceSemaphore = v8ValidationSemaphore,
            runV9CognitiveValidator = ::runV9CognitiveValidatorForDecoupledInference,
            inferenceGate = v9InferenceGate
        )
    }

    override suspend fun searchHotWords(): List<String> {
        return DEFAULT_HOT_WORDS
    }

    override suspend fun searchKeyWords(query: String?): List<String> {
        val keyword = query?.trim().orEmpty()
        if (keyword.isBlank()) return emptyList()
        return buildList {
            add(keyword)
            addAll(completedTitleQueries(keyword))
        }.distinct().take(MAX_KEYWORD_SUGGESTIONS)
    }

    private suspend fun <T> withSourceRequestScope(
        operation: String,
        key: String?,
        priority: SourceRequestPriority = SourceRequestPriority.FOREGROUND,
        block: suspend () -> T
    ): T {
        when (priority) {
            SourceRequestPriority.FOREGROUND -> SourceNetworkForegroundPriority.enter(operation, key)
            SourceRequestPriority.BACKGROUND,
            SourceRequestPriority.BACKGROUND_LOW -> waitForHigherPriorityNetworkIdle(operation, key, priority)
        }
        val scope = newSourceRequestScope(operation, key, parent = null, priority = priority)
        return try {
            withContext(sourceRequestContext(scope)) {
                block()
            }
        } finally {
            SourceNetworkTimingTracer.traceSummary(key.orEmpty(), "scope_end:$operation", scope)
            SourceNetworkTimingTracer.clear(scope)
            cancelSourceRequests(scope)
            if (priority == SourceRequestPriority.FOREGROUND) {
                SourceNetworkForegroundPriority.exit()
            }
        }
    }

    private suspend fun <T> withChildSourceRequestScope(
        operation: String,
        key: String?,
        priority: SourceRequestPriority,
        block: suspend () -> T
    ): T {
        waitForHigherPriorityNetworkIdle(operation, key, priority)
        val scope = newSourceRequestScope(operation, key, parent = currentSourceRequestScope(), priority = priority)
        return try {
            withContext(sourceRequestContext(scope)) {
                block()
            }
        } finally {
            cancelSourceRequests(scope)
        }
    }

    private fun newSourceRequestScope(
        operation: String,
        key: String?,
        parent: SourceRequestScope?,
        priority: SourceRequestPriority = parent?.priority ?: SourceRequestPriority.FOREGROUND
    ): SourceRequestScope {
        return SourceRequestScope(
            id = requestScopeIds.incrementAndGet(),
            name = "$operation:${key.orEmpty().debugToken()}",
            priority = priority,
            parent = parent
        )
    }

    private fun sourceRequestContext(scope: SourceRequestScope): CoroutineContext {
        return engineFetcher.requestScopeContext(scope) +
            searchEngineFetcher.requestScopeContext(scope) +
            detailProbeEngineFetcher.requestScopeContext(scope)
    }

    private fun activeSourceRequestContext(): CoroutineContext {
        val scope = engineFetcher.currentRequestScope() ?: return EmptyCoroutineContext
        return sourceRequestContext(scope)
    }

    private fun currentSourceRequestScope(): SourceRequestScope? {
        return engineFetcher.currentRequestScope()
    }

    private fun activeSourceRequestDispatcher() =
        SourceNetworkDispatchers.forScope(currentSourceRequestScope())

    private fun cancelSourceRequests(scope: SourceRequestScope) {
        engineFetcher.cancel(scope)
        searchEngineFetcher.cancel(scope)
        detailProbeEngineFetcher.cancel(scope)
    }

    private suspend fun ensureSourceRequestActive() {
        coroutineContext.ensureActive()
        if (currentSourceRequestScope()?.isCancelledInChain() == true) {
            throw CancellationException("Source request scope cancelled.")
        }
    }

    private suspend fun waitForForegroundNetworkIdle(operation: String, key: String?) {
        waitForHigherPriorityNetworkIdle(operation, key, SourceRequestPriority.BACKGROUND)
    }

    private suspend fun waitForHigherPriorityNetworkIdle(
        operation: String,
        key: String?,
        priority: SourceRequestPriority
    ) {
        val maxWaitMs = when (priority) {
            SourceRequestPriority.FOREGROUND -> 0L
            SourceRequestPriority.BACKGROUND -> MAX_BACKGROUND_COROUTINE_IDLE_WAIT_MS
            SourceRequestPriority.BACKGROUND_LOW -> MAX_BACKGROUND_LOW_COROUTINE_IDLE_WAIT_MS
        }
        var waitedMs = 0L
        while (SourceNetworkPriorityGate.higherPriorityCount(priority) > 0 && waitedMs < maxWaitMs) {
            if (waitedMs == 0L) {
                AiBridgeTrace.event(
                    "source_low_priority_network_wait",
                    key.orEmpty(),
                    AiBridgeTrace.fields(
                        "operation" to operation,
                        "priority" to priority.name.lowercase(),
                        "higherPriority" to SourceNetworkPriorityGate.higherPriorityCount(priority),
                        "foreground" to SourceNetworkPriorityGate.foregroundCount(),
                        "background" to SourceNetworkPriorityGate.backgroundCount()
                    )
                )
            }
            delay(LOW_PRIORITY_NETWORK_POLL_INTERVAL_MS)
            waitedMs += LOW_PRIORITY_NETWORK_POLL_INTERVAL_MS
        }
        if (waitedMs > 0L) {
            AiBridgeTrace.event(
                "source_low_priority_network_resumed",
                key.orEmpty(),
                AiBridgeTrace.fields(
                    "operation" to operation,
                    "priority" to priority.name.lowercase(),
                    "waitedMs" to waitedMs
                )
            )
        }
    }

    override suspend fun searchBooks(query: String?): List<BookSearchResult> = withSourceRequestScope("search", query) {
        withContext(SourceNetworkDispatchers.searchCoordinator) {
            searchBooksWaterfall(
                query = query,
                totalTimeoutMs = SEARCH_TIMEOUT_MS,
                progressive = false,
                onUpdate = {}
            )
        }
    }

    override suspend fun searchBooksProgressively(
        query: String?,
        onUpdate: suspend (List<BookSearchResult>) -> Unit
    ): List<BookSearchResult> = withSourceRequestScope("searchProgressive", query) {
        withContext(SourceNetworkDispatchers.searchCoordinator) {
            searchBooksWaterfall(
                query = query,
                totalTimeoutMs = SEARCH_PROGRESSIVE_TOTAL_TIMEOUT_MS,
                progressive = true,
                onUpdate = onUpdate
            )
        }
    }

    private suspend fun searchBooksWaterfall(
        query: String?,
        totalTimeoutMs: Long,
        progressive: Boolean,
        onUpdate: suspend (List<BookSearchResult>) -> Unit
    ): List<BookSearchResult> {
        val keyword = query?.trim().orEmpty()
        if (keyword.isBlank()) return emptyList()
        val metrics = SourceSearchRunMetrics()
        val counters = SearchSummaryCounters()
        var finalOutput: List<BookSearchResult> = emptyList()
        try {
            finalOutput = searchBooksWaterfallRun(
                keyword = keyword,
                totalTimeoutMs = totalTimeoutMs,
                progressive = progressive,
                onUpdate = onUpdate,
                metrics = metrics,
                counters = counters
            )
            return finalOutput
        } catch (error: CancellationException) {
            metrics.markReason("cancelled")
            throw error
        } catch (error: Throwable) {
            metrics.markReason("error")
            throw error
        } finally {
            metrics.onPublished(
                resultCount = finalOutput.size,
                readableCount = finalOutput.count { book -> book.readingReady }
            )
            AiBridgeTrace.event(
                "source_search_summary",
                keyword,
                metrics.summaryFields(
                    progressive = progressive,
                    sources = counters.sources,
                    started = counters.started,
                    completed = counters.completed,
                    success = counters.success,
                    rawCandidates = counters.rawCandidates,
                    output = finalOutput.size
                )
            )
        }
    }

    private class SearchSummaryCounters {
        @Volatile var sources: Int = 0
        @Volatile var started: Int = 0
        @Volatile var completed: Int = 0
        @Volatile var success: Int = 0
        @Volatile var rawCandidates: Int = 0
    }

    private suspend fun searchBooksWaterfallRun(
        keyword: String,
        totalTimeoutMs: Long,
        progressive: Boolean,
        onUpdate: suspend (List<BookSearchResult>) -> Unit,
        metrics: SourceSearchRunMetrics,
        counters: SearchSummaryCounters
    ): List<BookSearchResult> {
        val startedAt = metrics.startedAtMs
        val candidates = Collections.synchronizedList(ArrayList<SearchCandidate>())
        val compatibleSources = sourceProvider()
        val sources = searchSourcesFor(compatibleSources, keyword).take(MAX_SEARCH_SOURCES)
        AiBridgeTrace.event(
            "source_search_flow",
            keyword,
            "tag_search.flow_stage_start_progressive_${progressive}" +
                "_compatible_${compatibleSources.size}" +
                "_selected_${sources.size}" +
                "_maxSearchConcurrency_${MAX_CONCURRENT_SEARCHES}" +
                "_maxValidationConcurrency_${MAX_CONCURRENT_VALIDATIONS}"
        )
        AiBridgeTrace.state(
            "source_search_source_window",
            keyword,
            "compatible_${compatibleSources.size}_selected_${sources.size}_first_${
                sources.take(24).joinToString("|") { source -> sourceLabel(source).debugToken() }
            }"
        )
        traceSearchTierWindow(keyword, sources)
        val searchQueries = searchQueriesFor(keyword)
        val startedSearchRequests = AtomicInteger()
        val completedSearchRequests = AtomicInteger()
        val successfulSearchRequests = AtomicInteger()
        val sourceRequestTraces = Collections.synchronizedList(ArrayList<SearchSourceRequestTrace>())
        val firstSourceResponseLogged = AtomicBoolean(false)
        val firstAcceptedCandidateLogged = AtomicBoolean(false)
        val firstExactCandidateLogged = AtomicBoolean(false)
        val firstSourceResponseTrace = AtomicReference<SearchSourceRequestTrace?>()
        val firstAcceptedCandidateTrace = AtomicReference<SearchSourceRequestTrace?>()
        val firstExactCandidateTrace = AtomicReference<SearchSourceRequestTrace?>()
        val firstProgressPublishProfileLogged = AtomicBoolean(false)
        val semaphore = Semaphore(MAX_CONCURRENT_SEARCHES)
        val sourceLanes = searchSourceTierWaves(sources, keyword)
        val sourceByIndex = sourceLanes.flatMap { lane -> lane.sources }.associateBy { indexed -> indexed.index }
        val dispatchState = SourceSearchDispatchState(
            sources = sourceLanes.flatMap { lane ->
                lane.sources.map { indexed -> LaneSource(indexed.index, lane.tier, indexed.index.toString()) }
            },
            config = SourceSearchDispatchConfig(
                maxConcurrency = MAX_CONCURRENT_SEARCHES,
                unlockWaitMs = { lane -> searchTierSettleTimeoutMs(lane) }
            ),
            startedAtMs = startedAt
        )
        var lastEmittedKey = ""
        var lastExactProgressKey = ""
        var lastBroadProgressCandidateCount = 0
        var lastOutput: List<BookSearchResult> = emptyList()
        var progressRankAttempts = 0
        var emptyProgressRankAttempts = 0
        var readinessPromotionAttempts = 0
        var lastReadinessPromotionExactSourceCount = 0
        val progressRankGate = SearchProgressRankGate()
        val hasPublishedReadingReadyOutput = AtomicBoolean(false)
        val readyStageSequence = AtomicInteger(0)
        var lastReadyRankedCandidateCount = -1

        suspend fun publishSearchOutput(output: List<BookSearchResult>) {
            val readableCount = output.count { book -> book.readingReady }
            if (readableCount > 0) {
                hasPublishedReadingReadyOutput.set(true)
            }
            metrics.onPublished(resultCount = output.size, readableCount = readableCount)
            onUpdate(output)
        }

        fun hasVisibleExactOutput(): Boolean {
            val queryKey = normalizeHint(keyword)
            if (queryKey.length < MIN_EXACT_GROUP_ONLY_QUERY_CHARS) return false
            return lastOutput.any { book -> normalizeHint(book.title.orEmpty()) == queryKey }
        }

        fun exactCandidateSourceCount(snapshot: List<SearchCandidate>): Int {
            val queryKey = normalizeHint(keyword)
            return snapshot.asSequence()
                .filter { candidate -> searchRanker.canonicalTitleKey(candidate.book) == queryKey }
                .map { candidate -> sourceBookKey(candidate.book) }
                .distinct()
                .count()
        }

        val searchExecutor = Executors.newFixedThreadPool(MAX_CONCURRENT_SEARCHES)
        val searchDispatcher = searchExecutor.asCoroutineDispatcher()
        val rootRequestScope = currentSourceRequestScope()
        val searchJobs = ArrayList<Deferred<Unit>>()
        val searchWaveRuntimes = ArrayList<SearchSourceWaveRuntime>()
        suspend fun maybeEmitProgressLocked() {
            ensureSourceRequestActive()
            val snapshot = synchronized(candidates) { candidates.toList() }
            if (
                snapshot.size < FIRST_PROGRESS_MIN_CANDIDATES ||
                !progressSnapshotReadyForRank(keyword, snapshot)
            ) {
                return
            }
            suspend fun publishProgressOutput(
                progressOutput: List<BookSearchResult>,
                rankAttemptMs: Long
            ) {
                val visibleProgressOutput = mergeProgressiveSearchOutput(lastOutput, progressOutput)
                val progressKey = searchOutputStateKey(visibleProgressOutput)
                if (visibleProgressOutput.isNotEmpty() && progressKey != lastEmittedKey) {
                    ensureSourceRequestActive()
                    lastOutput = visibleProgressOutput
                    lastEmittedKey = progressKey
                    if (firstProgressPublishProfileLogged.compareAndSet(false, true)) {
                        SourceNetworkTimingTracer.traceSummary(keyword, "first_publish", currentSourceRequestScope())
                        traceSearchFirstPublishProfile(
                            keyword = keyword,
                            startedAt = startedAt,
                            rawCandidates = snapshot.size,
                            outputCount = visibleProgressOutput.size,
                            rankAttempts = progressRankAttempts,
                            emptyRankAttempts = emptyProgressRankAttempts,
                            rankAttemptMs = rankAttemptMs,
                            startedSearchRequests = startedSearchRequests.get(),
                            completedSearchRequests = completedSearchRequests.get(),
                            successfulSearchRequests = successfulSearchRequests.get(),
                            traces = sourceRequestTraces,
                            firstSourceResponseTrace = firstSourceResponseTrace.get(),
                            firstAcceptedCandidateTrace = firstAcceptedCandidateTrace.get(),
                            firstExactCandidateTrace = firstExactCandidateTrace.get()
                        )
                    }
                    AiBridgeTrace.state(
                        "source_search_progress",
                        keyword,
                        "raw_${snapshot.size}_count_${visibleProgressOutput.size}" +
                            "_elapsedMs_${System.currentTimeMillis() - startedAt}"
                    )
                    publishSearchOutput(visibleProgressOutput)
                }
            }
            suspend fun promoteExactReadiness(): List<BookSearchResult> {
                readinessPromotionAttempts += 1
                lastReadinessPromotionExactSourceCount = exactCandidateSourceCount(snapshot)
                progressRankAttempts += 1
                val promotionStartedAt = System.currentTimeMillis()
                val promotedOutput = searchOutputForCandidates(
                    keyword = keyword,
                    candidateSnapshot = snapshot,
                    startedAt = startedAt,
                    stage = "progress_exact_ready",
                    rankTimeoutMs = SEARCH_PROGRESS_READINESS_RANK_TIMEOUT_MS,
                    rankMode = SearchRankMode.READINESS_PROGRESS
                )
                val promotionMs = System.currentTimeMillis() - promotionStartedAt
                if (promotedOutput.isEmpty()) {
                    emptyProgressRankAttempts += 1
                }
                AiBridgeTrace.state(
                    "source_search_progress_attempt_latest",
                    keyword,
                    "attempt_${progressRankAttempts}_raw_${snapshot.size}_output_${promotedOutput.size}" +
                        "_rankAttemptMs_${promotionMs}_promotion_${readinessPromotionAttempts}" +
                        "_started_${startedSearchRequests.get()}_completed_${completedSearchRequests.get()}" +
                        "_success_${successfulSearchRequests.get()}" +
                        "_elapsedMs_${System.currentTimeMillis() - startedAt}"
                )
                publishProgressOutput(promotedOutput, promotionMs)
                return promotedOutput
            }
            val exactProgressKey = exactProgressSnapshotRankKey(keyword, snapshot)
            if (hasVisibleExactOutput()) {
                val alreadyReadable = lastOutput.any { book ->
                    book.readingReady && normalizeHint(book.title.orEmpty()) == normalizeHint(keyword)
                }
                val exactSourceCount = exactCandidateSourceCount(snapshot)
                if (
                    !alreadyReadable &&
                    readinessPromotionAttempts < MAX_SEARCH_PROGRESS_READINESS_PROMOTIONS &&
                    exactSourceCount - lastReadinessPromotionExactSourceCount >=
                    SEARCH_PROGRESS_READINESS_RETRY_MIN_NEW_SOURCES
                ) {
                    promoteExactReadiness()
                }
                return
            }
            if (exactProgressKey.isNotBlank() && exactProgressKey != lastExactProgressKey) {
                lastExactProgressKey = exactProgressKey
                progressRankAttempts += 1
                val rankAttemptStartedAt = System.currentTimeMillis()
                val progressOutput = searchOutputForCandidates(
                    keyword = keyword,
                    candidateSnapshot = snapshot,
                    startedAt = startedAt,
                    stage = "progress_exact",
                    rankTimeoutMs = SEARCH_PROGRESS_EXACT_RANK_TIMEOUT_MS,
                    rankMode = SearchRankMode.EXACT_PROGRESS
                )
                val rankAttemptMs = System.currentTimeMillis() - rankAttemptStartedAt
                if (progressOutput.isEmpty()) {
                    emptyProgressRankAttempts += 1
                }
                AiBridgeTrace.state(
                    "source_search_progress_attempt_latest",
                    keyword,
                    "attempt_${progressRankAttempts}_raw_${snapshot.size}_output_${progressOutput.size}" +
                        "_rankAttemptMs_${rankAttemptMs}_started_${startedSearchRequests.get()}" +
                        "_completed_${completedSearchRequests.get()}_success_${successfulSearchRequests.get()}" +
                    "_elapsedMs_${System.currentTimeMillis() - startedAt}"
                )
                publishProgressOutput(progressOutput, rankAttemptMs)
                if (progressOutput.isNotEmpty()) {
                    val needsReadinessPromotion = progressOutput.any { book -> !book.readingReady }
                    if (needsReadinessPromotion) {
                        promoteExactReadiness()
                    }
                    return
                }
            }
            if (snapshot.size == lastBroadProgressCandidateCount) return
            lastBroadProgressCandidateCount = snapshot.size
            progressRankAttempts += 1
            val rankAttemptStartedAt = System.currentTimeMillis()
            val progressOutput = searchOutputForCandidates(
                keyword = keyword,
                candidateSnapshot = snapshot,
                startedAt = startedAt,
                stage = "progress",
                rankTimeoutMs = SEARCH_PROGRESS_RANK_TIMEOUT_MS,
                rankMode = SearchRankMode.PROGRESS
            )
            val rankAttemptMs = System.currentTimeMillis() - rankAttemptStartedAt
            if (progressOutput.isEmpty()) {
                emptyProgressRankAttempts += 1
            }
            AiBridgeTrace.state(
                "source_search_progress_attempt_latest",
                keyword,
                "attempt_${progressRankAttempts}_raw_${snapshot.size}_output_${progressOutput.size}" +
                    "_rankAttemptMs_${rankAttemptMs}_started_${startedSearchRequests.get()}" +
                    "_completed_${completedSearchRequests.get()}_success_${successfulSearchRequests.get()}" +
                    "_elapsedMs_${System.currentTimeMillis() - startedAt}"
            )
            publishProgressOutput(progressOutput, rankAttemptMs)
        }
        suspend fun maybeEmitProgress() {
            if (!progressive) return
            progressRankGate.tryRun {
                maybeEmitProgressLocked()
            }
        }
        val progressSignals = Channel<Unit>(Channel.CONFLATED)
        val progressPumpSupervisor = SupervisorJob(coroutineContext[Job])
        val progressPumpJob = if (progressive) {
            CoroutineScope(coroutineContext + progressPumpSupervisor).launch {
                for (ignored in progressSignals) {
                    maybeEmitProgress()
                }
            }
        } else {
            null
        }
        suspend fun emitReadyOutputForCurrentCandidatesLocked(stage: String, rankTimeoutMs: Long) {
            ensureSourceRequestActive()
            if (!progressive) return
            val snapshot = synchronized(candidates) { candidates.toList() }
            if (snapshot.isEmpty()) return
            if (snapshot.size == lastReadyRankedCandidateCount && lastOutput.isNotEmpty()) return
            val readyOutput = searchOutputForCandidates(
                keyword = keyword,
                candidateSnapshot = snapshot,
                startedAt = startedAt,
                stage = stage,
                rankTimeoutMs = rankTimeoutMs,
                rankMode = if (hasVisibleExactOutput()) {
                    SearchRankMode.READINESS_PROGRESS
                } else {
                    SearchRankMode.PROGRESS
                }
            )
            if (readyOutput.isNotEmpty()) {
                lastReadyRankedCandidateCount = snapshot.size
            }
            val visibleReadyOutput = mergeProgressiveSearchOutput(lastOutput, readyOutput)
            val readyKey = searchOutputStateKey(visibleReadyOutput)
            if (visibleReadyOutput.isNotEmpty() && readyKey != lastEmittedKey) {
                ensureSourceRequestActive()
                lastOutput = visibleReadyOutput
                lastEmittedKey = readyKey
                AiBridgeTrace.state(
                    "source_search_${stage}",
                    keyword,
                    "raw_${snapshot.size}_count_${visibleReadyOutput.size}" +
                        "_elapsedMs_${System.currentTimeMillis() - startedAt}"
                )
                publishSearchOutput(visibleReadyOutput)
            }
        }
        suspend fun emitReadyOutputForCurrentCandidates(stage: String, rankTimeoutMs: Long, sequence: Int) {
            if (!progressive) return
            progressRankGate.runExclusive {
                if (readyStageSequence.get() != sequence ||
                    synchronized(dispatchState) { dispatchState.isAllCompleted() } ||
                    progressOutputReadyToStop(keyword, lastOutput)
                ) {
                    return@runExclusive
                }
                emitReadyOutputForCurrentCandidatesLocked(stage, rankTimeoutMs)
            }
        }

        val laneRuntimes = HashMap<Int, SearchSourceWaveRuntime>()
        val watchdogSupervisor = SupervisorJob(coroutineContext[Job])
        val watchdogScope = CoroutineScope(Dispatchers.Default + watchdogSupervisor)
        val readyStageSupervisor = SupervisorJob(coroutineContext[Job])
        val readyStageScope = CoroutineScope(coroutineContext + readyStageSupervisor)
        val completionSignals = Channel<Unit>(Channel.CONFLATED)
        val inFlightRequests = AtomicInteger()

        fun laneRuntime(lane: Int): SearchSourceWaveRuntime {
            return laneRuntimes.getOrPut(lane) {
                val laneRequestScope = newSourceRequestScope(
                    operation = "searchTier$lane",
                    key = keyword,
                    parent = rootRequestScope
                )
                val laneCoroutineScope = CoroutineScope(
                    searchDispatcher + SupervisorJob() + sourceRequestContext(laneRequestScope)
                )
                SearchSourceWaveRuntime(laneRequestScope, laneCoroutineScope).also { runtime ->
                    searchWaveRuntimes.add(runtime)
                }
            }
        }

        suspend fun runSourceSearchRequest(
            indexedSource: IndexedSearchSource,
            searchQuery: String
        ): SearchSourceRequestResult {
            ensureSourceRequestActive()
            var acceptedForProgress = 0
            var requestCompleted = false
            var requestSucceeded = false
            semaphore.withPermit {
                val requestStartedAt = System.currentTimeMillis()
                var success = false
                var resultCount = 0
                var acceptedCount = 0
                var firstAccepted = ""
                startedSearchRequests.incrementAndGet()
                val search = try {
                    when (
                        val value = searchEngine.search(
                            sources = listOf(indexedSource.source),
                            keyword = searchQuery,
                            maxSources = 1,
                            maxResultsPerSource = MAX_RESULTS_PER_SOURCE
                        )
                    ) {
                        is EngineResult.Success -> {
                            success = SourceSearchOutcomePolicy.requestSucceeded(value.value)
                            if (success) successfulSearchRequests.incrementAndGet()
                            value.value
                        }
                        is EngineResult.Failure -> null
                    }
                } finally {
                    completedSearchRequests.incrementAndGet()
                    requestCompleted = true
                    requestSucceeded = success
                } ?: run {
                    recordSearchSourceTrace(
                        keyword = keyword,
                        trace = SearchSourceRequestTrace(
                            source = sourceLabel(indexedSource.source),
                            sourceIndex = indexedSource.index,
                            query = searchQuery,
                            durationMs = System.currentTimeMillis() - requestStartedAt,
                            success = success,
                            resultCount = resultCount,
                            acceptedCount = acceptedCount,
                            firstAccepted = firstAccepted
                        ),
                        traces = sourceRequestTraces,
                        firstSourceResponseLogged = firstSourceResponseLogged,
                        firstAcceptedCandidateLogged = firstAcceptedCandidateLogged,
                        firstExactCandidateLogged = firstExactCandidateLogged,
                        firstSourceResponseTrace = firstSourceResponseTrace,
                        firstAcceptedCandidateTrace = firstAcceptedCandidateTrace,
                        firstExactCandidateTrace = firstExactCandidateTrace
                    )
                    return@withPermit
                }
                resultCount = search.books.size
                search.books.take(MAX_RESULTS_PER_SOURCE).forEachIndexed { resultIndex, book ->
                    val candidate = SearchCandidate(
                        book = book,
                        sourceIndex = indexedSource.index,
                        resultIndex = resultIndex,
                        searchQuery = searchQuery
                    )
                    if (searchCandidateAcceptedForCollection(keyword, candidate)) {
                        acceptedCount += 1
                        if (firstAccepted.isBlank()) {
                            firstAccepted = "${book.name}/${book.author}"
                        }
                        synchronized(candidates) {
                            candidates.add(candidate)
                        }
                    }
                }
                acceptedForProgress = acceptedCount
                recordSearchSourceTrace(
                    keyword = keyword,
                    trace = SearchSourceRequestTrace(
                        source = sourceLabel(indexedSource.source),
                        sourceIndex = indexedSource.index,
                        query = searchQuery,
                        durationMs = System.currentTimeMillis() - requestStartedAt,
                        success = success,
                        resultCount = resultCount,
                        acceptedCount = acceptedCount,
                        firstAccepted = firstAccepted
                    ),
                    traces = sourceRequestTraces,
                    firstSourceResponseLogged = firstSourceResponseLogged,
                    firstAcceptedCandidateLogged = firstAcceptedCandidateLogged,
                    firstExactCandidateLogged = firstExactCandidateLogged,
                    firstSourceResponseTrace = firstSourceResponseTrace,
                    firstAcceptedCandidateTrace = firstAcceptedCandidateTrace,
                    firstExactCandidateTrace = firstExactCandidateTrace
                )
            }
            return SearchSourceRequestResult(
                accepted = acceptedForProgress,
                completed = requestCompleted,
                success = requestSucceeded
            )
        }

        fun launchSourceRequest(laneSource: LaneSource) {
            val indexedSource = sourceByIndex.getValue(laneSource.index)
            val runtime = laneRuntime(laneSource.lane)
            inFlightRequests.incrementAndGet()
            val job = runtime.coroutineScope.async {
                val requestScope = newSourceRequestScope(
                    operation = "searchSource",
                    key = sourceLabel(indexedSource.source),
                    parent = runtime.requestScope
                )
                val requestStartedAt = System.currentTimeMillis()
                val finished = AtomicBoolean(false)
                val timedOut = AtomicBoolean(false)
                // Per-request hard timeout. Lane unlocking never cancels in-flight work; only this does.
                // The watchdog runs off the (possibly fully blocked) search threads.
                val watchdog = watchdogScope.launch {
                    delay(searchSourceRequestHardTimeoutMs)
                    if (!finished.get()) {
                        timedOut.set(true)
                        cancelSourceRequests(requestScope)
                    }
                }
                var accepted = 0
                var anyCompleted = false
                var anySucceeded = false
                try {
                    withContext(sourceRequestContext(requestScope)) {
                        searchQueries.forEach { searchQuery ->
                            val result = runSourceSearchRequest(indexedSource, searchQuery)
                            accepted += result.accepted
                            anyCompleted = anyCompleted || result.completed
                            anySucceeded = anySucceeded || result.success
                        }
                    }
                } finally {
                    finished.set(true)
                    watchdog.cancel()
                    val durationMs = System.currentTimeMillis() - requestStartedAt
                    if (timedOut.get()) {
                        metrics.timedOutRequests.incrementAndGet()
                        AiBridgeTrace.event(
                            "source_search_request_timeout",
                            keyword,
                            AiBridgeTrace.fields(
                                "source" to sourceLabel(indexedSource.source),
                                "lane" to laneSource.lane,
                                "timeoutMs" to searchSourceRequestHardTimeoutMs,
                                "durationMs" to durationMs
                            )
                        )
                    }
                    recordSearchSourceHealth(
                        source = indexedSource.source,
                        completed = anyCompleted,
                        succeeded = anySucceeded,
                        timedOut = timedOut.get(),
                        // Requests cut by an early stop / new search / back are not the source's fault.
                        cancelled = !timedOut.get() &&
                            (requestScope.isCancelledInChain() || coroutineContext[Job]?.isCancelled == true),
                        durationMs = durationMs
                    )
                    inFlightRequests.decrementAndGet()
                    synchronized(dispatchState) {
                        dispatchState.onCompleted(laneSource.key, System.currentTimeMillis())
                    }
                    completionSignals.trySend(Unit)
                }
                if (progressive && accepted > 0) {
                    progressSignals.trySend(Unit)
                }
            }
            searchJobs.add(job)
        }

        try {
            val deadline = startedAt + totalTimeoutMs
            while (true) {
                ensureSourceRequestActive()
                val now = System.currentTimeMillis()
                if (now >= deadline) break
                if (progressive && progressOutputReadyToStop(keyword, lastOutput)) {
                    AiBridgeTrace.event(
                        "source_search_tier_waterfall_stopped",
                        keyword,
                        AiBridgeTrace.fields(
                            "reason" to "progress_ready",
                            "tier" to (synchronized(dispatchState) { dispatchState.unlockedLanes().maxOrNull() } ?: 0),
                            "output" to lastOutput.size,
                            "started" to startedSearchRequests.get(),
                            "completed" to completedSearchRequests.get(),
                            "inFlight" to inFlightRequests.get(),
                            "elapsedMs" to (now - startedAt)
                        )
                    )
                    metrics.stop("progress_ready", inFlightRequests.get())
                    break
                }
                val step = synchronized(dispatchState) {
                    Triple(
                        dispatchState.nextToDispatch(now, inFlightRequests.get()),
                        dispatchState.drainNewlyUnlocked(),
                        dispatchState.drainNewlySettled()
                    )
                }
                step.second.forEach { unlock ->
                    metrics.lanesUnlocked.incrementAndGet()
                    AiBridgeTrace.event(
                        "source_search_tier_wave_started",
                        keyword,
                        AiBridgeTrace.fields(
                            "tier" to unlock.lane,
                            "sources" to unlock.sources,
                            "queries" to searchQueries.size,
                            "reason" to unlock.reason,
                            "elapsedMs" to (now - startedAt)
                        )
                    )
                }
                step.first.forEach { laneSource -> launchSourceRequest(laneSource) }
                step.third.forEach { lane ->
                    AiBridgeTrace.event(
                        "source_search_tier_wave_settled",
                        keyword,
                        AiBridgeTrace.fields(
                            "tier" to lane,
                            "started" to startedSearchRequests.get(),
                            "completed" to completedSearchRequests.get(),
                            "inFlight" to inFlightRequests.get(),
                            "candidates" to synchronized(candidates) { candidates.size },
                            "elapsedMs" to (System.currentTimeMillis() - startedAt)
                        )
                    )
                }
                val allCompletedNow = synchronized(dispatchState) { dispatchState.isAllCompleted() }
                if (progressive && step.third.isNotEmpty() && !allCompletedNow) {
                    val latestLane = step.third.last()
                    val sequence = readyStageSequence.incrementAndGet()
                    readyStageScope.launch {
                        if (readyStageSequence.get() != sequence ||
                            synchronized(dispatchState) { dispatchState.isAllCompleted() }
                        ) {
                            return@launch
                        }
                        if (!progressOutputReadyToStop(keyword, lastOutput)) {
                            emitReadyOutputForCurrentCandidates(
                                stage = "tier${latestLane}_ready",
                                rankTimeoutMs = searchTierReadyRankTimeoutMs(latestLane),
                                sequence = sequence
                            )
                        }
                        completionSignals.trySend(Unit)
                    }
                }
                if (allCompletedNow) {
                    metrics.markReason("completed")
                    // Every source answered: skip superseded lane-ready ranks and proceed directly to
                    // completed_ready / completed (readyStageSupervisor is cancelled in finally).
                    break
                }
                val nextUnlockAt = synchronized(dispatchState) { dispatchState.nextTimedUnlockAtMs() }
                val waitMs = listOfNotNull(
                    searchProgressPollIntervalMs,
                    nextUnlockAt?.let { unlockAt -> unlockAt - now },
                    deadline - now
                ).minOrNull()?.coerceAtLeast(1L) ?: searchProgressPollIntervalMs
                withTimeoutOrNull(waitMs) { completionSignals.receive() }
                if (progressive) progressSignals.trySend(Unit)
            }
            if (searchJobs.any { job -> !job.isCompleted }) {
                if (metrics.stopReason() != "progress_ready") {
                    metrics.stop("deadline", inFlightRequests.get())
                }
                AiBridgeTrace.state(
                    "source_search_timeout",
                    keyword,
                    "timeoutMs_${totalTimeoutMs}_started_${startedSearchRequests.get()}" +
                        "_completed_${completedSearchRequests.get()}_candidates_${synchronized(candidates) { candidates.size }}"
                )
            }
            searchJobs.forEach { it.cancel() }
        } finally {
            completionSignals.close()
            progressSignals.close()
            withContext(NonCancellable) {
                readyStageSupervisor.cancelAndJoin()
                progressPumpJob?.cancelAndJoin()
            }
            progressPumpSupervisor.cancel()
            watchdogSupervisor.cancel()
            searchWaveRuntimes.forEach { runtime ->
                runtime.coroutineScope.coroutineContext.cancelChildren()
                cancelSourceRequests(runtime.requestScope)
            }
            searchDispatcher.close()
            searchExecutor.shutdownNow()
            searchHealthTracker.flush()
            counters.sources = sources.size
            counters.started = startedSearchRequests.get()
            counters.completed = completedSearchRequests.get()
            counters.success = successfulSearchRequests.get()
            counters.rawCandidates = synchronized(candidates) { candidates.size }
        }

        ensureSourceRequestActive()
        SourceSearchOutcomePolicy.requireSuccessfulSourceOrTrueEmpty(
            selectedSourceCount = sources.size,
            startedRequestCount = startedSearchRequests.get(),
            completedRequestCount = completedSearchRequests.get(),
            successfulRequestCount = successfulSearchRequests.get()
        )
        val candidateSnapshot = synchronized(candidates) { candidates.toList() }
        val candidateCount = candidateSnapshot.size
        Log.i(
            TAG,
            "operation=searchCandidates provider=$providerName key=$keyword " +
                "rawCandidates=$candidateCount elapsedMs=${System.currentTimeMillis() - startedAt}"
        )
        AiBridgeTrace.state(
            "source_search_candidates",
            keyword,
            "raw_${candidateCount}_elapsedMs_${System.currentTimeMillis() - startedAt}"
        )
        AiBridgeTrace.state(
            "source_search_requests",
            keyword,
            "sources_${sources.size}_queries_${searchQueries.size}" +
                "_started_${startedSearchRequests.get()}_completed_${completedSearchRequests.get()}" +
                "_success_${successfulSearchRequests.get()}_candidates_$candidateCount"
        )
        traceSearchSourceLatency(keyword, sourceRequestTraces)
        if (progressive) {
            val normalizedQuery = normalizeHint(keyword)
            val alreadyPublishedExactReady = hasPublishedReadingReadyOutput.get() &&
                candidateCount == lastReadyRankedCandidateCount &&
                lastOutput.any { book ->
                    normalizeHint(book.title.orEmpty()) == normalizedQuery && book.readingReady
                }
            if (!alreadyPublishedExactReady) {
                progressRankGate.runExclusive {
                    val readyOutput = searchOutputForCandidates(
                        keyword = keyword,
                        candidateSnapshot = candidateSnapshot,
                        startedAt = startedAt,
                        stage = "completed_ready",
                        rankTimeoutMs = searchProgressGroupsValidationTimeoutMs,
                        rankMode = SearchRankMode.PROGRESS
                    )
                    val visibleReadyOutput = mergeProgressiveSearchOutput(lastOutput, readyOutput)
                    val readyKey = searchOutputStateKey(visibleReadyOutput)
                    if (visibleReadyOutput.isNotEmpty() && readyKey != lastEmittedKey) {
                        ensureSourceRequestActive()
                        lastOutput = visibleReadyOutput
                        lastEmittedKey = readyKey
                        AiBridgeTrace.state(
                            "source_search_completed_ready",
                            keyword,
                            "raw_${candidateCount}_count_${visibleReadyOutput.size}" +
                                "_elapsedMs_${System.currentTimeMillis() - startedAt}"
                        )
                        publishSearchOutput(visibleReadyOutput)
                    }
                }
            }
        }
        val skipVisibleCompletedTailProbe = progressive && hasPublishedReadingReadyOutput.get()
        suspend fun completedOutput(): List<BookSearchResult> {
            return searchOutputForCandidates(
                keyword = keyword,
                candidateSnapshot = candidateSnapshot,
                startedAt = startedAt,
                stage = "completed",
                rankTimeoutMs = if (progressive && lastOutput.isNotEmpty()) {
                    searchVisibleCompletedRankTimeoutMs
                } else {
                    null
                },
                rankMode = SearchRankMode.COMPLETED,
                skipInlineTailProbe = skipVisibleCompletedTailProbe
            )
        }
        val output = if (progressive) {
            progressRankGate.runExclusive { completedOutput() }
        } else {
            completedOutput()
        }
        if (progressive) {
            val visibleOutput = mergeProgressiveSearchOutput(lastOutput, output)
            val outputKey = searchOutputStateKey(visibleOutput)
            if (visibleOutput.isNotEmpty() && outputKey != lastEmittedKey) {
                lastOutput = visibleOutput
                lastEmittedKey = outputKey
                publishSearchOutput(visibleOutput)
            }
        }
        val finalOutput = if (progressive) {
            mergeProgressiveSearchOutput(lastOutput, output).ifEmpty { output }
        } else if (output.isNotEmpty() || lastOutput.isEmpty()) {
            output
        } else {
            lastOutput
        }
        AiBridgeTrace.state(
            "source_search_completed",
            keyword,
            "raw_${candidateCount}_count_${finalOutput.size}_durationMs_${System.currentTimeMillis() - startedAt}"
        )
        return finalOutput
    }

    private fun traceSearchTierWindow(keyword: String, sources: List<BookSource>) {
        val snapshots = sources.map { source -> source to sourceQualityRouter.sourceDebugSnapshot(source) }
        AiBridgeTrace.state(
            "source_search_tier_window",
            keyword,
            "tier1_${snapshots.count { it.second.tier == 1 }}" +
                "_tier2_${snapshots.count { it.second.tier == 2 }}" +
                "_tier3_${snapshots.count { it.second.tier == 3 }}" +
                "_first_${snapshots.take(24).joinToString("|") { (source, snapshot) ->
                    "${sourceLabel(source)}:tier_${snapshot.tier}:score_${snapshot.score}:bucket_${snapshot.bucket}".debugToken()
                }}"
        )
    }

    private fun searchSourceTierWaves(sources: List<BookSource>, keyword: String): List<SearchSourceWave> {
        val indexedSources = sources.mapIndexed { index, source ->
            IndexedSearchSource(index, source)
        }
        // Book-personal sources (proven readable for this exact title) must be searched in the first window,
        // whatever their static seed tier is; otherwise an early stop after tier 1 can skip them entirely.
        val personalKeys = sourceQualityRouter.personalWaterfallSourcesForBook(sources, keyword)
            .mapTo(HashSet()) { source -> searchSourceIdentityKey(source) }
        val personalSources = indexedSources.filter { indexed ->
            searchSourceIdentityKey(indexed.source) in personalKeys
        }
        val staticSources = indexedSources.filterNot { indexed ->
            searchSourceIdentityKey(indexed.source) in personalKeys
        }
        // Online health: circuit-open sources only get a few recovery probes in the last lane; slow or
        // unreliable sources sink inside their own lane (never across lanes).
        val (openSources, healthySources) = indexedSources.partition { indexed ->
            searchHealthTracker.isCircuitOpen(searchSourceIdentityKey(indexed.source))
        }
        val openKeys = openSources.mapTo(HashSet()) { indexed -> searchSourceIdentityKey(indexed.source) }
        fun List<IndexedSearchSource>.healthOrdered(): List<IndexedSearchSource> = sortedBy { indexed ->
            searchHealthTracker.orderingPenalty(searchSourceIdentityKey(indexed.source))
        }
        val personalLane = personalSources
            .filterNot { indexed -> searchSourceIdentityKey(indexed.source) in openKeys }
            .healthOrdered()
            .takeIf { it.isNotEmpty() }
            ?.let { SearchSourceWave(0, it) }
        val staticLanes = listOf(1, 2, 3).mapNotNull { tier ->
            staticSources.filter { indexed ->
                searchSourceIdentityKey(indexed.source) !in openKeys &&
                    sourceQualityRouter.sourceDebugSnapshot(indexed.source).tier == tier
            }.healthOrdered().takeIf { it.isNotEmpty() }?.let { SearchSourceWave(tier, it) }
        }
        val probationLane = openSources.takeIf { it.isNotEmpty() }?.let {
            SearchSourceWave(SourceSearchDispatchConfig.PROBATION_LANE, it)
        }
        val penalized = healthySources.count { indexed ->
            searchHealthTracker.orderingPenalty(searchSourceIdentityKey(indexed.source)) > 0
        }
        if (openSources.isNotEmpty() || penalized > 0) {
            AiBridgeTrace.state(
                "source_search_health_window",
                keyword,
                AiBridgeTrace.fields(
                    "open" to openSources.size,
                    "penalized" to penalized,
                    "openFirst" to openSources.take(8).joinToString("|") { indexed -> sourceLabel(indexed.source).debugToken() }
                )
            )
        }
        return listOfNotNull(personalLane) + staticLanes + listOfNotNull(probationLane)
    }

    private fun recordSearchSourceHealth(
        source: BookSource,
        completed: Boolean,
        succeeded: Boolean,
        timedOut: Boolean,
        cancelled: Boolean,
        durationMs: Long
    ) {
        val outcome = when {
            timedOut -> SourceSearchOutcome.TIMEOUT
            cancelled || !completed -> return
            succeeded -> SourceSearchOutcome.SUCCESS
            else -> SourceSearchOutcome.FAILURE
        }
        searchHealthTracker.record(searchSourceIdentityKey(source), outcome, durationMs)
    }

    private fun searchSourceIdentityKey(source: BookSource): String {
        return source.sourceUrl.ifBlank { source.sourceName }
    }

    /** How long lane [tier] may run before the next lane unlocks anyway (it never cancels in-flight work). */
    private fun searchTierSettleTimeoutMs(tier: Int): Long {
        return when (tier) {
            0, 1 -> searchTierOneSettleTimeoutMs
            2 -> SEARCH_TIER_TWO_SETTLE_TIMEOUT_MS
            else -> SEARCH_TIER_THREE_SETTLE_TIMEOUT_MS
        }
    }

    private fun searchTierReadyRankTimeoutMs(tier: Int): Long {
        val tierBaseTimeoutMs = when (tier) {
            0, 1 -> SEARCH_TIER_ONE_READY_RANK_TIMEOUT_MS
            2 -> SEARCH_TIER_TWO_READY_RANK_TIMEOUT_MS
            else -> SEARCH_TIER_THREE_READY_RANK_TIMEOUT_MS
        }
        val preferredValidationBudgetMs =
            SEARCH_PROGRESS_EXACT_GROUPS_VALIDATION_TOTAL_TIMEOUT_MS +
                SEARCH_TIER_READY_RANK_PREPARATION_ALLOWANCE_MS
        return maxOf(tierBaseTimeoutMs, preferredValidationBudgetMs)
    }

    private fun recordSearchSourceTrace(
        keyword: String,
        trace: SearchSourceRequestTrace,
        traces: MutableList<SearchSourceRequestTrace>,
        firstSourceResponseLogged: AtomicBoolean,
        firstAcceptedCandidateLogged: AtomicBoolean,
        firstExactCandidateLogged: AtomicBoolean,
        firstSourceResponseTrace: AtomicReference<SearchSourceRequestTrace?>,
        firstAcceptedCandidateTrace: AtomicReference<SearchSourceRequestTrace?>,
        firstExactCandidateTrace: AtomicReference<SearchSourceRequestTrace?>
    ) {
        traces.add(trace)
        if (firstSourceResponseLogged.compareAndSet(false, true)) {
            firstSourceResponseTrace.set(trace)
            AiBridgeTrace.event(
                "source_search_first_source_response",
                keyword,
                trace.debugValue()
            )
        }
        if (trace.acceptedCount > 0 && firstAcceptedCandidateLogged.compareAndSet(false, true)) {
            firstAcceptedCandidateTrace.set(trace)
            AiBridgeTrace.event(
                "source_search_first_accepted_candidate",
                keyword,
                trace.debugValue()
            )
        }
        if (
            trace.acceptedCount > 0 &&
            normalizeHint(trace.firstAccepted.substringBefore('/')) == normalizeHint(keyword) &&
            firstExactCandidateLogged.compareAndSet(false, true)
        ) {
            firstExactCandidateTrace.set(trace)
            AiBridgeTrace.event(
                "source_search_first_exact_candidate",
                keyword,
                trace.debugValue()
            )
        }
    }

    private fun traceSearchFirstPublishProfile(
        keyword: String,
        startedAt: Long,
        rawCandidates: Int,
        outputCount: Int,
        rankAttempts: Int,
        emptyRankAttempts: Int,
        rankAttemptMs: Long,
        startedSearchRequests: Int,
        completedSearchRequests: Int,
        successfulSearchRequests: Int,
        traces: List<SearchSourceRequestTrace>,
        firstSourceResponseTrace: SearchSourceRequestTrace?,
        firstAcceptedCandidateTrace: SearchSourceRequestTrace?,
        firstExactCandidateTrace: SearchSourceRequestTrace?
    ) {
        val snapshot = synchronized(traces) { traces.toList() }
        val accepted = snapshot.filter { trace -> trace.acceptedCount > 0 }
        AiBridgeTrace.state(
            "source_search_first_publish_profile",
            keyword,
            "elapsedMs_${System.currentTimeMillis() - startedAt}" +
                "_raw_${rawCandidates}_output_${outputCount}" +
                "_rankAttempts_${rankAttempts}_emptyRankAttempts_${emptyRankAttempts}" +
                "_lastRankAttemptMs_${rankAttemptMs}" +
                "_requestsStarted_${startedSearchRequests}_completed_${completedSearchRequests}" +
                "_success_${successfulSearchRequests}_traces_${snapshot.size}_acceptedTraces_${accepted.size}" +
                "_firstResponse_${firstSourceResponseTrace?.debugValue() ?: "none"}" +
                "_firstAccepted_${firstAcceptedCandidateTrace?.debugValue() ?: "none"}" +
                "_firstExact_${firstExactCandidateTrace?.debugValue() ?: "none"}" +
                "_fastAccepted_${accepted.sortedBy { trace -> trace.durationMs }.take(5).joinToString("|") { trace ->
                    trace.debugValue()
                }}"
        )
    }

    private fun traceSearchSourceLatency(
        keyword: String,
        traces: List<SearchSourceRequestTrace>
    ) {
        val snapshot = synchronized(traces) { traces.toList() }
        if (snapshot.isEmpty()) return
        val accepted = snapshot.filter { trace -> trace.acceptedCount > 0 }
        AiBridgeTrace.state(
            "source_search_source_latency",
            keyword,
            "requests_${snapshot.size}" +
                "_success_${snapshot.count { trace -> trace.success }}" +
                "_acceptedSources_${accepted.size}" +
                "_noResult_${snapshot.count { trace -> trace.success && trace.resultCount == 0 }}" +
                "_fastAccepted_${accepted.sortedBy { trace -> trace.durationMs }.take(8).joinToString("|") { trace ->
                    trace.debugValue()
                }}" +
                "_slow_${snapshot.sortedByDescending { trace -> trace.durationMs }.take(8).joinToString("|") { trace ->
                    trace.debugValue()
                }}"
        )
    }

    private suspend fun searchOutputForCandidates(
        keyword: String,
        candidateSnapshot: List<SearchCandidate>,
        startedAt: Long,
        stage: String,
        rankTimeoutMs: Long?,
        rankMode: SearchRankMode = SearchRankMode.COMPLETED,
        skipInlineTailProbe: Boolean = false
    ): List<BookSearchResult> {
        return try {
            searchRankStageLifecycle(stage, true)
            searchOutputForCandidatesTracked(
                keyword = keyword,
                candidateSnapshot = candidateSnapshot,
                startedAt = startedAt,
                stage = stage,
                rankTimeoutMs = rankTimeoutMs,
                rankMode = rankMode,
                skipInlineTailProbe = skipInlineTailProbe
            )
        } finally {
            withContext(NonCancellable) {
                searchRankStageLifecycle(stage, false)
            }
        }
    }

    private suspend fun searchOutputForCandidatesTracked(
        keyword: String,
        candidateSnapshot: List<SearchCandidate>,
        startedAt: Long,
        stage: String,
        rankTimeoutMs: Long?,
        rankMode: SearchRankMode,
        skipInlineTailProbe: Boolean
    ): List<BookSearchResult> {
        ensureSourceRequestActive()
        val stageStartedAt = System.currentTimeMillis()
        val progressiveRank = rankMode.progressive
        AiBridgeTrace.event(
            "source_search_rank_stage_started",
            keyword,
            "stage_${stage}_raw_${candidateSnapshot.size}_progressive_${progressiveRank}"
        )
        AiBridgeTrace.event(
            "source_search_flow",
            keyword,
            "tag_search.flow_stage_rank_start" +
                "_rankStage_${stage}" +
                "_raw_${candidateSnapshot.size}" +
                "_progressive_${progressiveRank}" +
                "_elapsedMs_${stageStartedAt - startedAt}"
        )
        SourceNetworkTimingTracer.traceSummary(keyword, "rank_start:$stage", currentSourceRequestScope())
        val effectiveRankTimeoutMs = rankTimeoutMs
        val rankResult = if (effectiveRankTimeoutMs == null) {
            rankSearchCandidates(
                keyword = keyword,
                candidates = candidateSnapshot,
                rankMode = rankMode,
                skipInlineTailProbe = skipInlineTailProbe
            )
        } else if (rankMode == SearchRankMode.COMPLETED) {
            rankSearchCandidates(
                keyword = keyword,
                candidates = candidateSnapshot,
                rankMode = rankMode,
                completedValidationTimeoutMs = effectiveRankTimeoutMs,
                skipInlineTailProbe = skipInlineTailProbe
            )
        } else {
            withTimeoutOrNull(effectiveRankTimeoutMs) {
                rankSearchCandidates(
                    keyword = keyword,
                    candidates = candidateSnapshot,
                    rankMode = rankMode,
                    skipInlineTailProbe = skipInlineTailProbe
                )
            } ?: run {
                SearchRankResult(emptyList(), timedOut = true)
            }
        }
        val ranked = rankResult.candidates
        if (rankResult.timedOut) {
            AiBridgeTrace.event(
                "source_search_rank_stage_timeout",
                keyword,
                "stage_${stage}_timeoutMs_${effectiveRankTimeoutMs}" +
                    "_raw_${candidateSnapshot.size}" +
                    "_progressive_${progressiveRank}" +
                    "_elapsedMs_${System.currentTimeMillis() - startedAt}"
            )
        }
        val rankedAt = System.currentTimeMillis()
        Log.i(
            TAG,
            "operation=searchRanked stage=$stage provider=$providerName key=$keyword " +
                "ranked=${ranked.size} elapsedMs=${System.currentTimeMillis() - startedAt}"
        )
        AiBridgeTrace.state(
            "source_search_ranked_$stage",
            keyword,
            "raw_${candidateSnapshot.size}_ranked_${ranked.size}_top_${
                ranked.take(5).joinToString("_") { it.debugLabel().debugToken() }
            }_rankMs_${rankedAt - stageStartedAt}_elapsedMs_${rankedAt - startedAt}"
        )
        val coverFilledRanked = if (progressiveRank) ranked else fillSearchCovers(ranked)
        val coverFilledAt = System.currentTimeMillis()
        AiBridgeTrace.event(
            "source_search_rank_stage_finished",
            keyword,
            "stage_${stage}_raw_${candidateSnapshot.size}_ranked_${ranked.size}" +
                "_rankMs_${rankedAt - stageStartedAt}" +
                "_coverMs_${coverFilledAt - rankedAt}" +
                "_elapsedMs_${coverFilledAt - startedAt}"
        )
        AiBridgeTrace.event(
            "source_search_flow",
            keyword,
            "tag_search.flow_stage_rank_end" +
                "_rankStage_${stage}" +
                "_raw_${candidateSnapshot.size}" +
                "_ranked_${ranked.size}" +
                "_rankMs_${rankedAt - stageStartedAt}" +
                "_coverMs_${coverFilledAt - rankedAt}" +
                "_elapsedMs_${coverFilledAt - startedAt}"
        )
        SourceNetworkTimingTracer.traceSummary(keyword, "rank_end:$stage", currentSourceRequestScope())
        val output = coverFilledRanked.mapIndexed { index, rankedBook ->
            val book = rankedBook.book
            rememberWaterfallSearchCandidates(book, candidateSnapshot)
            val sameBookCovers = sameSearchBookCoverCandidates(book, candidateSnapshot)
            val coverCandidates = coverCandidateUrls(book.coverUrl, rankedBook.coverCandidates + sameBookCovers)
            if (index < SEARCH_COVER_TRACE_RESULT_LIMIT && sameBookCovers.isNotEmpty()) {
                AiBridgeTrace.state(
                    "source_search_cover_candidates_merged",
                    keyword,
                    AiBridgeTrace.fields(
                        "stage" to stage,
                        "title" to searchRanker.displayTitle(book),
                        "author" to cleanAuthor(book.author),
                        "raw" to candidateSnapshot.size,
                        "sameBookCovers" to sameBookCovers.size,
                        "outputCovers" to coverCandidates.size
                    )
                )
            }
            BookSearchResult().apply {
                routeId = SourceEngineBookRoute.bookId(book, coverCandidates)
                title = searchRanker.displayTitle(book)
                author = cleanAuthor(book.author)
                cover = BookCoverUrl.clean(book.coverUrl).takeIf { BookCoverUrl.isLikelyImage(it) }.orEmpty()
                this.coverCandidates = coverCandidates
                desc = cleanIntro(book.intro)
                sourceCount = rankedBook.ranked.sourceCount
                readingReady = rankedBook.resolved?.catalog?.chapters?.isNotEmpty() == true &&
                    rankedBook.validation != SEARCH_DETAIL_DISPLAY_PREVIEW_VALIDATION
            }
        }
        return suppressRelatedSearchOutputWithoutExact(
            keyword = keyword,
            hasReadableExactCandidate = rankResult.hasReadableExactCandidate,
            output = output
        )
    }

    private fun suppressRelatedSearchOutputWithoutExact(
        keyword: String,
        hasReadableExactCandidate: Boolean,
        output: List<BookSearchResult>
    ): List<BookSearchResult> {
        if (output.isEmpty()) return output
        val queryKey = normalizeHint(keyword)
        if (queryKey.length < MIN_EXACT_GROUP_ONLY_QUERY_CHARS) return output
        if (!hasReadableExactCandidate) return output
        if (output.any { book -> normalizeHint(book.title.orEmpty()) == queryKey }) return output
        AiBridgeTrace.event(
            "source_search_related_output_suppressed",
            keyword,
            "query_${queryKey.debugToken()}_count_${output.size}_kept_0"
        )
        return emptyList()
    }

    internal fun searchOutputStateKey(books: List<BookSearchResult>): String {
        return books.joinToString("\n") { book ->
            val identity = book.routeId ?: "${book.title.orEmpty()}\t${book.author.orEmpty()}"
            "$identity\tready=${book.readingReady}"
        }
    }

    internal fun progressOutputReadyToStop(
        keyword: String,
        books: List<BookSearchResult>
    ): Boolean {
        val readableBooks = books.filter { book -> book.readingReady }
        if (readableBooks.size < SEARCH_PROGRESS_RESULT_TARGET) return false
        val queryKey = normalizeHint(keyword)
        if (queryKey.length < MIN_EXACT_GROUP_ONLY_QUERY_CHARS) return true
        return readableBooks.any { book -> normalizeHint(book.title.orEmpty()) == queryKey }
    }

    private fun progressSnapshotReadyForRank(
        keyword: String,
        candidates: List<SearchCandidate>
    ): Boolean {
        val queryKey = normalizeHint(keyword)
        val scored = scoreSearchCandidatesForValidation(keyword, candidates)
        val titleGroups = searchTitleGroupsForValidation(queryKey, scored)
        if (queryKey.length >= MIN_EXACT_GROUP_ONLY_QUERY_CHARS) {
            val exactSourceCount = candidates.asSequence()
                .filter { candidate -> searchRanker.canonicalTitleKey(candidate.book) == queryKey }
                .map { candidate -> sourceBookKey(candidate.book) }
                .distinct()
                .take(FIRST_DISPLAY_TRUSTED_SOURCE_COUNT)
                .count()
            val exactReady = exactSourceCount >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT &&
                titleGroups.any { group ->
                    group.titleKey == queryKey &&
                        group.candidates.uniqueSearchSourceCount() >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT
                }
            return exactReady ||
                preferredStrongCatalogAliasIdentityKeys(queryKey, titleGroups).isNotEmpty()
        }
        return titleGroups.any { group ->
            titleGroupMatchesKeyword(queryKey, group.titleKey) &&
                group.candidates.uniqueSearchSourceCount() >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT
        }
    }

    private fun exactProgressSnapshotRankKey(
        keyword: String,
        candidates: List<SearchCandidate>
    ): String {
        val queryKey = normalizeHint(keyword)
        if (queryKey.length < MIN_COMPLETION_QUERY_CHARS) return ""
        val groups = searchTitleGroupsForValidation(
            queryKey,
            scoreSearchCandidatesForValidation(keyword, candidates)
        )
            .mapNotNull { group ->
                if (
                    group.titleKey == queryKey &&
                    searchIdentityHasAuthor(group.identityKey) &&
                    group.candidates.uniqueSearchSourceCount() >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT
                ) {
                    group.identityKey to group.candidates
                } else {
                    null
                }
            }
        if (groups.isEmpty()) return ""
        val top = groups
            .sortedWith(
                compareByDescending<Pair<String, List<RankedSearchBook>>> { (_, group) ->
                    group.map { ranked -> sourceBookKey(ranked.book) }.toSet().size
                }.thenByDescending { (_, group) -> group.size }
                    .thenBy { (identityKey, _) -> identityKey }
            )
            .first()
        val sourceCount = top.second.map { ranked -> sourceBookKey(ranked.book) }.toSet().size
        return "${top.first}\t$sourceCount\t${top.second.size}"
    }

    private fun mergeProgressiveSearchOutput(
        previous: List<BookSearchResult>,
        next: List<BookSearchResult>
    ): List<BookSearchResult> {
        if (previous.isEmpty()) return next.take(MAX_SEARCH_RESULTS)
        if (next.isEmpty()) return previous.take(MAX_SEARCH_RESULTS)
        val previousByKey = LinkedHashMap<String, BookSearchResult>()
        previous.forEach { book ->
            previousByKey[progressiveSearchOutputKey(book)] = book
        }
        val merged = ArrayList<BookSearchResult>(previous.size + next.size)
        val consumed = LinkedHashSet<String>()
        next.forEach { book ->
            val key = progressiveSearchOutputKey(book)
            merged.add(book)
            consumed.add(key)
        }
        previous.forEach { oldBook ->
            val key = progressiveSearchOutputKey(oldBook)
            if (consumed.add(key)) {
                merged.add(previousByKey[key] ?: oldBook)
            }
        }
        return merged.take(MAX_SEARCH_RESULTS)
    }

    private fun progressiveSearchOutputKey(book: BookSearchResult): String {
        val title = book.title.orEmpty().trim()
        val author = book.author.orEmpty().trim()
        return if (title.isNotBlank() || author.isNotBlank()) {
            "$title\n$author"
        } else {
            book.routeId.orEmpty()
        }
    }

    override suspend fun refreshSearchCovers(
        query: String?,
        books: List<BookSearchResult>
    ): List<BookSearchResult> = withSourceRequestScope("searchCoverRefresh", query, priority = SourceRequestPriority.BACKGROUND) {
        withContext(activeSourceRequestDispatcher()) {
            if (books.isEmpty()) return@withContext books
            val updated = books.toMutableList()
            supervisorScope {
                books.take(MAX_BACKGROUND_COVER_REFRESH_RESULTS).mapIndexed { index, book ->
                    async {
                        val cacheKey = searchCoverCacheKey(book)
                        if (BookCoverUrl.isLikelyImage(book.cover)) return@async null
                        val routeId = book.routeId ?: return@async null
                        val route = SourceEngineBookRoute.decodeBookId(routeId)
                        val sourceBook = runCatching {
                            SourceEngineBookRoute.toSourceBook(
                                sourceFinder(route.sourceUrl),
                                route
                            )
                        }.getOrNull() ?: return@async null
                        val cached = searchCoverCache[cacheKey]
                        if (BookCoverUrl.isLikelyImage(cached)) {
                            val cleaned = BookCoverUrl.clean(cached)
                            val candidates = coverCandidateUrls(
                                cleaned,
                                SourceEngineBookRoute.coverCandidates(route) + book.coverCandidates.orEmpty()
                            )
                            val refreshedRouteId = SourceEngineBookRoute.bookId(
                                sourceBook.copy(coverUrl = cleaned),
                                candidates
                            )
                            return@async index to copySearchResultWithCover(book, cleaned, candidates, refreshedRouteId)
                        }
                        if (missingCoverCache.containsKey(cacheKey)) return@async null
                        val cover = withTimeoutOrNull(BACKGROUND_COVER_REFRESH_ITEM_TIMEOUT_MS) {
                            findCoverFallback(sourceBook)
                        }
                        if (!BookCoverUrl.isLikelyImage(cover)) {
                            missingCoverCache[cacheKey] = System.currentTimeMillis()
                            return@async null
                        }
                        val cleaned = BookCoverUrl.clean(cover)
                        searchCoverCache[cacheKey] = cleaned
                        val candidates = coverCandidateUrls(
                            cleaned,
                            SourceEngineBookRoute.coverCandidates(route) + book.coverCandidates.orEmpty()
                        )
                        val refreshedRouteId = SourceEngineBookRoute.bookId(
                            sourceBook.copy(coverUrl = cleaned),
                            candidates
                        )
                        index to copySearchResultWithCover(book, cleaned, candidates, refreshedRouteId)
                    }
                }.awaitAll().filterNotNull()
            }.forEach { (index, book) ->
                updated[index] = book
            }
            updated
        }
    }

    private fun searchCoverCacheKey(book: BookSearchResult): String {
        return book.routeId
            ?: "${book.title.orEmpty()}\n${book.author.orEmpty()}"
    }

    private fun copySearchResultWithCover(
        book: BookSearchResult,
        cover: String,
        coverCandidates: List<String> = coverCandidateUrls(cover, listOfNotNull(book.cover) + book.coverCandidates.orEmpty()),
        routeId: String? = book.routeId
    ): BookSearchResult {
        return BookSearchResult().apply {
            this.cover = cover
            this.coverCandidates = coverCandidates
            title = book.title
            author = book.author
            desc = book.desc
            sources = book.sources
            sourceCount = book.sourceCount
            readingReady = book.readingReady
            this.routeId = routeId
        }
    }

    private fun coverCandidateUrls(primary: String?, candidates: List<String> = emptyList()): List<String> {
        return (listOf(primary) + candidates)
            .map { url -> BookCoverUrl.clean(url) }
            .filter { url -> BookCoverUrl.isLikelyImage(url) }
            .distinct()
    }

    private fun sameSearchBookCoverCandidates(
        book: SourceBook,
        candidates: List<SearchCandidate>
    ): List<String> {
        val titleKey = searchRanker.canonicalTitleKey(book)
        if (titleKey.isBlank()) return emptyList()
        return candidates.asSequence()
            .map { candidate -> candidate.book }
            .filter { candidate ->
                searchRanker.canonicalTitleKey(candidate) == titleKey &&
                    BookIdentity.authorsCompatible(candidate.author, book.author)
            }
            .map { candidate -> BookCoverUrl.clean(candidate.coverUrl) }
            .filter { url -> BookCoverUrl.isLikelyImage(url) }
            .distinct()
            .toList()
    }

    private fun searchQueriesFor(keyword: String): List<String> {
        return listOf(keyword)
            .map { query -> query.trim() }
            .filter { query -> query.isNotBlank() }
            .distinct()
    }

    private fun completedTitleQueries(keyword: String): List<String> {
        val normalizedKeyword = normalizeHint(keyword)
        if (normalizedKeyword.length < MIN_COMPLETION_QUERY_CHARS) return emptyList()
        return DEFAULT_HOT_WORDS
            .filter { title ->
                val normalizedTitle = normalizeHint(title)
                normalizedTitle != normalizedKeyword && normalizedTitle.startsWith(normalizedKeyword)
            }
    }

    private fun normalizeHint(value: String): String {
        return value
            .lowercase()
            .replace(Regex("""[\s\p{Punct}，。！？、；：“”‘’（）【】《》〈〉]+"""), "")
            .trim()
    }

    private fun searchCandidateAcceptedForCollection(
        keyword: String,
        candidate: SearchCandidate
    ): Boolean {
        if (searchRanker.score(keyword, candidate).score > 0) return true
        val queryKey = normalizeHint(keyword)
        val titleKey = searchRanker.canonicalTitleKey(candidate.book)
        return queryAliasTitleMayNeedValidation(queryKey, titleKey)
    }

    private fun scoreSearchCandidatesForValidation(
        keyword: String,
        candidates: List<SearchCandidate>
    ): List<RankedSearchBook> {
        val scored = searchRanker.scoreCandidates(keyword, candidates)
        val scoredKeys = scored.mapTo(LinkedHashSet()) { rankedSearchCandidateKey(it) }
        val queryKey = normalizeHint(keyword)
        val aliasCandidates = candidates.mapNotNull { candidate ->
            if (rankedSearchCandidateKey(candidate) in scoredKeys) return@mapNotNull null
            val titleKey = searchRanker.canonicalTitleKey(candidate.book)
            if (!queryAliasTitleMayNeedValidation(queryKey, titleKey)) return@mapNotNull null
            RankedSearchBook(
                book = candidate.book,
                score = SEARCH_CATALOG_ALIAS_VALIDATION_SCORE -
                    (candidate.sourceIndex + candidate.resultIndex).coerceAtMost(MAX_ORDER_PENALTY_FOR_ALIAS_SCORE),
                evidence = "title:catalog-alias",
                sourceIndex = candidate.sourceIndex,
                resultIndex = candidate.resultIndex
            )
        }
        return (scored + aliasCandidates).sortedWith(rankedSearchComparator)
    }

    private fun rankedSearchCandidateKey(ranked: RankedSearchBook): String {
        return rankedSearchCandidateKey(
            SearchCandidate(
                book = ranked.book,
                sourceIndex = ranked.sourceIndex,
                resultIndex = ranked.resultIndex
            )
        )
    }

    private fun rankedSearchCandidateKey(candidate: SearchCandidate): String {
        return candidate.book.source.sourceUrl + "\n" +
            candidate.book.bookUrl + "\n" +
            candidate.sourceIndex + "\n" +
            candidate.resultIndex
    }

    private fun searchTitleGroupsForValidation(
        queryKey: String,
        scored: List<RankedSearchBook>
    ): List<SearchTitleGroup> {
        class ValidationGroup(
            val items: MutableList<RankedSearchBook>,
            val distinctKeys: MutableList<Pair<String, String>>,
            val seenKeys: HashSet<Pair<String, String>>
        )

        fun authorKeysCompatible(left: String, right: String): Boolean {
            if (left.isBlank() || right.isBlank()) return true
            return left == right || left.contains(right) || right.contains(left)
        }

        val groups = ArrayList<ValidationGroup>()
        scored.sortedWith(rankedSearchComparator).forEach { ranked ->
            val titleKey = searchRanker.canonicalTitleKey(ranked.book)
            val authorKey = BookIdentity.canonicalAuthorKey(ranked.book.author)
            val keyPair = titleKey to authorKey
            val existing = if (titleKey.isBlank()) {
                null
            } else {
                groups.firstOrNull { group ->
                    group.distinctKeys.any { (existingTitle, existingAuthor) ->
                        if (existingTitle.isBlank()) {
                            false
                        } else if (!authorKeysCompatible(existingAuthor, authorKey)) {
                            false
                        } else {
                            existingTitle == titleKey || sameOrContainedSearchKey(existingTitle, titleKey)
                        }
                    }
                }
            }
            if (existing == null) {
                groups.add(
                    ValidationGroup(
                        items = mutableListOf(ranked),
                        distinctKeys = mutableListOf(keyPair),
                        seenKeys = hashSetOf(keyPair)
                    )
                )
            } else {
                existing.items.add(ranked)
                if (existing.seenKeys.add(keyPair)) {
                    existing.distinctKeys.add(keyPair)
                }
            }
        }
        return groups.map { group ->
            val sorted = group.items.sortedWith(rankedSearchComparator)
            val representative = representativeSearchBook(queryKey, sorted)
            val titleKey = searchRanker.canonicalTitleKey(representative)
            SearchTitleGroup(
                identityKey = searchIdentityKey(representative),
                titleKey = titleKey,
                candidates = sorted,
                authorConsensus = authorConsensusFor(sorted.map { ranked -> ranked.book })
            )
        }
    }

    private fun representativeSearchBook(
        queryKey: String,
        group: List<RankedSearchBook>
    ): SourceBook {
        val selected = group.minWithOrNull(
            compareBy<RankedSearchBook> { ranked ->
                if (searchRanker.canonicalTitleKey(ranked.book) == queryKey) 0 else 1
            }.thenBy { ranked -> searchRanker.canonicalTitleKey(ranked.book).length }
                .then(rankedSearchComparator)
        ) ?: group.first()
        val displayAuthor = group
            .filter { ranked ->
                searchRanker.canonicalTitleKey(ranked.book) == searchRanker.canonicalTitleKey(selected.book) &&
                    BookIdentity.authorsCompatible(ranked.book.author, selected.book.author)
            }
            .map { ranked -> ranked.book.author }
            .fold(selected.book.author) { current, author ->
                BookIdentity.preferredDisplayAuthor(current, author)
            }
        return selected.book.copy(author = displayAuthor)
    }

    private fun catalogAliasTitleMayNeedValidation(left: String, right: String): Boolean {
        if (left.isBlank() || right.isBlank()) return false
        if (left == right) return true
        if (sameOrContainedSearchKey(left, right)) return true
        val shorterLength = minOf(left.length, right.length)
        if (shorterLength < MIN_CATALOG_ALIAS_TITLE_CHARS) return false
        val commonPrefix = commonPrefixLength(left, right)
        return commonPrefix >= MIN_CATALOG_ALIAS_COMMON_PREFIX_CHARS &&
            commonPrefix * 100 >= shorterLength * MIN_CATALOG_ALIAS_COMMON_PREFIX_PERCENT
    }

    private fun queryAliasTitleMayNeedValidation(queryKey: String, titleKey: String): Boolean {
        if (queryKey.isBlank() || titleKey.isBlank()) return false
        if (titleGroupMatchesKeyword(queryKey, titleKey)) return true
        val shorterLength = minOf(queryKey.length, titleKey.length)
        if (shorterLength < MIN_CATALOG_ALIAS_TITLE_CHARS) return false
        val commonPrefix = commonPrefixLength(queryKey, titleKey)
        return commonPrefix >= MIN_CATALOG_ALIAS_COMMON_PREFIX_CHARS &&
            commonPrefix * 100 >= shorterLength * MIN_CATALOG_ALIAS_COMMON_PREFIX_PERCENT
    }

    private fun commonPrefixLength(left: String, right: String): Int {
        val max = minOf(left.length, right.length)
        var index = 0
        while (index < max && left[index] == right[index]) {
            index += 1
        }
        return index
    }

    private suspend fun rankSearchCandidates(
        keyword: String,
        candidates: List<SearchCandidate>,
        rankMode: SearchRankMode = SearchRankMode.COMPLETED,
        completedValidationTimeoutMs: Long? = null,
        skipInlineTailProbe: Boolean = false
    ): SearchRankResult {
        val progressive = rankMode.progressive
        val scored = scoreSearchCandidatesForValidation(keyword, candidates)
        if (scored.isEmpty()) return SearchRankResult(emptyList())

        val queryKey = normalizeHint(keyword)
        val eligibleTitleGroups = searchTitleGroupsForValidation(queryKey, scored)
            .filter { group -> titleGroupEligibleForQueryValidation(queryKey, group.titleKey) }
        val hasRawExactGroup = eligibleTitleGroups.any { group -> group.titleKey == queryKey }
        val baseTitleGroups = eligibleTitleGroups
            .filter { group ->
                group.candidates.uniqueSearchSourceCount() >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT ||
                    (queryKey.length >= MIN_EXACT_GROUP_ONLY_QUERY_CHARS && group.titleKey == queryKey) ||
                    (
                        rankMode == SearchRankMode.COMPLETED &&
                            hasRawExactGroup &&
                            completedSingleSourceCatalogAliasEligible(queryKey, group)
                        )
            }
        val orderedTitleGroups = when (rankMode) {
            SearchRankMode.EXACT_PROGRESS,
            SearchRankMode.READINESS_PROGRESS -> exactProgressTitleGroups(queryKey, baseTitleGroups)
            SearchRankMode.PROGRESS -> prioritizeExactTitleGroups(queryKey, baseTitleGroups, progressive = true)
            SearchRankMode.COMPLETED -> prioritizeExactTitleGroups(queryKey, baseTitleGroups, progressive = false)
        }
            .sortedWith(searchTitleGroupComparator(queryKey))
        val preferredAliasIdentityKeys = if (rankMode == SearchRankMode.PROGRESS) {
            preferredStrongCatalogAliasIdentityKeys(queryKey, orderedTitleGroups)
        } else {
            emptySet()
        }
        val titleGroups = orderedTitleGroups
            .let { groups ->
                if (preferredAliasIdentityKeys.isEmpty()) {
                    groups
                } else {
                    groups.filter { group ->
                        group.titleKey == queryKey || group.identityKey in preferredAliasIdentityKeys
                    }
                }
            }
            .let { groups -> validationTitleGroupsForMode(groups, rankMode) }
        val preferredCompletedAliasGroup = if (
            rankMode == SearchRankMode.COMPLETED &&
            !hasRawExactGroup
        ) {
            val identityKeys = preferredStrongCatalogAliasIdentityKeys(queryKey, titleGroups)
            titleGroups.firstOrNull { group -> group.identityKey in identityKeys }
        } else {
            null
        }
        val preferredCompletedAliasPair = preferredCompletedAliasGroup?.let { group ->
            preferredCompletedAliasPairFor(group, queryKey)
        }
        AiBridgeTrace.state(
            "source_search_groups",
            keyword,
            "scored_${scored.size}_matched_${titleGroups.size}" +
                "_top_${titleGroups.take(5).joinToString("_") { group ->
                    "${group.identityKey.replace('\n', '@')}/${group.candidates.uniqueSearchSourceCount()}".debugToken()
                }}"
        )
        if (titleGroups.isEmpty()) return SearchRankResult(emptyList())
        val validationStageStartedAt = System.currentTimeMillis()
        val semaphore = Semaphore(MAX_CONCURRENT_VALIDATIONS)
        var completedValidationTimedOut = false
        var hasReadableExactCandidate = false
        val preferredProgressIdentityKeys = if (progressive) {
            preferredProgressIdentityKeys(queryKey, titleGroups)
        } else {
            emptySet()
        }
        val displayPreviewIdentityKeys = if (rankMode.allowDisplayPreview) {
            preferredProgressIdentityKeys - preferredAliasIdentityKeys
        } else {
            emptySet()
        }
        return supervisorScope {
            fun launchGroupValidationTask(
                titleGroup: SearchTitleGroup
            ): CompletedSearchValidationTask<List<ValidatedSearchCandidate>> {
                val requestScope = newSourceRequestScope(
                    operation = if (progressive) {
                        "searchProgressValidationGroup"
                    } else {
                        "searchCompletedValidationGroup"
                    },
                    key = titleGroup.identityKey,
                    parent = currentSourceRequestScope()
                )
                val validation = async(
                    SourceNetworkDispatchers.forScope(requestScope) +
                        sourceRequestContext(requestScope)
                ) {
                    try {
                        validateSearchTitleGroup(
                            titleGroup = titleGroup,
                            semaphore = semaphore,
                            allowEarlyReturn = progressive,
                            allowDisplayPreview = rankMode.allowDisplayPreview &&
                                titleGroup.identityKey in displayPreviewIdentityKeys,
                            queryKey = queryKey,
                            usePreferredProgressBudget = progressive &&
                                titleGroup.identityKey in preferredProgressIdentityKeys,
                            skipInlineTailProbe = progressive || skipInlineTailProbe
                        )
                    } finally {
                        cancelSourceRequests(requestScope)
                    }
                }
                launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        validation.join()
                    } finally {
                        if (!validation.isCompleted || validation.isCancelled) {
                            cancelSourceRequests(requestScope)
                        }
                    }
                }
                return CompletedSearchValidationTask(validation) {
                    cancelSourceRequests(requestScope)
                }
            }

            suspend fun validatePreferredCompletedAliasPair(
                titleGroup: SearchTitleGroup
            ): List<ValidatedSearchCandidate>? {
                val requestScope = newSourceRequestScope(
                    operation = "searchCompletedValidationGroup",
                    key = titleGroup.identityKey,
                    parent = currentSourceRequestScope()
                )
                return try {
                    withContext(
                        SourceNetworkDispatchers.forScope(requestScope) +
                            sourceRequestContext(requestScope)
                    ) {
                        validateSearchTitleGroup(
                            titleGroup = titleGroup,
                            semaphore = semaphore,
                            allowEarlyReturn = false,
                            allowDisplayPreview = false,
                            queryKey = queryKey,
                            usePreferredProgressBudget = false,
                            skipInlineTailProbe = skipInlineTailProbe
                        )
                    }
                } finally {
                    cancelSourceRequests(requestScope)
                }
            }

            fun remainingCompletedValidationTimeoutMs(): Long? {
                return completedValidationTimeoutMs?.let { timeoutMs ->
                    (validationStageStartedAt + timeoutMs - System.currentTimeMillis()).coerceAtLeast(0L)
                }
            }

            val preferredValidatedGroup = preferredCompletedAliasPair?.let { preferredPair ->
                AiBridgeTrace.event(
                    "source_search_completed_preferred_alias_started",
                    keyword,
                    "identity_${preferredPair.identityKey.replace('\n', '@').debugToken()}" +
                        "_pair_${preferredPair.candidates.joinToString("|") { ranked ->
                            sourceLabel(ranked.book).debugToken()
                        }}"
                )
                val remainingTimeoutMs = remainingCompletedValidationTimeoutMs()
                var phaseCompleted = remainingTimeoutMs == null
                val validated = if (remainingTimeoutMs == null) {
                    validatePreferredCompletedAliasPair(preferredPair)
                } else {
                    withTimeoutOrNull(remainingTimeoutMs) {
                        validatePreferredCompletedAliasPair(preferredPair).also {
                            phaseCompleted = true
                        }
                    }
                }
                if (!phaseCompleted) completedValidationTimedOut = true
                validated
            }
            val preferredMergedCandidate = preferredValidatedGroup?.let { candidates ->
                mergeValidatedTitleGroup(
                    group = candidates,
                    fastForProgress = false,
                    displayPreviewQueryKey = queryKey
                )
            }
            val preferredCompletedReady = preferredMergedCandidate?.let { candidate ->
                searchIdentityKey(candidate.book) == preferredCompletedAliasPair.identityKey &&
                    searchCandidateTrustedForReadingCatalog(candidate)
            } == true
            if (preferredCompletedAliasPair != null) {
                AiBridgeTrace.event(
                    "source_search_completed_preferred_alias_finished",
                    keyword,
                    "identity_${preferredCompletedAliasPair.identityKey.replace('\n', '@').debugToken()}" +
                        "_ready_${preferredCompletedReady}" +
                        "_completed_${preferredValidatedGroup?.size ?: 0}" +
                        "_durationMs_${System.currentTimeMillis() - validationStageStartedAt}"
                )
            }
            val attemptedPreferredSourceKeys = preferredCompletedAliasPair
                ?.candidates
                ?.mapTo(LinkedHashSet()) { ranked -> searchValidationSourceKey(ranked) }
                .orEmpty()
            val validationTitleGroups = when {
                preferredCompletedReady -> emptyList()
                preferredCompletedAliasPair == null -> titleGroups
                else -> titleGroups.mapNotNull { group ->
                    if (group.identityKey != preferredCompletedAliasPair.identityKey) {
                        group
                    } else {
                        val remainingCandidates = group.candidates.filterNot { ranked ->
                            searchValidationSourceKey(ranked) in attemptedPreferredSourceKeys
                        }
                        remainingCandidates.takeIf { candidates -> candidates.isNotEmpty() }?.let { candidates ->
                            group.copy(
                                candidates = candidates,
                                authorConsensus = authorConsensusFor(candidates.map { ranked -> ranked.book })
                            )
                        }
                    }
                }
            }
            val groupValidationTasks = validationTitleGroups.map { titleGroup ->
                launchGroupValidationTask(titleGroup)
            }
            val groupValidations = groupValidationTasks.map { task -> task.deferred }
            val validatedGroups = if (preferredCompletedReady) {
                listOf(requireNotNull(preferredValidatedGroup))
            } else if (progressive) {
                val waitForPreferredGroup = preferredProgressIdentityKeys.isNotEmpty()
                val timeoutMs = if (waitForPreferredGroup) {
                    SEARCH_PROGRESS_EXACT_GROUPS_VALIDATION_TOTAL_TIMEOUT_MS
                } else {
                    searchProgressGroupsValidationTimeoutMs
                }
                val preferredIdentityKeys = if (waitForPreferredGroup) {
                    preferredProgressIdentityKeys
                } else {
                    emptySet()
                }
                AiBridgeTrace.event(
                    "source_search_validation_stage_started",
                    keyword,
                    "mode_progress_groups_${titleGroups.size}_timeoutMs_${timeoutMs}" +
                        "_waitPreferred_${waitForPreferredGroup}" +
                        "_preferred_${preferredIdentityKeys.joinToString("|") { key -> key.replace('\n', '@').debugToken() }}"
                )
                AiBridgeTrace.event(
                    "source_search_flow",
                    keyword,
                    "tag_search.flow_stage_validation_start" +
                        "_mode_progress" +
                        "_groups_${titleGroups.size}" +
                        "_timeoutMs_${timeoutMs}" +
                        "_waitPreferred_${waitForPreferredGroup}"
                )
                SourceNetworkTimingTracer.traceSummary(keyword, "validation_start:progress", currentSourceRequestScope())
                awaitValidatedSearchGroupsUntilOutput(
                    keyword = keyword,
                    groupValidationTasks = groupValidationTasks,
                    timeoutMs = timeoutMs,
                    preferredIdentityKeys = preferredIdentityKeys
                )
            } else {
                AiBridgeTrace.event(
                    "source_search_validation_stage_started",
                    keyword,
                    "mode_completed_groups_${titleGroups.size}_timeoutMs_group_$SEARCH_TITLE_GROUP_VALIDATION_TIMEOUT_MS"
                )
                AiBridgeTrace.event(
                    "source_search_flow",
                    keyword,
                    "tag_search.flow_stage_validation_start" +
                        "_mode_completed" +
                        "_groups_${titleGroups.size}" +
                        "_timeoutMs_group_$SEARCH_TITLE_GROUP_VALIDATION_TIMEOUT_MS"
                )
                SourceNetworkTimingTracer.traceSummary(keyword, "validation_start:completed", currentSourceRequestScope())
                val fallbackGroups = if (completedValidationTimeoutMs == null) {
                    groupValidations.awaitAll().filterNotNull()
                } else {
                    val completed = awaitCompletedSearchValidationTasks(
                        tasks = groupValidationTasks,
                        timeoutMs = remainingCompletedValidationTimeoutMs() ?: 0L
                    )
                    completedValidationTimedOut = completedValidationTimedOut || completed.timedOut
                    completed.values
                }
                buildList {
                    preferredValidatedGroup?.takeIf { group -> group.isNotEmpty() }?.let(::add)
                    addAll(fallbackGroups)
                }
            }
            AiBridgeTrace.event(
                "source_search_validation_stage_finished",
                keyword,
                "groups_${titleGroups.size}_completed_${validatedGroups.size}" +
                    "_candidates_${validatedGroups.flatten().size}" +
                    "_durationMs_${System.currentTimeMillis() - validationStageStartedAt}"
            )
            AiBridgeTrace.event(
                "source_search_flow",
                keyword,
                "tag_search.flow_stage_validation_end" +
                    "_groups_${titleGroups.size}" +
                    "_completed_${validatedGroups.size}" +
                    "_candidates_${validatedGroups.flatten().size}" +
                    "_durationMs_${System.currentTimeMillis() - validationStageStartedAt}"
            )
            SourceNetworkTimingTracer.traceSummary(keyword, "validation_end", currentSourceRequestScope())
            val validatedCandidates = validatedGroups.flatten()
            val mergedGroups = mergeValidatedSearchGroups(
                keyword = keyword,
                candidates = validatedCandidates,
                fastForProgress = progressive
            )
            hasReadableExactCandidate = mergedGroups.any { candidate ->
                searchRanker.canonicalTitleKey(candidate.book) == queryKey &&
                    searchCandidateTrustedForReadingCatalog(candidate)
            }
            if (progressive) {
                progressVisibleCandidates(mergedGroups)
            } else {
                mergedGroups
            }
        }
            .sortedWith(validatedSearchComparatorForQuery(queryKey))
            .take(MAX_SEARCH_RESULTS)
            .let { ranked ->
                SearchRankResult(
                    candidates = ranked,
                    timedOut = completedValidationTimedOut,
                    hasReadableExactCandidate = hasReadableExactCandidate
                )
            }
    }

    internal suspend fun <T : Any> awaitCompletedSearchValidationTasks(
        tasks: List<CompletedSearchValidationTask<T>>,
        timeoutMs: Long
    ): CompletedSearchValidationResult<T> = withContext(Dispatchers.Default) {
        if (tasks.isEmpty()) return@withContext CompletedSearchValidationResult(emptyList(), timedOut = false)
        val completedByIndex = mutableMapOf<Int, T>()
        val pending = tasks.indices.associateWithTo(LinkedHashMap()) { index -> tasks[index] }
        var allCompleted = false
        try {
            allCompleted = withTimeoutOrNull(timeoutMs) {
                while (pending.isNotEmpty()) {
                    val next = select<Pair<Int, T?>> {
                        pending.forEach { (index, task) ->
                            task.deferred.onAwait { value -> index to value }
                        }
                    }
                    pending.remove(next.first)
                    next.second?.let { value -> completedByIndex[next.first] = value }
                }
                true
            } ?: false
        } finally {
            withContext(NonCancellable) {
                val cleanup = pending.entries.toList().map { (index, task) ->
                    Triple(index, task, task.deferred.isCompleted)
                }
                cleanup.filterNot { (_, _, completed) -> completed }.forEach { (_, task, _) ->
                    try {
                        task.cancelPending()
                    } catch (_: Throwable) {
                    }
                }
                cleanup.filterNot { (_, _, completed) -> completed }.forEach { (_, task, _) ->
                    task.deferred.cancel()
                }
                pending.entries.toList().forEach { (index, task) ->
                    task.deferred.join()
                    try {
                        task.deferred.await()?.let { value -> completedByIndex[index] = value }
                    } catch (_: CancellationException) {
                    } catch (_: Throwable) {
                    }
                    pending.remove(index)
                }
            }
        }
        CompletedSearchValidationResult(
            values = tasks.indices.mapNotNull { index -> completedByIndex[index] },
            timedOut = !allCompleted
        )
    }

    private suspend fun mergeValidatedSearchGroups(
        keyword: String,
        candidates: List<ValidatedSearchCandidate>,
        fastForProgress: Boolean = false
    ): List<ValidatedSearchCandidate> {
        if (candidates.isEmpty()) return emptyList()
        val queryKey = normalizeHint(keyword)
        val groups = catalogPrefixExpandedValidatedGroups(candidates)
            .mapNotNull { group ->
                mergeValidatedTitleGroup(
                    group = group.sortedWith(validatedSearchComparator),
                    fastForProgress = fastForProgress,
                    displayPreviewQueryKey = queryKey
                )
            }
        val mergeInputs = groups + exactQueryCatalogAnchorsForMerge(queryKey, candidates, groups)
        val mergedGroups = mergeCatalogPrefixEquivalentCandidates(keyword, mergeInputs)
            .let { merged -> filterMergedSearchGroupsForQuery(queryKey, merged, candidates) }
        AiBridgeTrace.state(
            "source_search_validated_groups",
            keyword,
            "groups_${mergedGroups.size}_rawGroups_${groups.size}_top_${mergedGroups.take(5).joinToString("_") { group ->
                "${group.book.name}@${group.book.author}/${group.chapterCount}".debugToken()
            }}"
        )
        return mergedGroups
    }

    private fun catalogPrefixExpandedValidatedGroups(
        candidates: List<ValidatedSearchCandidate>
    ): List<List<ValidatedSearchCandidate>> {
        return catalogPrefixExpandedValidatedGroupsWithoutQuery(candidates)
    }

    private fun exactQueryCatalogAnchorsForMerge(
        queryKey: String,
        candidates: List<ValidatedSearchCandidate>,
        mergedGroups: List<ValidatedSearchCandidate>
    ): List<ValidatedSearchCandidate> {
        if (queryKey.length < MIN_EXACT_GROUP_ONLY_QUERY_CHARS || mergedGroups.isEmpty()) return emptyList()
        val mergedKeys = mergedGroups.mapTo(LinkedHashSet()) { candidate -> sourceBookKey(candidate.book) }
        return candidates
            .filter { candidate ->
                searchRanker.canonicalTitleKey(candidate.book) == queryKey &&
                    searchCandidateTrustedForReadingCatalog(candidate) &&
                    sourceBookKey(candidate.book) !in mergedKeys &&
                    mergedGroups.any { merged ->
                        !titleGroupMatchesKeyword(queryKey, searchRanker.canonicalTitleKey(merged.book)) &&
                            sameValidatedBookIdentity(candidate, merged)
                    }
            }
            .distinctBy { candidate -> sourceBookKey(candidate.book) }
    }

    private fun filterMergedSearchGroupsForQuery(
        queryKey: String,
        candidates: List<ValidatedSearchCandidate>,
        validatedCandidates: List<ValidatedSearchCandidate>
    ): List<ValidatedSearchCandidate> {
        if (queryKey.length < MIN_EXACT_GROUP_ONLY_QUERY_CHARS) return candidates
        val exactAnchors = validatedCandidates.filter { candidate ->
            searchRanker.canonicalTitleKey(candidate.book) == queryKey &&
                searchCandidateTrustedForReadingCatalog(candidate)
        }
        if (exactAnchors.isEmpty()) return candidates
        return candidates.filter { candidate ->
            val titleKey = searchRanker.canonicalTitleKey(candidate.book)
            titleGroupEligibleForQueryValidation(queryKey, titleKey) ||
                exactAnchors.any { exact -> sameValidatedBookIdentity(exact, candidate) }
        }
    }

    private fun catalogPrefixExpandedValidatedGroupsWithoutQuery(
        candidates: List<ValidatedSearchCandidate>
    ): List<List<ValidatedSearchCandidate>> {
        if (candidates.isEmpty()) return emptyList()
        val identityGroups = titleAuthorCompatibleValidatedGroups(candidates)
        var expanded = true
        while (expanded) {
            expanded = false
            var leftIndex = 0
            while (leftIndex < identityGroups.size) {
                var rightIndex = leftIndex + 1
                while (rightIndex < identityGroups.size) {
                    if (identityGroups[leftIndex].any { left ->
                            identityGroups[rightIndex].any { right -> sameValidatedBookIdentity(left, right) }
                        }
                    ) {
                        identityGroups[leftIndex].addAll(identityGroups.removeAt(rightIndex))
                        expanded = true
                    } else {
                        rightIndex += 1
                    }
                }
                leftIndex += 1
            }
        }
        return identityGroups
    }

    private fun titleAuthorCompatibleValidatedGroups(
        candidates: List<ValidatedSearchCandidate>
    ): MutableList<MutableList<ValidatedSearchCandidate>> {
        val groups = ArrayList<MutableList<ValidatedSearchCandidate>>()
        candidates.forEach { candidate ->
            val existing = groups.firstOrNull { group ->
                group.any { current -> sameValidatedTitleAuthorIdentity(current, candidate) }
            }
            if (existing == null) {
                groups.add(mutableListOf(candidate))
            } else {
                existing.add(candidate)
            }
        }
        return groups
    }

    private fun mergeCatalogPrefixEquivalentCandidates(
        keyword: String,
        candidates: List<ValidatedSearchCandidate>
    ): List<ValidatedSearchCandidate> {
        if (candidates.size < 2) return candidates
        val queryKey = normalizeHint(keyword)
        val consumed = BooleanArray(candidates.size)
        val merged = ArrayList<ValidatedSearchCandidate>(candidates.size)
        candidates.indices.forEach { index ->
            if (consumed[index]) return@forEach
            consumed[index] = true
            val group = ArrayList<ValidatedSearchCandidate>()
            group.add(candidates[index])
            var expanded = true
            while (expanded) {
                expanded = false
                candidates.indices.forEach { otherIndex ->
                    if (!consumed[otherIndex] && group.any { candidate ->
                            sameValidatedBookIdentity(candidate, candidates[otherIndex])
                        }
                    ) {
                        consumed[otherIndex] = true
                        group.add(candidates[otherIndex])
                        expanded = true
                    }
                }
            }
            val selected = selectCatalogPrefixMergedCandidate(queryKey, group)
            if (group.size > 1) {
                AiBridgeTrace.event(
                    "source_search_catalog_prefix_merged",
                    keyword,
                    "selected_${selected.book.name}@${selected.book.author}".debugToken() +
                        "_count_${group.size}" +
                        "_items_${group.joinToString("|") { candidate ->
                            "${candidate.book.name}@${candidate.book.author}/${candidate.chapterCount}"
                        }.debugToken()}"
                )
            }
            merged.add(selected)
        }
        return merged
    }

    private fun selectCatalogPrefixMergedCandidate(
        queryKey: String,
        group: List<ValidatedSearchCandidate>
    ): ValidatedSearchCandidate {
        val selected = group.minWithOrNull(validatedSearchComparatorForQuery(queryKey)) ?: group.first()
        if (group.size < 2) return selected
        val coverCandidates = coverCandidateUrls(
            selected.book.coverUrl,
            group.flatMap { candidate -> listOf(candidate.book.coverUrl) + candidate.coverCandidates }
        )
        val merged = selected.copy(
            validation = selected.validation + "+catalog-prefix-merged",
            coverCandidates = coverCandidates
        )
        rememberSearchSessionEvidence(
            selectedBook = merged.book,
            group = group,
            trustedGroup = group.filter { candidate -> searchCandidateTrustedForReadingCatalog(candidate) }
        )
        return merged
    }

    private fun sameBookByCatalogPrefix(
        left: ValidatedSearchCandidate,
        right: ValidatedSearchCandidate
    ): Boolean {
        val leftResolved = left.resolved ?: return false
        val rightResolved = right.resolved ?: return false
        return sameBookByCatalogPrefix(
            leftBook = left.book,
            leftCatalog = leftResolved.catalog,
            rightBook = right.book,
            rightCatalog = rightResolved.catalog
        )
    }

    private fun sameBookByCatalogPrefix(
        leftBook: SourceBook,
        leftCatalog: CanonicalChapterList,
        rightBook: SourceBook,
        rightCatalog: CanonicalChapterList
    ): Boolean {
        val leftTitle = searchRanker.canonicalTitleKey(leftBook)
        val rightTitle = searchRanker.canonicalTitleKey(rightBook)
        val sameTitle = leftTitle.isNotBlank() && leftTitle == rightTitle
        val titleContained = !sameTitle && sameOrContainedSearchKey(leftTitle, rightTitle)
        val authorsCompatible = BookIdentity.authorsCompatible(leftBook.author, rightBook.author)
        if (sameTitle && !authorsCompatible) return false
        if (sameTitle) return true
        val titleAlias = !titleContained &&
            authorsCompatible &&
            catalogAliasTitleMayNeedValidation(leftTitle, rightTitle)
        if (!sameTitle && !titleContained && !titleAlias) return false
        if (!catalogPrefixesRoughlySimilar(leftCatalog, rightCatalog)) return false
        return catalogPrefixHasDistinctiveTitles(
            leftCatalog.chapters.take(SEARCH_CATALOG_PREFIX_COMPARE_CHAPTERS)
        )
    }

    private fun sameOrContainedSearchKey(left: String, right: String): Boolean {
        if (left.isBlank() || right.isBlank()) return false
        if (left == right) return true
        return (left.length >= MIN_CONTAINED_SEARCH_KEY_CHARS && right.contains(left)) ||
            (right.length >= MIN_CONTAINED_SEARCH_KEY_CHARS && left.contains(right))
    }

    private fun catalogPrefixKeys(
        chapters: List<CanonicalChapter>,
        count: Int,
        distinctiveOnly: Boolean = false
    ): List<String> {
        return chapters.take(count)
            .filter { chapter -> !distinctiveOnly || catalogPrefixTitleIsDistinctive(chapter) }
            .mapNotNull { chapter -> catalogPrefixKey(chapter) }
    }

    private fun catalogPrefixKey(chapter: CanonicalChapter): String? {
        val normalized = chapterNormalizer.normalize(chapter.displayTitle)
        val titleKey = normalizeHint(normalized.displayTitle.ifBlank { chapter.displayTitle })
        if (titleKey.isBlank()) return null
        val ordinal = normalized.ordinal ?: chapter.ordinal ?: -1
        return "$ordinal:$titleKey"
    }

    private fun catalogPrefixHasDistinctiveTitles(chapters: List<CanonicalChapter>): Boolean {
        val distinctiveCount = chapters.count { chapter -> catalogPrefixTitleIsDistinctive(chapter) }
        return distinctiveCount >= MIN_SEARCH_CATALOG_PREFIX_DISTINCTIVE_TITLES
    }

    private fun catalogPrefixTitleIsDistinctive(chapter: CanonicalChapter): Boolean {
        val suffix = chapterTitleSuffixKey(chapter.displayTitle)
        return suffix.length >= MIN_SEARCH_CATALOG_PREFIX_DISTINCTIVE_SUFFIX_CHARS &&
            suffix !in GENERIC_SEARCH_CATALOG_PREFIX_SUFFIXES
    }

    private fun catalogPrefixesRoughlySimilar(
        leftCatalog: CanonicalChapterList,
        rightCatalog: CanonicalChapterList
    ): Boolean {
        val compareCount = minOf(
            SEARCH_CATALOG_PREFIX_COMPARE_CHAPTERS,
            leftCatalog.chapters.size,
            rightCatalog.chapters.size
        )
        if (compareCount < MIN_SEARCH_CATALOG_PREFIX_MATCH_CHAPTERS) return false
        val leftPrefix = catalogPrefixKeys(leftCatalog.chapters, compareCount, distinctiveOnly = true).toSet()
        val rightPrefix = catalogPrefixKeys(rightCatalog.chapters, compareCount, distinctiveOnly = true).toSet()
        val comparableCount = minOf(leftPrefix.size, rightPrefix.size)
        if (comparableCount < MIN_SEARCH_CATALOG_PREFIX_SIMILAR_MATCH_CHAPTERS) return false
        val overlap = leftPrefix.count { key -> key in rightPrefix }
        val required = maxOf(
            MIN_SEARCH_CATALOG_PREFIX_SIMILAR_MATCH_CHAPTERS.coerceAtMost(comparableCount),
            (comparableCount * MIN_SEARCH_CATALOG_PREFIX_SIMILAR_MATCH_PERCENT + 99) / 100
        )
        return overlap >= required
    }

    private fun preferredProgressIdentityKeys(
        queryKey: String,
        titleGroups: List<SearchTitleGroup>
    ): Set<String> {
        val exactIdentityKeys = preferredExactProgressIdentityKeys(queryKey, titleGroups)
        if (exactIdentityKeys.isNotEmpty()) return exactIdentityKeys
        return preferredStrongCatalogAliasIdentityKeys(queryKey, titleGroups)
    }

    private fun preferredExactProgressIdentityKeys(
        queryKey: String,
        titleGroups: List<SearchTitleGroup>
    ): Set<String> {
        val exactGroups = titleGroups.filter { group -> group.titleKey == queryKey }
        if (exactGroups.isEmpty()) return emptySet()
        val maxSourceCount = exactGroups.maxOf { group -> group.candidates.uniqueSearchSourceCount() }
        if (maxSourceCount < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT) return emptySet()
        return exactGroups
            .filter { group -> group.candidates.uniqueSearchSourceCount() == maxSourceCount }
            .mapTo(LinkedHashSet()) { group -> group.identityKey }
    }

    private fun preferredStrongCatalogAliasIdentityKeys(
        queryKey: String,
        titleGroups: List<SearchTitleGroup>
    ): Set<String> {
        if (preferredExactProgressIdentityKeys(queryKey, titleGroups).isNotEmpty()) return emptySet()
        val selected = titleGroups
            .asSequence()
            .filter { group -> group.titleKey != queryKey }
            .filter { group -> searchIdentityHasAuthor(group.identityKey) }
            .filter { group ->
                group.candidates.uniqueSearchSourceCount() >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT
            }
            .filter { group -> group.titleKey.length >= queryKey.length }
            .filter { group ->
                val commonPrefix = commonPrefixLength(queryKey, group.titleKey)
                commonPrefix >= MIN_CATALOG_ALIAS_COMMON_PREFIX_CHARS &&
                    commonPrefix * 100 >=
                    minOf(queryKey.length, group.titleKey.length) * MIN_CATALOG_ALIAS_COMMON_PREFIX_PERCENT
            }
            .filter { group -> queryAliasTitleMayNeedValidation(queryKey, group.titleKey) }
            .sortedWith(searchTitleGroupComparator(queryKey))
            .firstOrNull()
            ?: return emptySet()
        return linkedSetOf(selected.identityKey)
    }

    private fun preferredCompletedAliasPairFor(
        titleGroup: SearchTitleGroup,
        queryKey: String
    ): SearchTitleGroup? {
        val candidates = orderedValidationCandidatesForTitle(
            group = titleGroup.candidates,
            spreadLimit = titleGroup.candidates.size,
            titleKey = titleGroup.titleKey,
            authorKey = searchIdentityAuthorKey(titleGroup.identityKey),
            queryKey = queryKey,
            preserveStrictRankOrder = true
        )
            .distinctBy { ranked -> searchValidationSourceKey(ranked) }
            .take(FIRST_DISPLAY_TRUSTED_SOURCE_COUNT)
        if (candidates.size < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT) return null
        return titleGroup.copy(
            candidates = candidates,
            authorConsensus = authorConsensusFor(candidates.map { ranked -> ranked.book })
        )
    }

    private fun exactProgressTitleGroups(
        queryKey: String,
        groups: List<SearchTitleGroup>
    ): List<SearchTitleGroup> {
        if (queryKey.length < MIN_COMPLETION_QUERY_CHARS) return emptyList()
        val exactAuthoredGroups = groups.filter { group ->
            group.titleKey == queryKey &&
                searchIdentityHasAuthor(group.identityKey) &&
                group.candidates.uniqueSearchSourceCount() >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT
        }
        if (exactAuthoredGroups.isEmpty()) return emptyList()
        val maxSourceCount = exactAuthoredGroups.maxOf { group -> group.candidates.uniqueSearchSourceCount() }
        val selected = exactAuthoredGroups
            .filter { group -> group.candidates.uniqueSearchSourceCount() == maxSourceCount }
            .sortedWith(searchTitleGroupComparator(queryKey))
            .take(MAX_EXACT_PROGRESS_VALIDATION_TITLE_GROUPS)
        AiBridgeTrace.state(
            "source_search_exact_progress_groups",
            queryKey,
            "groups_${selected.size}_exact_${exactAuthoredGroups.size}_maxSources_${maxSourceCount}" +
                "_top_${selected.joinToString("_") { group ->
                    "${group.identityKey.replace('\n', '@')}/${group.candidates.uniqueSearchSourceCount()}".debugToken()
                }}"
        )
        return selected
    }

    private suspend fun awaitValidatedSearchGroupsUntilOutput(
        keyword: String,
        groupValidationTasks: List<CompletedSearchValidationTask<List<ValidatedSearchCandidate>>>,
        timeoutMs: Long,
        preferredIdentityKeys: Set<String>
    ): List<List<ValidatedSearchCandidate>> = withContext(Dispatchers.Default) {
        if (groupValidationTasks.isEmpty()) return@withContext emptyList()
        val completed = ArrayList<List<ValidatedSearchCandidate>>()
        val pending = groupValidationTasks.toMutableList()
        suspend fun outputReady(): Boolean {
            val merged = mergeValidatedSearchGroups(
                keyword = keyword,
                candidates = completed.flatten(),
                fastForProgress = true
            )
            val visibleMerged = progressVisibleCandidates(merged)
            val preferredReady = preferredIdentityKeys.isEmpty() ||
                visibleMerged.any { candidate -> searchIdentityKey(candidate.book) in preferredIdentityKeys }
            return visibleMerged.isNotEmpty() && preferredReady
        }
        try {
            withTimeoutOrNull(timeoutMs) {
                while (pending.isNotEmpty()) {
                    val next = select<Pair<
                        CompletedSearchValidationTask<List<ValidatedSearchCandidate>>,
                        List<ValidatedSearchCandidate>?
                        >> {
                        pending.forEach { task ->
                            task.deferred.onAwait { value -> task to value }
                        }
                    }
                    pending.remove(next.first)
                    next.second?.let { group -> completed.add(group) }
                    if (outputReady()) return@withTimeoutOrNull
                }
            }
        } finally {
            val cancelled = pending.count { task -> !task.deferred.isCompleted }
            if (cancelled > 0) {
                AiBridgeTrace.event(
                    "source_search_progress_group_wait_cancelled",
                    keyword,
                    "timeoutMs_${timeoutMs}" +
                        "_completedGroups_${completed.size}" +
                        "_pendingGroups_${cancelled}" +
                        "_preferred_${preferredIdentityKeys.joinToString("|") { key -> key.replace('\n', '@').debugToken() }}"
                )
            }
            pending.filter { task -> !task.deferred.isCompleted }.forEach { task ->
                try {
                    task.cancelPending()
                } catch (_: Throwable) {
                }
            }
            pending.forEach { task ->
                if (!task.deferred.isCompleted) task.deferred.cancel()
            }
        }
        completed.toList()
    }

    private suspend fun progressVisibleCandidates(
        candidates: List<ValidatedSearchCandidate>
    ): List<ValidatedSearchCandidate> {
        if (candidates.isEmpty()) return emptyList()
        return candidates.filter { candidate -> searchProgressCandidateReady(candidate) }
    }

    private suspend fun searchProgressCandidateReady(candidate: ValidatedSearchCandidate): Boolean {
        if (candidate.validation == SEARCH_DETAIL_DISPLAY_PREVIEW_VALIDATION) {
            AiBridgeTrace.event(
                "source_search_progress_candidate_ready",
                candidate.book.name,
                "source_${sourceLabel(candidate.book).debugToken()}" +
                    "_chapters_${candidate.chapterCount}" +
                    "_validation_${candidate.validation.debugToken()}" +
                    "_resolved_0"
            )
            return true
        }
        val resolved = candidate.resolved
        if (resolved == null) {
            AiBridgeTrace.event(
                "source_search_progress_candidate_deferred",
                candidate.book.name,
                "reason_missing_resolved_source_${sourceLabel(candidate.book).debugToken()}" +
                    "_chapters_${candidate.chapterCount}"
            )
            return false
        }
        AiBridgeTrace.event(
            "source_search_progress_candidate_ready",
            candidate.book.name,
            "source_${sourceLabel(candidate.book).debugToken()}" +
                "_chapters_${candidate.chapterCount}" +
                "_validation_${candidate.validation.debugToken()}" +
                "_resolved_${resolved.catalog.chapters.size}"
        )
        return true
    }

    private fun ValidatedSearchCandidate.lastCatalogTitle(): String {
        return resolved?.catalog?.chapters?.lastOrNull()?.displayTitle.orEmpty()
    }

    private fun lastChapterOrdinal(chapters: List<CanonicalChapter>): Int {
        return chapters
            .asReversed()
            .firstNotNullOfOrNull { chapter ->
                chapter.ordinal ?: chapterNormalizer.normalize(chapter.displayTitle).ordinal
            } ?: 0
    }

    private fun tailOrdinalGapCount(chapters: List<CanonicalChapter>): Int {
        val ordinals = chapters
            .mapNotNull { chapter ->
                chapter.ordinal ?: chapterNormalizer.normalize(chapter.displayTitle).ordinal
            }
            .toSet()
        val last = ordinals.maxOrNull() ?: return 0
        val first = maxOf(1, last - READABLE_TAIL_CONTINUITY_WINDOW + 1)
        return (first..last).count { ordinal -> ordinal !in ordinals }
    }

    private fun tailContinuityScore(lastOrdinal: Int, gapCount: Int): Int {
        return lastOrdinal - gapCount * READABLE_TAIL_GAP_PENALTY_ORDINALS
    }

    private fun titleGroupMatchesKeyword(queryKey: String, titleKey: String): Boolean {
        if (queryKey.isBlank() || titleKey.isBlank()) return false
        return titleKey == queryKey ||
            titleKey.startsWith(queryKey) ||
            titleKey.contains(queryKey) ||
            reverseContainedTitleMatchesQuery(queryKey, titleKey)
    }

    private fun reverseContainedTitleMatchesQuery(queryKey: String, titleKey: String): Boolean {
        if (!queryKey.contains(titleKey)) return false
        if (titleKey.length < MIN_REVERSE_CONTAINED_SEARCH_KEY_CHARS) return false
        return titleKey.length * 100 >= queryKey.length * MIN_REVERSE_CONTAINED_SEARCH_KEY_PERCENT ||
            (titleKey.length >= MIN_REVERSE_PREFIX_SEARCH_KEY_CHARS && queryKey.startsWith(titleKey))
    }

    private fun titleGroupEligibleForQueryValidation(queryKey: String, titleKey: String): Boolean {
        return titleGroupMatchesKeyword(queryKey, titleKey) ||
            queryAliasTitleMayNeedValidation(queryKey, titleKey)
    }

    private fun completedSingleSourceCatalogAliasEligible(
        queryKey: String,
        group: SearchTitleGroup
    ): Boolean {
        return group.titleKey != queryKey &&
            group.candidates.uniqueSearchSourceCount() == 1 &&
            searchIdentityHasAuthor(group.identityKey) &&
            queryAliasTitleMayNeedValidation(queryKey, group.titleKey)
    }

    private fun prioritizeExactTitleGroups(
        queryKey: String,
        groups: List<SearchTitleGroup>,
        progressive: Boolean
    ): List<SearchTitleGroup> {
        val rawExactGroups = groups.filter { group -> group.titleKey == queryKey }
        if (rawExactGroups.isEmpty()) return groups
        val strongAuthoredExactGroups = rawExactGroups.filter { group ->
            searchIdentityHasAuthor(group.identityKey) &&
                group.candidates.uniqueSearchSourceCount() >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT
        }
        val suppressedTitleOnlyKeys = if (progressive && strongAuthoredExactGroups.isNotEmpty()) {
            rawExactGroups
                .filter { group -> !searchIdentityHasAuthor(group.identityKey) }
                .mapTo(LinkedHashSet()) { group -> group.identityKey }
        } else {
            emptySet()
        }
        val filteredGroups = if (suppressedTitleOnlyKeys.isEmpty()) {
            groups
        } else {
            groups.filterNot { group -> group.identityKey in suppressedTitleOnlyKeys }
        }
        val exactGroups = filteredGroups.filter { group -> group.titleKey == queryKey }
        if (exactGroups.isEmpty()) return filteredGroups
        val relatedConsensusGroups = filteredGroups.filter { group ->
            group.titleKey != queryKey &&
                (
                    group.titleKey.length >= MIN_EXACT_GROUP_ONLY_QUERY_CHARS ||
                        reverseContainedTitleMatchesQuery(queryKey, group.titleKey)
                    ) &&
                (
                    group.candidates.uniqueSearchSourceCount() >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT ||
                        (!progressive && completedSingleSourceCatalogAliasEligible(queryKey, group))
                    )
        }
        val exactAuthorKeys = exactGroups
            .flatMap { group -> group.authorConsensus.keys }
            .filter { author -> author.isNotBlank() }
            .toSet()
        val relatedForeignLongerTitleOnly = relatedConsensusGroups.isNotEmpty() &&
            exactAuthorKeys.isNotEmpty() &&
            relatedConsensusGroups.all { group ->
                group.titleKey.contains(queryKey) &&
                    group.authorConsensus.keys.none { author -> author in exactAuthorKeys }
            }
        val exactOnly = exactTitleOnlyReady(queryKey, exactGroups, progressive) &&
            (
                relatedConsensusGroups.isEmpty() ||
                    (queryKey.length >= MIN_EXACT_GROUP_ONLY_QUERY_CHARS && relatedForeignLongerTitleOnly)
                )
        val exactMaxSources = exactGroups.maxOf { group -> group.candidates.uniqueSearchSourceCount() }
        AiBridgeTrace.state(
            "source_search_exact_title_groups",
            queryKey,
            "exact_${exactGroups.size}_maxSources_${exactMaxSources}" +
                "_relatedConsensus_${relatedConsensusGroups.size}" +
                "_relatedForeignLongerOnly_${relatedForeignLongerTitleOnly}" +
                "_suppressed_${if (exactOnly) groups.size - exactGroups.size else 0}" +
                "_suppressedTitleOnly_${suppressedTitleOnlyKeys.size}" +
                "_mode_${if (progressive) "progress" else "completed"}" +
                "_exactOnly_${exactOnly}"
        )
        return if (exactOnly) exactGroups else filteredGroups
    }

    private fun validationTitleGroupsForMode(
        groups: List<SearchTitleGroup>,
        rankMode: SearchRankMode
    ): List<SearchTitleGroup> {
        return when (rankMode) {
            SearchRankMode.EXACT_PROGRESS,
            SearchRankMode.READINESS_PROGRESS -> groups.take(MAX_EXACT_PROGRESS_VALIDATION_TITLE_GROUPS)
            SearchRankMode.PROGRESS -> groups.take(MAX_PROGRESS_VALIDATION_TITLE_GROUPS)
            SearchRankMode.COMPLETED -> groups.take(MAX_COMPLETED_VALIDATION_TITLE_GROUPS)
        }
    }

    private fun exactTitleOnlyReady(
        queryKey: String,
        exactGroups: List<SearchTitleGroup>,
        progressive: Boolean
    ): Boolean {
        if (queryKey.length >= MIN_EXACT_GROUP_ONLY_QUERY_CHARS) return true
        return progressive &&
            queryKey.length >= MIN_COMPLETION_QUERY_CHARS &&
            exactGroups.any { group ->
                group.candidates.uniqueSearchSourceCount() >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT
            }
    }

    private fun searchIdentityKey(book: SourceBook): String {
        val titleKey = searchRanker.canonicalTitleKey(book)
        val authorKey = normalizedAuthor(book.author)
        return when {
            titleKey.isNotBlank() && authorKey.isNotBlank() -> "$titleKey\n$authorKey"
            titleKey.isNotBlank() -> titleKey
            authorKey.isNotBlank() -> authorKey
            else -> ""
        }
    }

    private fun searchIdentityHasAuthor(identityKey: String): Boolean {
        return identityKey.substringAfter('\n', "").isNotBlank()
    }

    private data class SearchTitleGroup(
        val identityKey: String,
        val titleKey: String,
        val candidates: List<RankedSearchBook>,
        val authorConsensus: Map<String, Int>
    )

    private data class SearchRankResult(
        val candidates: List<ValidatedSearchCandidate>,
        val timedOut: Boolean = false,
        val hasReadableExactCandidate: Boolean = false
    )

    internal data class CompletedSearchValidationTask<T : Any>(
        val deferred: Deferred<T?>,
        val cancelPending: () -> Unit = {}
    )

    internal data class CompletedSearchValidationResult<T : Any>(
        val values: List<T>,
        val timedOut: Boolean
    )

    private fun searchTitleGroupComparator(queryKey: String): Comparator<SearchTitleGroup> {
        return compareByDescending<SearchTitleGroup> { group -> if (group.titleKey == queryKey) 1 else 0 }
            .thenByDescending { group -> group.candidates.uniqueSearchSourceCount() }
            .thenByDescending { group -> group.candidates.firstOrNull()?.score ?: 0 }
            .thenBy { group -> group.candidates.firstOrNull()?.book?.name?.length ?: Int.MAX_VALUE }
            .thenBy { group -> group.candidates.firstOrNull()?.book?.name.orEmpty() }
    }

    private fun validatedSearchComparatorForQuery(
        queryKey: String
    ): Comparator<ValidatedSearchCandidate> {
        return compareByDescending<ValidatedSearchCandidate> { candidate ->
            if (searchRanker.canonicalTitleKey(candidate.book) == queryKey) 1 else 0
        }.then(validatedSearchComparator)
    }

    private fun List<RankedSearchBook>.uniqueSearchSourceCount(): Int {
        return map { ranked -> ranked.book.source.sourceUrl.ifBlank { ranked.sourceIndex.toString() } }
            .toSet()
            .size
    }

    private suspend fun mergeValidatedTitleGroup(
        group: List<ValidatedSearchCandidate>,
        fastForProgress: Boolean = false,
        displayPreviewQueryKey: String? = null
    ): ValidatedSearchCandidate? {
        val catalogBackedGroup = group.filter { candidate ->
            searchCandidateTrustedForReadingCatalog(candidate)
        }
        val displayPreview = if (fastForProgress) {
            displayPreviewMergedCandidate(group, displayPreviewQueryKey)
        } else {
            null
        }
        val scopedCatalogBackedGroup = queryScopedCatalogBackedGroup(
            group = group,
            catalogBackedGroup = catalogBackedGroup,
            queryKey = displayPreviewQueryKey
        )
        val consensusCatalogGroup = trustedCatalogEquivalentConsensusGroup(scopedCatalogBackedGroup)
        val consensusSourceCount = consensusCatalogGroup.uniqueValidatedSearchSourceCount()
        if (consensusSourceCount < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT) {
            if (displayPreview != null) return displayPreview
            traceSearchTitleGroupRejected(group, "insufficient-trusted")
            return null
        }
        val consensusAnchor = consensusCatalogGroup.firstOrNull { candidate ->
            normalizedAuthor(candidate.book.author).isNotBlank()
        } ?: consensusCatalogGroup.first()
        val consensusKey = validatedTitleAuthorConsensusKey(consensusAnchor).orEmpty()
        val metadataGroup = group.filter { candidate ->
            sameValidatedBookIdentity(candidate, consensusAnchor) &&
                searchCandidateTrustedForDisplayMetadata(candidate)
        }
        if (metadataGroup.isEmpty()) {
            traceSearchTitleGroupRejected(group, "missing-trusted-metadata")
            return null
        }
        val readingCandidates = readingCandidatesForConsensus(group, consensusKey, consensusAnchor)
        if (readingCandidates.isEmpty()) {
            if (displayPreview != null) return displayPreview
            traceSearchTitleGroupRejected(group, "missing-complete-reading-catalog")
            return null
        }
        val readingSelectionPool = publishableReadingCandidates(
            readingCandidates,
            if (fastForProgress) "progress" else "completed"
        )
        if (readingSelectionPool.isEmpty()) {
            if (displayPreview != null) return displayPreview
            traceSearchTitleGroupRejected(group, "insufficient-reading-catalog-consensus")
            return null
        }
        val readingCandidate = if (fastForProgress) {
            selectProgressReadingCandidate(readingSelectionPool)
        } else {
            selectReadingCandidate(readingSelectionPool)
        }
        val metadataCandidate = metadataGroup.minWithOrNull(metadataCandidateComparator)
            ?: consensusCatalogGroup.minWithOrNull(metadataCandidateComparator)
            ?: consensusCatalogGroup.first()
        val displayAnchor = displayAnchorCandidateForQuery(
            group = group,
            consensusAnchor = consensusAnchor,
            queryKey = displayPreviewQueryKey
        )
        val coverCandidate = if (hasTrustedSearchCover(readingCandidate)) {
            readingCandidate
        } else {
            metadataGroup
                .filter { candidate -> hasTrustedSearchCover(candidate) }
                .minWithOrNull(coverCandidateComparator)
        }
        val selectedCoverQuality = coverCandidate?.trustedSearchCoverQuality() ?: readingCandidate.coverQuality
        val consensusGroup = group.filter { candidate ->
            sameValidatedBookIdentity(candidate, consensusAnchor)
        }
        val displayAuthorGroup = consensusGroup.filter { candidate ->
            sameValidatedTitleAuthorIdentity(candidate, displayAnchor ?: consensusAnchor)
        }
        val displayAuthor = displayAuthorGroup
            .map { candidate -> candidate.book.author }
            .fold((displayAnchor ?: metadataCandidate).book.author) { current, author ->
                BookIdentity.preferredDisplayAuthor(current, author)
            }
        val selectedCoverCandidates = mergedSearchCoverCandidates(
            primary = coverCandidate?.book?.coverUrl ?: readingCandidate.book.coverUrl,
            group = consensusGroup + readingCandidate
        )
        val selectedBook = readingCandidate.book.copy(
            name = displayAnchor?.book?.name ?: readingCandidate.book.name,
            author = displayAuthor,
            intro = metadataCandidate.book.intro,
            coverUrl = coverCandidate?.book?.coverUrl ?: readingCandidate.book.coverUrl
        )
        val score = consensusGroup.maxOf { candidate -> candidate.ranked.score } +
            catalogScoreForCount(readingCandidate.chapterCount) +
            coverScore(selectedCoverQuality)
        val merged = readingCandidate.copy(
            book = selectedBook,
            score = score,
            coverQuality = selectedCoverQuality,
            validation = readingCandidate.validation + "+merged-cover",
            coverCandidates = selectedCoverCandidates
        )
        AiBridgeTrace.event(
            "source_search_group_merged",
            readingCandidate.book.name,
            "trusted_${consensusSourceCount}_metadata_${metadataGroup.uniqueValidatedSearchSourceCount()}" +
                "_readingPool_${readingCandidates.size}" +
                "_reading_${sourceLabel(readingCandidate.book).debugToken()}" +
                "_readingChapters_${readingCandidate.chapterCount}" +
                "_readingLast_${readingCandidate.lastCatalogTitle().debugToken()}" +
                "_cover_${sourceLabel(coverCandidate?.book ?: readingCandidate.book).debugToken()}"
        )
        val evidenceGroup = (consensusGroup + readingCandidate)
            .distinctBy { candidate -> sourceBookKey(candidate.book) }
        val trustedEvidenceGroup = (consensusCatalogGroup + readingCandidate)
            .distinctBy { candidate -> sourceBookKey(candidate.book) }
        rememberSearchSessionEvidence(merged.book, evidenceGroup, trustedEvidenceGroup)
        return merged
    }

    private fun displayAnchorCandidateForQuery(
        group: List<ValidatedSearchCandidate>,
        consensusAnchor: ValidatedSearchCandidate,
        queryKey: String?
    ): ValidatedSearchCandidate? {
        val normalizedQuery = queryKey.orEmpty()
        if (normalizedQuery.length < MIN_EXACT_GROUP_ONLY_QUERY_CHARS) return null
        return group
            .filter { candidate ->
                searchRanker.canonicalTitleKey(candidate.book) == normalizedQuery &&
                    sameValidatedBookIdentity(candidate, consensusAnchor)
            }
            .minWithOrNull(metadataCandidateComparator)
    }

    private fun queryScopedCatalogBackedGroup(
        group: List<ValidatedSearchCandidate>,
        catalogBackedGroup: List<ValidatedSearchCandidate>,
        queryKey: String?
    ): List<ValidatedSearchCandidate> {
        val normalizedQuery = queryKey.orEmpty()
        if (normalizedQuery.length < MIN_EXACT_GROUP_ONLY_QUERY_CHARS) return catalogBackedGroup
        val hasExactQueryCandidate = group.any { candidate ->
            searchRanker.canonicalTitleKey(candidate.book) == normalizedQuery
        }
        if (!hasExactQueryCandidate) return catalogBackedGroup
        val exactCatalogCandidates = catalogBackedGroup.filter { candidate ->
            searchRanker.canonicalTitleKey(candidate.book) == normalizedQuery
        }
        val scoped = if (exactCatalogCandidates.isEmpty()) {
            emptyList()
        } else {
            catalogBackedGroup.filter { candidate ->
                exactCatalogCandidates.any { exact -> sameValidatedBookIdentity(exact, candidate) }
            }
        }
        if (scoped.size != catalogBackedGroup.size) {
            AiBridgeTrace.event(
                "source_search_query_scoped_catalog",
                normalizedQuery,
                "before_${catalogBackedGroup.size}_after_${scoped.size}" +
                    "_exactCatalog_${exactCatalogCandidates.size}" +
                    "_exactCandidates_${group.count { candidate ->
                        searchRanker.canonicalTitleKey(candidate.book) == normalizedQuery
                    }}"
            )
        }
        return scoped
    }

    private fun displayPreviewMergedCandidate(
        group: List<ValidatedSearchCandidate>,
        queryKey: String?
    ): ValidatedSearchCandidate? {
        val previewGroup = group
            .filter { candidate -> searchCandidateTrustedForDisplayPreview(candidate) }
            .let { candidates ->
                if (queryKey.orEmpty().length >= MIN_EXACT_GROUP_ONLY_QUERY_CHARS) {
                    candidates.filter { candidate -> searchRanker.canonicalTitleKey(candidate.book) == queryKey }
                } else {
                    candidates
                }
            }
        val consensusGroup = trustedTitleAuthorConsensusGroup(previewGroup)
        val consensusSourceCount = consensusGroup.uniqueValidatedSearchSourceCount()
        if (consensusSourceCount < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT) return null
        if (consensusGroup.none { candidate -> searchPreviewCandidateHasLongLastChapter(candidate) }) {
            return null
        }
        val metadataGroup = consensusGroup.filter { candidate ->
            cleanIntro(candidate.book.intro).isNotBlank() || hasTrustedSearchCover(candidate)
        }
        if (metadataGroup.isEmpty()) return null
        val metadataCandidate = metadataGroup.minWithOrNull(metadataCandidateComparator)
            ?: consensusGroup.minWithOrNull(metadataCandidateComparator)
            ?: consensusGroup.first()
        val coverCandidate = metadataGroup
            .filter { candidate -> hasTrustedSearchCover(candidate) }
            .minWithOrNull(coverCandidateComparator)
        val selectedCoverQuality = coverCandidate?.trustedSearchCoverQuality() ?: metadataCandidate.coverQuality
        val displayAuthor = consensusGroup
            .map { candidate -> candidate.book.author }
            .fold(metadataCandidate.book.author) { current, author ->
                BookIdentity.preferredDisplayAuthor(current, author)
            }
        val selectedCoverCandidates = mergedSearchCoverCandidates(
            primary = coverCandidate?.book?.coverUrl ?: metadataCandidate.book.coverUrl,
            group = consensusGroup
        )
        val selectedBook = metadataCandidate.book.copy(
            author = displayAuthor,
            intro = metadataCandidate.book.intro,
            coverUrl = coverCandidate?.book?.coverUrl ?: metadataCandidate.book.coverUrl
        )
        val score = consensusGroup.maxOf { candidate -> candidate.ranked.score } +
            coverScore(selectedCoverQuality) +
            sourceQualityRouter.routeScoreBoost(selectedBook)
        val merged = metadataCandidate.copy(
            book = selectedBook,
            score = score,
            chapterCount = 0,
            coverQuality = selectedCoverQuality,
            validation = SEARCH_DETAIL_DISPLAY_PREVIEW_VALIDATION,
            resolved = null,
            pageCatalog = false,
            coverCandidates = selectedCoverCandidates
        )
        AiBridgeTrace.event(
            "source_search_display_preview_merged",
            merged.book.name,
            "trusted_${consensusSourceCount}" +
                "_metadata_${metadataGroup.uniqueValidatedSearchSourceCount()}" +
                "_cover_${sourceLabel(coverCandidate?.book ?: metadataCandidate.book).debugToken()}" +
                "_sources_${consensusGroup.joinToString("|") { candidate ->
                    sourceLabel(candidate.book).debugToken()
                }}"
        )
        rememberSearchSessionEvidence(merged.book, consensusGroup, emptyList())
        return merged
    }

    private fun searchPreviewCandidateHasLongLastChapter(candidate: ValidatedSearchCandidate): Boolean {
        val ordinal = chapterNormalizer.normalize(candidate.book.lastChapter.orEmpty()).ordinal ?: 0
        return ordinal > MIN_SEARCH_LONG_CATALOG_CHAPTERS
    }

    private fun readingCandidatesForConsensus(
        group: List<ValidatedSearchCandidate>,
        consensusKey: String,
        consensusAnchor: ValidatedSearchCandidate
    ): List<ValidatedSearchCandidate> {
        val titleKey = consensusKey.substringBefore('\n')
        val authorKey = consensusKey.substringAfter('\n', "")
        return group.filter { candidate ->
            if (!searchCandidateTrustedForReadingCatalog(candidate)) return@filter false
            val sameIdentity = searchRanker.canonicalTitleKey(candidate.book) == titleKey &&
                (
                    normalizedAuthor(candidate.book.author) == authorKey ||
                        BookIdentity.authorsCompatible(candidate.book.author, consensusAnchor.book.author)
                    )
            sameIdentity || sameBookByCatalogPrefix(consensusAnchor, candidate)
        }
    }

    private fun singleSourceExactLongCatalogFallback(
        group: List<ValidatedSearchCandidate>,
        catalogBackedGroup: List<ValidatedSearchCandidate>,
        queryKey: String?
    ): ValidatedSearchCandidate? {
        if (queryKey.isNullOrBlank()) return null
        val exactIdentityGroup = group.filter { candidate ->
            searchRanker.canonicalTitleKey(candidate.book) == queryKey &&
                normalizedAuthor(candidate.book.author).isNotBlank()
        }
        if (exactIdentityGroup.uniqueValidatedSearchSourceCount() < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT) {
            return null
        }
        return catalogBackedGroup
            .filter { candidate ->
                searchRanker.canonicalTitleKey(candidate.book) == queryKey &&
                    candidate.chapterCount > MIN_SEARCH_LONG_CATALOG_CHAPTERS
            }
            .minWithOrNull(validatedSearchComparatorForQuery(queryKey))
    }

    private fun trustedTitleAuthorConsensusGroup(
        candidates: List<ValidatedSearchCandidate>
    ): List<ValidatedSearchCandidate> {
        val groups = ArrayList<MutableList<ValidatedSearchCandidate>>()
        candidates.filter { candidate -> searchRanker.canonicalTitleKey(candidate.book).isNotBlank() }
            .forEach { candidate ->
                val existing = groups.firstOrNull { group ->
                    group.any { current -> sameValidatedTitleAuthorIdentity(current, candidate) }
                }
                if (existing == null) {
                    groups.add(mutableListOf(candidate))
                } else {
                    existing.add(candidate)
                }
            }
        return groups.filter { group ->
            group.any { candidate -> normalizedAuthor(candidate.book.author).isNotBlank() }
        }.sortedWith(
            compareByDescending<List<ValidatedSearchCandidate>> { group -> group.uniqueValidatedSearchSourceCount() }
                .thenByDescending { group -> group.maxOf { candidate -> candidate.score } }
                .thenBy { group -> group.minOf { candidate -> candidate.ranked.sourceIndex } }
        )
            .firstOrNull()
            .orEmpty()
    }

    private fun trustedCatalogEquivalentConsensusGroup(
        candidates: List<ValidatedSearchCandidate>
    ): List<ValidatedSearchCandidate> {
        val groups = ArrayList<MutableList<ValidatedSearchCandidate>>()
        candidates.filter { candidate -> searchRanker.canonicalTitleKey(candidate.book).isNotBlank() }
            .forEach { candidate ->
                val existing = groups.firstOrNull { group ->
                    group.any { current -> sameValidatedBookIdentity(current, candidate) }
                }
                if (existing == null) {
                    groups.add(mutableListOf(candidate))
                } else {
                    existing.add(candidate)
                }
            }
        return groups.filter { group ->
            group.any { candidate -> normalizedAuthor(candidate.book.author).isNotBlank() }
        }.sortedWith(
            compareByDescending<List<ValidatedSearchCandidate>> { group -> group.uniqueValidatedSearchSourceCount() }
                .thenByDescending { group -> group.maxOf { candidate -> candidate.score } }
                .thenBy { group -> group.minOf { candidate -> candidate.ranked.sourceIndex } }
        )
            .firstOrNull()
            .orEmpty()
    }

    private fun List<ValidatedSearchCandidate>.uniqueValidatedSearchSourceCount(): Int {
        return map { candidate -> candidate.book.source.sourceUrl.ifBlank { candidate.ranked.sourceIndex.toString() } }
            .toSet()
            .size
    }

    private fun mergedSearchCoverCandidates(
        primary: String?,
        group: List<ValidatedSearchCandidate>
    ): List<String> {
        val trusted = group
            .filter { candidate -> hasTrustedSearchCover(candidate) }
            .sortedWith(coverCandidateComparator)
            .flatMap { candidate -> listOf(candidate.book.coverUrl) + candidate.coverCandidates }
        return coverCandidateUrls(primary, trusted)
    }

    private fun validatedTitleAuthorConsensusKey(candidate: ValidatedSearchCandidate): String? {
        val titleKey = searchRanker.canonicalTitleKey(candidate.book)
        val authorKey = normalizedAuthor(candidate.book.author)
        if (titleKey.isBlank() || authorKey.isBlank()) return null
        return "$titleKey\n$authorKey"
    }

    private fun sameValidatedTitleAuthorIdentity(
        first: ValidatedSearchCandidate,
        second: ValidatedSearchCandidate
    ): Boolean {
        val firstTitle = searchRanker.canonicalTitleKey(first.book)
        val secondTitle = searchRanker.canonicalTitleKey(second.book)
        if (firstTitle.isBlank() || firstTitle != secondTitle) return false
        return BookIdentity.authorsCompatible(first.book.author, second.book.author)
    }

    private fun sameValidatedBookIdentity(
        first: ValidatedSearchCandidate,
        second: ValidatedSearchCandidate
    ): Boolean {
        return sameValidatedTitleAuthorIdentity(first, second) ||
            sameBookByCatalogPrefix(first, second)
    }

    private fun selectProgressReadingCandidate(
        candidates: List<ValidatedSearchCandidate>
    ): ValidatedSearchCandidate {
        val selected = candidates.minWith(progressReadingCandidateComparator)
        AiBridgeTrace.event(
            "source_search_progress_reading_candidate_selected",
            selected.book.name,
            "source_${sourceLabel(selected.book).debugToken()}" +
                "_chapters_${selected.chapterCount}" +
                "_cover_${selected.coverQuality.usable}" +
                "_validation_${selected.validation.debugToken()}"
        )
        return selected
    }

    private suspend fun selectReadingCandidate(
        candidates: List<ValidatedSearchCandidate>
    ): ValidatedSearchCandidate {
        val signals = candidates.map { candidate ->
            val readableChapters = candidate.resolved?.let { resolved ->
                probeCatalogTail(resolved)
                resolved.catalog.chapters
            }.orEmpty()
            val lastReadableOrdinal = lastChapterOrdinal(readableChapters)
            val tailOrdinalGapCount = tailOrdinalGapCount(readableChapters)
            ReadingCandidateSignal(
                candidate = candidate,
                readableChapterCount = readableChapters.size,
                lastReadableOrdinal = lastReadableOrdinal,
                tailOrdinalGapCount = tailOrdinalGapCount,
                tailContinuityScore = tailContinuityScore(lastReadableOrdinal, tailOrdinalGapCount)
            )
        }
        val selected = signals.minWith(readingCandidateSignalComparator)
        AiBridgeTrace.event(
            "source_search_reading_candidate_signals",
            selected.candidate.book.name,
            signals.sortedWith(readingCandidateSignalComparator).take(8).joinToString("|") { signal ->
                "${sourceLabel(signal.candidate.book).debugToken()}" +
                    ":readable_${signal.readableChapterCount}" +
                    ":last_${signal.lastReadableOrdinal}" +
                    ":gaps_${signal.tailOrdinalGapCount}" +
                    ":tailScore_${signal.tailContinuityScore}" +
                    ":raw_${signal.candidate.chapterCount}"
            }
        )
        AiBridgeTrace.event(
            "source_search_reading_candidate_selected",
            selected.candidate.book.name,
            "source_${sourceLabel(selected.candidate.book).debugToken()}" +
                "_readable_${selected.readableChapterCount}" +
                "_lastOrdinal_${selected.lastReadableOrdinal}" +
                "_tailGaps_${selected.tailOrdinalGapCount}" +
                "_tailScore_${selected.tailContinuityScore}" +
                "_raw_${selected.candidate.chapterCount}"
        )
        return selected.candidate
    }

    private fun publishableReadingCandidates(
        candidates: List<ValidatedSearchCandidate>,
        stage: String
    ): List<ValidatedSearchCandidate> {
        val longCatalogCandidates = candidates.filter { candidate ->
            candidate.chapterCount > MIN_SEARCH_LONG_CATALOG_CHAPTERS
        }
        if (longCatalogCandidates.isNotEmpty()) {
            val first = candidates.first()
            AiBridgeTrace.event(
                "source_search_reading_catalog_consensus",
                first.book.name,
                "stage_${stage}_mode_long_catalog" +
                    "_kept_${longCatalogCandidates.size}_total_${candidates.size}" +
                    "_sources_${longCatalogCandidates.uniqueValidatedSearchSourceCount()}" +
                    "_items_${longCatalogCandidates.joinToString("|") { candidate ->
                        "${sourceLabel(candidate.book).debugToken()}:${candidate.chapterCount}"
                    }}"
            )
            return longCatalogCandidates
        }
        val shortConsensus = shortCatalogConsensusCandidates(candidates)
        if (shortConsensus.isNotEmpty()) {
            val first = shortConsensus.first()
            AiBridgeTrace.event(
                "source_search_reading_catalog_consensus",
                first.book.name,
                "stage_${stage}_mode_short_four_source" +
                    "_kept_${shortConsensus.size}_total_${candidates.size}" +
                    "_sources_${shortConsensus.uniqueValidatedSearchSourceCount()}" +
                    "_items_${shortConsensus.joinToString("|") { candidate ->
                        "${sourceLabel(candidate.book).debugToken()}:${candidate.chapterCount}"
                    }}"
            )
            return shortConsensus
        }
        val first = candidates.firstOrNull() ?: return emptyList()
        AiBridgeTrace.event(
            "source_search_reading_catalog_consensus_deferred",
            first.book.name,
            "stage_${stage}_reason_short_catalog_needs_four_sources" +
                "_total_${candidates.size}" +
                "_sources_${candidates.uniqueValidatedSearchSourceCount()}" +
                "_items_${candidates.joinToString("|") { candidate ->
                    "${sourceLabel(candidate.book).debugToken()}:${candidate.chapterCount}"
                }}"
        )
        return emptyList()
    }

    private fun shortCatalogConsensusCandidates(
        candidates: List<ValidatedSearchCandidate>
    ): List<ValidatedSearchCandidate> {
        return shortCatalogConsensusGroup(candidates)
            .takeIf { group ->
                group.uniqueValidatedSearchSourceCount() >= SHORT_CATALOG_CONSENSUS_SOURCE_COUNT
            }
            .orEmpty()
    }

    private fun shortCatalogConsensusGroup(
        candidates: List<ValidatedSearchCandidate>
    ): List<ValidatedSearchCandidate> {
        val shortCandidates = candidates.filter { candidate ->
            candidate.chapterCount in 1..MIN_SEARCH_LONG_CATALOG_CHAPTERS &&
                candidate.resolved?.catalog?.chapters?.isNotEmpty() == true
        }
        return shortCandidates
            .map { seed ->
                shortCandidates.filter { candidate -> shortCatalogsRoughlySimilar(seed, candidate) }
            }
            .maxWithOrNull(
                compareBy<List<ValidatedSearchCandidate>> { group -> group.uniqueValidatedSearchSourceCount() }
                    .thenBy { group -> group.maxOf { candidate -> candidate.chapterCount } }
                    .thenBy { group -> group.maxOf { candidate -> candidate.score } }
            )
            .orEmpty()
    }

    private fun shortCatalogsRoughlySimilar(
        left: ValidatedSearchCandidate,
        right: ValidatedSearchCandidate
    ): Boolean {
        if (left === right) return true
        val leftChapters = left.resolved?.catalog?.chapters ?: return false
        val rightChapters = right.resolved?.catalog?.chapters ?: return false
        val compareCount = minOf(
            SEARCH_SHORT_CATALOG_COMPARE_CHAPTERS,
            leftChapters.size,
            rightChapters.size
        )
        if (compareCount <= 0) return false
        val leftKeys = catalogPrefixKeys(leftChapters, compareCount).toSet()
        val rightKeys = catalogPrefixKeys(rightChapters, compareCount).toSet()
        if (leftKeys.isEmpty() || rightKeys.isEmpty()) return false
        val overlap = leftKeys.count { key -> key in rightKeys }
        val required = maxOf(
            MIN_SEARCH_SHORT_CATALOG_MATCH_CHAPTERS.coerceAtMost(compareCount),
            (compareCount * MIN_SEARCH_SHORT_CATALOG_MATCH_PERCENT + 99) / 100
        )
        return overlap >= required
    }

    private fun hasTrustedSearchCover(candidate: ValidatedSearchCandidate): Boolean {
        return candidate.trustedSearchCoverQuality().usable
    }

    private fun ValidatedSearchCandidate.trustedSearchCoverQuality(): CoverQuality {
        if (coverQuality.usable) return coverQuality
        return if (BookCoverUrl.isLikelyImage(book.coverUrl)) {
            CoverQuality(true, MIN_COVER_WIDTH, MIN_COVER_HEIGHT, "trusted-url")
        } else {
            coverQuality
        }
    }

    private fun traceSearchTitleGroupRejected(
        group: List<ValidatedSearchCandidate>,
        reason: String
    ) {
        val first = group.firstOrNull() ?: return
        AiBridgeTrace.event(
            "source_search_group_rejected",
            first.book.name,
            "reason_${reason}_candidates_${group.size}" +
                "_trusted_${group.count { candidate -> searchCandidateTrustedForFirstDisplay(candidate) }}" +
                "_cover_${group.count { candidate -> hasTrustedSearchCover(candidate) }}" +
                "_intro_${group.count { candidate -> cleanIntro(candidate.book.intro).isNotBlank() }}" +
                "_authors_${group.take(5).joinToString("_") { candidate ->
                    normalizedAuthor(candidate.book.author).debugToken()
                }}" +
                "_validations_${group.take(5).joinToString("_") { candidate -> candidate.validation.debugToken() }}"
        )
    }

    private fun searchCandidateTrustedForFirstDisplay(candidate: ValidatedSearchCandidate): Boolean {
        return (searchCandidateTrustedForReadingCatalog(candidate) || searchCandidateTrustedForDisplayPreview(candidate)) &&
            normalizedAuthor(candidate.book.author).isNotBlank()
    }

    private fun searchCandidateTrustedForReadingCatalog(candidate: ValidatedSearchCandidate): Boolean {
        return searchCatalogValidated(candidate.chapterCount, candidate.validation) &&
            !candidate.pageCatalog &&
            candidate.resolved != null
    }

    private fun searchCandidateTrustedForDisplayMetadata(candidate: ValidatedSearchCandidate): Boolean {
        return candidate.resolved != null &&
            candidate.chapterCount >= MIN_SEARCH_READABLE_CATALOG_CHAPTERS &&
            normalizedAuthor(candidate.book.author).isNotBlank()
    }

    private fun searchCandidateTrustedForDisplayPreview(candidate: ValidatedSearchCandidate): Boolean {
        return candidate.validation == SEARCH_DETAIL_DISPLAY_PREVIEW_VALIDATION &&
            normalizedAuthor(candidate.book.author).isNotBlank()
    }

    private fun rememberSearchSessionEvidence(
        selectedBook: SourceBook,
        group: List<ValidatedSearchCandidate>,
        trustedGroup: List<ValidatedSearchCandidate>
    ) {
        rememberBookIdentityProfile(selectedBook, group)
        val waterfall = rememberBookContentWaterfall(selectedBook, group.map { candidate -> candidate.ranked })
        trustedGroup.mapNotNull { candidate -> candidate.resolved }
            .forEach { resolved -> promoteResolvedBookInWaterfall(waterfall, resolved) }
        Log.i(
            TAG,
            "operation=searchSessionEvidence provider=$providerName title=${selectedBook.name} " +
                "author=${selectedBook.author} trusted=${verifiedBookCount(waterfall)} candidates=${group.size}"
        )
    }

    private fun rememberBookIdentityProfile(
        selectedBook: SourceBook,
        group: List<ValidatedSearchCandidate>
    ): BookIdentityProfile {
        val evidenceBooks = searchEvidenceBooks(selectedBook, group)
        return rememberBookIdentityProfileFromEvidence(selectedBook, evidenceBooks)
    }

    private fun rememberBookIdentityProfileFromEvidence(
        selectedBook: SourceBook,
        evidenceBooks: List<SourceBook>
    ): BookIdentityProfile {
        val profile = synchronized(bookIdentityProfileLock) {
            val existing = evidenceBooks
                .asSequence()
                .mapNotNull { book -> bookIdentityProfilesBySourceBookKey[sourceBookKey(book)] }
                .firstOrNull()
                ?: bookIdentityProfiles.firstOrNull { profile ->
                    evidenceBooks.any { book -> bookMatchesIdentityProfile(profile, book) }
                }
            val current = existing ?: BookIdentityProfile(
                displayTitle = selectedBook.name,
                displayAuthor = cleanAuthor(selectedBook.author),
                waterfallKey = rawBookWaterfallKey(selectedBook)
            ).also { profile -> bookIdentityProfiles.add(profile) }
            evidenceBooks.forEach { book -> addBookToIdentityProfile(current, book) }
            current
        }
        AiBridgeTrace.event(
            "source_book_identity_profile",
            selectedBook.name,
            AiBridgeTrace.fields(
                "aliases" to synchronized(bookIdentityProfileLock) { profile.titleKeys.joinToString("|") },
                "authors" to synchronized(bookIdentityProfileLock) { profile.authorNames.joinToString("|") },
                "sources" to synchronized(bookIdentityProfileLock) { profile.sourceBookKeys.size },
                "waterfallKey" to profile.waterfallKey.debugToken()
            )
        )
        return profile
    }

    private fun searchEvidenceBooks(
        selectedBook: SourceBook,
        group: List<ValidatedSearchCandidate>
    ): List<SourceBook> {
        val books = ArrayList<SourceBook>()
        fun add(book: SourceBook?) {
            if (book == null) return
            if (books.none { existing -> sourceBookKey(existing) == sourceBookKey(book) && existing.name == book.name }) {
                books.add(book)
            }
        }
        add(selectedBook)
        group.forEach { candidate ->
            add(candidate.ranked.book)
            add(candidate.book)
            candidate.resolved?.let { resolved ->
                add(resolved.book)
                add(resolved.detail.book)
            }
        }
        return books
    }

    private fun addBookToIdentityProfile(profile: BookIdentityProfile, book: SourceBook) {
        val titleKey = searchRanker.canonicalTitleKey(book).ifBlank { normalizeHint(book.name) }
        if (titleKey.isNotBlank()) profile.titleKeys.add(titleKey)
        cleanAuthor(book.author).takeIf { author -> author.isNotBlank() }?.let { author ->
            profile.authorNames.add(author)
        }
        profile.sourceBookKeys.add(sourceBookKey(book))
        profile.rawWaterfallKeys.add(rawBookWaterfallKey(book))
        bookIdentityProfilesBySourceBookKey[sourceBookKey(book)] = profile
    }

    private fun bookIdentityProfileFor(book: SourceBook): BookIdentityProfile? {
        return synchronized(bookIdentityProfileLock) {
            bookIdentityProfilesBySourceBookKey[sourceBookKey(book)]?.let { return@synchronized it }
            val profile = bookIdentityProfiles.firstOrNull { candidate -> bookMatchesIdentityProfile(candidate, book) }
                ?: return@synchronized null
            addBookToIdentityProfile(profile, book)
            profile
        }
    }

    private fun bookMatchesIdentityProfile(profile: BookIdentityProfile, book: SourceBook): Boolean {
        val titleKey = searchRanker.canonicalTitleKey(book).ifBlank { normalizeHint(book.name) }
        if (titleKey.isBlank() || titleKey !in profile.titleKeys) return false
        val author = cleanAuthor(book.author)
        if (author.isBlank() || BookIdentity.isAnonymousAuthor(author)) return true
        val concreteAuthors = profile.authorNames.filter { candidate ->
            candidate.isNotBlank() && !BookIdentity.isAnonymousAuthor(candidate) && normalizedAuthor(candidate).isNotBlank()
        }
        if (concreteAuthors.isEmpty()) {
            return profile.authorNames.any { candidate -> BookIdentity.isAnonymousAuthor(candidate) }
        }
        return concreteAuthors.any { candidate -> BookIdentity.authorsCompatible(candidate, author) }
    }

    private fun certifiedIdentityAcceptsBook(original: SourceBook, candidate: SourceBook): Boolean {
        val profile = bookIdentityProfileFor(original) ?: return false
        return synchronized(bookIdentityProfileLock) {
            bookMatchesCertifiedIdentityProfile(profile, candidate)
        }
    }

    private fun certifiedIdentityTitleKeysFor(book: SourceBook): Set<String> {
        val profile = bookIdentityProfileFor(book) ?: return emptySet()
        return synchronized(bookIdentityProfileLock) {
            profile.titleKeys.toSet()
        }
    }

    private fun bookMatchesCertifiedIdentityProfile(profile: BookIdentityProfile, book: SourceBook): Boolean {
        val titleKey = searchRanker.canonicalTitleKey(book).ifBlank { normalizeHint(book.name) }
        if (titleKey.isBlank() || titleKey !in profile.titleKeys) return false
        val author = cleanAuthor(book.author)
        val concreteAuthors = profile.authorNames.filter { candidate ->
            candidate.isNotBlank() && !BookIdentity.isAnonymousAuthor(candidate) && normalizedAuthor(candidate).isNotBlank()
        }
        if (concreteAuthors.isEmpty()) {
            return author.isBlank() ||
                BookIdentity.isAnonymousAuthor(author) ||
                profile.authorNames.any { candidate -> BookIdentity.authorsCompatible(candidate, author) }
        }
        if (author.isBlank() || BookIdentity.isAnonymousAuthor(author)) return false
        return concreteAuthors.any { candidate -> BookIdentity.authorsCompatible(candidate, author) }
    }

    private suspend fun validateSearchTitleGroup(
        titleGroup: SearchTitleGroup,
        semaphore: Semaphore,
        allowEarlyReturn: Boolean,
        allowDisplayPreview: Boolean,
        queryKey: String,
        usePreferredProgressBudget: Boolean,
        skipInlineTailProbe: Boolean
    ): List<ValidatedSearchCandidate>? = supervisorScope {
        val groupStartedAt = System.currentTimeMillis()
        val maxValidationCandidates = validationCandidateLimitForTitleGroup(
            titleGroup = titleGroup,
            queryKey = queryKey,
            allowEarlyReturn = allowEarlyReturn
        )
        val exactOrPreferredTitle = titleGroup.titleKey == queryKey || usePreferredProgressBudget
        val plannedCandidateBatches = validationCandidateBatchesForTitle(
            titleGroup = titleGroup,
            maxValidationCandidates = maxValidationCandidates,
            allowEarlyReturn = allowEarlyReturn,
            queryKey = queryKey,
            preserveStrictRankOrder = allowEarlyReturn && exactOrPreferredTitle
        )
        val candidateBatches = if (allowEarlyReturn && exactOrPreferredTitle) {
            buildList {
                plannedCandidateBatches.forEach { batch ->
                    addValidationCandidateBatches(
                        label = batch.label,
                        candidates = batch.candidates,
                        batchSize = FIRST_DISPLAY_TRUSTED_SOURCE_COUNT
                    )
                }
            }
        } else if (!allowEarlyReturn) {
            val allPlanned = plannedCandidateBatches.flatMap { batch -> batch.candidates }
            val primaryCandidates = allPlanned.filter { ranked ->
                searchRanker.canonicalTitleKey(ranked.book) == titleGroup.titleKey
            }.ifEmpty { allPlanned }.take(maxValidationCandidates)
            val subtitleCandidates = allPlanned.filter { ranked ->
                searchRanker.canonicalTitleKey(ranked.book) != titleGroup.titleKey
            }
                .groupBy { ranked -> searchRanker.canonicalTitleKey(ranked.book) }
                .entries
                .filter { (subTitle, items) ->
                    items.uniqueSearchSourceCount() >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT ||
                        catalogAliasTitleMayNeedValidation(titleGroup.titleKey, subTitle)
                }
                .sortedByDescending { (_, items) -> items.uniqueSearchSourceCount() }
                .take(MAX_COMPLETED_SUBTITLE_GROUPS)
                .flatMap { (_, items) -> items.take(MAX_COMPLETED_SUBTITLE_VALIDATION_CANDIDATES) }
            buildList {
                addValidationCandidateBatches(
                    label = "front-tier",
                    candidates = primaryCandidates,
                    batchSize = MAX_COMPLETED_VALIDATION_BATCH_SIZE
                )
                addValidationCandidateBatches(
                    label = "subtitle",
                    candidates = subtitleCandidates,
                    batchSize = MAX_COMPLETED_VALIDATION_BATCH_SIZE
                )
            }
        } else {
            plannedCandidateBatches
        }
        val selectedCandidates = candidateBatches.flatMap { batch -> batch.candidates }
        if (selectedCandidates.isEmpty()) return@supervisorScope null
        traceSearchValidationPlan(titleGroup, selectedCandidates)
        AiBridgeTrace.event(
            "source_search_validation_group_started",
            titleGroup.identityKey.replace('\n', '@'),
            "total_${titleGroup.candidates.size}_selected_${selectedCandidates.size}" +
                "_batches_${candidateBatches.joinToString("|") { batch -> "${batch.label}:${batch.candidates.size}" }}" +
                "_early_${allowEarlyReturn}" +
                "_displayPreview_${allowDisplayPreview}"
        )
        if (allowDisplayPreview) {
            validateSearchDisplayPreviewGroup(
                titleGroup = titleGroup,
                candidates = selectedCandidates,
                semaphore = semaphore,
                queryKey = queryKey
            )?.let { preview ->
                return@supervisorScope preview
            }
        }
        val completed = ArrayList<ValidatedSearchCandidate>()
        val groupRequestScope = if (allowEarlyReturn) {
            newSourceRequestScope(
                operation = "searchValidationGroup",
                key = titleGroup.identityKey,
                parent = currentSourceRequestScope()
            )
        } else {
            null
        }
        var pending = mutableSetOf<SearchValidationCandidateTask>()
        try {
            val deadline = System.currentTimeMillis() + SEARCH_TITLE_GROUP_VALIDATION_TIMEOUT_MS
            var primaryMergedReady = false
            for ((batchIndex, batch) in candidateBatches.withIndex()) {
                if (!allowEarlyReturn && primaryMergedReady && !batch.label.startsWith("subtitle")) {
                    continue
                }
                if (System.currentTimeMillis() >= deadline) break
                val batchDeadline = minOf(
                    deadline,
                    System.currentTimeMillis() + searchValidationBatchTimeoutMs(
                        allowEarlyReturn = allowEarlyReturn,
                        exactOrPreferredTitle = exactOrPreferredTitle
                    )
                )
                AiBridgeTrace.event(
                    "source_search_validation_batch_started",
                    titleGroup.identityKey.replace('\n', '@'),
                    "label_${batch.label}_selected_${batch.candidates.size}" +
                        "_completedBefore_${completed.size}" +
                        "_batchTimeoutMs_${batchDeadline - System.currentTimeMillis()}" +
                        "_remainingMs_${deadline - System.currentTimeMillis()}"
                )
                pending = batch.candidates.map { ranked ->
                    val requestScope = newSourceRequestScope(
                        operation = "searchValidationCandidate",
                        key = sourceBookKey(ranked.book),
                        parent = groupRequestScope ?: currentSourceRequestScope()
                    )
                    SearchValidationCandidateTask(
                        requestScope = requestScope,
                        deferred = async(
                            SourceNetworkDispatchers.forScope(requestScope) +
                                sourceRequestContext(requestScope)
                        ) {
                            try {
                                validateSearchCandidateForTitle(
                                    ranked = ranked,
                                    titleGroup = titleGroup,
                                    semaphore = semaphore,
                                    skipInlineTailProbe = skipInlineTailProbe
                                )
                            } finally {
                                cancelSourceRequests(requestScope)
                            }
                        }
                    )
                }.toMutableSet()
                val completedBeforeBatch = completed.size
                var provisionalMerged: ValidatedSearchCandidate? = null
                var provisionalReadyAt = 0L
                while (pending.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    val batchCompleted = completed.size - completedBeforeBatch
                    val minCompletedForSoftEarly = searchProgressValidationMinCompletedBeforeEarlyReturn(
                        allowEarlyReturn = allowEarlyReturn,
                        exactOrPreferredTitle = exactOrPreferredTitle,
                        batchCandidateCount = batch.candidates.size
                    )
                    if (
                        allowEarlyReturn &&
                        provisionalMerged != null &&
                        batchCompleted >= minCompletedForSoftEarly
                    ) {
                        break
                    }
                    val remainingMs = if (allowEarlyReturn && provisionalMerged != null) {
                        minOf(
                            batchDeadline - now,
                            provisionalReadyAt + SEARCH_PROGRESS_VALIDATION_SOFT_GRACE_MS - now
                        )
                    } else {
                        batchDeadline - now
                    }
                    if (remainingMs <= 0) break
                    val next = withTimeoutOrNull(remainingMs) {
                        select<Pair<SearchValidationCandidateTask, ValidatedSearchCandidate>> {
                            pending.forEach { task ->
                                task.deferred.onAwait { value -> task to value }
                            }
                        }
                    } ?: break
                    pending.remove(next.first)
                    completed.add(next.second)
                    val merged = mergeValidatedTitleGroup(
                        group = completed,
                        fastForProgress = allowEarlyReturn,
                        displayPreviewQueryKey = queryKey
                    )
                    if (
                        allowEarlyReturn &&
                        merged != null &&
                        hasStrongSearchCoverage(merged) &&
                        searchProgressCandidateReady(merged)
                    ) {
                        if (provisionalMerged == null) {
                            provisionalReadyAt = System.currentTimeMillis()
                            AiBridgeTrace.event(
                                "source_search_validation_group_provisional",
                                titleGroup.identityKey.replace('\n', '@'),
                                "batch_${batch.label}" +
                                    "_completed_${completed.size}" +
                                    "_pending_${pending.size}" +
                                    "_merged_${merged.book.name.debugToken()}/${merged.chapterCount}/${merged.validation}" +
                                    "_durationMs_${provisionalReadyAt - groupStartedAt}"
                            )
                        }
                        provisionalMerged = merged
                        val updatedBatchCompleted = completed.size - completedBeforeBatch
                        if (updatedBatchCompleted < minCompletedForSoftEarly && pending.isNotEmpty()) {
                            continue
                        }
                        AiBridgeTrace.event(
                            "source_search_validation_group_finished",
                            titleGroup.identityKey.replace('\n', '@'),
                            "outcome_soft_early_batch_${batch.label}" +
                                "_completed_${completed.size}" +
                                "_cancelled_${pending.size}" +
                                "_merged_${merged.book.name.debugToken()}/${merged.chapterCount}/${merged.validation}" +
                                "_durationMs_${System.currentTimeMillis() - groupStartedAt}"
                        )
                        cancelAndDrainSearchValidationTasks(pending.toList())
                        pending.clear()
                        return@supervisorScope completed.toList()
                    }
                }
                val batchOutcome = if (pending.isNotEmpty()) "timeout" else "completed"
                val cancelled = pending.size
                cancelAndDrainSearchValidationTasks(pending.toList())
                pending.clear()
                val merged = mergeValidatedTitleGroup(
                    group = completed,
                    fastForProgress = allowEarlyReturn,
                    displayPreviewQueryKey = queryKey
                )
                AiBridgeTrace.event(
                    "source_search_validation_batch_finished",
                    titleGroup.identityKey.replace('\n', '@'),
                    "label_${batch.label}_outcome_${batchOutcome}" +
                        "_batchCompleted_${completed.size - completedBeforeBatch}" +
                        "_totalCompleted_${completed.size}" +
                        "_cancelled_${cancelled}" +
                        "_merged_${merged?.book?.name.orEmpty().debugToken()}/${merged?.chapterCount ?: 0}/${merged?.validation.orEmpty()}" +
                        "_durationMs_${System.currentTimeMillis() - groupStartedAt}"
                )
                if (merged != null && !allowEarlyReturn) {
                    primaryMergedReady = true
                    val hasPendingSubtitleBatch = candidateBatches.drop(batchIndex + 1)
                        .any { remaining -> remaining.label.startsWith("subtitle") }
                    if (!hasPendingSubtitleBatch) {
                        AiBridgeTrace.event(
                            "source_search_validation_group_finished",
                            titleGroup.identityKey.replace('\n', '@'),
                            "outcome_ready_batch_${batch.label}" +
                                "_completed_${completed.size}" +
                                "_merged_${merged.book.name.debugToken()}/${merged.chapterCount}/${merged.validation}" +
                                "_durationMs_${System.currentTimeMillis() - groupStartedAt}"
                        )
                        return@supervisorScope completed.toList()
                    }
                }
            }
            groupRequestScope?.let { cancelSourceRequests(it) }
            val merged = mergeValidatedTitleGroup(
                group = completed,
                fastForProgress = allowEarlyReturn,
                displayPreviewQueryKey = queryKey
            )
            AiBridgeTrace.event(
                "source_search_validation_group_finished",
                titleGroup.identityKey.replace('\n', '@'),
                "outcome_exhausted_completed_${completed.size}" +
                    "_merged_${merged?.book?.name.orEmpty().debugToken()}/${merged?.chapterCount ?: 0}/${merged?.validation.orEmpty()}" +
                    "_durationMs_${System.currentTimeMillis() - groupStartedAt}"
            )
            completed.takeIf { it.isNotEmpty() }?.toList()
        } finally {
            cancelAndDrainSearchValidationTasks(pending.toList())
            pending.clear()
            groupRequestScope?.let { cancelSourceRequests(it) }
        }
    }

    private suspend fun cancelAndDrainSearchValidationTasks(tasks: List<SearchValidationCandidateTask>) {
        if (tasks.isEmpty()) return
        tasks.forEach { task -> cancelSourceRequests(task.requestScope) }
        tasks.forEach { task -> task.deferred.cancel() }
        withContext(NonCancellable) {
            tasks.map { task -> task.deferred }.joinAll()
        }
    }

    private suspend fun validateSearchDisplayPreviewGroup(
        titleGroup: SearchTitleGroup,
        candidates: List<RankedSearchBook>,
        semaphore: Semaphore,
        queryKey: String
    ): List<ValidatedSearchCandidate>? = supervisorScope {
        val previewStartedAt = System.currentTimeMillis()
        val previewCandidates = candidates
            .distinctBy { ranked -> searchValidationSourceKey(ranked) }
            .take(MAX_SEARCH_DISPLAY_PREVIEW_VALIDATION_CANDIDATES)
        if (previewCandidates.size < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT) return@supervisorScope null
        AiBridgeTrace.event(
            "source_search_display_preview_started",
            titleGroup.identityKey.replace('\n', '@'),
            "selected_${previewCandidates.size}" +
                "_sources_${previewCandidates.joinToString("|") { ranked ->
                    sourceLabel(ranked.book).debugToken()
                }}"
        )
        val completed = ArrayList<ValidatedSearchCandidate>()
        val pending = previewCandidates.map { ranked ->
            async {
                validateSearchCandidateForTitle(
                    ranked = ranked,
                    titleGroup = titleGroup,
                    semaphore = semaphore,
                    displayPreviewOnly = true
                )
            }
        }.toMutableSet()
        try {
            withTimeoutOrNull(SEARCH_DISPLAY_PREVIEW_TOTAL_TIMEOUT_MS) {
                while (pending.isNotEmpty()) {
                    val next = select<Pair<Deferred<ValidatedSearchCandidate>, ValidatedSearchCandidate>> {
                        pending.forEach { deferred ->
                            deferred.onAwait { value -> deferred to value }
                        }
                    }
                    pending.remove(next.first)
                    completed.add(next.second)
                    val merged = mergeValidatedTitleGroup(
                        group = completed,
                        fastForProgress = true,
                        displayPreviewQueryKey = queryKey
                    )
                    if (merged != null && searchProgressCandidateReady(merged)) {
                        AiBridgeTrace.event(
                            "source_search_display_preview_ready",
                            titleGroup.identityKey.replace('\n', '@'),
                            "completed_${completed.size}" +
                                "_pending_${pending.size}" +
                                "_merged_${merged.book.name.debugToken()}" +
                                "_durationMs_${System.currentTimeMillis() - previewStartedAt}"
                        )
                        return@withTimeoutOrNull
                    }
                }
            }
        } finally {
            val cancelled = pending.count { deferred -> !deferred.isCompleted }
            pending.forEach { deferred ->
                if (!deferred.isCompleted) deferred.cancel()
            }
            if (cancelled > 0) {
                AiBridgeTrace.event(
                    "source_search_display_preview_cancelled",
                    titleGroup.identityKey.replace('\n', '@'),
                    "completed_${completed.size}" +
                        "_cancelled_${cancelled}" +
                        "_durationMs_${System.currentTimeMillis() - previewStartedAt}"
                )
            }
        }
        val merged = mergeValidatedTitleGroup(
            group = completed,
            fastForProgress = true,
            displayPreviewQueryKey = queryKey
        )
        if (merged != null && searchProgressCandidateReady(merged)) {
            AiBridgeTrace.event(
                "source_search_validation_group_finished",
                titleGroup.identityKey.replace('\n', '@'),
                "outcome_display_preview" +
                    "_completed_${completed.size}" +
                    "_merged_${merged.book.name.debugToken()}/${merged.chapterCount}/${merged.validation}" +
                    "_durationMs_${System.currentTimeMillis() - previewStartedAt}"
            )
            completed
        } else {
            AiBridgeTrace.event(
                "source_search_display_preview_deferred",
                titleGroup.identityKey.replace('\n', '@'),
                "completed_${completed.size}" +
                    "_durationMs_${System.currentTimeMillis() - previewStartedAt}"
            )
            null
        }
    }

    private fun validationCandidateLimitForTitleGroup(
        titleGroup: SearchTitleGroup,
        queryKey: String,
        allowEarlyReturn: Boolean
    ): Int {
        val isExactTitle = titleGroup.titleKey == queryKey
        if (!allowEarlyReturn) {
            return if (isExactTitle) {
                MAX_SEARCH_VALIDATION_CANDIDATES_PER_TITLE
            } else {
                MAX_COMPLETED_RELATED_VALIDATION_CANDIDATES_PER_TITLE
            }
        }
        val sourceCount = titleGroup.candidates.uniqueSearchSourceCount()
        return if (isExactTitle && sourceCount >= SEARCH_PROGRESS_EXPANDED_VALIDATION_MIN_SOURCES) {
            MAX_EXPANDED_PROGRESS_SEARCH_VALIDATION_CANDIDATES_PER_TITLE
        } else {
            MAX_PROGRESS_SEARCH_VALIDATION_CANDIDATES_PER_TITLE
        }
    }

    private fun searchValidationBatchTimeoutMs(
        allowEarlyReturn: Boolean,
        exactOrPreferredTitle: Boolean
    ): Long {
        return when {
            allowEarlyReturn && exactOrPreferredTitle -> searchProgressExactValidationBatchTimeoutMs
            allowEarlyReturn -> SEARCH_PROGRESS_VALIDATION_BATCH_TIMEOUT_MS
            else -> SEARCH_VALIDATION_BATCH_TIMEOUT_MS
        }
    }

    private fun searchProgressValidationMinCompletedBeforeEarlyReturn(
        allowEarlyReturn: Boolean,
        exactOrPreferredTitle: Boolean,
        batchCandidateCount: Int
    ): Int {
        val target = if (allowEarlyReturn && exactOrPreferredTitle) {
            FIRST_DISPLAY_TRUSTED_SOURCE_COUNT
        } else {
            SEARCH_PROGRESS_VALIDATION_MIN_COMPLETED_BEFORE_EARLY_RETURN
        }
        return minOf(batchCandidateCount, target)
    }

    private suspend fun validateSearchCandidateForTitle(
        ranked: RankedSearchBook,
        titleGroup: SearchTitleGroup,
        semaphore: Semaphore,
        displayPreviewOnly: Boolean = false,
        skipInlineTailProbe: Boolean = false
    ): ValidatedSearchCandidate {
        val queuedAt = System.currentTimeMillis()
        var acquired = false
        return try {
            semaphore.acquire()
            acquired = true
            val permitWaitMs = System.currentTimeMillis() - queuedAt
            try {
                validateSearchCandidate(
                    ranked = ranked,
                    authorConsensus = titleGroup.authorConsensus[normalizedAuthor(ranked.book.author)] ?: 0,
                    permitWaitMs = permitWaitMs,
                    displayPreviewOnly = displayPreviewOnly,
                    skipInlineTailProbe = skipInlineTailProbe
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                AiBridgeTrace.event(
                    "source_search_validation_error",
                    ranked.book.name,
                    "error_${error.javaClass.simpleName}_message_${error.message.orEmpty().debugToken()}" +
                        "_source_${sourceLabel(ranked.book).debugToken()}" +
                        "_permitWaitMs_${permitWaitMs}"
                )
                fallbackValidatedSearchCandidate(ranked)
            }
        } finally {
            if (acquired) semaphore.release()
        }
    }

    private fun hasStrongSearchCoverage(candidate: ValidatedSearchCandidate): Boolean {
        return searchCatalogValidated(candidate.chapterCount, candidate.validation) ||
            candidate.validation == SEARCH_DETAIL_DISPLAY_PREVIEW_VALIDATION
    }

    private fun validationCandidateBatchesForTitle(
        titleGroup: SearchTitleGroup,
        maxValidationCandidates: Int,
        allowEarlyReturn: Boolean,
        queryKey: String,
        preserveStrictRankOrder: Boolean
    ): List<SearchValidationCandidateBatch> {
        return validationCandidateBatchesForTitle(
            group = titleGroup.candidates,
            maxValidationCandidates = maxValidationCandidates,
            allowEarlyReturn = allowEarlyReturn,
            titleKey = titleGroup.titleKey,
            authorKey = searchIdentityAuthorKey(titleGroup.identityKey),
            queryKey = queryKey,
            preserveStrictRankOrder = preserveStrictRankOrder
        )
    }

    private fun validationCandidateBatchesForTitle(
        group: List<RankedSearchBook>,
        maxValidationCandidates: Int,
        allowEarlyReturn: Boolean
    ): List<SearchValidationCandidateBatch> {
        return validationCandidateBatchesForTitle(
            group = group,
            maxValidationCandidates = maxValidationCandidates,
            allowEarlyReturn = allowEarlyReturn,
            titleKey = null,
            authorKey = null,
            queryKey = null,
            preserveStrictRankOrder = false
        )
    }

    private fun validationCandidateBatchesForTitle(
        group: List<RankedSearchBook>,
        maxValidationCandidates: Int,
        allowEarlyReturn: Boolean,
        titleKey: String?,
        authorKey: String?,
        queryKey: String?,
        preserveStrictRankOrder: Boolean
    ): List<SearchValidationCandidateBatch> {
        val frontTierCandidates = group.filter { ranked -> searchValidationTier(ranked) <= 2 }
        val supplementTierCandidates = group.filter { ranked -> searchValidationTier(ranked) > 2 }
        val frontCandidates = normalizeValidationCandidatesForMode(
            orderedValidationCandidatesForTitle(
                group = frontTierCandidates,
                spreadLimit = maxValidationCandidates,
                titleKey = titleKey,
                authorKey = authorKey,
                queryKey = queryKey,
                preserveStrictRankOrder = preserveStrictRankOrder
            ),
            allowEarlyReturn
        )
        val frontKeys = frontCandidates.mapTo(LinkedHashSet()) { ranked -> searchValidationCandidateKey(ranked) }
        val supplementCandidates = normalizeValidationCandidatesForMode(
            orderedValidationCandidatesForTitle(
                group = supplementTierCandidates,
                spreadLimit = maxValidationCandidates,
                titleKey = titleKey,
                authorKey = authorKey,
                queryKey = queryKey,
                preserveStrictRankOrder = preserveStrictRankOrder
            ),
            allowEarlyReturn
        )
            .filterNot { ranked -> searchValidationCandidateKey(ranked) in frontKeys }
        return buildList {
            addValidationCandidateBatches("front-tier", frontCandidates, maxValidationCandidates)
            addValidationCandidateBatches("tier3-supplement", supplementCandidates, maxValidationCandidates)
        }
    }

    private fun MutableList<SearchValidationCandidateBatch>.addValidationCandidateBatches(
        label: String,
        candidates: List<RankedSearchBook>,
        batchSize: Int
    ) {
        if (candidates.isEmpty() || batchSize <= 0) return
        candidates.chunked(batchSize).forEachIndexed { index, batch ->
            val suffix = if (index == 0) "" else "-${index + 1}"
            add(SearchValidationCandidateBatch(label + suffix, batch))
        }
    }

    private fun normalizeValidationCandidatesForMode(
        candidates: List<RankedSearchBook>,
        allowEarlyReturn: Boolean
    ): List<RankedSearchBook> {
        return candidates.distinctBy { ranked -> searchValidationSourceKey(ranked) }
    }

    private fun validationCandidatesForTitle(group: List<RankedSearchBook>): List<RankedSearchBook> {
        return validationCandidatesForTitle(
            group = group,
            limit = MAX_SEARCH_VALIDATION_CANDIDATES_PER_TITLE
        )
    }

    private fun validationCandidatesForTitle(
        group: List<RankedSearchBook>,
        limit: Int
    ): List<RankedSearchBook> {
        return orderedValidationCandidatesForTitle(group, limit).take(limit)
    }

    private fun orderedValidationCandidatesForTitle(
        group: List<RankedSearchBook>,
        spreadLimit: Int,
        titleKey: String? = null,
        authorKey: String? = null,
        queryKey: String? = null,
        preserveStrictRankOrder: Boolean = false
    ): List<RankedSearchBook> {
        if (group.isEmpty() || spreadLimit <= 0) return emptyList()
        val limit = maxOf(1, spreadLimit)
        val targetTitle = titleKey.orEmpty()
        val targetAuthor = authorKey.orEmpty()
        val normalizedQuery = queryKey.orEmpty()
        // Source quality is updated concurrently as sibling validation jobs finish. Reading it from
        // a comparator lets the same candidate change rank during TimSort, which violates the
        // comparator contract. Snapshot every ordering key once before sorting.
        val orderedGroup = group.mapIndexed { originalIndex, ranked ->
            SearchValidationOrderSnapshot(
                ranked = ranked,
                identityPriority = validationCandidateIdentityPriority(
                    ranked,
                    targetTitle,
                    targetAuthor,
                    normalizedQuery
                ),
                hasPositiveHint = searchValidationHints.hasFreshPositive(searchValidationCacheKey(ranked.book)),
                sourcePriority = sourcePriorityIndex(ranked.book.source, ranked.book.name),
                score = ranked.score,
                sourceIndex = ranked.sourceIndex,
                resultIndex = ranked.resultIndex,
                name = ranked.book.name,
                originalIndex = originalIndex
            )
        }.sortedWith(
            compareBy<SearchValidationOrderSnapshot> { snapshot -> snapshot.identityPriority }
                .thenByDescending { snapshot -> snapshot.hasPositiveHint }
                .thenBy { snapshot -> snapshot.sourcePriority }
                .thenByDescending { snapshot -> snapshot.score }
                .thenBy { snapshot -> snapshot.sourceIndex }
                .thenBy { snapshot -> snapshot.resultIndex }
                .thenBy { snapshot -> snapshot.name.length }
                .thenBy { snapshot -> snapshot.name }
                .thenBy { snapshot -> snapshot.originalIndex }
        ).map { snapshot -> snapshot.ranked }
        if (preserveStrictRankOrder) {
            return orderedGroup.distinctBy { ranked -> searchValidationCandidateKey(ranked) }
        }
        val spreadCandidates = spreadValidationCandidates(
            orderedGroup,
            limit
        )
        val priorityCandidates = orderedGroup.take(minOf(MAX_VALIDATION_PRIORITY_PER_TITLE, limit))
        return (spreadCandidates +
            priorityCandidates +
            orderedGroup.take(MAX_VALIDATION_PER_TITLE) +
            orderedGroup.filter { ranked -> BookCoverUrl.isLikelyImage(ranked.book.coverUrl) }
                .take(MAX_VALIDATION_COVER_FALLBACK_PER_TITLE) +
            orderedGroup)
            .distinctBy { ranked ->
                searchValidationCandidateKey(ranked)
            }
    }

    private fun validationCandidateIdentityPriority(
        ranked: RankedSearchBook,
        targetTitle: String,
        targetAuthor: String,
        queryKey: String
    ): Int {
        val candidateTitle = searchRanker.canonicalTitleKey(ranked.book)
        val authorCompatible = targetAuthor.isBlank() ||
            BookIdentity.authorsCompatible(ranked.book.author, targetAuthor)
        return when {
            targetTitle.isNotBlank() && candidateTitle == targetTitle && authorCompatible -> 0
            queryKey.isNotBlank() && candidateTitle == queryKey && authorCompatible -> 1
            targetTitle.isNotBlank() && candidateTitle == targetTitle -> 2
            targetTitle.isNotBlank() &&
                sameOrContainedSearchKey(targetTitle, candidateTitle) &&
                authorCompatible -> 3
            targetTitle.isNotBlank() &&
                catalogAliasTitleMayNeedValidation(targetTitle, candidateTitle) &&
                authorCompatible -> 4
            else -> 5
        }
    }

    private fun searchIdentityAuthorKey(identityKey: String): String {
        return if (identityKey.contains('\n')) {
            identityKey.substringAfter('\n', "")
        } else {
            ""
        }
    }

    private fun spreadValidationCandidates(
        group: List<RankedSearchBook>,
        limit: Int
    ): List<RankedSearchBook> {
        if (group.size <= limit || limit <= 1) return group.take(limit)
        val lastIndex = group.lastIndex
        val slots = limit - 1
        return (0 until limit)
            .map { slot -> group[(slot * lastIndex) / slots] }
            .distinctBy { ranked -> searchValidationCandidateKey(ranked) }
    }

    private fun searchValidationTier(ranked: RankedSearchBook): Int {
        return sourceQualityRouter.sourceDebugSnapshot(ranked.book.source).tier
    }

    private fun searchValidationCandidateKey(ranked: RankedSearchBook): String {
        return ranked.book.source.sourceUrl + "\n" + ranked.book.bookUrl
    }

    private fun searchValidationSourceKey(ranked: RankedSearchBook): String {
        return ranked.book.source.sourceUrl.ifBlank { ranked.sourceIndex.toString() }
    }

    private fun traceSearchValidationPlan(
        titleGroup: SearchTitleGroup,
        candidates: List<RankedSearchBook>
    ) {
        val first = candidates.firstOrNull()?.book ?: titleGroup.candidates.firstOrNull()?.book ?: return
        AiBridgeTrace.event(
                "source_search_validation_plan",
            first.name,
            "identity_${titleGroup.identityKey.replace('\n', '@').debugToken()}" +
                "_total_${titleGroup.candidates.size}_selected_${candidates.size}" +
                "_items_${candidates.take(8).joinToString("__") { ranked ->
                    "${sourceLabel(ranked.book)}/idx_${ranked.sourceIndex}/${normalizedAuthor(ranked.book.author)}/" +
                        "cover_${BookCoverUrl.isLikelyImage(ranked.book.coverUrl)}"
                }.debugToken()}"
        )
    }

    private suspend fun validateSearchCandidate(
        ranked: RankedSearchBook,
        authorConsensus: Int,
        permitWaitMs: Long,
        displayPreviewOnly: Boolean = false,
        skipInlineTailProbe: Boolean = false
    ): ValidatedSearchCandidate {
        val candidateStartedAt = System.currentTimeMillis()
        val cacheKey = searchValidationCacheKey(ranked.book)
        searchValidationCache[cacheKey]?.let { cached ->
            AiBridgeTrace.event(
                "source_search_validation_cache_hit",
                ranked.book.name,
                "source_${sourceLabel(ranked.book).debugToken()}_validation_${cached.validation}" +
                    "_chapters_${cached.chapterCount}_cover_${cached.coverQuality.usable}"
            )
            traceSearchValidationCandidateTiming(
                name = ranked.book.name,
                source = sourceLabel(ranked.book),
                outcome = "cache-hit",
                permitWaitMs = permitWaitMs,
                lockWaitMs = 0L,
                detailMs = 0L,
                catalogMs = 0L,
                tailMs = 0L,
                workMs = System.currentTimeMillis() - candidateStartedAt,
                validation = cached.validation,
                chapterCount = cached.chapterCount,
                tailContent = 0
            )
            return rebaseValidatedSearchCandidate(cached, ranked, authorConsensus)
        }
        val lock = synchronized(searchValidationLocks) {
            searchValidationLocks.getOrPut(cacheKey) { Mutex() }
        }
        val lockStartedAt = System.currentTimeMillis()
        return lock.withLock {
            val lockWaitMs = System.currentTimeMillis() - lockStartedAt
            searchValidationCache[cacheKey]?.let { cached ->
                AiBridgeTrace.event(
                    "source_search_validation_cache_hit",
                    ranked.book.name,
                    "source_${sourceLabel(ranked.book).debugToken()}_validation_${cached.validation}" +
                        "_chapters_${cached.chapterCount}_cover_${cached.coverQuality.usable}"
                )
                traceSearchValidationCandidateTiming(
                    name = ranked.book.name,
                    source = sourceLabel(ranked.book),
                    outcome = "cache-hit-after-lock",
                    permitWaitMs = permitWaitMs,
                    lockWaitMs = lockWaitMs,
                    detailMs = 0L,
                    catalogMs = 0L,
                    tailMs = 0L,
                    workMs = System.currentTimeMillis() - candidateStartedAt,
                    validation = cached.validation,
                    chapterCount = cached.chapterCount,
                    tailContent = 0
                )
                return@withLock rebaseValidatedSearchCandidate(cached, ranked, authorConsensus)
            }
            if (!displayPreviewOnly) {
                searchValidationHints.freshNegative(cacheKey)?.let { validation ->
                    AiBridgeTrace.event(
                        "source_search_validation_hint_skip",
                        ranked.book.name,
                        AiBridgeTrace.fields(
                            "source" to sourceLabel(ranked.book).debugToken(),
                            "validation" to validation
                        )
                    )
                    return@withLock negativeHintValidatedSearchCandidate(ranked, authorConsensus, validation)
                }
            }
            val validated = validateSearchCandidateUncached(
                ranked,
                authorConsensus,
                permitWaitMs,
                lockWaitMs,
                displayPreviewOnly,
                skipInlineTailProbe
            )
            val requestActive = coroutineContext[Job]?.isActive != false &&
                currentSourceRequestScope()?.isCancelledInChain() != true
            if (!displayPreviewOnly && !skipInlineTailProbe && validated.cacheableSearchValidation()) {
                if (requestActive) {
                    searchValidationCache[cacheKey] = validated
                }
            }
            if (!displayPreviewOnly && requestActive) {
                if (validated.validation in SourceSearchValidationHints.NEGATIVE_VALIDATIONS) {
                    searchValidationHints.recordNegative(cacheKey, validated.validation)
                } else if (searchCatalogValidated(validated.chapterCount, validated.validation)) {
                    searchValidationHints.recordPositive(cacheKey, validated.validation, validated.chapterCount)
                }
            }
            validated
        }
    }

    private suspend fun validateSearchCandidateUncached(
        ranked: RankedSearchBook,
        authorConsensus: Int,
        permitWaitMs: Long,
        lockWaitMs: Long,
        displayPreviewOnly: Boolean = false,
        skipInlineTailProbe: Boolean = false
    ): ValidatedSearchCandidate {
        val validationStartedAt = System.currentTimeMillis()
        // Lazy: building the fallback records "unvalidated" quality evidence, which must only happen when the
        // fallback is actually the outcome (it used to be recorded for every validation, successful or not).
        val fallback by lazy { fallbackValidatedSearchCandidate(ranked, authorConsensus) }
        val validated = withTimeoutOrNull(searchValidationTimeoutMs) {
            val detailStartedAt = System.currentTimeMillis()
            val detailResult = if (displayPreviewOnly) {
                withTimeoutOrNull(SEARCH_DISPLAY_PREVIEW_DETAIL_TIMEOUT_MS) {
                    engine.getBookDetail(ranked.book)
                }
            } else {
                engine.getBookDetail(ranked.book)
            }
            val detail = when (val value = detailResult) {
                is EngineResult.Success -> {
                    value.value
                }
                null -> {
                    AiBridgeTrace.event(
                        "source_search_validation",
                        ranked.book.name,
                        "source_${sourceLabel(ranked.book).debugToken()}_validation_display-preview-timeout" +
                            "_detailMs_${System.currentTimeMillis() - detailStartedAt}" +
                            "_permitWaitMs_${permitWaitMs}_lockWaitMs_${lockWaitMs}" +
                            "_durationMs_${System.currentTimeMillis() - validationStartedAt}"
                    )
                    traceSearchValidationCandidateTiming(
                        name = ranked.book.name,
                        source = sourceLabel(ranked.book),
                        outcome = "display-preview-timeout",
                        permitWaitMs = permitWaitMs,
                        lockWaitMs = lockWaitMs,
                        detailMs = System.currentTimeMillis() - detailStartedAt,
                        catalogMs = 0L,
                        tailMs = 0L,
                        workMs = System.currentTimeMillis() - validationStartedAt,
                        validation = "display-preview-timeout",
                        chapterCount = 0,
                        tailContent = 0
                    )
                    return@withTimeoutOrNull fallback.copy(validation = "display-preview-timeout")
                }
                is EngineResult.Failure -> {
                    AiBridgeTrace.event(
                        "source_search_validation",
                        ranked.book.name,
                        "source_${sourceLabel(ranked.book).debugToken()}_validation_detail-failed" +
                            "_detailMs_${System.currentTimeMillis() - detailStartedAt}" +
                            "_permitWaitMs_${permitWaitMs}_lockWaitMs_${lockWaitMs}" +
                            "_durationMs_${System.currentTimeMillis() - validationStartedAt}"
                    )
                    traceSearchValidationCandidateTiming(
                        name = ranked.book.name,
                        source = sourceLabel(ranked.book),
                        outcome = "detail-failed",
                        permitWaitMs = permitWaitMs,
                        lockWaitMs = lockWaitMs,
                        detailMs = System.currentTimeMillis() - detailStartedAt,
                        catalogMs = 0L,
                        tailMs = 0L,
                        workMs = System.currentTimeMillis() - validationStartedAt,
                        validation = "detail-failed",
                        chapterCount = 0,
                        tailContent = 0
                    )
                    return@withTimeoutOrNull fallback.copy(
                        score = fallback.score - DETAIL_FAILURE_PENALTY,
                        validation = "detail-failed"
                    )
                }
            }
            if (detailAgreementScore(ranked.book, detail) < 0) {
                AiBridgeTrace.event(
                    "source_search_validation",
                    ranked.book.name,
                    "validation_detail-title-mismatch_source_${sourceLabel(ranked.book).debugToken()}" +
                        "_detailMs_${System.currentTimeMillis() - detailStartedAt}" +
                        "_permitWaitMs_${permitWaitMs}_lockWaitMs_${lockWaitMs}" +
                        "_durationMs_${System.currentTimeMillis() - validationStartedAt}"
                )
                traceSearchValidationCandidateTiming(
                    name = ranked.book.name,
                    source = sourceLabel(ranked.book),
                    outcome = "detail-title-mismatch",
                    permitWaitMs = permitWaitMs,
                    lockWaitMs = lockWaitMs,
                    detailMs = System.currentTimeMillis() - detailStartedAt,
                    catalogMs = 0L,
                    tailMs = 0L,
                    workMs = System.currentTimeMillis() - validationStartedAt,
                    validation = "detail-title-mismatch",
                    chapterCount = 0,
                    tailContent = 0
                )
                return@withTimeoutOrNull fallback.copy(
                    score = 0,
                    validation = "detail-title-mismatch"
                )
            }
            val detailMs = System.currentTimeMillis() - detailStartedAt
            val enrichedBook = detail.toSearchBook(ranked.book)
            val coverQuality = searchValidationCoverQuality(enrichedBook)
            val coverCandidates = coverCandidateUrls(enrichedBook.coverUrl, listOf(ranked.book.coverUrl))
            if (displayPreviewOnly) {
                val score = ranked.score +
                    coverScore(coverQuality) +
                    detailAgreementScore(ranked.book, detail) +
                    sourceQualityRouter.routeScoreBoost(enrichedBook)
                val validated = ValidatedSearchCandidate(
                    ranked = ranked,
                    book = enrichedBook,
                    score = score,
                    chapterCount = 0,
                    freshnessHint = 0,
                    duplicateCount = 0,
                    coverQuality = coverQuality,
                    authorConsensus = authorConsensus,
                    validation = SEARCH_DETAIL_DISPLAY_PREVIEW_VALIDATION,
                    resolved = null,
                    pageCatalog = false,
                    coverCandidates = coverCandidates
                )
                AiBridgeTrace.event(
                    "source_search_validation",
                    enrichedBook.name,
                    "source_${sourceLabel(enrichedBook).debugToken()}_validation_${validated.validation}" +
                        "_author_${normalizedAuthor(enrichedBook.author).debugToken()}" +
                        "_chapters_0_tailContent_0" +
                        "_cover_${coverQuality.usable}_${coverQuality.reason.debugToken()}" +
                        "_pageCatalog_false" +
                        "_intro_${cleanIntro(enrichedBook.intro).isNotBlank()}" +
                        "_detailMs_${detailMs}_catalogMs_0_tailMs_0" +
                        "_permitWaitMs_${permitWaitMs}_lockWaitMs_${lockWaitMs}" +
                        "_durationMs_${System.currentTimeMillis() - validationStartedAt}"
                )
                traceSearchValidationCandidateTiming(
                    name = enrichedBook.name,
                    source = sourceLabel(enrichedBook),
                    outcome = "validated",
                    permitWaitMs = permitWaitMs,
                    lockWaitMs = lockWaitMs,
                    detailMs = detailMs,
                    catalogMs = 0L,
                    tailMs = 0L,
                    workMs = System.currentTimeMillis() - validationStartedAt,
                    validation = validated.validation,
                    chapterCount = 0,
                    tailContent = 0
                )
                return@withTimeoutOrNull validated
            }
            val catalogStartedAt = System.currentTimeMillis()
            val catalog = when (val value = withCatalogMaterializationBudget(enrichedBook) {
                ensureSourceRequestActive()
                runInterruptible {
                    canonicalCatalogLoader?.invoke(detail)
                        ?: engine.getCanonicalChapterList(detail, SEARCH_VALIDATION_MAX_TOC_PAGES)
                }
            }) {
                is EngineResult.Success -> {
                    value.value
                }
                is EngineResult.Failure -> {
                    null
                }
            }
            val catalogMs = System.currentTimeMillis() - catalogStartedAt
            val resolved = catalog?.let {
                ResolvedSourceBook(
                    book = enrichedBook,
                    detail = detail.copy(
                        book = enrichedBook,
                        name = enrichedBook.name,
                        author = enrichedBook.author,
                        coverUrl = enrichedBook.coverUrl,
                        intro = enrichedBook.intro,
                        kind = enrichedBook.kind,
                        lastChapter = enrichedBook.lastChapter
                    ),
                    catalog = it,
                    routeId = SourceEngineBookRoute.bookId(enrichedBook, coverCandidates),
                    coverCandidates = coverCandidates
                )
            }
            val catalogChapters = catalog?.chapters.orEmpty()
            val chapterCount = catalogChapters.size
            val pageCatalog = looksLikePageCatalog(catalogChapters)
            val tailStartedAt = System.currentTimeMillis()
            val shouldProbeTailContent = resolved != null &&
                !skipInlineTailProbe &&
                catalogChapters.isNotEmpty()
            val readableTailContent = if (shouldProbeTailContent) {
                probeReadableSearchTailContent(catalogChapters)
            } else {
                SearchTailContentProbeResult(readableContent = 0, pending = true)
            }
            val readableTailContentCount = readableTailContent.readableContent
            val tailMs = System.currentTimeMillis() - tailStartedAt
            val score = ranked.score +
                coverScore(coverQuality) +
                catalogScore(catalog) +
                searchTailContentScore(readableTailContentCount) +
                detailAgreementScore(ranked.book, detail) +
                sourceQualityRouter.routeScoreBoost(enrichedBook)
            val validation = when {
                catalog == null -> "detail-only"
                pageCatalog -> "detail-catalog-page-list"
                readableTailContentCount > 0 -> "detail-catalog-tail-content"
                readableTailContent.pending -> "detail-catalog-tail-pending"
                else -> "detail-catalog-unreadable"
            }
            val validated = ValidatedSearchCandidate(
                ranked = ranked,
                book = enrichedBook,
                score = score,
                chapterCount = chapterCount,
                freshnessHint = 0,
                duplicateCount = catalog?.duplicateCount ?: 0,
                coverQuality = coverQuality,
                authorConsensus = authorConsensus,
                validation = validation,
                resolved = resolved,
                pageCatalog = pageCatalog,
                coverCandidates = coverCandidates
            )
            sourceQualityRouter.recordSearchValidation(
                book = enrichedBook,
                chapterCount = chapterCount,
                freshnessHint = 0,
                coverUsable = coverQuality.usable,
                validation = validated.validation
            )
            AiBridgeTrace.event(
                "source_search_validation",
                enrichedBook.name,
                "source_${sourceLabel(enrichedBook).debugToken()}_validation_${validated.validation}" +
                    "_author_${normalizedAuthor(enrichedBook.author).debugToken()}" +
                    "_chapters_${chapterCount}_tailContent_${readableTailContentCount}" +
                    "_cover_${coverQuality.usable}_${coverQuality.reason.debugToken()}" +
                    "_pageCatalog_${validated.pageCatalog}" +
                    "_intro_${cleanIntro(enrichedBook.intro).isNotBlank()}" +
                    "_detailMs_${detailMs}_catalogMs_${catalogMs}_tailMs_${tailMs}" +
                    "_permitWaitMs_${permitWaitMs}_lockWaitMs_${lockWaitMs}" +
                    "_durationMs_${System.currentTimeMillis() - validationStartedAt}"
            )
            traceSearchValidationCandidateTiming(
                name = enrichedBook.name,
                source = sourceLabel(enrichedBook),
                outcome = "validated",
                permitWaitMs = permitWaitMs,
                lockWaitMs = lockWaitMs,
                detailMs = detailMs,
                catalogMs = catalogMs,
                tailMs = tailMs,
                workMs = System.currentTimeMillis() - validationStartedAt,
                validation = validated.validation,
                chapterCount = chapterCount,
                tailContent = readableTailContentCount
            )
            validated
        }
        if (validated == null) {
            AiBridgeTrace.event(
                "source_search_validation",
                ranked.book.name,
                "source_${sourceLabel(ranked.book).debugToken()}_validation_timeout" +
                    "_timeoutMs_${searchValidationTimeoutMs}" +
                    "_permitWaitMs_${permitWaitMs}_lockWaitMs_${lockWaitMs}" +
                    "_durationMs_${System.currentTimeMillis() - validationStartedAt}"
            )
            traceSearchValidationCandidateTiming(
                name = ranked.book.name,
                source = sourceLabel(ranked.book),
                outcome = "timeout",
                permitWaitMs = permitWaitMs,
                lockWaitMs = lockWaitMs,
                detailMs = 0L,
                catalogMs = 0L,
                tailMs = 0L,
                workMs = System.currentTimeMillis() - validationStartedAt,
                validation = "timeout",
                chapterCount = 0,
                tailContent = 0
            )
        }
        return validated ?: fallback
    }

    private fun traceSearchValidationCandidateTiming(
        name: String,
        source: String,
        outcome: String,
        permitWaitMs: Long,
        lockWaitMs: Long,
        detailMs: Long,
        catalogMs: Long,
        tailMs: Long,
        workMs: Long,
        validation: String,
        chapterCount: Int,
        tailContent: Int
    ) {
        AiBridgeTrace.event(
            "source_search_validation_candidate_timing",
            name,
            "tag_search.validation.candidate" +
                "_source_${source.debugToken()}" +
                "_outcome_${outcome.debugToken()}" +
                "_validation_${validation.debugToken()}" +
                "_chapters_${chapterCount}" +
                "_tailContent_${tailContent}" +
                "_permitWaitMs_${permitWaitMs}" +
                "_lockWaitMs_${lockWaitMs}" +
                "_detailMs_${detailMs}" +
                "_catalogMs_${catalogMs}" +
                "_tailMs_${tailMs}" +
                "_workMs_${workMs}" +
                "_totalMs_${permitWaitMs + lockWaitMs + workMs}"
        )
    }

    private fun searchValidationCacheKey(book: SourceBook): String {
        return sourceBookKey(book)
    }

    private fun rebaseValidatedSearchCandidate(
        cached: ValidatedSearchCandidate,
        ranked: RankedSearchBook,
        authorConsensus: Int
    ): ValidatedSearchCandidate {
        val score = when (cached.validation) {
            "detail-title-mismatch" -> 0
            else -> ranked.score + (cached.score - cached.ranked.score)
        }
        return cached.copy(
            ranked = ranked,
            score = score,
            authorConsensus = authorConsensus
        )
    }

    private fun ValidatedSearchCandidate.cacheableSearchValidation(): Boolean {
        return validation != "unvalidated" &&
            validation != SEARCH_DETAIL_DISPLAY_PREVIEW_VALIDATION
    }

    /**
     * Same outcome a fresh failed validation would produce (see validateSearchCandidateUncached), rebuilt from a
     * persisted negative hint. Quality evidence is not recorded again: the failure was already counted once.
     */
    private fun negativeHintValidatedSearchCandidate(
        ranked: RankedSearchBook,
        authorConsensus: Int,
        validation: String
    ): ValidatedSearchCandidate {
        val hasCoverUrl = BookCoverUrl.isLikelyImage(ranked.book.coverUrl)
        val unvalidatedScore = ranked.score - UNVALIDATED_RESULT_PENALTY + sourceQualityRouter.routeScoreBoost(ranked.book)
        return ValidatedSearchCandidate(
            ranked = ranked,
            book = ranked.book,
            score = when (validation) {
                "detail-title-mismatch" -> 0
                else -> unvalidatedScore - DETAIL_FAILURE_PENALTY
            },
            chapterCount = 0,
            freshnessHint = 0,
            duplicateCount = 0,
            coverQuality = if (hasCoverUrl) {
                CoverQuality(true, MIN_COVER_WIDTH, MIN_COVER_HEIGHT, "url-only")
            } else {
                CoverQuality(false, 0, 0, "unvalidated")
            },
            authorConsensus = authorConsensus,
            validation = validation,
            resolved = null,
            pageCatalog = false,
            coverCandidates = coverCandidateUrls(ranked.book.coverUrl)
        )
    }

    private fun fallbackValidatedSearchCandidate(
        ranked: RankedSearchBook,
        authorConsensus: Int = 0
    ): ValidatedSearchCandidate {
        val hasCoverUrl = BookCoverUrl.isLikelyImage(ranked.book.coverUrl)
        val coverCandidates = coverCandidateUrls(ranked.book.coverUrl)
        val validated = ValidatedSearchCandidate(
            ranked = ranked,
            book = ranked.book,
            score = ranked.score - UNVALIDATED_RESULT_PENALTY + sourceQualityRouter.routeScoreBoost(ranked.book),
            chapterCount = 0,
            freshnessHint = 0,
            duplicateCount = 0,
            coverQuality = if (hasCoverUrl) {
                CoverQuality(true, MIN_COVER_WIDTH, MIN_COVER_HEIGHT, "url-only")
            } else {
                CoverQuality(false, 0, 0, "unvalidated")
            },
            authorConsensus = authorConsensus,
            validation = "unvalidated",
            resolved = null,
            pageCatalog = false,
            coverCandidates = coverCandidates
        )
        sourceQualityRouter.recordSearchValidation(
            book = ranked.book,
            chapterCount = 0,
            freshnessHint = 0,
            coverUsable = hasCoverUrl,
            validation = validated.validation
        )
        return validated
    }

    private fun SourceBookDetail.toSearchBook(fallback: SourceBook): SourceBook {
        val cleanedIntro = cleanIntro(intro)
        val fallbackIntro = cleanIntro(fallback.intro)
        return fallback.copy(
            name = name.ifBlank { fallback.name },
            author = cleanAuthor(author.ifBlank { fallback.author }),
            coverUrl = BookCoverUrl.bestLikelyImage(coverUrl, fallback.coverUrl),
            intro = cleanedIntro.ifBlank { fallbackIntro },
            kind = kind.ifBlank { fallback.kind },
            lastChapter = lastChapter.ifBlank { fallback.lastChapter }
        )
    }

    private fun cleanAuthor(value: String): String {
        return value
            .replace(Regex("""^(?:作\s*者[:：]?\s*)+"""), "")
            .replace(Regex("""[_＿][A-Za-z]*\d+$"""), "")
            .trim()
    }

    private fun normalizedAuthor(value: String): String {
        return BookIdentity.canonicalAuthorKey(cleanAuthor(value))
    }

    private fun cleanIntro(value: String): String = SourceEngineMetadataCleaner.cleanIntro(value)

    private fun displayIntro(value: String): String {
        return if (cleanIntroEnabled()) {
            cleanIntro(value)
        } else {
            value.trim()
        }
    }

    private fun coverScore(quality: CoverQuality): Int {
        return if (quality.usable) COVER_PRESENT_BONUS else MISSING_COVER_PENALTY
    }

    private fun inspectCoverQuality(book: SourceBook): CoverQuality {
        return inspectCoverUrl(book.coverUrl)
    }

    private fun searchValidationCoverQuality(book: SourceBook): CoverQuality {
        val url = BookCoverUrl.clean(book.coverUrl)
        return if (BookCoverUrl.isLikelyImage(url)) {
            CoverQuality(true, MIN_COVER_WIDTH, MIN_COVER_HEIGHT, "trusted-url")
        } else {
            CoverQuality(false, 0, 0, "missing-or-placeholder-url")
        }
    }

    private fun inspectCoverUrl(coverUrl: String?): CoverQuality {
        val url = BookCoverUrl.clean(coverUrl)
        if (!BookCoverUrl.isUsable(url)) {
            return CoverQuality(false, 0, 0, "missing-or-placeholder-url")
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return CoverQuality(true, 0, 0, "local-or-non-http")
        }
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", COVER_USER_AGENT)
                .header("Referer", refererFor(url))
                .build()
            coverHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return CoverQuality(false, 0, 0, "http-${response.code}")
                }
                val bytes = response.body?.bytes() ?: return CoverQuality(false, 0, 0, "empty-body")
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                val width = options.outWidth
                val height = options.outHeight
                val usable = isBookCoverShape(width, height)
                CoverQuality(
                    usable = usable,
                    width = width,
                    height = height,
                    reason = if (usable) "ok" else "bad-shape"
                )
            }
        }.getOrElse { error ->
            CoverQuality(false, 0, 0, error.javaClass.simpleName)
        }
    }

    private fun isBookCoverShape(width: Int, height: Int): Boolean {
        if (width < MIN_COVER_WIDTH || height < MIN_COVER_HEIGHT) return false
        val ratio = width.toFloat() / height.toFloat()
        return ratio in MIN_COVER_RATIO..MAX_COVER_RATIO
    }

    private fun refererFor(url: String): String {
        val uri = Uri.parse(url)
        val scheme = uri.scheme ?: return url
        val host = uri.host ?: return url
        return "$scheme://$host/"
    }

    private suspend fun fillSearchCovers(
        ranked: List<ValidatedSearchCandidate>
    ): List<ValidatedSearchCandidate> {
        if (ranked.isEmpty() || ranked.all { BookCoverUrl.isLikelyImage(it.book.coverUrl) }) {
            return ranked
        }
        return withTimeoutOrNull(SEARCH_COVER_FILL_TOTAL_TIMEOUT_MS) {
            supervisorScope {
                val semaphore = Semaphore(MAX_SEARCH_COVER_FILL_CONCURRENT)
                ranked.mapIndexed { index, candidate ->
                    async {
                        if (BookCoverUrl.isLikelyImage(candidate.book.coverUrl)) return@async candidate
                        if (index >= MAX_SEARCH_COVER_FILL_RESULTS) return@async candidate
                        semaphore.withPermit {
                            val fallback = withTimeoutOrNull(SEARCH_COVER_FILL_ITEM_TIMEOUT_MS) {
                                findCoverFallback(candidate.book)
                            }
                            if (!BookCoverUrl.isLikelyImage(fallback)) return@withPermit candidate
                            val filledBook = candidate.book.copy(coverUrl = fallback.orEmpty())
                            Log.i(
                                TAG,
                                "operation=searchCoverFallbackResolved provider=$providerName " +
                                    "title=${candidate.book.name} source=${sourceLabel(candidate.book)} cover=$fallback"
                            )
                            val coverCandidates = coverCandidateUrls(
                                fallback,
                                listOf(candidate.book.coverUrl) + candidate.coverCandidates
                            )
                            candidate.copy(
                                book = filledBook,
                                coverQuality = CoverQuality(
                                    usable = true,
                                    width = MIN_COVER_WIDTH,
                                    height = MIN_COVER_HEIGHT,
                                    reason = "search-fallback"
                                ),
                                validation = candidate.validation + "+search-cover",
                                coverCandidates = coverCandidates
                            )
                        }
                    }
                }.awaitAll()
            }
        } ?: ranked
    }

    private fun catalogScore(catalog: CanonicalChapterList?): Int {
        val chapterCount = catalog?.chapters?.size ?: 0
        return catalogScoreForCount(chapterCount)
    }

    private fun searchTailContentScore(readableTailContent: Int): Int {
        return if (readableTailContent > 0) SEARCH_READABLE_TAIL_BONUS else 0
    }

    private suspend fun probeReadableSearchTailContent(
        chapters: List<CanonicalChapter>
    ): SearchTailContentProbeResult {
        val chapter = chapters.lastOrNull()?.sourceChapters?.firstOrNull()
            ?: return SearchTailContentProbeResult(readableContent = 0, pending = false)
        val startedAt = System.currentTimeMillis()
        var failureReason: String? = null
        val content = runDetachedWithTimeout(SEARCH_TAIL_CONTENT_TIMEOUT_MS) {
            when (val value = searchTailContentLoader(chapter)) {
                is EngineResult.Success -> value.value
                is EngineResult.Failure -> {
                    failureReason = value.failure.toString()
            null
        }
    }

        }
        if (content == null) {
            recordContentLoadFailure(
                chapter = chapter,
                purpose = "search-tail",
                timeoutMs = SEARCH_TAIL_CONTENT_TIMEOUT_MS,
                fingerprint = null,
                reason = failureReason ?: "timeout_or_empty",
                durationMs = System.currentTimeMillis() - startedAt
            )
            return SearchTailContentProbeResult(
                readableContent = 0,
                pending = failureReason == null
            )
        }
        return SearchTailContentProbeResult(
            readableContent = if (isReadableContent(content)) 1 else 0,
            pending = false
        )
    }

    private fun looksLikePageCatalog(chapters: List<CanonicalChapter>): Boolean {
        if (chapters.size < MIN_PAGE_CATALOG_CHAPTERS) return false
        val pageTitles = chapters.count { chapter ->
            PAGE_CATALOG_TITLE_PATTERN.matches(chapter.displayTitle.trim())
        }
        return pageTitles * 100 >= chapters.size * MIN_PAGE_CATALOG_PERCENT
    }

    private fun catalogScoreForCount(chapterCount: Int): Int {
        return when {
            chapterCount >= 1_000 -> 1_200
            chapterCount >= 500 -> 900
            chapterCount >= 100 -> 500
            chapterCount >= 30 -> 100
            chapterCount > 0 -> SHORT_CATALOG_PENALTY
            else -> MISSING_CATALOG_PENALTY
        }
    }

    internal fun searchCatalogValidated(chapterCount: Int, validation: String): Boolean {
        if (chapterCount < MIN_SEARCH_READABLE_CATALOG_CHAPTERS) return false
        return validation.startsWith("detail-catalog-tail-content") ||
            validation.startsWith("detail-catalog-tail-pending")
    }

    private fun detailAgreementScore(original: SourceBook, detail: SourceBookDetail): Int {
        val originalTitle = searchRanker.canonicalTitleKey(original)
        val detailBook = detail.toSearchBook(original)
        val detailTitle = searchRanker.canonicalTitleKey(detailBook)
        if (originalTitle.isBlank() || detailTitle.isBlank()) return 0
        return if (originalTitle == detailTitle || detailTitle.contains(originalTitle) || originalTitle.contains(detailTitle)) {
            0
        } else if (certifiedIdentityAcceptsBook(original, detailBook)) {
            0
        } else {
            DETAIL_TITLE_MISMATCH_PENALTY
        }
    }

    private fun boundRouteDetailAccepted(original: SourceBook, detail: SourceBookDetail): Boolean {
        if (detailAgreementScore(original, detail) >= 0) return true
        val detailBook = detail.toSearchBook(original)
        val originalAuthor = normalizedAuthor(original.author)
        val detailAuthor = normalizedAuthor(detailBook.author)
        val originalTitle = searchRanker.canonicalTitleKey(original)
        val detailTitle = searchRanker.canonicalTitleKey(detailBook)
        val accepted = originalAuthor.isNotBlank() &&
            originalAuthor == detailAuthor &&
            catalogAliasTitleMayNeedValidation(originalTitle, detailTitle)
        if (accepted) {
            AiBridgeTrace.event(
                "source_bound_detail_alias_accepted",
                original.name,
                AiBridgeTrace.fields(
                    "detailTitle" to detailBook.name,
                    "author" to detailBook.author,
                    "source" to sourceLabel(original),
                    "bookUrl" to original.bookUrl
                )
            )
        }
        return accepted
    }

    private fun prioritizedSearchSources(
        sources: List<BookSource>,
        bookName: String? = null
    ): List<BookSource> {
        return if (bookName.isNullOrBlank()) {
            sourceQualityRouter.waterfallSources(sources)
        } else {
            sourceQualityRouter.waterfallSourcesForBook(sources, bookName)
        }
    }

    private fun searchSourcesFor(sources: List<BookSource>, keyword: String): List<BookSource> {
        return prioritizedSearchSources(sources, keyword)
    }

    private suspend fun resolveReadableBook(
        sourceBook: SourceBook,
        fallbackGlobalSearchWhenPersonalBelow: Int = 1,
        minimumFreshness: CatalogFreshnessSignal? = null
    ): ResolvedSourceBook = supervisorScope {
        val direct = async {
            loadReadableBookWithTimeout(sourceBook, engine, DETAIL_DIRECT_TIMEOUT_MS)
                ?.let { resolved -> readableResolvedBookIfFresh(0, resolved, minimumFreshness) }
        }
        val fallback = async {
            findReadableFallback(sourceBook, fallbackGlobalSearchWhenPersonalBelow, minimumFreshness)
                ?.let { resolved -> readableResolvedBookIfFresh(1, resolved, minimumFreshness) }
        }
        var directResult: ReadableResolvedSourceBook? = null
        var fallbackResult: ReadableResolvedSourceBook? = null
        var directCompleted = false
        var fallbackCompleted = false

        while (!directCompleted || !fallbackCompleted) {
            val outcome = awaitNextDetailResolution(direct, fallback, directCompleted, fallbackCompleted)
            when (outcome) {
                is DetailResolutionOutcome.Direct -> {
                    directCompleted = true
                    directResult = outcome.value
                }
                is DetailResolutionOutcome.Fallback -> {
                    fallbackCompleted = true
                    fallbackResult = outcome.value
                }
            }

            bestPreferredResolvedBook(listOfNotNull(directResult, fallbackResult), minimumFreshness)?.let { selected ->
                direct.cancel()
                fallback.cancel()
                logDetailFallbackIfNeeded(sourceBook, selected, directResult)
                return@supervisorScope selected.resolved
            }
        }

        val candidates = listOfNotNull(directResult, fallbackResult)
        val selected = bestResolvedBook(candidates, minimumFreshness) ?: bestResolvedBook(candidates)
            ?: error("Source-engine readable source failed: ${sourceBook.name} ${sourceBook.bookUrl}")
        logDetailFallbackIfNeeded(sourceBook, selected, directResult)
        selected.resolved
    }

    private suspend fun awaitNextDetailResolution(
        direct: Deferred<ReadableResolvedSourceBook?>,
        fallback: Deferred<ReadableResolvedSourceBook?>,
        directCompleted: Boolean,
        fallbackCompleted: Boolean
    ): DetailResolutionOutcome {
        return select {
            if (!directCompleted) {
                direct.onAwait { DetailResolutionOutcome.Direct(it) }
            }
            if (!fallbackCompleted) {
                fallback.onAwait { DetailResolutionOutcome.Fallback(it) }
            }
        }
    }

    private fun bestPreferredResolvedBook(
        candidates: List<ReadableResolvedSourceBook>,
        minimumFreshness: CatalogFreshnessSignal? = null
    ): ReadableResolvedSourceBook? {
        return candidates
            .filter { candidate -> candidate.meetsMinimumFreshness(minimumFreshness) }
            .filter { candidate -> candidate.hasPreferredReadableCoverage() }
            .sortedWith(readableResolvedBookComparator)
            .firstOrNull()
    }

    private fun ReadableResolvedSourceBook.hasPreferredReadableCoverage(): Boolean {
        if (!resolved.hasReadableCatalogHead()) {
            return false
        }
        val chapterCount = resolved.catalog.chapters.size
        if (chapterCount < PREFERRED_CATALOG_CHAPTERS || readableChapterCount < PREFERRED_CATALOG_CHAPTERS) {
            return false
        }
        val trimmedTailCount = chapterCount - readableChapterCount
        if (trimmedTailCount <= 0) return true
        if (trimmedTailCount <= MAX_PREFERRED_TAIL_TRIM_CHAPTERS) return true
        return readableChapterCount * 100 >= chapterCount * MIN_PREFERRED_READABLE_PERCENT
    }

    private fun ResolvedSourceBook.hasReadableCatalogHead(): Boolean {
        val firstOrdinal = catalog.chapters.firstOrNull()?.ordinal
        return firstOrdinal == null || firstOrdinal <= 1
    }

    private fun bestResolvedBook(
        candidates: List<ReadableResolvedSourceBook>,
        minimumFreshness: CatalogFreshnessSignal? = null
    ): ReadableResolvedSourceBook? {
        return candidates
            .filter { candidate -> candidate.meetsMinimumFreshness(minimumFreshness) }
            .filter { candidate ->
                candidate.readableChapterCount >= minReadableChapterCountFor(candidate.resolved.catalog.chapters.size)
            }
            .sortedWith(readableResolvedBookComparator)
            .firstOrNull()
    }

    private fun ReadableResolvedSourceBook.meetsMinimumFreshness(
        minimumFreshness: CatalogFreshnessSignal?
    ): Boolean {
        return minimumFreshness == null || !catalogFreshnessBehind(catalogFreshnessSignal(), minimumFreshness)
    }

    private fun ReadableResolvedSourceBook.catalogFreshnessSignal(): CatalogFreshnessSignal {
        return CatalogFreshnessSignal(
            chapterCount = readableChapterCount,
            lastReadableOrdinal = lastReadableOrdinal,
            lastTitle = resolved.catalog.chapters.lastOrNull()?.displayTitle.orEmpty()
        )
    }

    private suspend fun logDetailFallbackIfNeeded(
        sourceBook: SourceBook,
        selected: ReadableResolvedSourceBook,
        direct: ReadableResolvedSourceBook?
    ) {
        if (selected.order == 0 || selected.resolved.routeId == direct?.resolved?.routeId) return
        Log.i(
            TAG,
            "operation=detailFallbackResolved provider=$providerName " +
                "title=${sourceBook.name} from=${sourceLabel(sourceBook)} " +
                "to=${sourceLabel(selected.resolved.book)} chapters=${selected.resolved.catalog.chapters.size} " +
                "readable=${selected.readableChapterCount}"
        )
    }

    private suspend fun findReadableFallback(
        sourceBook: SourceBook,
        globalSearchWhenPersonalBelow: Int = 1,
        minimumFreshness: CatalogFreshnessSignal? = null,
        materializationMemo: RequestCatalogMaterializationMemo = RequestCatalogMaterializationMemo()
    ): ResolvedSourceBook? {
        val waterfall = rememberBookContentWaterfall(sourceBook)
        val waterfallCandidates = contentFallbackCandidatesFor(sourceBook, waterfall)
        val cachedCandidates = (
            waterfallCandidates.filter { candidate -> candidate.evidence == PERSISTED_TIER_EVIDENCE } +
                waterfallCandidates.filterNot { candidate -> candidate.evidence == PERSISTED_TIER_EVIDENCE }
            )
            .distinctBy { candidate -> sourceBookKey(candidate.book) }
            .take(MAX_DETAIL_FALLBACK_CANDIDATES)
        val cachedStage = probeReadableFallbackCandidates(
            sourceBook = sourceBook,
            ranked = cachedCandidates,
            minimumFreshness = minimumFreshness,
            stage = "cached",
            materializationMemo = materializationMemo
        )
        val cachedBest = cachedStage.best
        val cachedIsEnough = when {
            cachedBest == null -> false
            minimumFreshness != null -> cachedBest.meetsMinimumFreshness(minimumFreshness)
            else -> cachedBest.hasPreferredReadableCoverage()
        }
        if (cachedIsEnough) {
            return cachedBest?.resolved
        }

        val searchedCandidates = fallbackCandidatesFor(
            sourceBook,
            globalSearchWhenPersonalBelow = globalSearchWhenPersonalBelow
        )
        rememberBookContentWaterfall(sourceBook, searchedCandidates)
        val freshCandidates = searchedCandidates
            .filter { candidate -> sourceBookKey(candidate.book) !in cachedStage.completedBookKeys }
            .take(MAX_DETAIL_FALLBACK_CANDIDATES)
        val searchedStage = probeReadableFallbackCandidates(
            sourceBook = sourceBook,
            ranked = freshCandidates,
            minimumFreshness = minimumFreshness,
            stage = "searched",
            materializationMemo = materializationMemo
        )
        val candidates = listOfNotNull(cachedBest, searchedStage.best)
        return (
            bestPreferredResolvedBook(candidates, minimumFreshness)
                ?: bestResolvedBook(candidates, minimumFreshness)
                ?: bestResolvedBook(candidates)
            )?.resolved
    }

    private suspend fun probeReadableFallbackCandidates(
        sourceBook: SourceBook,
        ranked: List<RankedSearchBook>,
        minimumFreshness: CatalogFreshnessSignal?,
        stage: String,
        materializationMemo: RequestCatalogMaterializationMemo
    ): DetailFallbackProbeStageResult {
        if (ranked.isEmpty()) return DetailFallbackProbeStageResult()
        Log.i(
            TAG,
            "operation=detailFallbackCandidates provider=$providerName title=${sourceBook.name} " +
                "stage=$stage count=${ranked.size} " +
                "top=${ranked.take(8).joinToString(" | ") { fallbackDebugLabel(it) }}"
        )
        AiBridgeTrace.event(
            "source_detail_fallback_probe_started",
            sourceBook.name,
            AiBridgeTrace.fields(
                "stage" to stage,
                "candidates" to ranked.size,
                "maxConcurrent" to MAX_DETAIL_FALLBACK_CONCURRENT_PROBES
            )
        )

        val probeScope = CoroutineScope(activeSourceRequestDispatcher() + SupervisorJob() + activeSourceRequestContext())
        val completedBookKeys = LinkedHashSet<String>()
        var best: ReadableResolvedSourceBook? = null
        var timedOut = false
        val deadline = System.currentTimeMillis() + DETAIL_FALLBACK_PROBE_TIMEOUT_MS
        try {
            for ((batchIndex, batch) in ranked.chunked(MAX_DETAIL_FALLBACK_CONCURRENT_PROBES).withIndex()) {
                val remainingMs = deadline - System.currentTimeMillis()
                if (remainingMs <= 0L) {
                    timedOut = true
                    break
                }
                val tasks = batch.mapIndexed { offset, candidate ->
                    val order = batchIndex * MAX_DETAIL_FALLBACK_CONCURRENT_PROBES + offset
                    val requestScope = newSourceRequestScope(
                        operation = "detailFallbackProbe",
                        key = sourceBookKey(candidate.book),
                        parent = currentSourceRequestScope()
                    )
                    DetailFallbackProbeTask(
                        requestScope = requestScope,
                        deferred = probeScope.async(
                            SourceNetworkDispatchers.forScope(requestScope) + sourceRequestContext(requestScope)
                        ) {
                            try {
                                loadReadableBookWithinMaterializationBudget(
                                    candidate.book,
                                    detailProbeEngine,
                                    materializationMemo
                                )
                                    ?.let { resolved -> order to resolved }
                            } finally {
                                cancelSourceRequests(requestScope)
                            }
                        }
                    )
                }
                val pending = tasks.toMutableSet()
                var stopProbing = false
                try {
                    while (pending.isNotEmpty()) {
                        val nextRemainingMs = deadline - System.currentTimeMillis()
                        if (nextRemainingMs <= 0L) {
                            timedOut = true
                            cancelAndDrainDetailFallbackTasks(pending.toList())
                            stopProbing = true
                            break
                        }
                        val next = withTimeoutOrNull(nextRemainingMs) {
                            select<Pair<DetailFallbackProbeTask, Pair<Int, ResolvedSourceBook>?>> {
                                pending.forEach { task ->
                                    task.deferred.onAwait { value -> task to value }
                                }
                            }
                        }
                        if (next == null) {
                            timedOut = true
                            cancelAndDrainDetailFallbackTasks(pending.toList())
                            stopProbing = true
                            break
                        }
                        pending.remove(next.first)
                        next.second?.let { (order, resolved) ->
                            completedBookKeys.add(sourceBookKey(resolved.book))
                            readableResolvedBookIfFresh(order, resolved, minimumFreshness)?.let { candidate ->
                                best = bestResolvedBook(listOfNotNull(best, candidate), minimumFreshness)
                                    ?: bestResolvedBook(listOfNotNull(best, candidate))
                            }
                        }
                        val stageGoalReached = when {
                            best == null -> false
                            minimumFreshness != null -> best?.meetsMinimumFreshness(minimumFreshness) == true
                            else -> best?.hasPreferredReadableCoverage() == true
                        }
                        if (stageGoalReached) {
                            cancelAndDrainDetailFallbackTasks(pending.toList())
                            stopProbing = true
                            break
                        }
                    }
                } catch (error: CancellationException) {
                    cancelAndDrainDetailFallbackTasks(pending.toList())
                    throw error
                }
                if (stopProbing) {
                    break
                }
            }
            Log.i(
                TAG,
                "operation=detailFallbackProbes provider=$providerName title=${sourceBook.name} " +
                    "stage=$stage selected=${best?.let { resolvedDebugLabel(it.resolved) }} " +
                    "completed=${completedBookKeys.size} timedOut=$timedOut"
            )
            return DetailFallbackProbeStageResult(
                best = best,
                completedBookKeys = completedBookKeys,
                timedOut = timedOut
            )
        } finally {
            probeScope.coroutineContext.cancelChildren()
        }
    }

    private suspend fun cancelAndDrainDetailFallbackTasks(tasks: List<DetailFallbackProbeTask>) {
        tasks.forEach { task ->
            cancelSourceRequests(task.requestScope)
            task.deferred.cancel()
        }
        withContext(NonCancellable) {
            withTimeoutOrNull(CATALOG_MATERIALIZATION_DRAIN_TIMEOUT_MS) {
                tasks.forEach { task -> task.deferred.join() }
            }
        }
    }

    private suspend fun rankResolvedByReadableTail(
        resolved: List<Pair<Int, ResolvedSourceBook>>
    ): List<ReadableResolvedSourceBook> {
        if (resolved.isEmpty()) return emptyList()
        val earlyRanked = ArrayList<ReadableResolvedSourceBook>()
        resolved.take(MAX_DETAIL_FALLBACK_EARLY_TAIL_RANK_CANDIDATES).forEach { (order, book) ->
            val ranked = readableResolvedBook(order, book)
            if (ranked.hasPreferredReadableCoverage()) {
                return listOf(ranked)
            }
            earlyRanked.add(ranked)
        }
        return withTimeoutOrNull(DETAIL_FALLBACK_TAIL_RANK_TIMEOUT_MS) {
            supervisorScope {
                val semaphore = Semaphore(MAX_DETAIL_FALLBACK_TAIL_RANK_CONCURRENT_PROBES)
                resolved.drop(MAX_DETAIL_FALLBACK_EARLY_TAIL_RANK_CANDIDATES).map { (order, book) ->
                    async {
                        semaphore.withPermit {
                            readableResolvedBook(order, book)
                        }
                    }
                }.awaitAll() + earlyRanked
            }
        } ?: earlyRanked
    }

    private suspend fun readableResolvedBook(
        order: Int,
        resolved: ResolvedSourceBook
    ): ReadableResolvedSourceBook {
        probeCatalogTail(resolved)
        val readableChapters = resolved.catalog.chapters
        val lastReadableOrdinal = lastChapterOrdinal(readableChapters)
        val tailOrdinalGapCount = tailOrdinalGapCount(readableChapters)
        return ReadableResolvedSourceBook(
            order = order,
            resolved = resolved,
            readableChapterCount = readableChapters.size,
            lastReadableOrdinal = lastReadableOrdinal,
            tailOrdinalGapCount = tailOrdinalGapCount,
            tailContinuityScore = tailContinuityScore(lastReadableOrdinal, tailOrdinalGapCount)
        )
    }

    private suspend fun readableChapterCount(resolved: ResolvedSourceBook): Int {
        probeCatalogTail(resolved)
        return resolved.catalog.chapters.size
    }

    private val readableResolvedBookComparator = compareByDescending<ReadableResolvedSourceBook> {
        it.resolved.hasReadableCatalogHead()
    }.thenByDescending {
        it.readableChapterCount
    }.thenByDescending {
        it.tailContinuityScore
    }.thenByDescending {
        it.lastReadableOrdinal
    }.thenBy {
        it.tailOrdinalGapCount
    }.thenByDescending {
        it.resolved.catalog.chapters.size
    }.thenByDescending {
        sourceQualityRouter.bookSourceScore(it.resolved.book)
    }.thenBy {
        sourcePriorityIndex(it.resolved.book.source, it.resolved.book.name)
    }.thenBy {
        it.order
    }

    private val catalogAnchorSignalComparator = compareByDescending<CatalogAnchorSignal> {
        it.lastReadableOrdinal
    }.thenByDescending {
        it.readableChapterCount
    }.thenByDescending {
        it.tailContinuityScore
    }.thenBy {
        it.tailOrdinalGapCount
    }.thenByDescending {
        sourceQualityRouter.bookSourceScore(it.resolved.book)
    }.thenByDescending {
        it.resolved.catalog.chapters.size
    }.thenBy {
        sourcePriorityIndex(it.resolved.book.source, it.resolved.book.name)
    }

    private fun sourcePriorityIndex(source: BookSource, bookName: String? = null): Int {
        return MAX_SOURCE_SCORE - if (bookName.isNullOrBlank()) {
            sourceQualityRouter.sourceScore(source)
        } else {
            sourceQualityRouter.bookSourceScore(source, bookName)
        }
    }

    private val contentWaterfallComparator = compareByDescending<RankedSearchBook> {
        sourceQualityRouter.bookSourceScore(it.book)
    }.thenByDescending {
        it.score
    }.thenBy {
        it.sourceIndex
    }.thenBy {
        it.resultIndex
    }

    private suspend fun fallbackCandidatesFor(
        sourceBook: SourceBook,
        policy: FallbackSearchPolicy = FallbackSearchPolicy.PERSONAL_THEN_GLOBAL,
        globalSearchWhenPersonalBelow: Int = 1,
        globalSearchNames: List<String> = emptyList(),
        maxGlobalSources: Int = MAX_DETAIL_FALLBACK_SOURCES,
        globalTargetCandidates: Int = 0
    ): List<RankedSearchBook> {
        val allSources = sourceProvider()
        val personalSources = personalWaterfallSourcesForBook(allSources, sourceBook)
        val personalCandidates = searchFallbackCandidatesForSources(
            sourceBook = sourceBook,
            sources = personalSources,
            stage = "personal"
        )
        if (
            policy == FallbackSearchPolicy.PERSONAL_ONLY ||
            personalCandidates.size >= globalSearchWhenPersonalBelow
        ) {
            return personalCandidates
        }
        val globalCandidates = searchFallbackCandidatesForSources(
            sourceBook = sourceBook,
            sources = globalWaterfallSourcesForBook(allSources, sourceBook),
            stage = "global",
            searchNames = globalFallbackSearchNames(sourceBook, globalSearchNames),
            maxSources = maxGlobalSources,
            targetCandidates = globalTargetCandidates
        )
        val merged = mergeFallbackCandidates(personalCandidates, globalCandidates)
        AiBridgeTrace.event(
            "source_content_fallback_search_merged",
            sourceBook.name,
            AiBridgeTrace.fields(
                "policy" to policy.name.lowercase(),
                "personal" to personalCandidates.size,
                "global" to globalCandidates.size,
                "merged" to merged.size,
                "threshold" to globalSearchWhenPersonalBelow
            )
        )
        return merged
    }

    private fun mergeFallbackCandidates(
        personalCandidates: List<RankedSearchBook>,
        globalCandidates: List<RankedSearchBook>
    ): List<RankedSearchBook> {
        if (personalCandidates.isEmpty()) return globalCandidates
        if (globalCandidates.isEmpty()) return personalCandidates
        val seen = personalCandidates.mapTo(LinkedHashSet()) { candidate -> sourceBookKey(candidate.book) }
        return personalCandidates + globalCandidates.filter { candidate -> seen.add(sourceBookKey(candidate.book)) }
    }

    private fun globalFallbackSearchNames(
        sourceBook: SourceBook,
        extraSearchNames: List<String>
    ): List<String> {
        val names = linkedSetOf<String>()
        fun addName(name: String?) {
            val clean = name?.trim().orEmpty()
            if (clean.isNotBlank()) names.add(clean)
        }
        personalTierBookNamesFor(sourceBook).forEach(::addName)
        extraSearchNames.forEach(::addName)
        return names.take(MAX_CONTENT_FALLBACK_SEARCH_NAMES)
    }

    private suspend fun searchFallbackCandidatesForSources(
        sourceBook: SourceBook,
        sources: List<BookSource>,
        stage: String,
        searchNames: List<String> = listOf(sourceBook.name),
        maxSources: Int = MAX_DETAIL_FALLBACK_SOURCES,
        targetCandidates: Int = 0
    ): List<RankedSearchBook> {
        val searchSources = sources.take(maxSources.coerceAtLeast(1))
        val searchQueries = searchNames
            .map { name -> name.trim() }
            .filter { name -> name.isNotBlank() }
            .distinct()
            .ifEmpty { listOf(sourceBook.name) }
        val acceptedTitleKeys = fallbackAcceptedTitleKeys(sourceBook, searchQueries)
        if (searchSources.isEmpty()) {
            AiBridgeTrace.event(
                "source_content_fallback_search_stage",
                sourceBook.name,
                AiBridgeTrace.fields(
                    "stage" to stage,
                    "sources" to 0,
                    "candidates" to 0
                )
            )
            return emptyList()
        }
        val candidates = Collections.synchronizedList(ArrayList<SearchCandidate>())
        val acceptedSourceKeys = Collections.synchronizedSet(HashSet<String>())
        val earlyStopTriggered = AtomicBoolean(false)
        val semaphore = Semaphore(MAX_DETAIL_FALLBACK_CONCURRENT_SEARCHES)
        // The stage runs in its own child request scope so cancelling stage stragglers cannot
        // poison the caller's scope: SourceRequestScope cancellation is permanent, and the
        // enclosing scope still has to run later stages, tier probes, and anchor loads.
        val stageScope = newSourceRequestScope("fallbackSearch", stage, parent = currentSourceRequestScope())
        val searchScope = CoroutineScope(
            SourceNetworkDispatchers.forScope(stageScope) + SupervisorJob() + sourceRequestContext(stageScope)
        )
        val watchdogSupervisor = SupervisorJob(coroutineContext[Job])
        val watchdogScope = CoroutineScope(Dispatchers.Default + watchdogSupervisor)
        try {
            val jobs = searchSources.mapIndexed { sourceIndex, source ->
                searchScope.async {
                    if (earlyStopTriggered.get()) return@async
                    semaphore.withPermit {
                        if (earlyStopTriggered.get()) return@withPermit
                        val itemScope = newSourceRequestScope(
                            operation = "fallbackSearchSource",
                            key = sourceLabel(source),
                            parent = stageScope
                        )
                        val itemStartedAt = System.currentTimeMillis()
                        val finished = AtomicBoolean(false)
                        val timedOut = AtomicBoolean(false)
                        val watchdog = watchdogScope.launch {
                            delay(searchSourceRequestHardTimeoutMs)
                            if (!finished.get()) {
                                timedOut.set(true)
                                cancelSourceRequests(itemScope)
                            }
                        }
                        var itemCompleted = false
                        var itemSucceeded = false
                        var acceptedHere = 0
                        try {
                            withContext(sourceRequestContext(itemScope)) {
                                for ((queryIndex, searchQuery) in searchQueries.withIndex()) {
                                    if (earlyStopTriggered.get()) break
                                    val search = when (
                                        val value = searchEngine.search(
                                            sources = listOf(source),
                                            keyword = searchQuery,
                                            maxSources = 1,
                                            maxResultsPerSource = MAX_DETAIL_FALLBACK_RESULTS_PER_SOURCE
                                        )
                                    ) {
                                        is EngineResult.Success -> {
                                            itemCompleted = true
                                            itemSucceeded = true
                                            value.value
                                        }
                                        is EngineResult.Failure -> continue
                                    }
                                    search.books.take(MAX_DETAIL_FALLBACK_RESULTS_PER_SOURCE).forEachIndexed { resultIndex, book ->
                                        if (isSameTitleCandidate(sourceBook, acceptedTitleKeys, book)) {
                                            acceptedHere += 1
                                            candidates.add(
                                                SearchCandidate(
                                                    book = book,
                                                    sourceIndex = sourceIndex,
                                                    resultIndex = queryIndex * MAX_DETAIL_FALLBACK_RESULTS_PER_SOURCE + resultIndex,
                                                    searchQuery = searchQuery
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        } finally {
                            finished.set(true)
                            watchdog.cancel()
                            val durationMs = System.currentTimeMillis() - itemStartedAt
                            val cancelled = !timedOut.get() &&
                                (itemScope.isCancelledInChain() || coroutineContext[Job]?.isCancelled == true)
                            recordSearchSourceHealth(
                                source = source,
                                completed = itemCompleted,
                                succeeded = itemSucceeded,
                                timedOut = timedOut.get(),
                                cancelled = cancelled,
                                durationMs = durationMs
                            )
                            if (acceptedHere > 0) {
                                acceptedSourceKeys.add(searchSourceIdentityKey(source))
                                if (targetCandidates > 0 &&
                                    acceptedSourceKeys.size >= targetCandidates &&
                                    earlyStopTriggered.compareAndSet(false, true)
                                ) {
                                    cancelSourceRequests(stageScope)
                                    searchScope.coroutineContext.cancelChildren()
                                }
                            }
                        }
                    }
                }
            }
            withTimeoutOrNull(DETAIL_FALLBACK_SEARCH_TIMEOUT_MS) {
                for (job in jobs) {
                    job.join()
                }
            }
        } finally {
            watchdogSupervisor.cancel()
            cancelSourceRequests(stageScope)
            searchScope.coroutineContext.cancelChildren()
        }
        val candidateSnapshot = synchronized(candidates) { candidates.toList() }
        val authorConsensus = authorConsensusFor(candidateSnapshot.map { candidate -> candidate.book })
        val ranked = candidateSnapshot
            .groupBy { candidate -> candidate.searchQuery?.takeIf { query -> query.isNotBlank() } ?: sourceBook.name }
            .flatMap { (query, queryCandidates) -> searchRanker.scoreCandidates(query, queryCandidates) }
            .filter { ranked ->
                ranked.book.source.sourceUrl != sourceBook.source.sourceUrl || ranked.book.bookUrl != sourceBook.bookUrl
            }
            .sortedWith(
                compareByDescending<RankedSearchBook> {
                    authorConfidenceScore(sourceBook, it.book, authorConsensus)
                }
                    .thenByDescending { sourceQualityRouter.bookSourceScore(it.book) }
                    .thenByDescending { it.score }
                    .thenBy { it.sourceIndex }
                    .thenBy { it.resultIndex }
            )
            .distinctBy { ranked -> sourceBookKey(ranked.book) }
        AiBridgeTrace.event(
            "source_content_fallback_search_stage",
            sourceBook.name,
            AiBridgeTrace.fields(
                "stage" to stage,
                "sources" to searchSources.size,
                "queries" to searchQueries.size,
                "raw" to candidateSnapshot.size,
                "candidates" to ranked.size,
                "first" to ranked.take(8).joinToString("|") { candidate -> sourceLabel(candidate.book).debugToken() }
            )
        )
        return ranked
    }

    private fun fallbackDebugLabel(ranked: RankedSearchBook): String {
        return "${ranked.book.source.sourceName}/${ranked.book.source.sourceUrl}" +
            "/score=${ranked.score}" +
            "/last=${ranked.book.lastChapter}"
    }

    private fun resolvedDebugLabel(resolved: ResolvedSourceBook): String {
        return "${resolved.book.source.sourceName}/${resolved.book.source.sourceUrl}" +
            "/chapters=${resolved.catalog.chapters.size}" +
            "/first=${resolved.catalog.chapters.firstOrNull()?.displayTitle}" +
            "/last=${resolved.catalog.chapters.lastOrNull()?.displayTitle}"
    }

    private fun isSameTitleCandidate(target: SourceBook, candidate: SourceBook): Boolean {
        val targetTitle = searchRanker.canonicalTitleKey(target)
        return isSameTitleCandidate(target, setOf(targetTitle), candidate)
    }

    private fun isSameTitleCandidate(
        sourceBook: SourceBook,
        acceptedTitleKeys: Set<String>,
        candidate: SourceBook
    ): Boolean {
        val candidateTitle = searchRanker.canonicalTitleKey(candidate)
        if (candidateTitle.isBlank()) return false
        if (candidateTitle !in acceptedTitleKeys) return certifiedIdentityAcceptsBook(sourceBook, candidate)
        val certifiedTitleKeys = certifiedIdentityTitleKeysFor(sourceBook)
        val sourceTitle = searchRanker.canonicalTitleKey(sourceBook)
        if (candidateTitle == sourceTitle) {
            if (certifiedTitleKeys.isEmpty()) return true
            val candidateAuthor = cleanAuthor(candidate.author)
            if (candidateAuthor.isBlank() || BookIdentity.isAnonymousAuthor(candidateAuthor)) return true
            return certifiedIdentityAcceptsBook(sourceBook, candidate)
        }
        return candidateTitle !in certifiedTitleKeys || certifiedIdentityAcceptsBook(sourceBook, candidate)
    }

    private fun fallbackAcceptedTitleKeys(sourceBook: SourceBook, searchNames: List<String>): Set<String> {
        return searchNames
            .map { name -> searchRanker.canonicalTitleKey(sourceBook.copy(name = name)) }
            .filter { titleKey -> titleKey.isNotBlank() }
            .toSet()
    }

    private fun authorAgreementScore(target: SourceBook, candidate: SourceBook): Int {
        val expectedAuthor = normalizedAuthor(target.author)
        if (expectedAuthor.isBlank()) return 0
        val candidateAuthor = normalizedAuthor(candidate.author)
        if (candidateAuthor.isBlank()) return 1
        return if (
            candidateAuthor.contains(expectedAuthor) ||
            expectedAuthor.contains(candidateAuthor)
        ) {
            2
        } else {
            0
        }
    }

    private fun authorConfidenceScore(
        target: SourceBook,
        candidate: SourceBook,
        authorConsensus: Map<String, Int>
    ): Int {
        val candidateAuthor = normalizedAuthor(candidate.author)
        val consensusScore = if (candidateAuthor.isBlank()) {
            0
        } else {
            (authorConsensus[candidateAuthor] ?: 0) * AUTHOR_CONSENSUS_WEIGHT
        }
        return consensusScore + authorAgreementScore(target, candidate)
    }

    private fun authorConsensusFor(books: List<SourceBook>): Map<String, Int> {
        return books
            .map { book -> normalizedAuthor(book.author) }
            .filter { author -> author.isNotBlank() }
            .groupingBy { author -> author }
            .eachCount()
    }

    private suspend fun loadReadableBookWithTimeout(
        sourceBook: SourceBook,
        sourceEngine: LegadoSourceEngine,
        timeoutMs: Long,
        materializationMemo: RequestCatalogMaterializationMemo? = null,
        pinMaterializationMemoResult: Boolean = false
    ): ResolvedSourceBook? {
        return loadReadableBookDetachedAndDrained(
            sourceBook,
            sourceEngine,
            timeoutMs,
            materializationMemo,
            pinMaterializationMemoResult
        )
    }

    private suspend fun loadReadableBookDetachedAndDrained(
        sourceBook: SourceBook,
        sourceEngine: LegadoSourceEngine,
        timeoutMs: Long,
        materializationMemo: RequestCatalogMaterializationMemo? = null,
        pinMaterializationMemoResult: Boolean = false
    ): ResolvedSourceBook? {
        val parentScope = currentSourceRequestScope()
        val childScope = newSourceRequestScope("catalogMaterialization", sourceBookKey(sourceBook), parentScope)
        val scope = CoroutineScope(
            SourceNetworkDispatchers.forScope(childScope) +
                SupervisorJob() +
                sourceRequestContext(childScope)
        )
        val deferred = scope.async {
            loadReadableBookWithinMaterializationBudget(
                sourceBook,
                sourceEngine,
                materializationMemo,
                pinMaterializationMemoResult
            )
        }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            if (!deferred.isCompleted) {
                cancelSourceRequests(childScope)
                deferred.cancel()
            }
            withContext(NonCancellable) {
                withTimeoutOrNull(CATALOG_MATERIALIZATION_DRAIN_TIMEOUT_MS) { deferred.join() }
            }
            cancelSourceRequests(childScope)
            scope.coroutineContext.cancelChildren()
        }
    }

    private suspend fun loadReadableBookInCurrentRequestWithTimeout(
        sourceBook: SourceBook,
        sourceEngine: LegadoSourceEngine,
        timeoutMs: Long
    ): ResolvedSourceBook? {
        return withTimeoutOrNull(timeoutMs) {
            loadReadableBookWithinMaterializationBudget(sourceBook, sourceEngine)
        }
    }

    private suspend fun loadReadableBookWithinMaterializationBudget(
        sourceBook: SourceBook,
        sourceEngine: LegadoSourceEngine,
        materializationMemo: RequestCatalogMaterializationMemo? = null,
        pinMaterializationMemoResult: Boolean = false
    ): ResolvedSourceBook? {
        val prepared = prepareReadableBook(sourceBook, sourceEngine) ?: return null
        val physicalCatalogKey = physicalCatalogKey(prepared.book, prepared.detail)
        suspend fun materialize(): ResolvedSourceBook? {
            return withCatalogMaterializationBudget(sourceBook) {
                materializeReadableBook(sourceBook, prepared, sourceEngine)
            }
        }
        return if (materializationMemo != null && physicalCatalogKey != null) {
            materializationMemo.resolve(physicalCatalogKey, pinMaterializationMemoResult) { materialize() }
        } else {
            materialize()
        }
    }

    private suspend fun <T> withCatalogMaterializationBudget(
        sourceBook: SourceBook,
        block: suspend () -> T
    ): T {
        return catalogMaterializationSemaphore.withPermit {
            notifyCatalogMaterialization(sourceBook, started = true)
            try {
                block()
            } finally {
                notifyCatalogMaterialization(sourceBook, started = false)
            }
        }
    }

    private fun notifyCatalogMaterialization(sourceBook: SourceBook, started: Boolean) {
        runCatching { catalogMaterializationLifecycle(sourceBook, started) }
            .onFailure { error -> LogUtils.e(error) }
    }

    private fun prepareReadableBook(
        sourceBook: SourceBook,
        sourceEngine: LegadoSourceEngine
    ): PreparedReadableBook? {
        return runCatching {
            val detail = when (val value = sourceEngine.getBookDetail(sourceBook)) {
                is EngineResult.Success -> value.value
                is EngineResult.Failure -> return null
            }
            if (!boundRouteDetailAccepted(sourceBook, detail)) return null
            val enrichedBook = detail.toSearchBook(sourceBook)
            val enrichedDetail = detail.copy(
                book = enrichedBook,
                name = enrichedBook.name,
                author = enrichedBook.author,
                coverUrl = enrichedBook.coverUrl,
                intro = enrichedBook.intro,
                kind = enrichedBook.kind,
                lastChapter = enrichedBook.lastChapter
            )
            PreparedReadableBook(enrichedBook, enrichedDetail)
        }.getOrElse { error ->
            LogUtils.e(error)
            null
        }
    }

    private fun materializeReadableBook(
        sourceBook: SourceBook,
        prepared: PreparedReadableBook,
        sourceEngine: LegadoSourceEngine
    ): ResolvedSourceBook? {
        return runCatching {
            val enrichedBook = prepared.book
            val enrichedDetail = prepared.detail
            val catalog = when (val value = sourceEngine.getCanonicalChapterList(enrichedDetail)) {
                is EngineResult.Success -> value.value
                is EngineResult.Failure -> return null
            }
            if (catalog.chapters.size < minReadableChapterCountFor(catalog.chapters.size)) return null
            val coverCandidates = coverCandidateUrls(enrichedBook.coverUrl, listOf(sourceBook.coverUrl))
            ResolvedSourceBook(
                book = enrichedBook,
                detail = enrichedDetail,
                catalog = catalog,
                routeId = SourceEngineBookRoute.bookId(enrichedBook, coverCandidates),
                coverCandidates = coverCandidates
            )
        }.getOrNull()
    }

    private suspend fun <T> runDetachedWithTimeout(timeoutMs: Long, block: () -> T?): T? {
        val parentScope = currentSourceRequestScope()
        val childScope = newSourceRequestScope("detached", timeoutMs.toString(), parentScope)
        val scope = CoroutineScope(
            SourceNetworkDispatchers.forScope(childScope) +
                SupervisorJob() +
                sourceRequestContext(childScope)
        )
        val deferred = scope.async { block() }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            if (!deferred.isCompleted) deferred.cancel()
            cancelSourceRequests(childScope)
            scope.coroutineContext.cancelChildren()
        }
    }

    private fun physicalCatalogKey(book: SourceBook, detail: SourceBookDetail): String? {
        val sourceUrl = book.source.sourceUrl.trim().trimEnd('/')
        val tocUrl = detail.tocUrl.trim().trimEnd('/')
        if (sourceUrl.isBlank() || tocUrl.isBlank()) return null
        return "$sourceUrl\n$tocUrl"
    }

    private fun sourceLabel(book: SourceBook): String {
        return "${book.source.sourceName}@${book.source.sourceUrl}"
    }

    private fun sourceLabel(source: BookSource): String {
        return "${source.sourceName}@${source.sourceUrl}"
    }

    private fun sourceKey(source: BookSource): String {
        return source.sourceUrl.ifBlank { source.sourceName }
    }

    private fun v9MemorySourceKey(book: SourceBook): String {
        return SourceEngineBookRoute.sourceKey(book)
    }

    private fun String.debugToken(): String {
        return replace(Regex("""[\s=:/\\#]+"""), "_").take(180)
    }

    override suspend fun getBookInfo(bookId: String?): BookDetailBeanInOwn = withSourceRequestScope("detail", bookId) {
        withContext(activeSourceRequestDispatcher()) {
            val startedAt = System.currentTimeMillis()
            val route = SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
            val source = sourceFinder(route.sourceUrl)
            val sourceBook = SourceEngineBookRoute.toSourceBook(source, route)
            AiBridgeTrace.event(
                "source_detail_started",
                sourceBook.name,
                "author_${sourceBook.author.debugToken()}_source_${sourceLabel(sourceBook).debugToken()}"
            )
            val preview = resolveDetailPreviewBook(sourceBook)
            val resolved = preview.resolved
            val detail = resolved.detail
            val rawChapters = resolved.catalog.chapters
            val displayChapters = displayAnchorCatalogChapters(resolved)
            val previewCover = selectVerifiedCover(detail.coverUrl, resolved.book.coverUrl, sourceBook.coverUrl)
            val previewCoverCandidates = coverCandidateUrls(
                previewCover,
                SourceEngineBookRoute.coverCandidates(route) +
                    resolved.coverCandidates +
                    listOf(detail.coverUrl, resolved.book.coverUrl, sourceBook.coverUrl)
            )
            val displayBook = detailDisplayRouteBook(
                requestedBook = sourceBook,
                resolvedBook = resolved.book,
                detail = detail,
                coverUrl = previewCover,
                sessionValidated = preview.mode.startsWith("session-")
            )
            val detailRouteId = SourceEngineBookRoute.bookId(
                displayBook,
                previewCoverCandidates
            )
            val previewLastChapter = rawChapters.lastOrNull()?.displayTitle
                ?: SourceEngineMetadataCleaner.cleanText(detail.lastChapter).ifBlank {
                    SourceEngineMetadataCleaner.cleanText(route.lastChapter)
                }
            val detailBean = BookDetailBeanInOwn().apply {
                routeId = detailRouteId
                shelfBookId = SourceEngineBookRoute.shelfBookId(displayBook)
                this.bookId = detailRouteId.hashCode()
                title = displayBook.name
                author = cleanAuthor(displayBook.author)
                cover = previewCover
                coverCandidates = previewCoverCandidates
                desc = displayIntro(detail.intro)
                lastChapter = previewLastChapter.ifBlank { null }
                chaptersCount = displayChapters.size.takeIf { it > 0 } ?: rawChapters.size
                updateTime = System.currentTimeMillis()
                Log.i(
                    TAG,
                    "operation=detailPreviewResolved provider=$providerName title=$title author=$author " +
                        "mode=${preview.mode} rawChapters=${rawChapters.size} cover=${!cover.isNullOrBlank()} " +
                        "intro=${!desc.isNullOrBlank()} durationMs=${System.currentTimeMillis() - startedAt} " +
                        "source=${sourceLabel(resolved.book)}"
                )
                AiBridgeTrace.state(
                    "source_detail_preview_resolved",
                    title.orEmpty(),
                    "author_${author.orEmpty().debugToken()}_raw_${rawChapters.size}" +
                        "_last_${lastChapter.orEmpty().debugToken()}" +
                        "_cover_${!cover.isNullOrBlank()}_intro_${!desc.isNullOrBlank()}" +
                        "_mode_${preview.mode.debugToken()}_ms_${System.currentTimeMillis() - startedAt}" +
                        "_source_${sourceLabel(resolved.book).debugToken()}"
                )
            }
            val collBook = detailBean.collBookBean
            val chapterBeans = displayChapters.toBookChapterBeans(collBook)
            if (chapterBeans.isNotEmpty()) {
                detailBean.bookChapters = chapterBeans
                collBook.setBookChapters(chapterBeans)
                collBook.chaptersCount = chapterBeans.size
                collBook.lastChapter = chapterBeans.lastOrNull()?.title ?: detailBean.lastChapter
            }
            detailBean
        }
    }

    private fun detailDisplayRouteBook(
        requestedBook: SourceBook,
        resolvedBook: SourceBook,
        detail: SourceBookDetail,
        coverUrl: String,
        sessionValidated: Boolean
    ): SourceBook {
        val enrichedBook = detail.toSearchBook(resolvedBook)
        val preserveRequestedIdentity = shouldPreserveDetailDisplayIdentity(
            requestedBook = requestedBook,
            resolvedBook = enrichedBook,
            sessionValidated = sessionValidated
        )
        val displayName = if (preserveRequestedIdentity) {
            requestedBook.name.ifBlank { enrichedBook.name }
        } else {
            enrichedBook.name.ifBlank { requestedBook.name }
        }
        val displayAuthor = if (preserveRequestedIdentity) {
            preferredCompatibleDetailAuthor(
                requestedBook.author,
                enrichedBook.author,
                resolvedBook.author,
                detail.author
            )
        } else {
            preferredCompatibleDetailAuthor(
                enrichedBook.author,
                resolvedBook.author,
                detail.author,
                requestedBook.author
            )
        }
        return resolvedBook.copy(
            name = displayName,
            author = displayAuthor,
            coverUrl = coverUrl,
            intro = cleanIntro(detail.intro).ifBlank { cleanIntro(enrichedBook.intro).ifBlank { cleanIntro(resolvedBook.intro) } },
            kind = detail.kind.ifBlank { enrichedBook.kind.ifBlank { resolvedBook.kind } },
            lastChapter = detail.lastChapter.ifBlank { enrichedBook.lastChapter.ifBlank { resolvedBook.lastChapter } }
        )
    }

    private suspend fun readableResolvedBookIfFresh(
        order: Int,
        resolved: ResolvedSourceBook,
        minimumFreshness: CatalogFreshnessSignal?
    ): ReadableResolvedSourceBook? {
        if (minimumFreshness != null) {
            val catalogSignal = rawCatalogFreshnessSignal(resolved)
            if (catalogFreshnessBehind(catalogSignal, minimumFreshness)) {
                AiBridgeTrace.event(
                    "source_detail_fallback_probe_skipped",
                    resolved.detail.name,
                    AiBridgeTrace.fields(
                        "reason" to "catalog_behind_existing",
                        "source" to sourceLabel(resolved.book),
                        "candidateOrdinal" to catalogSignal.lastReadableOrdinal,
                        "existingOrdinal" to minimumFreshness.lastReadableOrdinal,
                        "candidateCount" to catalogSignal.chapterCount,
                        "existingCount" to minimumFreshness.chapterCount
                    )
                )
                return null
            }
        }
        return readableResolvedBook(order, resolved)
    }

    private fun shouldPreserveDetailDisplayIdentity(
        requestedBook: SourceBook,
        resolvedBook: SourceBook,
        sessionValidated: Boolean
    ): Boolean {
        val requestedTitle = searchRanker.canonicalTitleKey(requestedBook)
        val resolvedTitle = searchRanker.canonicalTitleKey(resolvedBook)
        if (requestedTitle.isBlank() || resolvedTitle.isBlank()) return false
        val authorsCompatible = BookIdentity.authorsCompatible(requestedBook.author, resolvedBook.author)
        if (requestedTitle == resolvedTitle) return authorsCompatible
        if (!sessionValidated) return false
        if (sameOrContainedSearchKey(requestedTitle, resolvedTitle)) return true
        return authorsCompatible && catalogAliasTitleMayNeedValidation(requestedTitle, resolvedTitle)
    }

    private fun preferredCompatibleDetailAuthor(primary: String?, vararg candidates: String?): String {
        var selected = cleanAuthor(primary.orEmpty())
        candidates.forEach { candidate ->
            val author = cleanAuthor(candidate.orEmpty())
            if (author.isBlank()) return@forEach
            if (selected.isBlank() || BookIdentity.authorsCompatible(selected, author)) {
                selected = BookIdentity.preferredDisplayAuthor(selected, author)
            }
        }
        return selected
    }

    private suspend fun resolveDetailPreviewBook(sourceBook: SourceBook): DetailPreviewResolved {
        val waterfall = rememberBookContentWaterfall(sourceBook)
        cachedResolvedBook(waterfall, sourceBook)?.let { resolved ->
            return DetailPreviewResolved(resolved, "session-cached")
        }
        if (!strictSingleSourceLock()) {
            bestFirstDisplayBook(waterfall)?.let { resolved ->
                return DetailPreviewResolved(resolved, "session-evidence")
            }
        }
        val resolved = loadReadableBookWithTimeout(sourceBook, engine, DETAIL_PREVIEW_TIMEOUT_MS)
            ?: error("Source-engine detail preview failed: ${sourceBook.name} ${sourceBook.bookUrl}")
        cacheResolvedBookInWaterfall(waterfall, resolved)
        return DetailPreviewResolved(resolved, "direct")
    }

    private suspend fun selectCoverWithFallback(
        requestedBook: SourceBook,
        resolved: ResolvedSourceBook
    ): String {
        val direct = selectVerifiedCover(resolved.detail.coverUrl, resolved.book.coverUrl, requestedBook.coverUrl)
        if (inspectCoverUrl(direct).usable) return direct
        val fallback = findCoverFallback(requestedBook)
        return selectVerifiedCover(direct, fallback)
    }

    private fun selectVerifiedCover(vararg candidates: String?): String {
        val cleaned = candidates
            .map { candidate -> BookCoverUrl.clean(candidate) }
            .filter { candidate -> candidate.isNotBlank() }
            .distinct()
        cleaned.firstOrNull { candidate -> inspectCoverUrl(candidate).usable }?.let { return it }
        return cleaned.fold("") { best, candidate -> BookCoverUrl.bestLikelyImage(best, candidate) }
    }

    private suspend fun findCoverFallback(sourceBook: SourceBook): String? {
        val waterfall = rememberBookContentWaterfall(sourceBook)
        val memoryCover = buildList {
            verifiedBooksSnapshot(waterfall).forEach { resolved ->
                add(resolved.detail.coverUrl)
                add(resolved.book.coverUrl)
            }
            synchronized(waterfall.candidates) { waterfall.candidates.toList() }.forEach { ranked ->
                add(ranked.book.coverUrl)
            }
        }.map { url -> BookCoverUrl.clean(url) }
            .firstOrNull { url -> BookCoverUrl.isLikelyImage(url) && inspectCoverUrl(url).usable }
        if (memoryCover != null) return memoryCover
        val candidates = fallbackCandidatesFor(
            sourceBook = sourceBook,
            maxGlobalSources = MAX_COVER_FALLBACK_SEARCH_SOURCES,
            globalTargetCandidates = MAX_COVER_FALLBACK_SEARCH_TARGETS
        ).take(MAX_COVER_FALLBACK_CANDIDATES)
        if (candidates.isEmpty()) return null
        val probeScope = CoroutineScope(activeSourceRequestDispatcher() + SupervisorJob() + activeSourceRequestContext())
        val semaphore = Semaphore(MAX_COVER_FALLBACK_CONCURRENT_PROBES)
        return try {
            val probes = candidates.mapIndexed { order, candidate ->
                probeScope.async {
                    semaphore.withPermit {
                        val detail = runDetachedWithTimeout(COVER_FALLBACK_DETAIL_TIMEOUT_MS) {
                            when (val value = detailProbeEngine.getBookDetail(candidate.book)) {
                                is EngineResult.Success -> value.value
                                is EngineResult.Failure -> null
                            }
                        } ?: return@withPermit null
                        if (detailAgreementScore(candidate.book, detail) < 0) return@withPermit null
                        val cover = selectVerifiedCover(detail.coverUrl, candidate.book.coverUrl)
                        if (!inspectCoverUrl(cover).usable) return@withPermit null
                        CoverFallback(order, candidate, cover)
                    }
                }
            }
            val resolved = awaitFinishedValuesWithin(probes, COVER_FALLBACK_TOTAL_TIMEOUT_MS)
            val best = resolved.sortedWith(
                compareByDescending<CoverFallback> { sourceQualityRouter.bookSourceScore(it.ranked.book) }
                    .thenBy { sourcePriorityIndex(it.ranked.book.source, it.ranked.book.name) }
                    .thenBy { it.order }
            ).firstOrNull()
            if (best != null) {
                Log.i(
                    TAG,
                    "operation=coverFallbackResolved provider=$providerName title=${sourceBook.name} " +
                        "source=${sourceLabel(best.ranked.book)} cover=${best.coverUrl}"
                )
            }
            best?.coverUrl
        } finally {
            probeScope.coroutineContext.cancelChildren()
        }
    }

    override suspend fun getBookFolder(bookId: String?, collBookBean: CollBookBean): List<BookChapterBean> =
        getBookFolder(bookId, collBookBean, triggerV8ForReading = false)

    suspend fun getBookFolder(
        bookId: String?,
        collBookBean: CollBookBean,
        triggerV8ForReading: Boolean,
        priority: SourceRequestPriority = SourceRequestPriority.FOREGROUND
    ): List<BookChapterBean> =
        withSourceRequestScope("catalog", bookId, priority = priority) {
            val startedAt = System.currentTimeMillis()
            val materializationMemo = RequestCatalogMaterializationMemo()
            AiBridgeTrace.event(
                "source_catalog_provider_entered",
                collBookBean.title.orEmpty(),
                AiBridgeTrace.fields(
                    "bookId" to bookId.orEmpty(),
                    "cached" to (collBookBean.getBookChapters()?.size ?: 0)
                )
            )
            val fastResult = withContext(Dispatchers.Default) {
                fastCatalogBookChapterBeans(
                    bookId,
                    collBookBean,
                    startedAt,
                    triggerV8ForReading,
                    materializationMemo
                )
            }
            fastResult.chapters?.let { chapters ->
                return@withSourceRequestScope chapters
            }
            withContext(activeSourceRequestDispatcher()) {
                verifiedCatalogBookChapterBeans(
                    bookId = bookId,
                    collBookBean = collBookBean,
                    startedAt = startedAt,
                    triggerV8ForReading = triggerV8ForReading,
                    fastStaleResolved = fastResult.staleResolved,
                    materializationMemo = materializationMemo
                )
            }
        }

    private suspend fun fastCatalogBookChapterBeans(
        bookId: String?,
        collBookBean: CollBookBean,
        startedAt: Long,
        triggerV8ForReading: Boolean,
        materializationMemo: RequestCatalogMaterializationMemo
    ): FastCatalogBookChapterResult {
        val routeStartedAt = System.currentTimeMillis()
        val route = SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
        val sourceStartedAt = System.currentTimeMillis()
        val source = sourceFinder(route.sourceUrl)
        val sourceBook = SourceEngineBookRoute.toSourceBook(source, route)
        val waterfallStartedAt = System.currentTimeMillis()
        val waterfall = rememberBookContentWaterfall(sourceBook)
        loadPersistedTierIntoWaterfall(waterfall, tierShelfBookId(collBookBean))
        val sessionTrusted = verifiedBookCount(waterfall)
        val sessionHasCover = hasTrustedCover(waterfall)
        val fastResolved = resolveCatalogAnchorBook(
            sourceBook,
            waterfall,
            DETAIL_PREVIEW_TIMEOUT_MS,
            materializationMemo
        )
        val fastReason = when {
            fastResolved != null && sessionTrusted >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT -> "trusted_session_catalog"
            fastResolved != null -> "single_anchor_catalog"
            sessionTrusted < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT -> "insufficient_trusted_sources"
            !sessionHasCover -> "missing_trusted_cover"
            else -> "no_readable_head_catalog"
        }
        AiBridgeTrace.event(
            "source_catalog_fast_probe",
            sourceBook.name,
            AiBridgeTrace.fields(
                "routeMs" to (sourceStartedAt - routeStartedAt),
                "sourceMs" to (waterfallStartedAt - sourceStartedAt),
                "waterfallMs" to (System.currentTimeMillis() - waterfallStartedAt),
                "trusted" to sessionTrusted,
                "cover" to sessionHasCover,
                "result" to (fastResolved != null),
                "reason" to fastReason,
                "elapsedMs" to (System.currentTimeMillis() - startedAt)
            )
        )
        val resolved = fastResolved ?: return FastCatalogBookChapterResult()
        staleCatalogComparison(resolved, collBookBean.getBookChapters())?.let { comparison ->
            traceCatalogAnchorStaleAgainstExisting(
                sourceBook = sourceBook,
                resolved = resolved,
                comparison = comparison,
                mode = "anchor-fast",
                elapsedMs = System.currentTimeMillis() - startedAt
            )
            return FastCatalogBookChapterResult(staleResolved = resolved)
        }
        val detail = resolved.detail
        val canonicalCatalog = resolved.catalog
        AiBridgeTrace.event(
            "source_catalog_anchor_selected",
            detail.name,
            AiBridgeTrace.fields(
                "rawChapters" to canonicalCatalog.chapters.size,
                "duplicates" to canonicalCatalog.duplicateCount,
                "trusted" to verifiedBookCount(waterfall),
                "reason" to fastReason,
                "elapsedMs" to (System.currentTimeMillis() - startedAt)
            )
        )
        val trimStartedAt = System.currentTimeMillis()
        val chapters = displayAnchorCatalogChapters(resolved, waterfall)
        val trimMs = System.currentTimeMillis() - trimStartedAt
        val trimmedCount = canonicalCatalog.chapters.size - chapters.size
        val mode = "anchor-fast"
        Log.i(
            TAG,
            "operation=catalogResolved provider=$providerName mode=$mode title=${detail.name} " +
                "chapters=${chapters.size} rawChapters=${canonicalCatalog.chapters.size} " +
                "trimmed=$trimmedCount duplicates=${canonicalCatalog.duplicateCount} trimMs=$trimMs " +
                "first=${chapters.firstOrNull()?.displayTitle} last=${chapters.lastOrNull()?.displayTitle} " +
                "durationMs=${System.currentTimeMillis() - startedAt}"
        )
        AiBridgeTrace.state(
            "source_catalog_anchor_displayed",
            detail.name,
            "chapters_${chapters.size}_raw_${canonicalCatalog.chapters.size}" +
                "_hidden_${trimmedCount}" +
                "_first_${chapters.firstOrNull()?.displayTitle.orEmpty().debugToken()}" +
                "_last_${chapters.lastOrNull()?.displayTitle.orEmpty().debugToken()}" +
                "_source_${sourceLabel(resolved.book).debugToken()}" +
                "_mode_${mode}_reason_${fastReason}_trusted_${verifiedBookCount(waterfall)}" +
                "_trimMs_${trimMs}" +
                "_durationMs_${System.currentTimeMillis() - startedAt}"
        )
        scheduleDisplayedCatalogV8IfNeeded(
            waterfall = waterfall,
            resolved = resolved,
            triggerV8ForReading = triggerV8ForReading,
            reason = "reading-catalog-anchor-fast",
            bookId = bookId,
            collBookBean = collBookBean
        )
        return FastCatalogBookChapterResult(chapters = chapters.toBookChapterBeans(collBookBean))
    }

    private suspend fun verifiedCatalogBookChapterBeans(
        bookId: String?,
        collBookBean: CollBookBean,
        startedAt: Long,
        triggerV8ForReading: Boolean,
        fastStaleResolved: ResolvedSourceBook?,
        materializationMemo: RequestCatalogMaterializationMemo
    ): List<BookChapterBean> {
        val route = SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
        val source = sourceFinder(route.sourceUrl)
        val sourceBook = SourceEngineBookRoute.toSourceBook(source, route)
        val waterfall = rememberBookContentWaterfall(sourceBook)
        loadPersistedTierIntoWaterfall(waterfall, tierShelfBookId(collBookBean))
        val sessionTrusted = verifiedBookCount(waterfall)
        val sessionHasCover = hasTrustedCover(waterfall)
        AiBridgeTrace.event(
            "source_catalog_started",
            sourceBook.name,
            AiBridgeTrace.fields(
                "author" to sourceBook.author,
                "source" to sourceLabel(sourceBook),
                "sessionTrusted" to sessionTrusted,
                "sessionCover" to sessionHasCover,
                "fast" to false
            )
        )
        AiBridgeTrace.event(
            "source_catalog_decision",
            sourceBook.name,
            AiBridgeTrace.fields(
                "mode" to "verified_tail",
                "reason" to "fast_probe_failed",
                "sessionTrusted" to sessionTrusted,
                "candidates" to synchronized(waterfall.candidates) { waterfall.candidates.size }
            )
        )
        val anchorResolved = fastStaleResolved
            ?: resolveCatalogAnchorBook(
                sourceBook,
                waterfall,
                DETAIL_DIRECT_TIMEOUT_MS,
                materializationMemo
            )
        val resolved = if (strictSingleSourceLock()) {
            anchorResolved
                ?: error("Primary source catalog load failed: ${sourceBook.name} ${sourceBook.bookUrl}")
        } else {
            anchorResolved
                ?.let { resolved ->
                    refreshStaleCatalogAnchorIfNeeded(
                        sourceBook = sourceBook,
                        waterfall = waterfall,
                        collBookBean = collBookBean,
                        resolved = resolved,
                        startedAt = startedAt,
                        materializationMemo = materializationMemo
                    )
                }
                ?: resolveReadableBook(sourceBook).also { anchor -> cacheResolvedBookInWaterfall(waterfall, anchor) }
        }
        val detail = resolved.detail
        val canonicalCatalog = resolved.catalog
        val chapters = displayAnchorCatalogChapters(resolved, waterfall)
        val trimmedCount = canonicalCatalog.chapters.size - chapters.size
        val mode = "anchor-direct"
        Log.i(
            TAG,
            "operation=catalogResolved provider=$providerName mode=$mode title=${detail.name} " +
                "chapters=${chapters.size} rawChapters=${canonicalCatalog.chapters.size} " +
                "trimmed=$trimmedCount duplicates=${canonicalCatalog.duplicateCount} " +
                "first=${chapters.firstOrNull()?.displayTitle} last=${chapters.lastOrNull()?.displayTitle} " +
                "durationMs=${System.currentTimeMillis() - startedAt}"
        )
        AiBridgeTrace.state(
            "source_catalog_resolved",
            detail.name,
            "chapters_${chapters.size}_raw_${canonicalCatalog.chapters.size}" +
                "_trimmed_${trimmedCount}" +
                "_first_${chapters.firstOrNull()?.displayTitle.orEmpty().debugToken()}" +
                "_last_${chapters.lastOrNull()?.displayTitle.orEmpty().debugToken()}" +
                "_source_${sourceLabel(resolved.book).debugToken()}" +
                "_mode_${mode}_reason_fast_probe_failed_trusted_${verifiedBookCount(waterfall)}" +
                "_durationMs_${System.currentTimeMillis() - startedAt}"
        )
        scheduleDisplayedCatalogV8IfNeeded(
            waterfall = waterfall,
            resolved = resolved,
            triggerV8ForReading = triggerV8ForReading,
            reason = "reading-catalog-anchor-direct",
            bookId = bookId,
            collBookBean = collBookBean
        )
        return chapters.toBookChapterBeans(collBookBean)
    }

    private fun scheduleDisplayedCatalogV8IfNeeded(
        waterfall: BookContentWaterfall,
        resolved: ResolvedSourceBook,
        triggerV8ForReading: Boolean,
        reason: String,
        bookId: String? = null,
        collBookBean: CollBookBean? = null
    ) {
        if (!triggerV8ForReading) return
        if (!wrongChapterAnalysisEnabled()) return
        scheduleV8ValidationForResolvedBooks(
            waterfall = waterfall,
            resolvedBooks = listOf(resolved),
            reason = reason,
            priority = V8ValidationPriority.BACKGROUND,
            scope = V8ValidationScope.READING_LIGHT,
            bookId = bookId,
            collBookBean = collBookBean
        )
    }

    suspend fun getReadingBootstrapChapters(
        bookId: String?,
        collBookBean: CollBookBean,
        limit: Int
    ): List<BookChapterBean> = withSourceRequestScope("catalog-bootstrap", bookId) {
        withContext(Dispatchers.Default) {
            val startedAt = System.currentTimeMillis()
            val route = SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
            val source = sourceFinder(route.sourceUrl)
            val sourceBook = SourceEngineBookRoute.toSourceBook(source, route)
            val waterfall = rememberBookContentWaterfall(sourceBook)
            val resolved = resolveCatalogAnchorBook(sourceBook, waterfall, DETAIL_PREVIEW_TIMEOUT_MS)
            val reason = when {
                resolved != null && verifiedBookCount(waterfall) >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT -> "trusted_session_catalog"
                resolved != null -> "single_anchor_catalog"
                verifiedBookCount(waterfall) < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT -> "insufficient_trusted_sources"
                !hasTrustedCover(waterfall) -> "missing_trusted_cover"
                else -> "no_readable_head_catalog"
            }
            val chapters = resolved
                ?.catalog
                ?.chapters
                ?.let { chapters -> dropLeadingCatalogFrontMatter(sourceBook.name, chapters) }
                ?.take(limit.coerceAtLeast(1))
                .orEmpty()
            AiBridgeTrace.event(
                "source_catalog_bootstrap",
                sourceBook.name,
                AiBridgeTrace.fields(
                    "chapters" to chapters.size,
                    "limit" to limit,
                    "raw" to (resolved?.catalog?.chapters?.size ?: 0),
                    "trusted" to verifiedBookCount(waterfall),
                    "cover" to hasTrustedCover(waterfall),
                    "reason" to reason,
                    "display" to false,
                    "first" to chapters.firstOrNull()?.displayTitle.orEmpty(),
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
            chapters.toBookChapterBeans(collBookBean)
        }
    }

    fun getCachedReadingCatalog(
        bookId: String?,
        collBookBean: CollBookBean
    ): List<BookChapterBean> {
        val startedAt = System.currentTimeMillis()
        val route = runCatching { SourceEngineBookRoute.decodeBookId(requireNotNull(bookId)) }
            .getOrElse { error ->
                AiBridgeTrace.event(
                    "source_catalog_session_cache_skipped",
                    collBookBean.title.orEmpty(),
                    AiBridgeTrace.fields(
                        "reason" to error.javaClass.simpleName,
                        "durationMs" to (System.currentTimeMillis() - startedAt)
                    )
                )
                return emptyList()
            }
        val sourceBook = runCatching {
            SourceEngineBookRoute.toSourceBook(sourceFinder(route.sourceUrl), route)
        }.getOrElse { error ->
            AiBridgeTrace.event(
                "source_catalog_session_cache_skipped",
                route.name,
                AiBridgeTrace.fields(
                    "reason" to error.javaClass.simpleName,
                    "source" to route.sourceUrl,
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
            return emptyList()
        }
        val waterfall = bookContentWaterfallCache[bookWaterfallKey(sourceBook)] ?: run {
            AiBridgeTrace.event(
                "source_catalog_session_cache_skipped",
                sourceBook.name,
                AiBridgeTrace.fields(
                    "reason" to "missing_waterfall",
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
            return emptyList()
        }
        val resolved = if (strictSingleSourceLock()) {
            cachedResolvedBook(waterfall, sourceBook)
        } else {
            cachedReadingResolvedBook(sourceBook, waterfall)
        } ?: run {
            AiBridgeTrace.event(
                "source_catalog_session_cache_skipped",
                sourceBook.name,
                AiBridgeTrace.fields(
                    "reason" to "missing_resolved",
                    "trusted" to verifiedBookCount(waterfall),
                    "resolved" to synchronized(waterfall.resolvedBooks) { waterfall.resolvedBooks.size },
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
            return emptyList()
        }
        val chapters = displayAnchorCatalogChapters(resolved, waterfall)
        if (chapters.isEmpty()) {
            AiBridgeTrace.event(
                "source_catalog_session_cache_skipped",
                sourceBook.name,
                AiBridgeTrace.fields(
                    "reason" to "empty_catalog",
                    "raw" to resolved.catalog.chapters.size,
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
            return emptyList()
        }
        AiBridgeTrace.state(
            "source_catalog_session_cache_hit",
            sourceBook.name,
            AiBridgeTrace.fields(
                "chapters" to chapters.size,
                "raw" to resolved.catalog.chapters.size,
                "trusted" to verifiedBookCount(waterfall),
                "resolved" to synchronized(waterfall.resolvedBooks) { waterfall.resolvedBooks.size },
                "source" to sourceLabel(resolved.book),
                "last" to chapters.lastOrNull()?.displayTitle.orEmpty(),
                "durationMs" to (System.currentTimeMillis() - startedAt)
            )
        )
        return chapters.toBookChapterBeans(collBookBean)
    }

    override suspend fun getBookContent(
        bookId: String?,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        sourceIndex: Int
    ): String = withSourceRequestScope("content", bookChapter.link) {
        withContext(activeSourceRequestDispatcher()) {
            val route = SourceEngineBookRoute.decodeChapterId(requireNotNull(bookChapter.link))
            val source = sourceFinder(route.sourceUrl)
            val chapter = SourceEngineBookRoute.toSourceChapter(source, route)
            if (bookChapter.sourceEngineCurrentReadRequest) {
                val focusKeys = readingFocusKeysForBook(bookId, sourceBook, sourceBook = chapter.book)
                focusKeys.forEach { key ->
                    readingFocusChapterIndexByBook[key] = chapter.index
                    activeLocalInferenceWakeChannels[key]?.forEach { channel ->
                        channel.trySend(Unit)
                    }
                }
            }
            val startedAt = System.currentTimeMillis()
            var completed = false
            AiBridgeTrace.event(
                "source_content_request",
                sourceBook.title ?: chapter.book.name,
                "chapter_${bookChapter.title.orEmpty().debugToken()}_index_${chapter.index}" +
                    "_source_${sourceLabel(chapter.book).debugToken()}"
            )
            val text = withTimeoutOrNull(CONTENT_REQUEST_TOTAL_TIMEOUT_MS) {
                if (strictSingleSourceLock()) {
                    if (sourceIndex == 0) {
                        val cacheBookIds = resolveChapterCacheBookIds(
                            bookId = bookId,
                            collBookBean = sourceBook,
                            sourceBook = chapter.book
                        )
                        val expectedTitle = expectedChapterTitle(chapter, bookChapter)
                        val chapterLink = bookChapter.link ?: SourceEngineBookRoute.chapterId(chapter)
                        runCatching {
                            readDiskCachedChapterText(cacheBookIds, expectedTitle, chapterLink)
                        }.getOrNull()?.let { cached ->
                            completed = true
                            return@withTimeoutOrNull cached
                        }
                        val primary = loadCleanContentInCurrentRequestWithTimeout(
                            chapter,
                            CONTENT_REQUEST_TOTAL_TIMEOUT_MS,
                            fingerprint = null,
                            expectedChapterTitle = expectedTitle
                        )?.takeIf(::hasDisplayableContent)
                        if (primary != null) {
                            sourceQualityRouter.recordContentResolved(chapter, primary)
                            completed = true
                            return@withTimeoutOrNull primary.cleanedContent
                        }
                        completed = true
                        return@withTimeoutOrNull null
                    }
                    val rotated = readRotatedSingleChapterAlternate(chapter, sourceBook, bookChapter, sourceIndex)
                    completed = true
                    return@withTimeoutOrNull rotated?.cleanedContent
                }
                val hasHiddenMark = wrongChapterAnalysisEnabled() && hasHiddenSourceIntegrityMark(bookChapter)
                if (!hasHiddenMark && sourceIndex == 0) {
                    readFastRoutedChapterContent(chapter, sourceBook, bookChapter)?.let { content ->
                        completed = true
                        return@withTimeoutOrNull content.cleanedContent
                    }
                } else {
                    AiBridgeTrace.event(
                        "source_content_fast_path_bypassed",
                        sourceBook.title ?: chapter.book.name,
                        AiBridgeTrace.fields(
                            "chapter" to bookChapter.title.orEmpty(),
                            "sourceIndex" to sourceIndex,
                            "reason" to if (hasHiddenMark) "v8_mark" else "source_index"
                        )
                    )
                }
                val content = readFirstDisplayChapterContent(chapter, sourceBook, bookChapter, sourceIndex)
                    ?: if (hasHiddenMark && sourceIndex == 0) {
                        readFastRoutedChapterContent(chapter, sourceBook, bookChapter)?.also {
                            AiBridgeTrace.event(
                                "source_content_fast_path_fallback_after_no_alternate",
                                sourceBook.title ?: chapter.book.name,
                                AiBridgeTrace.fields(
                                    "chapter" to bookChapter.title.orEmpty(),
                                    "sourceIndex" to sourceIndex
                                )
                            )
                        }
                    } else {
                        null
                    }
                val resolvedText = content?.cleanedContent
                completed = true
                resolvedText
            }
            if (text != null) return@withContext text
            val reason = if (completed) {
                if (strictSingleSourceLock() && sourceIndex == 0) "primary_source_load_failed" else "trusted_content_missing"
            } else {
                "timeout"
            }
            AiBridgeTrace.state(
                "source_content_request_failed",
                sourceBook.title ?: chapter.book.name,
                AiBridgeTrace.fields(
                    "chapter" to bookChapter.title.orEmpty(),
                    "reason" to reason,
                    "timeoutMs" to CONTENT_REQUEST_TOTAL_TIMEOUT_MS,
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
            error("Source-engine content request failed: $reason ${chapter.book.name} ${chapter.name}")
        }
    }

    private fun List<CanonicalChapter>.toBookChapterBeans(collBookBean: CollBookBean): List<BookChapterBean> {
        return mapIndexedNotNull { index, canonicalChapter ->
            val chapter = canonicalChapter.sourceChapters.firstOrNull() ?: return@mapIndexedNotNull null
            BookChapterBean().apply {
                link = SourceEngineBookRoute.chapterId(chapter)
                title = canonicalChapter.displayTitle
                id = MD5Utils.strToMd5By16(link!!)
                this.bookId = collBookBean.get_id()
                start = index.toLong()
            }
        }
    }

    private suspend fun fastCatalogResolvedBook(waterfall: BookContentWaterfall): ResolvedSourceBook? {
        if (!isTrustedTierReady(waterfall, FIRST_DISPLAY_TRUSTED_SOURCE_COUNT)) return null
        return verifiedBooksSnapshot(waterfall)
            .filter { resolved ->
                resolved.catalog.chapters.size >= minReadableChapterCountFor(resolved.catalog.chapters.size) &&
                    resolved.hasReadableCatalogHead()
            }
            .map { resolved -> catalogAnchorSignal(resolved) }
            .minWithOrNull(catalogAnchorSignalComparator)
            ?.resolved
    }

    private suspend fun resolveCatalogAnchorBook(
        sourceBook: SourceBook,
        waterfall: BookContentWaterfall,
        directTimeoutMs: Long,
        materializationMemo: RequestCatalogMaterializationMemo? = null
    ): ResolvedSourceBook? {
        if (strictSingleSourceLock()) {
            cachedResolvedBook(waterfall, sourceBook)?.let { return it }
            return loadReadableBookWithTimeout(
                sourceBook,
                engine,
                directTimeoutMs,
                materializationMemo,
                pinMaterializationMemoResult = materializationMemo != null
            )?.also { resolved -> traceCatalogAnchorLoaded(waterfall, sourceBook, resolved) }
        }
        val trustedResolved = fastCatalogResolvedBook(waterfall)
        val cachedResolved = cachedResolvedBook(waterfall, sourceBook)
        val sessionResolved = if (
            trustedResolved != null && shouldPreferTrustedCatalogAnchor(trustedResolved, cachedResolved)
        ) {
            trustedResolved
        } else {
            cachedResolved ?: trustedResolved
        }
        val directResolved = loadReadableBookWithTimeout(
            sourceBook,
            engine,
            directTimeoutMs,
            materializationMemo,
            pinMaterializationMemoResult = materializationMemo != null
        )
            ?.also { resolved -> traceCatalogAnchorLoaded(waterfall, sourceBook, resolved) }
            ?: return sessionResolved
        return if (
            sessionResolved != null && shouldPreferTrustedCatalogAnchor(sessionResolved, directResolved)
        ) {
            sessionResolved
        } else {
            directResolved
        }
    }

    private fun traceCatalogAnchorLoaded(
        waterfall: BookContentWaterfall,
        sourceBook: SourceBook,
        resolved: ResolvedSourceBook
    ) {
        cacheResolvedBookInWaterfall(waterfall, resolved)
        AiBridgeTrace.event(
            "source_catalog_anchor_loaded",
            sourceBook.name,
            AiBridgeTrace.fields(
                "source" to sourceLabel(resolved.book),
                "chapters" to resolved.catalog.chapters.size,
                "trusted" to verifiedBookCount(waterfall)
            )
        )
    }

    private suspend fun shouldPreferTrustedCatalogAnchor(
        trustedResolved: ResolvedSourceBook,
        cachedResolved: ResolvedSourceBook?
    ): Boolean {
        if (cachedResolved != null && trustedResolved.routeId == cachedResolved.routeId) {
            val trustedRaw = rawCatalogFreshnessSignal(trustedResolved)
            val cachedRaw = rawCatalogFreshnessSignal(cachedResolved)
            return !catalogFreshnessBehind(trustedRaw, cachedRaw)
        }
        val cachedSignal = cachedResolved?.let { catalogAnchorSignal(it) } ?: return true
        val trustedSignal = catalogAnchorSignal(trustedResolved)
        return trustedSignal.lastReadableOrdinal > cachedSignal.lastReadableOrdinal ||
            trustedSignal.readableChapterCount > cachedSignal.readableChapterCount
    }

    private suspend fun refreshStaleCatalogAnchorIfNeeded(
        sourceBook: SourceBook,
        waterfall: BookContentWaterfall,
        collBookBean: CollBookBean,
        resolved: ResolvedSourceBook,
        startedAt: Long,
        materializationMemo: RequestCatalogMaterializationMemo
    ): ResolvedSourceBook {
        val comparison = staleCatalogComparison(resolved, collBookBean.getBookChapters()) ?: return resolved
        traceCatalogAnchorStaleAgainstExisting(
            sourceBook = sourceBook,
            resolved = resolved,
            comparison = comparison,
            mode = "anchor-direct",
            elapsedMs = System.currentTimeMillis() - startedAt
        )
        val refreshed = try {
            findReadableFallback(
                sourceBook,
                globalSearchWhenPersonalBelow = BOOK_CONTENT_TIER_GLOBAL_SEARCH_PERSONAL_THRESHOLD,
                minimumFreshness = comparison.existing,
                materializationMemo = materializationMemo
            )?.also { anchor -> cacheResolvedBookInWaterfall(waterfall, anchor) }
                ?: return resolved
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            LogUtils.e(error)
            AiBridgeTrace.event(
                "source_catalog_anchor_refresh_failed",
                sourceBook.name,
                AiBridgeTrace.fields(
                    "source" to sourceLabel(resolved.book),
                    "anchorOrdinal" to comparison.anchor.lastReadableOrdinal,
                    "existingOrdinal" to comparison.existing.lastReadableOrdinal,
                    "elapsedMs" to (System.currentTimeMillis() - startedAt)
                )
            )
            return resolved
        }
        val refreshedSignal = catalogFreshnessSignal(refreshed)
        val useRefreshed = !catalogFreshnessBehind(refreshedSignal, comparison.existing) &&
            catalogFreshnessAhead(refreshedSignal, comparison.anchor)
        AiBridgeTrace.event(
            if (useRefreshed) "source_catalog_anchor_refreshed_from_fallback" else "source_catalog_anchor_refresh_not_better",
            sourceBook.name,
            AiBridgeTrace.fields(
                "source" to sourceLabel(refreshed.book),
                "fromOrdinal" to comparison.anchor.lastReadableOrdinal,
                "toOrdinal" to refreshedSignal.lastReadableOrdinal,
                "existingOrdinal" to comparison.existing.lastReadableOrdinal,
                "fromCount" to comparison.anchor.chapterCount,
                "toCount" to refreshedSignal.chapterCount,
                "existingCount" to comparison.existing.chapterCount,
                "elapsedMs" to (System.currentTimeMillis() - startedAt)
            )
        )
        return if (useRefreshed) refreshed else resolved
    }

    private suspend fun catalogAnchorSignal(resolved: ResolvedSourceBook): CatalogAnchorSignal {
        val readableChapters = catalogAnchorReadableChapters(resolved)
        val lastReadableOrdinal = lastChapterOrdinal(readableChapters)
        val tailOrdinalGapCount = tailOrdinalGapCount(readableChapters)
        return CatalogAnchorSignal(
            resolved = resolved,
            readableChapterCount = readableChapters.size,
            lastReadableOrdinal = lastReadableOrdinal,
            tailOrdinalGapCount = tailOrdinalGapCount,
            tailContinuityScore = tailContinuityScore(lastReadableOrdinal, tailOrdinalGapCount)
        )
    }

    private fun staleCatalogComparison(
        resolved: ResolvedSourceBook,
        existingChapters: List<BookChapterBean>?
    ): CatalogStalenessComparison? {
        val existing = catalogFreshnessSignal(existingChapters) ?: return null
        val anchor = rawCatalogFreshnessSignal(resolved)
        if (!catalogFreshnessBehind(anchor, existing)) return null
        return CatalogStalenessComparison(existing = existing, anchor = anchor)
    }

    private suspend fun catalogFreshnessSignal(resolved: ResolvedSourceBook): CatalogFreshnessSignal {
        val readableChapters = catalogAnchorReadableChapters(resolved)
        return CatalogFreshnessSignal(
            chapterCount = readableChapters.size,
            lastReadableOrdinal = lastChapterOrdinal(readableChapters),
            lastTitle = readableChapters.lastOrNull()?.displayTitle.orEmpty()
        )
    }

    private fun rawCatalogFreshnessSignal(resolved: ResolvedSourceBook): CatalogFreshnessSignal {
        val readableChapters = readableAnchorCatalogChapters(resolved)
        return CatalogFreshnessSignal(
            chapterCount = readableChapters.size,
            lastReadableOrdinal = lastChapterOrdinal(readableChapters),
            lastTitle = readableChapters.lastOrNull()?.displayTitle.orEmpty()
        )
    }

    private fun catalogFreshnessSignal(chapters: List<BookChapterBean>?): CatalogFreshnessSignal? {
        val visibleChapters = chapters.orEmpty().filter { chapter -> !chapter.title.isNullOrBlank() }
        if (visibleChapters.isEmpty()) return null
        return CatalogFreshnessSignal(
            chapterCount = visibleChapters.size,
            lastReadableOrdinal = visibleChapters
                .asReversed()
                .firstNotNullOfOrNull { chapter -> chapterNormalizer.normalize(chapter.title.orEmpty()).ordinal }
                ?: 0,
            lastTitle = visibleChapters.last().title.orEmpty()
        )
    }

    private fun catalogFreshnessBehind(
        candidate: CatalogFreshnessSignal,
        existing: CatalogFreshnessSignal
    ): Boolean {
        if (candidate.lastReadableOrdinal > 0 && existing.lastReadableOrdinal > 0) {
            return candidate.lastReadableOrdinal < existing.lastReadableOrdinal
        }
        return candidate.chapterCount < existing.chapterCount
    }

    private fun catalogFreshnessAhead(
        candidate: CatalogFreshnessSignal,
        existing: CatalogFreshnessSignal
    ): Boolean {
        if (candidate.lastReadableOrdinal > 0 && existing.lastReadableOrdinal > 0 &&
            candidate.lastReadableOrdinal != existing.lastReadableOrdinal
        ) {
            return candidate.lastReadableOrdinal > existing.lastReadableOrdinal
        }
        if (candidate.chapterCount != existing.chapterCount) {
            return candidate.chapterCount > existing.chapterCount
        }
        return candidate.lastTitle.isNotBlank() &&
            existing.lastTitle.isNotBlank() &&
            candidate.lastTitle != existing.lastTitle
    }

    private fun traceCatalogAnchorStaleAgainstExisting(
        sourceBook: SourceBook,
        resolved: ResolvedSourceBook,
        comparison: CatalogStalenessComparison,
        mode: String,
        elapsedMs: Long
    ) {
        AiBridgeTrace.event(
            "source_catalog_anchor_stale_against_existing",
            sourceBook.name,
            AiBridgeTrace.fields(
                "source" to sourceLabel(resolved.book),
                "mode" to mode,
                "anchorOrdinal" to comparison.anchor.lastReadableOrdinal,
                "existingOrdinal" to comparison.existing.lastReadableOrdinal,
                "anchorCount" to comparison.anchor.chapterCount,
                "existingCount" to comparison.existing.chapterCount,
                "anchorLast" to comparison.anchor.lastTitle,
                "existingLast" to comparison.existing.lastTitle,
                "elapsedMs" to elapsedMs
            )
        )
    }

    private suspend fun catalogAnchorReadableChapters(resolved: ResolvedSourceBook): List<CanonicalChapter> {
        val signalChapters = readableAnchorCatalogChapters(resolved)
        if (signalChapters.size > SMALL_CATALOG_CONTIGUITY_SCAN_CHAPTERS) return signalChapters
        val prefix = ArrayList<CanonicalChapter>(signalChapters.size)
        for (chapter in signalChapters) {
            val sourceChapter = chapter.sourceChapters.firstOrNull() ?: break
            val content = loadCleanContentWithTimeout(sourceChapter, CATALOG_ANCHOR_CONTENT_TIMEOUT_MS) ?: break
            if (!isReadableContent(content)) break
            prefix.add(chapter)
        }
        return prefix
    }

    private fun displayAnchorCatalogChapters(resolved: ResolvedSourceBook): List<CanonicalChapter> {
        val canonicalCatalog = catalogTitleEnricher.enrich(
            primaryCatalog = resolved.catalog,
            candidateCatalogs = emptyList()
        ).catalog
        return dropLeadingCatalogFrontMatter(
            resolved.detail.name,
            canonicalCatalog.chapters
        )
    }

    private fun displayAnchorCatalogChapters(
        resolved: ResolvedSourceBook,
        waterfall: BookContentWaterfall
    ): List<CanonicalChapter> {
        val primaryKey = sourceBookKey(resolved.book)
        val candidateCatalogs = verifiedBooksSnapshot(waterfall)
            .filter { candidate -> sourceBookKey(candidate.book) != primaryKey }
            .map { candidate -> candidate.catalog }
        val enrichment = catalogTitleEnricher.enrich(resolved.catalog, candidateCatalogs)
        if (enrichment.upgradedCount > 0) {
            AiBridgeTrace.state(
                "source_catalog_titles_enriched",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceLabel(resolved.book),
                    "candidates" to candidateCatalogs.size,
                    "upgraded" to enrichment.upgradedCount
                )
            )
        }
        return dropLeadingCatalogFrontMatter(
            resolved.detail.name,
            enrichment.catalog.chapters
        )
    }

    private fun cachedReadingResolvedBook(
        sourceBook: SourceBook,
        waterfall: BookContentWaterfall
    ): ResolvedSourceBook? {
        verifiedBooksSnapshot(waterfall)
            .firstOrNull { resolved ->
                resolved.hasReadableCatalogHead() && readableAnchorCatalogChapters(resolved).isNotEmpty()
            }
            ?.let { return it }
        cachedResolvedBook(waterfall, sourceBook)
            ?.takeIf { resolved ->
                resolved.hasReadableCatalogHead() && readableAnchorCatalogChapters(resolved).isNotEmpty()
            }
            ?.let { return it }
        return synchronized(waterfall.resolvedBooks) {
            waterfall.resolvedBooks.values.toList()
        }.sortedWith(
            compareByDescending<ResolvedSourceBook> { sourceQualityRouter.bookSourceScore(it.book) }
                .thenByDescending { it.catalog.chapters.size }
                .thenBy { sourcePriorityIndex(it.book.source, it.book.name) }
        ).firstOrNull { resolved ->
            resolved.hasReadableCatalogHead() && readableAnchorCatalogChapters(resolved).isNotEmpty()
        }
    }

    private fun readableAnchorCatalogChapters(resolved: ResolvedSourceBook): List<CanonicalChapter> {
        return dropLeadingCatalogFrontMatter(
            resolved.detail.name,
            resolved.catalog.chapters
        )
    }

    private fun isReadableContent(content: CleanContent): Boolean {
        return content.report.cleanedLength >= MIN_CLEAN_CONTENT_CHARS &&
            content.report.qualityScore >= MIN_CONTENT_QUALITY_SCORE &&
            content.report.coherenceScore >= MIN_CONTENT_COHERENCE_SCORE
    }

    private fun hasDisplayableContent(content: CleanContent): Boolean {
        return content.cleanedContent.isNotBlank() && content.report.cleanedLength > 0
    }

    private fun failContentQuality(content: CleanContent): Nothing {
        error(
            "Source-engine content quality too low: " +
                "score=${content.report.qualityScore}, " +
                "coherence=${content.report.coherenceScore}, " +
                "cleaned=${content.report.cleanedLength}, " +
                "warnings=${content.report.warnings.joinToString()}"
        )
    }

    private suspend fun resolveFirstDisplayBook(sourceBook: SourceBook): ResolvedSourceBook {
        rememberBookContentWaterfall(sourceBook).let { cached ->
            if (isTrustedTierReady(cached, FIRST_DISPLAY_TRUSTED_SOURCE_COUNT)) {
                bestFirstDisplayBook(cached)?.let { resolved ->
                    probeCatalogTail(resolved)
                    Log.i(
                        TAG,
                        "operation=firstDisplayFromSession provider=$providerName title=${sourceBook.name} " +
                            "author=${sourceBook.author} trusted=${verifiedBookCount(cached)}"
                    )
                    return resolved
                }
            }
        }
        val initialWaterfall = rememberBookContentWaterfall(sourceBook)
        val resolved = cachedResolvedBook(initialWaterfall, sourceBook) ?: resolveReadableBook(sourceBook)
        val waterfall = refreshBookContentWaterfall(resolved.book)
        promoteTrustedResolvedBookInWaterfall(waterfall, resolved)
        fillBookContentTierOnce(
            waterfall,
            FIRST_DISPLAY_TRUSTED_SOURCE_COUNT,
            FIRST_DISPLAY_TIER_FILL_TIMEOUT_MS
        )
        if (!isTrustedTierReady(waterfall, FIRST_DISPLAY_TRUSTED_SOURCE_COUNT)) {
            error("Source-engine first display trusted source count too low: ${sourceBook.name}")
        }
        return bestFirstDisplayBook(waterfall) ?: resolved
    }

    suspend fun prepareBookContentTier(
        bookId: String?,
        collBookBean: CollBookBean?,
        persist: Boolean = false,
        triggerV8: Boolean = false,
        requestPriority: SourceRequestPriority = SourceRequestPriority.FOREGROUND,
        maintenanceOnly: Boolean = false,
        mode: SourceContentTierMode = SourceContentTierMode.FULL,
        currentChapterIndex: Int = -1,
        p1ProbeOnly: Boolean = false
    ): Boolean {
        return prepareBookContentTierResult(
            bookId = bookId,
            collBookBean = collBookBean,
            persist = persist,
            triggerV8 = triggerV8,
            requestPriority = requestPriority,
            maintenanceOnly = maintenanceOnly,
            mode = mode,
            currentChapterIndex = currentChapterIndex,
            p1ProbeOnly = p1ProbeOnly
        ).isReady
    }

    suspend fun prepareBookContentTierResult(
        bookId: String?,
        collBookBean: CollBookBean?,
        persist: Boolean = false,
        triggerV8: Boolean = false,
        requestPriority: SourceRequestPriority = SourceRequestPriority.FOREGROUND,
        maintenanceOnly: Boolean = false,
        mode: SourceContentTierMode = SourceContentTierMode.FULL,
        currentChapterIndex: Int = -1,
        p1ProbeOnly: Boolean = false
    ): SourceContentTierPrepareResult =
        withSourceRequestScope("contentTier", bookId, requestPriority) {
            withContext(activeSourceRequestDispatcher()) {
                val startedAt = System.currentTimeMillis()
                val route = SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
                val source = sourceFinder(route.sourceUrl)
                val sourceBook = SourceEngineBookRoute.toSourceBook(source, route)
                val waterfall = rememberBookContentWaterfall(sourceBook)
                if (currentChapterIndex >= 0) {
                    updateReadingChapterFocus(bookId, collBookBean, currentChapterIndex)
                }
                val tierTargetSize = contentTierTargetSize(mode)
                val tierBatchSize = contentTierBatchSize(mode)
                AiBridgeTrace.event(
                    "source_content_tier_prepare_started",
                    sourceBook.name,
                    AiBridgeTrace.fields(
                        "target" to tierTargetSize,
                        "mode" to mode.name.lowercase(),
                        "persist" to persist,
                        "trustedBefore" to verifiedBookCount(waterfall),
                        "candidates" to synchronized(waterfall.candidates) { waterfall.candidates.size }
                    )
                )
                if (persist) {
                    loadPersistedTierIntoWaterfall(waterfall, tierShelfBookId(collBookBean))
                }
                val scheduledV8Keys = LinkedHashSet<String>()
                val scheduledV8Jobs = ArrayList<Job>()
                fun scheduleV8Once(stage: String) {
                    if (!triggerV8 || verifiedBookCount(waterfall) <= 0) return
                    if (!wrongChapterAnalysisEnabled()) return
                    val primary = v8ValidationResolvedBookForContentTier(
                        waterfall,
                        collBookBean,
                        mode
                    ) ?: return
                    if (!scheduledV8Keys.add(v8ValidationKey(primary))) return
                    scheduledV8Jobs += scheduleV8ValidationForResolvedBooks(
                        waterfall,
                        listOf(primary),
                        stage,
                        priority = V8ValidationPriority.BACKGROUND,
                        scope = v8ValidationScopeForContentTier(mode),
                        bookId = bookId,
                        collBookBean = collBookBean,
                        p1ProbeOnly = p1ProbeOnly
                    )
                }
                scheduleV8Once("reading-tier-persisted")
                if (strictSingleSourceLock() || (v9DecoupledPipelineEnabled() && !maintenanceOnly)) {
                    val primaryResolved = cachedResolvedBook(waterfall, sourceBook)?.also { resolved ->
                        if (strictSingleSourceLock()) {
                            synchronized(waterfall.verifiedBooks) {
                                if (waterfall.verifiedBooks.none { sourceBookKey(it.book) == sourceBookKey(resolved.book) }) {
                                    waterfall.verifiedBooks.add(0, resolved)
                                }
                            }
                        }
                    }
                        ?: v8ValidationResolvedBookForContentTier(waterfall, collBookBean, mode)
                            ?.takeIf { !strictSingleSourceLock() || sourceBookKey(it.book) == sourceBookKey(sourceBook) }
                        ?: loadReadableBookWithTimeout(sourceBook, detailProbeEngine, DETAIL_PROBE_TIMEOUT_MS)?.also { resolved ->
                            if (strictSingleSourceLock()) {
                                cacheResolvedBookInWaterfall(waterfall, resolved)
                                synchronized(waterfall.verifiedBooks) {
                                    if (waterfall.verifiedBooks.none { sourceBookKey(it.book) == sourceBookKey(resolved.book) }) {
                                        waterfall.verifiedBooks.add(0, resolved)
                                    }
                                }
                            } else {
                                promoteTrustedResolvedBookInWaterfall(waterfall, resolved, mode)
                            }
                        }
                    if (primaryResolved != null) {
                        if (triggerV8 && wrongChapterAnalysisEnabled()) {
                            scheduleV8Once("reading-tier-v9-single-source")
                        }
                        if (persist) {
                            persistCandidateRoutesToTierFile(waterfall, primaryResolved, tierShelfBookId(collBookBean))
                        }
                        if (maintenanceOnly) {
                            scheduledV8Jobs.forEach { job -> job.join() }
                        }
                        AiBridgeTrace.state(
                            "source_content_tier_prepare_finished",
                            sourceBook.name,
                            AiBridgeTrace.fields(
                                "ready" to true,
                                "status" to SourceContentTierPrepareResult.READY.name.lowercase(),
                                "mode" to mode.name.lowercase(),
                                "persist" to persist,
                                "singleSourceV9Isolation" to true,
                                "strictSingleSourceLock" to strictSingleSourceLock(),
                                "trustedAfter" to verifiedBookCount(waterfall),
                                "hasCover" to hasTrustedCover(waterfall),
                                "durationMs" to (System.currentTimeMillis() - startedAt)
                            )
                        )
                        return@withContext SourceContentTierPrepareResult.READY
                    }
                    if (strictSingleSourceLock()) {
                        return@withContext SourceContentTierPrepareResult.EXHAUSTED
                    }
                }
                val skipReadingLightPersonalRefresh =
                    mode.usesLightweightTier &&
                        synchronized(waterfall.candidates) { waterfall.candidates.size >= tierTargetSize }
                if (skipReadingLightPersonalRefresh) {
                    AiBridgeTrace.event(
                        "source_content_tier_personal_search_skipped",
                        sourceBook.name,
                        AiBridgeTrace.fields(
                            "reason" to "reading_light_persisted_candidates",
                            "mode" to mode.name.lowercase(),
                            "target" to tierTargetSize,
                            "candidates" to synchronized(waterfall.candidates) { waterfall.candidates.size }
                        )
                    )
                } else {
                    refreshBookContentWaterfall(sourceBook, FallbackSearchPolicy.PERSONAL_ONLY)
                }
                loadReadableBookWithTimeout(sourceBook, detailProbeEngine, DETAIL_PROBE_TIMEOUT_MS)
                    ?.let { resolved ->
                        promoteTrustedResolvedBookInWaterfall(waterfall, resolved, mode)
                        scheduleV8Once("reading-tier-readable")
                    }
                val personalResult = fillBookContentTierOnce(
                    waterfall,
                    tierTargetSize,
                    BOOK_CONTENT_TIER_FILL_TIMEOUT_MS,
                    policy = FallbackSearchPolicy.PERSONAL_ONLY,
                    batchSize = tierBatchSize,
                    mode = mode
                ) {
                    scheduleV8Once("reading-tier-first-trusted")
                }
                scheduleV8Once("reading-tier-personal")
                val result = if (personalResult.isReady) {
                    SourceContentTierPrepareResult.READY
                } else if (mode.usesLightweightTier) {
                    personalResult
                } else if (maintenanceOnly) {
                    personalResult
                } else if (requestPriority == SourceRequestPriority.FOREGROUND) {
                    val globalSearchNames = contentTierGlobalSearchNames(waterfall)
                    refreshBookContentWaterfall(
                        sourceBook,
                        FallbackSearchPolicy.PERSONAL_THEN_GLOBAL,
                        BOOK_CONTENT_TIER_GLOBAL_SEARCH_PERSONAL_THRESHOLD,
                        globalSearchNames = globalSearchNames,
                        maxGlobalSources = MAX_TIER_GLOBAL_FALLBACK_SOURCES,
                        globalTargetCandidates = MAX_TIER_GLOBAL_FALLBACK_TARGETS
                    )
                    fillBookContentTierOnce(
                        waterfall,
                        tierTargetSize,
                        BOOK_CONTENT_TIER_FILL_TIMEOUT_MS,
                        policy = FallbackSearchPolicy.PERSONAL_THEN_GLOBAL,
                        batchSize = tierBatchSize,
                        mode = mode
                    ) {
                        scheduleV8Once("reading-tier-global")
                    }
                } else {
                    withChildSourceRequestScope(
                        "contentTierGlobal",
                        bookId,
                        SourceRequestPriority.BACKGROUND_LOW
                    ) {
                        withContext(activeSourceRequestDispatcher()) {
                            val globalSearchNames = contentTierGlobalSearchNames(waterfall)
                            refreshBookContentWaterfall(
                                sourceBook,
                                FallbackSearchPolicy.PERSONAL_THEN_GLOBAL,
                                BOOK_CONTENT_TIER_GLOBAL_SEARCH_PERSONAL_THRESHOLD,
                                globalSearchNames = globalSearchNames,
                                maxGlobalSources = MAX_TIER_GLOBAL_FALLBACK_SOURCES,
                                globalTargetCandidates = MAX_TIER_GLOBAL_FALLBACK_TARGETS
                            )
                            fillBookContentTierOnce(
                                waterfall,
                                tierTargetSize,
                                BOOK_CONTENT_TIER_FILL_TIMEOUT_MS,
                                policy = FallbackSearchPolicy.PERSONAL_THEN_GLOBAL,
                                batchSize = tierBatchSize,
                                mode = mode
                            ) {
                                scheduleV8Once("reading-tier-global-low")
                            }
                        }
                    }
                }
                if (persist) {
                    val tierKey = tierShelfBookId(collBookBean)
                    persistVerifiedTier(waterfall, tierKey)
                    val globalPassCompleted = !personalResult.isReady &&
                        !mode.usesLightweightTier &&
                        !maintenanceOnly &&
                        result != SourceContentTierPrepareResult.RETRY_LATER
                    if (globalPassCompleted) {
                        recordCompletedTierFill(tierKey, result)
                    }
                }
                scheduleV8Once("reading-tier")
                if (maintenanceOnly) {
                    scheduledV8Jobs.forEach { job -> job.join() }
                }
                AiBridgeTrace.state(
                    "source_content_tier_prepare_finished",
                    sourceBook.name,
                    AiBridgeTrace.fields(
                        "ready" to result.isReady,
                        "status" to result.name.lowercase(),
                        "mode" to mode.name.lowercase(),
                        "persist" to persist,
                        "trustedAfter" to verifiedBookCount(waterfall),
                        "hasCover" to hasTrustedCover(waterfall),
                        "durationMs" to (System.currentTimeMillis() - startedAt)
                    )
                )
                result
            }
        }

    fun startLowPriorityV8Maintenance(collectedBooksProvider: () -> List<CollBookBean>) {
        if (!v8MaintenanceStarted.compareAndSet(false, true)) return
        val job = v8BackgroundScope.launch(start = CoroutineStart.LAZY) {
            AiBridgeTrace.event(
                "source_catalog_v8_maintenance_started",
                "global",
                AiBridgeTrace.fields(
                    "intervalMs" to V8_MAINTENANCE_INTERVAL_MS,
                    "networkPriority" to SourceRequestPriority.BACKGROUND.name.lowercase()
                )
            )
            try {
                delay(V8_MAINTENANCE_INITIAL_DELAY_MS)
                while (true) {
                    if (!wrongChapterAnalysisEnabled()) {
                        delay(V8_MAINTENANCE_INTERVAL_MS)
                        continue
                    }
                    val retryBooks = runCatching {
                        runLowPriorityV8MaintenanceCycle(collectedBooksProvider)
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        Log.w(TAG, "operation=v8MaintenanceFailed provider=$providerName", error)
                        AiBridgeTrace.event(
                            "source_catalog_v8_maintenance_failed",
                            "global",
                            AiBridgeTrace.fields("reason" to error.javaClass.simpleName)
                        )
                    }.getOrDefault(0)
                    AiBridgeTrace.event(
                        "source_catalog_v8_maintenance_next_delay",
                        "global",
                        AiBridgeTrace.fields(
                            "retryBooks" to retryBooks,
                            "delayMs" to V8_MAINTENANCE_INTERVAL_MS
                        )
                    )
                    delay(V8_MAINTENANCE_INTERVAL_MS)
                }
            } finally {
                if (v8MaintenanceJob === coroutineContext[Job]) {
                    v8MaintenanceStarted.set(false)
                    v8MaintenanceJob = null
                    if (activeMaintenanceHoldCount.get() == 0) {
                        v8MaintenanceLifecycleListener?.onMaintenanceIdle("loop-exit")
                    }
                }
            }
        }
        v8MaintenanceJob = job
        job.start()
    }

    private fun acquireMaintenanceForegroundHold() {
        if (activeMaintenanceHoldCount.incrementAndGet() == 1) {
            v8MaintenanceLifecycleListener?.onMaintenanceActive()
        }
    }

    private fun releaseMaintenanceForegroundHold(reason: String) {
        val remaining = activeMaintenanceHoldCount.updateAndGet { current ->
            (current - 1).coerceAtLeast(0)
        }
        if (remaining == 0) {
            v8MaintenanceLifecycleListener?.onMaintenanceIdle(reason)
        }
    }

    fun stopLowPriorityV8Maintenance(reason: String) {
        if (reason == "settings-disabled") {
            v8ValidationTracker.cancelAll(
                CancellationException("stopLowPriorityV8Maintenance:$reason")
            )
            activeLocalInferenceWakeChannels.values.forEach { channels ->
                channels.forEach { channel ->
                    channel.trySend(Unit)
                    channel.close()
                }
            }
            activeMaintenanceHoldCount.set(0)
        }
        val job = v8MaintenanceJob
        if (job != null && job.isActive) {
            AiBridgeTrace.event(
                "source_catalog_v8_maintenance_stopped",
                "global",
                AiBridgeTrace.fields("reason" to reason)
            )
            job.cancel(CancellationException("stopLowPriorityV8Maintenance:$reason"))
            v8MaintenanceStarted.set(false)
            if (v8MaintenanceJob === job) {
                v8MaintenanceJob = null
            }
        }
        if (reason == "settings-disabled" || reason == "fgs-timeout" || activeMaintenanceHoldCount.get() == 0) {
            v8MaintenanceLifecycleListener?.onMaintenanceIdle(reason)
        }
    }

    private suspend fun runLowPriorityV8MaintenanceCycle(collectedBooksProvider: () -> List<CollBookBean>): Int {
        if (!wrongChapterAnalysisEnabled()) return 0
        val candidates = selectedLowPriorityV8MaintenanceBooks(collectedBooksProvider())
        AiBridgeTrace.event(
            "source_catalog_v8_maintenance_cycle",
            "global",
            AiBridgeTrace.fields(
                "books" to candidates.size,
                "stale" to candidates.count { candidate -> candidate.cacheState == V8MaintenanceCacheState.STALE },
                "missing" to candidates.count { candidate -> candidate.cacheState == V8MaintenanceCacheState.MISSING },
                "current" to candidates.count { candidate -> candidate.cacheState == V8MaintenanceCacheState.CURRENT }
            )
        )
        var retryBooks = 0
        val currentCacheCandidates = candidates.filter { candidate -> candidate.cacheState == V8MaintenanceCacheState.CURRENT }
        val coldCandidates = candidates
            .filterNot { candidate -> candidate.cacheState == V8MaintenanceCacheState.CURRENT }
            .sortedWith(
                compareByDescending<V8MaintenanceBook> { candidate ->
                    val routeId = sourceEngineRouteBookId(candidate.book)
                    bookHasAnyChapterCacheFiles(candidate.book.get_id(), routeId)
                }
                    .thenBy { candidate -> candidate.cacheState.sortOrder }
                    .thenByDescending { candidate -> candidate.book.lastRead.orEmpty() }
                    .thenByDescending { candidate -> candidate.book.updated.orEmpty() }
                    .thenBy { candidate -> candidate.book.title.orEmpty() }
            )
        // Immediately restore & persist marks for all CURRENT books before long Phase 1/2 work begins.
        val phase2CurrentCandidates = ArrayList<V8MaintenanceBook>()
        for (candidate in currentCacheCandidates) {
            val routeId = sourceEngineRouteBookId(candidate.book) ?: continue
            val cached = candidate.cache.cacheIdentity?.let { identity -> v8MarkCache.load(identity) }
            val restored = cached
                ?.let { current -> recordCachedV8Marks(current, "maintenance-current-cache", "maintenance") }
                ?: false
            val cachedCoveredCount = cached?.targetChapterIndexes?.distinct()?.size ?: 0
            val hasUncoveredCachedFiles = cached != null &&
                cachedCoveredCount < cached.identity.catalogSize &&
                bookCacheFolderHasMoreChapterFiles(candidate.book.get_id(), routeId, cachedCoveredCount)
            val skipHealthyPhase2 = shouldSkipPostP2SweepForHealthyProbe(cached)
            val ready = cached != null &&
                restored &&
                cachedV8MarksCanSkip(cached, V8ValidationScope.FULL) &&
                (!hasUncoveredCachedFiles || skipHealthyPhase2)
            if (ready && hasUncoveredCachedFiles && skipHealthyPhase2) {
                AiBridgeTrace.event(
                    "source_catalog_v8_maintenance_phase2_skipped_healthy",
                    candidate.book.title.orEmpty(),
                    AiBridgeTrace.fields(
                        "source" to cached!!.sourceLabel,
                        "stage" to "current-cache",
                        "covered" to cachedCoveredCount,
                        "catalog" to cached.identity.catalogSize
                    )
                )
            }
            if (!ready) {
                phase2CurrentCandidates.add(candidate)
            }
        }
        // Phase 1: fast P1 dynamic probes across all stale/missing books (cached books first) so tail rot
        // across the whole shelf is discovered quickly without waiting behind hours of P2 sweeps.
        val phase2ColdCandidates = ArrayList<V8MaintenanceBook>()
        if (coldCandidates.isNotEmpty()) {
            acquireMaintenanceForegroundHold()
            try {
                val p1SucceededCandidates = ArrayList<V8MaintenanceBook>()
                for (candidate in coldCandidates) {
                    val retries = runLowPriorityV8MaintenanceBook(
                        candidate = candidate,
                        p1ProbeOnly = true,
                        timeoutMs = V8_MAINTENANCE_P1_BOOK_TIMEOUT_MS
                    )
                    retryBooks += retries
                    if (retries == 0) {
                        p1SucceededCandidates.add(candidate)
                    }
                }
                if (p1SucceededCandidates.isNotEmpty()) {
                    val postPhase1Summaries = v8MarkCache.summaries()
                    for (candidate in p1SucceededCandidates) {
                        val postState = v8MaintenanceCacheState(candidate.book, postPhase1Summaries)
                        val postCached = postState.cacheIdentity?.let { identity -> v8MarkCache.load(identity) }
                        if (shouldSkipPostP2SweepForHealthyProbe(postCached)) {
                            AiBridgeTrace.event(
                                "source_catalog_v8_maintenance_phase2_skipped_healthy",
                                candidate.book.title.orEmpty(),
                                AiBridgeTrace.fields(
                                    "source" to postCached!!.sourceLabel,
                                    "stage" to "post-phase1",
                                    "covered" to postCached.targetChapterIndexes.distinct().size,
                                    "catalog" to postCached.identity.catalogSize
                                )
                            )
                        } else {
                            phase2ColdCandidates.add(candidate)
                        }
                    }
                }
            } finally {
                releaseMaintenanceForegroundHold("cycle-phase1-finished")
            }
        }
        // Phase 2: finish offline P2 sweeps for partial CURRENT books first (smallest first), then Phase 1 books.
        val sortedPhase2Current = phase2CurrentCandidates.sortedWith(
            compareByDescending<V8MaintenanceBook> { candidate -> candidate.book.lastRead.orEmpty() }
                .thenBy { candidate -> candidate.book.chaptersCount }
                .thenBy { candidate -> candidate.book.title.orEmpty() }
        )
        sortedPhase2Current.chunked(V8_MAINTENANCE_CACHED_BOOK_CONCURRENCY).forEach { chunk ->
            val retries = supervisorScope {
                chunk.map { candidate ->
                    async {
                        runLowPriorityV8MaintenanceBook(
                            candidate = candidate,
                            p1ProbeOnly = false,
                            timeoutMs = V8_MAINTENANCE_BOOK_TIMEOUT_MS
                        )
                    }
                }.awaitAll()
            }
            retryBooks += retries.sum()
        }
        if (phase2ColdCandidates.isNotEmpty()) {
            acquireMaintenanceForegroundHold()
            try {
                for (candidate in phase2ColdCandidates) {
                    retryBooks += runLowPriorityV8MaintenanceBook(
                        candidate = candidate,
                        p1ProbeOnly = false,
                        timeoutMs = V8_MAINTENANCE_BOOK_TIMEOUT_MS
                    )
                }
            } finally {
                releaseMaintenanceForegroundHold("cycle-phase2-finished")
            }
        }
        AiBridgeTrace.event(
            "source_catalog_v8_maintenance_cycle_finished",
            "global",
            AiBridgeTrace.fields(
                "books" to candidates.size,
                "retryBooks" to retryBooks
            )
        )
        return retryBooks
    }

    private suspend fun runLowPriorityV8MaintenanceBook(
        candidate: V8MaintenanceBook,
        p1ProbeOnly: Boolean = false,
        timeoutMs: Long = V8_MAINTENANCE_BOOK_TIMEOUT_MS
    ): Int {
        val book = candidate.book
        val routeId = sourceEngineRouteBookId(book) ?: return 0
        AiBridgeTrace.event(
            "source_catalog_v8_maintenance_book_started",
            book.title.orEmpty(),
            AiBridgeTrace.fields(
                "route" to routeId,
                "author" to book.author.orEmpty(),
                "cacheState" to candidate.cacheState.name.lowercase(),
                "cacheCatalog" to candidate.cacheCatalogSize,
                "bookCatalog" to book.chaptersCount,
                "lastChapter" to book.lastChapter.orEmpty()
            )
        )
        if (candidate.cacheState == V8MaintenanceCacheState.CURRENT) {
            val cached = candidate.cache.cacheIdentity
                ?.let { identity -> v8MarkCache.load(identity) }
            val restored = cached
                ?.let { current -> recordCachedV8Marks(current, "maintenance-current-cache", "maintenance") }
                ?: false
            val cachedCoveredCount = cached?.targetChapterIndexes?.distinct()?.size ?: 0
            val hasUncoveredCachedFiles = cached != null &&
                cachedCoveredCount < cached.identity.catalogSize &&
                bookCacheFolderHasMoreChapterFiles(book.get_id(), routeId, cachedCoveredCount)
            val currentCacheReady = cached?.let { current ->
                restored &&
                    cachedV8MarksCanSkip(current, V8ValidationScope.FULL) &&
                    (!hasUncoveredCachedFiles || shouldSkipPostP2SweepForHealthyProbe(current))
            } ?: false
            if (currentCacheReady) {
                AiBridgeTrace.event(
                    "source_catalog_v8_maintenance_book_finished",
                    book.title.orEmpty(),
                    AiBridgeTrace.fields(
                        "ready" to true,
                        "v8Ready" to true,
                        "tierSkipped" to true,
                        "route" to routeId,
                        "cacheState" to candidate.cacheState.name.lowercase(),
                        "cachedRestored" to restored
                    )
                )
                delay(V8_MAINTENANCE_BETWEEN_BOOK_DELAY_MS)
                return 0
            }
            AiBridgeTrace.event(
                "source_catalog_v8_maintenance_current_cache_insufficient",
                book.title.orEmpty(),
                AiBridgeTrace.fields(
                    "route" to routeId,
                    "cachedRestored" to restored,
                    "targets" to (cached?.targetChapterIndexes?.distinct()?.size ?: 0),
                    "marks" to (cached?.marks?.size ?: 0)
                )
            )
        }
        val ready = runLowPriorityContentTierMaintenance(
            book = book,
            routeId = routeId,
            triggerV8 = true,
            p1ProbeOnly = p1ProbeOnly,
            timeoutMs = timeoutMs
        )
        AiBridgeTrace.event(
            "source_catalog_v8_maintenance_book_finished",
            book.title.orEmpty(),
            AiBridgeTrace.fields(
                "ready" to (ready == true),
                "timeout" to (ready == null),
                "p1ProbeOnly" to p1ProbeOnly,
                "route" to routeId,
                "cacheState" to candidate.cacheState.name.lowercase()
            )
        )
        delay(V8_MAINTENANCE_BETWEEN_BOOK_DELAY_MS)
        return if (ready == true) 0 else 1
    }

    private suspend fun runLowPriorityContentTierMaintenance(
        book: CollBookBean,
        routeId: String,
        triggerV8: Boolean,
        p1ProbeOnly: Boolean = false,
        timeoutMs: Long = V8_MAINTENANCE_BOOK_TIMEOUT_MS
    ): Boolean? {
        waitForForegroundNetworkIdle("v8-maintenance", book.title)
        return withTimeoutOrNull(timeoutMs) {
            prepareBookContentTier(
                bookId = routeId,
                collBookBean = book,
                persist = true,
                triggerV8 = triggerV8,
                requestPriority = SourceRequestPriority.BACKGROUND,
                maintenanceOnly = true,
                mode = SourceContentTierMode.FULL,
                p1ProbeOnly = p1ProbeOnly
            )
        }
    }

    private fun selectedLowPriorityV8MaintenanceBooks(books: List<CollBookBean>): List<V8MaintenanceBook> {
        val cacheSummaries = v8MarkCache.summaries()
        val candidates = books
            .filter { book -> !book.isLocal() && sourceEngineRouteBookId(book) != null }
            .distinctBy { book -> BookIdentity.sourceEngineIdentityKey(book.title, book.author) }
            .map { book -> V8MaintenanceBook(book, v8MaintenanceCacheState(book, cacheSummaries)) }
            .sortedWith(
                compareBy<V8MaintenanceBook> { candidate -> candidate.cacheState.sortOrder }
                    .thenByDescending { candidate -> candidate.book.lastRead.orEmpty() }
                    .thenByDescending { candidate -> candidate.book.updated.orEmpty() }
                    .thenBy { candidate -> candidate.book.title.orEmpty() }
            )
        recordV8MaintenanceAudit(candidates)
        return candidates
    }

    private fun recordV8MaintenanceAudit(candidates: List<V8MaintenanceBook>) {
        AiBridgeTrace.event(
            "source_catalog_v8_maintenance_audit_cycle",
            "global",
            AiBridgeTrace.fields(
                "books" to candidates.size,
                "current" to candidates.count { candidate -> candidate.cacheState == V8MaintenanceCacheState.CURRENT },
                "stale" to candidates.count { candidate -> candidate.cacheState == V8MaintenanceCacheState.STALE },
                "missing" to candidates.count { candidate -> candidate.cacheState == V8MaintenanceCacheState.MISSING },
                "marks" to candidates.sumOf { candidate -> candidate.cacheMarkCount ?: 0 }
            )
        )
        candidates.forEach { candidate ->
            val book = candidate.book
            AiBridgeTrace.event(
                "source_catalog_v8_maintenance_audit_book",
                book.title.orEmpty(),
                AiBridgeTrace.fields(
                    "state" to candidate.cacheState.name.lowercase(Locale.ROOT),
                    "bookCatalog" to book.chaptersCount,
                    "cacheCatalog" to candidate.cacheCatalogSize,
                    "cacheMarks" to candidate.cacheMarkCount,
                    "lastChapter" to book.lastChapter.orEmpty()
                )
            )
        }
    }

    private fun v8MaintenanceCacheState(
        book: CollBookBean,
        cacheSummaries: List<SourceEngineV8MarkCache.Summary>
    ): V8MaintenanceCacheSnapshot {
        val bookName = normalizedMaintenanceTitle(book.title)
        val author = normalizedMaintenanceTitle(book.author)
        val routeSourceBookKey = sourceEngineRouteSourceBookKey(book)
        val summaries = cacheSummaries.filter { summary ->
            val titleMatch = normalizedMaintenanceTitle(summary.identity.bookName) == bookName
            val titleAndAuthorMatch = titleMatch &&
                (author.isBlank() || normalizedMaintenanceTitle(summary.identity.author) == author)
            val strongAliasMatch = maintenanceAuthorCompatible(summary.identity.author, book.author) &&
                summary.identity.catalogSize == book.chaptersCount &&
                maintenanceLastTitleCompatible(summary.identity.lastTitle, book.lastChapter)
            (routeSourceBookKey != null && summary.identity.sourceBookKey == routeSourceBookKey) ||
                titleAndAuthorMatch ||
                strongAliasMatch
        }
        if (summaries.isEmpty()) return V8MaintenanceCacheSnapshot(V8MaintenanceCacheState.MISSING)
        val current = summaries.firstOrNull { summary ->
            (routeSourceBookKey == null || summary.identity.sourceBookKey == routeSourceBookKey) &&
                summary.identity.catalogSize == book.chaptersCount &&
                maintenanceLastTitleCompatible(summary.identity.lastTitle, book.lastChapter)
        }
        if (current != null) {
            return V8MaintenanceCacheSnapshot(
                state = V8MaintenanceCacheState.CURRENT,
                cacheCatalogSize = current.identity.catalogSize,
                cacheLastTitle = current.identity.lastTitle,
                cacheMarkCount = current.marks,
                cacheCreatedAtMs = current.createdAtMs,
                cacheIdentity = current.identity
            )
        }
        val newest = summaries.maxByOrNull { summary -> summary.createdAtMs }
        return V8MaintenanceCacheSnapshot(
            state = V8MaintenanceCacheState.STALE,
            cacheCatalogSize = newest?.identity?.catalogSize,
            cacheLastTitle = newest?.identity?.lastTitle,
            cacheMarkCount = newest?.marks,
            cacheCreatedAtMs = newest?.createdAtMs ?: 0L
        )
    }

    private fun sourceEngineRouteSourceBookKey(book: CollBookBean): String? {
        val routeId = sourceEngineRouteBookId(book) ?: return null
        return runCatching {
            SourceEngineBookRoute.sourceBookKey(SourceEngineBookRoute.decodeBookId(routeId))
        }.getOrNull()
    }

    private fun maintenanceAuthorCompatible(cacheAuthor: String?, bookAuthor: String?): Boolean {
        val cache = normalizedMaintenanceTitle(cacheAuthor)
        val book = normalizedMaintenanceTitle(bookAuthor)
        if (cache.isBlank() || book.isBlank()) return true
        if (cache == book) return true
        if (cache.length < 4 || book.length < 4) return false
        return cache.endsWith(book) || book.endsWith(cache)
    }

    private fun maintenanceLastTitleCompatible(cacheLastTitle: String?, bookLastTitle: String?): Boolean {
        val cacheLast = cacheLastTitle.orEmpty()
        val bookLast = bookLastTitle.orEmpty()
        if (normalizedMaintenanceTitle(cacheLast) == normalizedMaintenanceTitle(bookLast)) return true
        return chapterTitleSuffixCompatible(cacheLast, bookLast) ||
            chapterTitleSuffixCompatible(bookLast, cacheLast)
    }

    private fun normalizedMaintenanceTitle(value: String?): String {
        return value
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.replace(Regex("""\s+"""), "")
            .orEmpty()
    }

    private fun sourceEngineRouteBookId(book: CollBookBean): String? {
        val currentRoute = when {
            SourceEngineBookRoute.isBookId(book.bookIdInBiquge) -> book.bookIdInBiquge
            SourceEngineBookRoute.isBookId(book.get_id()) -> book.get_id()
            else -> null
        }
        val chapters = book.getBookChapters()
        if (!chapters.isNullOrEmpty()) {
            return SourceEngineBookRoute.reconcileRouteIdWithChapterLinks(
                currentRouteId = currentRoute,
                chapterLinks = chapters.map { it.link },
                fallbackName = book.title.orEmpty(),
                fallbackAuthor = book.author.orEmpty(),
                fallbackCover = book.cover.orEmpty(),
                fallbackIntro = book.shortIntro.orEmpty(),
                fallbackLastChapter = book.lastChapter.orEmpty()
            )
        }
        return currentRoute
    }

    private fun bookCacheFolderHasMoreChapterFiles(
        shelfBookId: String?,
        routeBookId: String?,
        coveredCount: Int
    ): Boolean {
        val ids = listOfNotNull(
            shelfBookId?.takeIf { it.isNotBlank() },
            routeBookId?.takeIf { it.isNotBlank() }
        ).distinct()
        return ids.any { id ->
            val dir = runCatching { File(bookCacheFolderPath(id)) }.getOrNull() ?: return@any false
            if (!dir.isDirectory) return@any false
            val count = dir.listFiles { file ->
                file.isFile && file.name.endsWith(FileUtils.SUFFIX_CHAPTER_CACHE) && file.length() > 0L
            }?.size ?: 0
            count > coveredCount
        }
    }

    private fun bookHasAnyChapterCacheFiles(shelfBookId: String?, routeBookId: String?): Boolean {
        return bookCacheFolderHasMoreChapterFiles(shelfBookId, routeBookId, coveredCount = 0)
    }

    private fun scheduleV8ValidationForTrustedSources(
        waterfall: BookContentWaterfall,
        reason: String
    ) {
        schedulePrimaryV8Validation(waterfall, reason, V8ValidationPriority.BACKGROUND)
    }

    private fun schedulePrimaryV8Validation(
        waterfall: BookContentWaterfall,
        reason: String,
        priority: V8ValidationPriority,
        scope: V8ValidationScope = V8ValidationScope.FULL
    ): List<Job> {
        val primary = verifiedBooksSnapshot(waterfall).firstOrNull()
        if (primary == null) {
            return scheduleV8ValidationForResolvedBooks(
                waterfall,
                emptyList(),
                reason,
                priority = priority,
                scope = scope
            )
        }
        return scheduleV8ValidationForResolvedBooks(
            waterfall,
            listOf(primary),
            reason,
            priority = priority,
            scope = scope
        )
    }

    private fun scheduleV8ValidationForResolvedBooks(
        waterfall: BookContentWaterfall,
        resolvedBooks: List<ResolvedSourceBook>,
        reason: String,
        allowSecondaryProbe: Boolean = true,
        priority: V8ValidationPriority = V8ValidationPriority.BACKGROUND,
        scope: V8ValidationScope = V8ValidationScope.FULL,
        bookId: String? = null,
        collBookBean: CollBookBean? = null,
        p1ProbeOnly: Boolean = false
    ): List<Job> {
        if (!wrongChapterAnalysisEnabled()) {
            AiBridgeTrace.event(
                "source_catalog_v8_schedule_skipped",
                waterfall.sourceBook.name,
                AiBridgeTrace.fields("reason" to "disabled", "trigger" to reason)
            )
            return emptyList()
        }
        if (resolvedBooks.isEmpty()) {
            AiBridgeTrace.event(
                "source_catalog_v8_schedule_skipped",
                waterfall.sourceBook.name,
                AiBridgeTrace.fields("reason" to "empty_resolved_books", "trigger" to reason)
            )
            return emptyList()
        }
        val scheduled = ArrayList<Job>()
        resolvedBooks.distinctBy { resolved -> v8ValidationKey(resolved) }
            .take(BOOK_CONTENT_TIER_TARGET_SIZE)
            .forEach { resolved ->
                val validationKey = v8ValidationKey(resolved)
                val cacheIdentity = v8MarkCacheIdentity(resolved)
                val currentCached = v8MarkCache.load(cacheIdentity)
                val useDecoupledV9 = v9DecoupledPipelineEnabled()
                val rawEffectiveScope = effectiveV8ValidationScope(resolved, reason, scope, currentCached)
                val effectiveScope = if (useDecoupledV9) V8ValidationScope.FULL else rawEffectiveScope
                val fullCatalogTrackerKey = fullCatalogValidationTrackerKey(validationKey)
                val trackerKey = if (useDecoupledV9 || effectiveScope.scansFullCatalog) {
                    fullCatalogTrackerKey
                } else {
                    validationKey
                }
                if (!effectiveScope.scansFullCatalog) {
                    v8ValidationTracker.activeJob(fullCatalogTrackerKey)?.let { fullCatalogJob ->
                        scheduled += fullCatalogJob
                        AiBridgeTrace.event(
                            "source_catalog_v8_schedule_skipped",
                            resolved.detail.name,
                            AiBridgeTrace.fields(
                                "reason" to "full_catalog_active",
                                "trigger" to reason,
                                "source" to sourceLabel(resolved.book),
                                "scope" to effectiveScope.traceName
                            )
                        )
                        return@forEach
                    }
                }
                val prerequisiteJob = if (effectiveScope.scansFullCatalog) {
                    v8ValidationTracker.activeJob(validationKey)
                } else {
                    null
                }
                val activeBook = SourceEngineV8ValidationTracker.ActiveBook(
                    sourceBookKey = sourceBookKey(resolved.book),
                    bookName = resolved.detail.name,
                    author = resolved.detail.author
                )
                val fullCatalogTargets = if (useDecoupledV9 || effectiveScope.scansFullCatalog) {
                    fullCatalogEligibleChapterIndexes(resolved)
                } else {
                    emptySet()
                }
                val cacheBookIds = resolveChapterCacheBookIds(bookId, collBookBean, resolved)
                val hasDirtyLocalCache = useDecoupledV9 &&
                    hasDirtyEvaluatedLocalCacheChapters(resolved, currentCached, cacheBookIds)
                if (!hasDirtyLocalCache && restoreCachedV8MarksForResolvedBook(
                        resolved = resolved,
                        reason = reason,
                        phase = "schedule",
                        waterfall = waterfall,
                        scope = effectiveScope,
                        cachedOverride = currentCached,
                        requiredTargetIndexes = fullCatalogTargets.takeIf { useDecoupledV9 || effectiveScope.scansFullCatalog }
                    )
                ) {
                    if (useDecoupledV9 || effectiveScope.scansFullCatalog) {
                        v8ValidationTracker.recordFullCatalogCacheHit(
                            key = trackerKey,
                            activeBook = activeBook,
                            progress = SourceEngineV8ScanProgress(
                                phase = SourceEngineV8ScanPhase.CACHE_HIT,
                                processed = fullCatalogTargets.size,
                                target = fullCatalogTargets.size,
                                wrong = currentCached?.marks.orEmpty().count { mark -> mark.state.isBadForTail }
                            )
                        )
                    }
                    AiBridgeTrace.event(
                        "source_catalog_v8_schedule_skipped",
                        resolved.detail.name,
                        AiBridgeTrace.fields(
                            "reason" to "cache_current",
                            "trigger" to reason,
                            "source" to sourceLabel(resolved.book),
                            "priority" to priority.name.lowercase(),
                            "scope" to effectiveScope.traceName
                        )
                    )
                    return@forEach
                }
                // V8 校验是挂在 v8BackgroundScope 上的延迟启动后台任务,生命周期由任务自身
                // 的 finally 与 cancelV8ValidationForBook 管理。若把网络作用域挂到调度时的
                // contentTier 作用域下,调度调用结束触发 cancelSourceRequests 后,尚未启动的
                // 校验任务的所有网络请求会立刻以 scope-cancelled 失败,进而把成功的扫描状态
                // 覆盖为「检查失败」。因此这里必须使用独立的根作用域。
                val v8RequestScope = newSourceRequestScope(
                    "v8-${priority.name.lowercase()}",
                    reason,
                    parent = null,
                    priority = SourceRequestPriority.BACKGROUND
                )
                val job = v8BackgroundScope.launch(start = CoroutineStart.LAZY) {
                    val validationJob = coroutineContext[Job]
                    acquireMaintenanceForegroundHold()
                    try {
                        prerequisiteJob?.join()
                        val completed = try {
                            withTimeoutOrNull(V8_VALIDATION_TOTAL_TIMEOUT_MS) {
                                if (useDecoupledV9) {
                                    runDecoupledV9BookPipeline(
                                        waterfall = waterfall,
                                        resolved = resolved,
                                        bookId = bookId,
                                        collBookBean = collBookBean,
                                        reason = reason,
                                        validationKey = validationKey,
                                        trackerKey = trackerKey,
                                        validationJob = validationJob,
                                        cacheIdentity = cacheIdentity,
                                        v8RequestScope = v8RequestScope,
                                        p1ProbeOnly = p1ProbeOnly
                                    )
                                } else {
                                    withContext(sourceRequestContext(v8RequestScope)) {
                                        waitForForegroundNetworkIdle("v8-validation", resolved.detail.name)
                                        AiBridgeTrace.event(
                                            "source_catalog_v8_epoch_running",
                                            resolved.detail.name,
                                            AiBridgeTrace.fields(
                                                "trigger" to reason,
                                                "source" to sourceLabel(resolved.book),
                                                "secondaryProbe" to (allowSecondaryProbe && effectiveScope.allowSecondaryProbe),
                                                "maxConcurrent" to V8_VALIDATION_MAX_CONCURRENT_EPOCHS,
                                                "priority" to priority.name.lowercase(),
                                                "scope" to effectiveScope.traceName,
                                                "targetLimit" to effectiveScope.targetLimit,
                                                "strategy" to "dynamic",
                                                "networkPriority" to SourceRequestPriority.BACKGROUND.name.lowercase()
                                            )
                                        )
                                        runV8ValidationForResolvedBook(
                                            waterfall,
                                            resolved,
                                            reason,
                                            allowSecondaryProbe && effectiveScope.allowSecondaryProbe,
                                            effectiveScope,
                                            progressTrackerKey = trackerKey,
                                            progressOwnerJob = validationJob,
                                            crossSourceWaterfall = if (
                                                effectiveScope == V8ValidationScope.FULL ||
                                                effectiveScope.scansFullCatalog
                                            ) {
                                                waterfall
                                            } else {
                                                null
                                            }
                                        )
                                    }
                                }
                                Unit
                            }
                        } catch (error: CancellationException) {
                            if (useDecoupledV9 || effectiveScope.scansFullCatalog) {
                                val msg = error.message.orEmpty()
                                val silentCancel = msg.contains("view-model-cleared") ||
                                    msg.contains("view-model-cancelled") ||
                                    msg.contains("whole-book-source-switch") ||
                                    msg.contains("replaced:")
                                if (silentCancel) {
                                    v8ValidationTracker.clearRunningFullCatalogProgress(
                                        trackerKey,
                                        expectedJob = validationJob
                                    )
                                } else {
                                    v8ValidationTracker.updateFullCatalogProgress(
                                        trackerKey,
                                        SourceEngineV8ScanProgress(
                                            SourceEngineV8ScanPhase.CANCELLED,
                                            processed = 0,
                                            target = fullCatalogTargets.size
                                        ),
                                        expectedJob = validationJob
                                    )
                                }
                            }
                            AiBridgeTrace.event(
                                "source_catalog_v8_epoch_cancelled",
                                resolved.detail.name,
                                AiBridgeTrace.fields(
                                    "trigger" to reason,
                                    "source" to sourceLabel(resolved.book),
                                    "priority" to priority.name.lowercase()
                                )
                            )
                            return@launch
                        } catch (error: Throwable) {
                            if (useDecoupledV9 || effectiveScope.scansFullCatalog) {
                                v8ValidationTracker.updateFullCatalogProgress(
                                    trackerKey,
                                    SourceEngineV8ScanProgress(
                                        SourceEngineV8ScanPhase.FAILED,
                                        processed = 0,
                                        target = fullCatalogTargets.size
                                    ),
                                    expectedJob = validationJob
                                )
                            }
                            Log.w(
                                TAG,
                                "operation=sourceV8ValidationFailed provider=$providerName " +
                                    "title=${resolved.detail.name} source=${sourceLabel(resolved.book)}",
                                error
                            )
                            AiBridgeTrace.event(
                                "source_catalog_v8_epoch_failed",
                                resolved.detail.name,
                                AiBridgeTrace.fields(
                                    "reason" to error.javaClass.simpleName,
                                    "trigger" to reason,
                                    "source" to sourceLabel(resolved.book),
                                    "priority" to priority.name.lowercase(),
                                    *runtimeHeapTraceFields()
                                )
                            )
                            return@launch
                        }
                        if (completed == null) {
                            val persistedCompleted = if (useDecoupledV9) {
                                v8MarkCache.load(cacheIdentity)?.takeIf { cached ->
                                    cached.probeCompleted == true &&
                                        cached.marks.any { mark -> mark.state != V8ChapterMarkState.INCONCLUSIVE }
                                }
                            } else {
                                null
                            }
                            if (persistedCompleted != null) {
                                val persistedProcessed = persistedCompleted.targetChapterIndexes.size
                                    .coerceAtLeast(persistedCompleted.marks.size)
                                    .coerceAtMost(fullCatalogTargets.size)
                                val persistedWrong = persistedCompleted.marks.count { mark -> mark.state.isBadForTail }
                                v8ValidationTracker.updateFullCatalogProgress(
                                    trackerKey,
                                    SourceEngineV8ScanProgress(
                                        phase = SourceEngineV8ScanPhase.COMPLETED,
                                        processed = persistedProcessed,
                                        target = fullCatalogTargets.size,
                                        wrong = persistedWrong,
                                        progressPercent = 100
                                    ),
                                    expectedJob = validationJob
                                )
                                AiBridgeTrace.event(
                                    "source_catalog_v8_epoch_timeout_preserved_completed",
                                    resolved.detail.name,
                                    AiBridgeTrace.fields(
                                        "marks" to persistedCompleted.marks.size,
                                        "wrong" to persistedWrong,
                                        "trigger" to reason,
                                        "source" to sourceLabel(resolved.book),
                                        "priority" to priority.name.lowercase()
                                    )
                                )
                            } else {
                                if (useDecoupledV9 || effectiveScope.scansFullCatalog) {
                                    v8ValidationTracker.updateFullCatalogProgress(
                                        trackerKey,
                                        SourceEngineV8ScanProgress(
                                            SourceEngineV8ScanPhase.FAILED,
                                            processed = 0,
                                            target = fullCatalogTargets.size
                                        ),
                                        expectedJob = validationJob
                                    )
                                }
                                Log.w(
                                    TAG,
                                    "operation=sourceV8ValidationTimeout provider=$providerName " +
                                        "title=${resolved.detail.name} source=${sourceLabel(resolved.book)}"
                                )
                                AiBridgeTrace.event(
                                    "source_catalog_v8_epoch_failed",
                                    resolved.detail.name,
                                    AiBridgeTrace.fields(
                                        "reason" to "timeout",
                                        "trigger" to reason,
                                        "source" to sourceLabel(resolved.book),
                                        "priority" to priority.name.lowercase()
                                    )
                                )
                            }
                        }
                    } finally {
                        cancelSourceRequests(v8RequestScope)
                        v8ValidationTracker.finish(trackerKey, expectedJob = validationJob)
                        releaseMaintenanceForegroundHold("epoch-finished")
                    }
                }
                if (!v8ValidationTracker.start(
                        trackerKey,
                        job,
                        activeBook,
                        if (!useDecoupledV9 && effectiveScope.scansFullCatalog) {
                            SourceEngineV8ScanProgress(
                                phase = SourceEngineV8ScanPhase.RUNNING,
                                processed = currentCached
                                    ?.targetChapterIndexes
                                    .orEmpty()
                                    .count { index -> index in fullCatalogTargets },
                                target = fullCatalogTargets.size,
                                wrong = currentCached?.marks.orEmpty().count { mark -> mark.state.isBadForTail }
                            )
                        } else {
                            null
                        }
                    )
                ) {
                    job.cancel(CancellationException("Duplicate V8 validation."))
                    v8ValidationTracker.activeJob(trackerKey)?.let { activeJob ->
                        scheduled += activeJob
                    }
                    AiBridgeTrace.event(
                        "source_catalog_v8_schedule_skipped",
                        resolved.detail.name,
                        AiBridgeTrace.fields(
                            "reason" to "already_started",
                            "trigger" to reason,
                            "source" to sourceLabel(resolved.book),
                            "priority" to priority.name.lowercase()
                        )
                    )
                    return@forEach
                }
                AiBridgeTrace.event(
                    "source_catalog_v8_epoch_started",
                    resolved.detail.name,
                    AiBridgeTrace.fields(
                            "trigger" to reason,
                            "source" to sourceLabel(resolved.book),
                            "chapters" to resolved.catalog.chapters.size,
                            "secondaryProbe" to (allowSecondaryProbe && effectiveScope.allowSecondaryProbe),
                            "priority" to priority.name.lowercase(),
                            "scope" to if (useDecoupledV9) "v9_decoupled_local_cache" else effectiveScope.traceName,
                            "targetLimit" to effectiveScope.targetLimit,
                            "networkPriority" to SourceRequestPriority.BACKGROUND.name.lowercase()
                        )
                    )
                job.start()
                scheduled += job
            }
        return scheduled
    }

    private suspend fun runDecoupledV9BookPipeline(
        waterfall: BookContentWaterfall,
        resolved: ResolvedSourceBook,
        bookId: String?,
        collBookBean: CollBookBean?,
        reason: String,
        validationKey: String,
        trackerKey: String,
        validationJob: Job?,
        cacheIdentity: SourceEngineV8MarkCache.Identity,
        v8RequestScope: SourceRequestScope,
        p1ProbeOnly: Boolean = false
    ) {
        val rawStoryChapters = extractStoryChapters(resolved)
        val storyChapters = if (rawStoryChapters.size >= 2 &&
            rawStoryChapters.first().index > rawStoryChapters.last().index &&
            rawStoryChapters.zipWithNext().count { (a, b) -> a.index > b.index } >= rawStoryChapters.size / 2
        ) {
            rawStoryChapters.sortedBy { it.index }
        } else {
            rawStoryChapters
        }
        if (storyChapters.isEmpty()) {
            v8ValidationTracker.updateFullCatalogProgress(
                trackerKey,
                SourceEngineV8ScanProgress(SourceEngineV8ScanPhase.FAILED, processed = 0, target = 0),
                expectedJob = validationJob
            )
            AiBridgeTrace.event(
                "source_catalog_v8_epoch_failed",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "reason" to "empty_catalog",
                    "trigger" to reason,
                    "source" to sourceLabel(resolved.book)
                )
            )
            return
        }
        val cacheBookIds = resolveChapterCacheBookIds(bookId, collBookBean, resolved)
        val focusKeys = readingFocusKeysForBook(bookId, collBookBean, resolved)
        val wakeChannel = Channel<Unit>(Channel.CONFLATED)
        val downloadDone = AtomicBoolean(false)
        val sourceKey = sourceLabel(resolved.book)
        val bookKey = sourceBookKey(resolved.book)
        val memorySourceKey = v9MemorySourceKey(resolved.book)
        val diagnosticSink = V8DiagnosticSink { line -> traceV8Diagnostic(resolved, line) }
        val initialFocusIndex = resolveReadingFocusChapterIndex(focusKeys)
        val useDynamicProbe = V9DynamicProbePlanner.shouldUseDynamicProbe(storyChapters.size)
        val p0FocusPositions = if (initialFocusIndex >= 0 && storyChapters.isNotEmpty()) {
            val focusPos = storyChapters.indexOfFirst { it.index == initialFocusIndex }
                .takeIf { it >= 0 }
                ?: initialFocusIndex.takeIf { it in storyChapters.indices }
            if (focusPos != null) {
                ((focusPos - 2)..(focusPos + 8)).filter { it in storyChapters.indices }
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
        val p1ProbePositions = if (useDynamicProbe) {
            val descriptors = storyChapters.mapIndexed { pos, ch ->
                V9ChapterDescriptor(position = pos, chapterIndex = ch.index, title = ch.name)
            }
            val focusPos = if (initialFocusIndex >= 0) {
                storyChapters.indexOfFirst { it.index == initialFocusIndex }
                    .takeIf { it >= 0 }
                    ?: initialFocusIndex.takeIf { it in storyChapters.indices }
            } else {
                null
            }
            V9DynamicProbePlanner(descriptors, focusPosition = focusPos)
                .initialP1RequiredPositionsWithHeadroom(p0FocusPositions)
        } else {
            emptyList()
        }
        val urgentLock = Any()
        val urgentPositions = LinkedHashSet<Int>()
        val failedPositions = Collections.synchronizedSet(HashSet<Int>())

        AiBridgeTrace.event(
            "source_catalog_v8_epoch_running",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "trigger" to reason,
                "source" to sourceKey,
                "chapters" to storyChapters.size,
                "dynamicProbe" to useDynamicProbe,
                "p1Size" to p1ProbePositions.size,
                "maxConcurrent" to V8_VALIDATION_MAX_CONCURRENT_EPOCHS,
                "scope" to "v9_decoupled_local_cache",
                "strategy" to if (useDynamicProbe) "dynamic_probe_p1_p2_full_cache" else "decoupled_download_then_local_v9",
                "networkPriority" to SourceRequestPriority.BACKGROUND.name.lowercase()
            )
        )

        registerLocalInferenceWakeChannel(focusKeys, wakeChannel)
        try {
            if (useDynamicProbe) {
                // Cancel any previous detached P2 silent download for the same book before starting a new epoch.
                activeP2DownloadJobsByBook.remove(bookKey)?.job?.cancel(CancellationException("superseded_v9_p2_download"))
                val p1ProbeActive = AtomicBoolean(true)
                val p2SweepLock = Any()
                var p1Done = false
                var p1EarlyStoppedHealthy = false
                var needsPostP2IncrementalSweep = false
                cacheBookIds.firstOrNull()?.let { cacheId ->
                    SourceEngineContentCachePolicy.markFreshForFolder(File(bookCacheFolderPath(cacheId)))
                }
                val p1RequestScope = newSourceRequestScope(
                    operation = "v9-p1-probe-download",
                    key = resolved.detail.name,
                    parent = null,
                    priority = SourceRequestPriority.BACKGROUND
                )
                val p2LowRequestScope = newSourceRequestScope(
                    operation = "v9-p2-silent-cache",
                    key = resolved.detail.name,
                    parent = null,
                    priority = SourceRequestPriority.BACKGROUND_LOW
                )
                val downloadJob = v8BackgroundScope.launch(start = CoroutineStart.LAZY) {
                    acquireMaintenanceForegroundHold()
                    var dlSummary: SourceEngineLocalChapterDownloader.DownloadSummary? = null
                    try {
                        try {
                            withContext(sourceRequestContext(p1RequestScope)) {
                                dlSummary = localChapterDownloader.downloadBookChapters(
                                    resolved = resolved,
                                    storyChapters = storyChapters,
                                    cacheBookIds = cacheBookIds,
                                    focusChapterIndexProvider = { resolveReadingFocusChapterIndex(focusKeys) },
                                    onChaptersAvailableOnDisk = { wakeChannel.trySend(Unit) },
                                    p1ProbePositions = p1ProbePositions,
                                    urgentPositionsProvider = {
                                        synchronized(urgentLock) { urgentPositions.toList() }
                                    },
                                    onPositionsFailed = { failed ->
                                        failedPositions.addAll(failed)
                                    },
                                    onPositionsSkippedProtected = {},
                                    isP1ProbeActiveProvider = { p1ProbeActive.get() },
                                    batchExecutionContextProvider = { tier ->
                                        if (tier == SourceEngineLocalChapterDownloader.DownloadTier.P2_SILENT_FULL_CACHE) {
                                            sourceRequestContext(p2LowRequestScope)
                                        } else {
                                            sourceRequestContext(p1RequestScope)
                                        }
                                    }
                                )
                            }
                        } finally {
                            cancelSourceRequests(p1RequestScope)
                            cancelSourceRequests(p2LowRequestScope)
                            downloadDone.set(true)
                            wakeChannel.trySend(Unit)
                            wakeChannel.close()
                        }
                        val finished = dlSummary
                        if (finished != null && !finished.disabled) {
                            enforcePerBookCacheQuotaForStoryChapters(cacheBookIds.firstOrNull(), storyChapters)
                            val hasUnevaluatedCached = hasUnevaluatedLocalCacheChapters(
                                storyChapters = storyChapters,
                                cached = v8MarkCache.load(cacheIdentity),
                                cacheBookIds = cacheBookIds
                            )
                            val shouldCheckSweep = !p1ProbeOnly &&
                                (finished.downloaded > 0 || hasUnevaluatedCached) &&
                                wrongChapterAnalysisEnabled()
                            val sweepDecision = if (shouldCheckSweep) {
                                synchronized(p2SweepLock) {
                                    if (!p1Done) {
                                        needsPostP2IncrementalSweep = true
                                        "deferred"
                                    } else if (p1EarlyStoppedHealthy) {
                                        "skip_healthy"
                                    } else {
                                        "run"
                                    }
                                }
                            } else {
                                "none"
                            }
                            val cachedSkipHealthy = sweepDecision == "run" &&
                                shouldSkipPostP2SweepForHealthyProbe(v8MarkCache.load(cacheIdentity))
                            if (sweepDecision == "skip_healthy" || cachedSkipHealthy) {
                                AiBridgeTrace.event(
                                    "source_v9_post_p2_sweep_skipped_healthy",
                                    resolved.detail.name,
                                    AiBridgeTrace.fields(
                                        "source" to sourceKey,
                                        "reason" to "p2-full-cache-complete"
                                    )
                                )
                            }
                            val runSweepNow = sweepDecision == "run" && !cachedSkipHealthy
                            if (runSweepNow) {
                                // P1 may have just set p1Done=true before validationJob's finally clears activeJob.
                                if (validationJob != null && validationJob.isActive) {
                                    validationJob.join()
                                }
                                if (validationJob?.isCancelled != true &&
                                    v8ValidationTracker.activeJob(trackerKey) == null &&
                                    v8MarkCache.load(cacheIdentity) != null
                                ) {
                                    runCatching {
                                        runLocalCacheOnlyV9InferenceInternal(
                                            waterfall = waterfall,
                                            resolved = resolved,
                                            storyChapters = storyChapters,
                                            cacheBookIds = cacheBookIds,
                                            cacheIdentity = cacheIdentity,
                                            validationKey = validationKey,
                                            trackerKey = trackerKey,
                                            validationJob = null,
                                            sourceKey = sourceKey,
                                            memorySourceKey = memorySourceKey,
                                            wakeChannel = Channel<Unit>(Channel.CONFLATED).apply { close() },
                                            downloadDone = AtomicBoolean(true),
                                            reason = "p2-full-cache-complete",
                                            diagnosticSink = diagnosticSink,
                                            focusChapterIndex = resolveReadingFocusChapterIndex(focusKeys),
                                            allowIncrementalSweep = true
                                        )
                                    }
                                }
                            }
                        }
                    } finally {
                        releaseMaintenanceForegroundHold("p2-download-finished")
                    }
                }
                val p2Entry = ActiveP2Download(
                    job = downloadJob,
                    sourceBookKey = bookKey,
                    bookName = resolved.detail.name,
                    author = resolved.detail.author
                )
                activeP2DownloadJobsByBook[bookKey] = p2Entry
                downloadJob.invokeOnCompletion {
                    activeP2DownloadJobsByBook.remove(bookKey, p2Entry)
                }
                downloadJob.start()

                val summary = try {
                    runLocalCacheOnlyV9InferenceInternal(
                        waterfall = waterfall,
                        resolved = resolved,
                        storyChapters = storyChapters,
                        cacheBookIds = cacheBookIds,
                        cacheIdentity = cacheIdentity,
                        validationKey = validationKey,
                        trackerKey = trackerKey,
                        validationJob = validationJob,
                        sourceKey = sourceKey,
                        memorySourceKey = memorySourceKey,
                        wakeChannel = wakeChannel,
                        downloadDone = downloadDone,
                        reason = reason,
                        diagnosticSink = diagnosticSink,
                        focusChapterIndex = initialFocusIndex,
                        requestPriorityDownload = { missing ->
                            synchronized(urgentLock) { urgentPositions.addAll(missing) }
                        },
                        failedDownloadPositionsProvider = { failedPositions.toSet() }
                    )
                } catch (t: Throwable) {
                    p1ProbeActive.set(false)
                    synchronized(p2SweepLock) { p1Done = true }
                    if (downloadJob.isActive) {
                        downloadJob.cancel()
                    }
                    throw t
                } finally {
                    p1ProbeActive.set(false)
                }
                val healthyEarlyStop = summary.earlyStoppedHealthy ||
                    shouldSkipPostP2SweepForHealthyProbe(v8MarkCache.load(cacheIdentity))
                var skippedDeferredHealthy = false
                val runDeferredSweep = synchronized(p2SweepLock) {
                    p1Done = true
                    p1EarlyStoppedHealthy = healthyEarlyStop
                    val hadDeferred = !p1ProbeOnly &&
                        needsPostP2IncrementalSweep &&
                        (summary.phase == SourceEngineV8ScanPhase.COMPLETED ||
                            summary.phase == SourceEngineV8ScanPhase.CACHE_HIT) &&
                        downloadDone.get()
                    needsPostP2IncrementalSweep = false
                    if (hadDeferred && healthyEarlyStop) {
                        skippedDeferredHealthy = true
                        false
                    } else {
                        hadDeferred
                    }
                }
                if (skippedDeferredHealthy) {
                    AiBridgeTrace.event(
                        "source_v9_post_p2_sweep_skipped_healthy",
                        resolved.detail.name,
                        AiBridgeTrace.fields(
                            "source" to sourceKey,
                            "reason" to reason,
                            "processed" to summary.processedCount,
                            "total" to summary.targetCount
                        )
                    )
                }
                if (runDeferredSweep &&
                    wrongChapterAnalysisEnabled() &&
                    v8MarkCache.load(cacheIdentity) != null
                ) {
                    runCatching {
                        runLocalCacheOnlyV9InferenceInternal(
                            waterfall = waterfall,
                            resolved = resolved,
                            storyChapters = storyChapters,
                            cacheBookIds = cacheBookIds,
                            cacheIdentity = cacheIdentity,
                            validationKey = validationKey,
                            trackerKey = trackerKey,
                            validationJob = validationJob,
                            sourceKey = sourceKey,
                            memorySourceKey = memorySourceKey,
                            wakeChannel = Channel<Unit>(Channel.CONFLATED).apply { close() },
                            downloadDone = AtomicBoolean(true),
                            reason = "p2-full-cache-complete",
                            diagnosticSink = diagnosticSink,
                            focusChapterIndex = resolveReadingFocusChapterIndex(focusKeys),
                            allowIncrementalSweep = true
                        )
                    }
                }
                if (summary.phase == SourceEngineV8ScanPhase.CANCELLED && wrongChapterAnalysisEnabled()) {
                    v8ValidationTracker.clearRunningFullCatalogProgress(
                        trackerKey,
                        expectedJob = validationJob
                    )
                }
                if (p1ProbeOnly ||
                    summary.phase == SourceEngineV8ScanPhase.CANCELLED ||
                    summary.phase == SourceEngineV8ScanPhase.FAILED
                ) {
                    if (downloadJob.isActive) {
                        downloadJob.cancel()
                    }
                }
                // For COMPLETED long books, P1 probe is finished and detached P2 silent cache auto-demotes to BACKGROUND_LOW.
            } else {
                cacheBookIds.firstOrNull()?.let { cacheId ->
                    SourceEngineContentCachePolicy.markFreshForFolder(File(bookCacheFolderPath(cacheId)))
                }
                coroutineScope {
                    val downloadJob = launch {
                        try {
                            withContext(sourceRequestContext(v8RequestScope)) {
                                localChapterDownloader.downloadBookChapters(
                                    resolved = resolved,
                                    storyChapters = storyChapters,
                                    cacheBookIds = cacheBookIds,
                                    focusChapterIndexProvider = { resolveReadingFocusChapterIndex(focusKeys) },
                                    onChaptersAvailableOnDisk = { wakeChannel.trySend(Unit) },
                                    urgentPositionsProvider = {
                                        synchronized(urgentLock) { urgentPositions.toList() }
                                    },
                                    onPositionsFailed = { failed ->
                                        failedPositions.addAll(failed)
                                    },
                                    onPositionsSkippedProtected = {}
                                )
                            }
                        } finally {
                            downloadDone.set(true)
                            wakeChannel.trySend(Unit)
                            wakeChannel.close()
                        }
                    }
                    val summary = try {
                        runLocalCacheOnlyV9InferenceInternal(
                            waterfall = waterfall,
                            resolved = resolved,
                            storyChapters = storyChapters,
                            cacheBookIds = cacheBookIds,
                            cacheIdentity = cacheIdentity,
                            validationKey = validationKey,
                            trackerKey = trackerKey,
                            validationJob = validationJob,
                            sourceKey = sourceKey,
                            memorySourceKey = memorySourceKey,
                            wakeChannel = wakeChannel,
                            downloadDone = downloadDone,
                            reason = reason,
                            diagnosticSink = diagnosticSink,
                            focusChapterIndex = initialFocusIndex,
                            requestPriorityDownload = { missing ->
                                synchronized(urgentLock) { urgentPositions.addAll(missing) }
                            },
                            failedDownloadPositionsProvider = { failedPositions.toSet() }
                        )
                    } catch (t: Throwable) {
                        if (downloadJob.isActive) {
                            downloadJob.cancel()
                        }
                        throw t
                    }
                    if (summary.phase == SourceEngineV8ScanPhase.CANCELLED && wrongChapterAnalysisEnabled()) {
                        v8ValidationTracker.clearRunningFullCatalogProgress(
                            trackerKey,
                            expectedJob = validationJob
                        )
                    }
                    if (summary.phase == SourceEngineV8ScanPhase.CACHE_HIT ||
                        summary.phase == SourceEngineV8ScanPhase.CANCELLED
                    ) {
                        if (downloadJob.isActive) {
                            downloadJob.cancel()
                        }
                    }
                    downloadJob.join()
                    enforcePerBookCacheQuotaForStoryChapters(cacheBookIds.firstOrNull(), storyChapters)
                }
            }
        } finally {
            unregisterLocalInferenceWakeChannel(focusKeys, wakeChannel)
            if (!useDynamicProbe) {
                downloadDone.set(true)
                wakeChannel.close()
            }
        }
    }

    internal suspend fun runLocalCacheOnlyV9InferenceForResolvedBook(
        resolved: ResolvedSourceBook,
        bookId: String? = null,
        collBookBean: CollBookBean? = null,
        reason: String = "local-cache-only"
    ): SourceEngineV9LocalInferenceEngine.InferenceSummary {
        val waterfall = rememberBookContentWaterfall(resolved.book)
        val rawStoryChapters = extractStoryChapters(resolved)
        val storyChapters = if (rawStoryChapters.size >= 2 &&
            rawStoryChapters.first().index > rawStoryChapters.last().index &&
            rawStoryChapters.zipWithNext().count { (a, b) -> a.index > b.index } >= rawStoryChapters.size / 2
        ) {
            rawStoryChapters.sortedBy { it.index }
        } else {
            rawStoryChapters
        }
        val cacheBookIds = resolveChapterCacheBookIds(bookId, collBookBean, resolved)
        val cacheIdentity = v8MarkCacheIdentity(resolved)
        val validationKey = v8ValidationKey(resolved)
        val trackerKey = fullCatalogValidationTrackerKey(validationKey)
        val wakeChannel = Channel<Unit>(Channel.CONFLATED).apply { close() }
        val downloadDone = AtomicBoolean(true)
        return runLocalCacheOnlyV9InferenceInternal(
            waterfall = waterfall,
            resolved = resolved,
            storyChapters = storyChapters,
            cacheBookIds = cacheBookIds,
            cacheIdentity = cacheIdentity,
            validationKey = validationKey,
            trackerKey = trackerKey,
            validationJob = coroutineContext[Job],
            sourceKey = sourceLabel(resolved.book),
            memorySourceKey = v9MemorySourceKey(resolved.book),
            wakeChannel = wakeChannel,
            downloadDone = downloadDone,
            reason = reason,
            diagnosticSink = V8DiagnosticSink { line -> traceV8Diagnostic(resolved, line) }
        )
    }

    private suspend fun runLocalCacheOnlyV9InferenceInternal(
        waterfall: BookContentWaterfall,
        resolved: ResolvedSourceBook,
        storyChapters: List<SourceChapter>,
        cacheBookIds: List<String>,
        cacheIdentity: SourceEngineV8MarkCache.Identity,
        validationKey: String,
        trackerKey: String,
        validationJob: Job?,
        sourceKey: String,
        memorySourceKey: String,
        wakeChannel: ReceiveChannel<Unit>,
        downloadDone: AtomicBoolean,
        reason: String,
        diagnosticSink: V8DiagnosticSink,
        focusChapterIndex: Int = -1,
        requestPriorityDownload: (Collection<Int>) -> Unit = {},
        failedDownloadPositionsProvider: () -> Set<Int> = { emptySet() },
        allowIncrementalSweep: Boolean = false
    ): SourceEngineV9LocalInferenceEngine.InferenceSummary {
        val bookKey = sourceBookKey(resolved.book)
        val mutex = localInferenceLocks.computeIfAbsent(trackerKey) { Mutex() }
        return mutex.withLock {
            v9LocalInferenceEngine.inferFromLocalCache(
                resolved = resolved,
                storyChapters = storyChapters,
                cacheBookIds = cacheBookIds,
                cacheIdentity = cacheIdentity,
                sourceKey = sourceKey,
                memorySourceKey = memorySourceKey,
                wakeChannel = wakeChannel,
                downloadDone = downloadDone,
                focusChapterIndex = focusChapterIndex,
                requestPriorityDownload = requestPriorityDownload,
                failedDownloadPositionsProvider = failedDownloadPositionsProvider,
                allowIncrementalSweep = allowIncrementalSweep,
                isHighPriorityProvider = { isActiveReadingBook(resolved, bookKey) },
                onDiagnosticsUpdated = { updated ->
                    if (updated.isNotEmpty()) {
                        v9ParagraphDiagnostics
                            .computeIfAbsent(bookKey) { ConcurrentHashMap() }
                            .putAll(updated)
                    }
                },
                onMarksUpdated = { marks, coveredIndexes ->
                    val hasDecisive = marks.any { it.state != V8ChapterMarkState.INCONCLUSIVE }
                    if (hasDecisive) {
                        val catalogIdentity = v8CatalogMarkIdentity(resolved, waterfall)
                        val bookKeyForMarks = sourceBookKey(resolved.book)
                        v8ChapterMarks[validationKey] = marks.associateBy { it.chapterIndex }
                        SourceEngineCatalogMarkRegistry.record(
                            bookKeyForMarks,
                            sourceKey,
                            resolved.book.source.sourceUrl,
                            resolved.detail.name,
                            resolved.detail.author,
                            marks,
                            catalogIdentity = catalogIdentity,
                            coveredChapterIndexes = coveredIndexes
                        )
                        catalogMarksPersister(
                            bookKeyForMarks,
                            resolved.detail.name,
                            resolved.detail.author,
                            marks,
                            catalogIdentity
                        )
                    }
                },
                onProgress = { progress ->
                    v8ValidationTracker.updateFullCatalogProgress(
                        trackerKey,
                        progress,
                        expectedJob = validationJob
                    )
                },
                onQualitySummary = { finalMarks, firstBadIndex ->
                    // Marks are strictly offline local-cache annotations; never feed them into source routing.
                    traceV8MarkDetails(
                        origin = "v9_local_cache_commit",
                        bookName = resolved.detail.name,
                        trigger = reason,
                        phase = "full_catalog_commit",
                        source = sourceKey,
                        catalogSize = resolved.catalog.chapters.size,
                        marks = finalMarks,
                        targetIndexes = storyChapters.map { it.index }.toSet(),
                        scope = V8ValidationScope.FULL
                    )
                },
                diagnosticSink = diagnosticSink
            )
        }
    }

    private fun rememberWaterfallSearchCandidates(
        primaryBook: SourceBook,
        candidates: List<SearchCandidate>
    ) {
        val titleKey = searchRanker.canonicalTitleKey(primaryBook)
        if (titleKey.isBlank()) return
        val matched = candidates.asSequence()
            .filter { candidate ->
                searchRanker.canonicalTitleKey(candidate.book) == titleKey &&
                    BookIdentity.authorsCompatible(candidate.book.author, primaryBook.author)
            }
            .mapIndexed { idx, candidate ->
                RankedSearchBook(
                    book = candidate.book,
                    score = MAX_SOURCE_SCORE,
                    evidence = "search_metadata",
                    sourceIndex = idx,
                    resultIndex = candidate.resultIndex
                )
            }
            .toList()
        if (matched.isNotEmpty()) {
            rememberBookContentWaterfall(primaryBook, matched)
        }
    }

    private fun persistCandidateRoutesToTierFile(
        waterfall: BookContentWaterfall,
        primaryResolved: ResolvedSourceBook?,
        shelfBookId: String?
    ) {
        val file = persistedTierFile(shelfBookId) ?: return
        val existingRouteIds = if (file.exists()) {
            distinctPersistedTierRouteIds(
                file.readLines()
                    .map { line -> line.trim() }
                    .filter { routeId -> SourceEngineBookRoute.isBookId(routeId) }
            )
        } else {
            emptyList()
        }
        val candidateRouteIds = buildList {
            primaryResolved?.let { add(SourceEngineBookRoute.bookId(it.book)) }
            verifiedBooksSnapshot(waterfall).forEach { add(SourceEngineBookRoute.bookId(it.book)) }
            synchronized(waterfall.candidates) { waterfall.candidates.toList() }
                .forEach { add(SourceEngineBookRoute.bookId(it.book)) }
            addAll(existingRouteIds)
        }.let(::distinctPersistedTierRouteIds).take(BOOK_CONTENT_TIER_TARGET_SIZE)
        if (candidateRouteIds.isEmpty() || candidateRouteIds == existingRouteIds) return
        file.parentFile?.mkdirs()
        file.writeText(candidateRouteIds.joinToString("\n"))
    }

    private fun enforcePerBookCacheQuotaForStoryChapters(
        cacheBookId: String?,
        storyChapters: List<SourceChapter>
    ): Int {
        val id = cacheBookId?.takeIf { it.isNotBlank() } ?: return 0
        val protected = SourceEngineContentCachePolicy.activeCatalogCacheFileNames(
            cacheBookId = id,
            chapterLinks = storyChapters.map { SourceEngineBookRoute.chapterId(it) },
            chapterTitles = storyChapters.map { it.name }
        )
        return SourceEngineContentCachePolicy.enforcePerBookQuota(
            folder = File(bookCacheFolderPath(id)),
            protectedActiveFileNames = protected
        )
    }

    fun enforcePerBookCacheQuota(
        bookId: String?,
        collBookBean: CollBookBean,
        activeChapters: List<BookChapterBean>
    ): Int {
        val cacheBookId = resolveChapterCacheBookIds(bookId, collBookBean, null).firstOrNull()
            ?: return 0
        val protected = SourceEngineContentCachePolicy.activeCatalogCacheFileNames(
            cacheBookId = cacheBookId,
            chapterLinks = activeChapters.map { it.link },
            chapterTitles = activeChapters.map { it.title }
        )
        return SourceEngineContentCachePolicy.enforcePerBookQuota(
            folder = File(bookCacheFolderPath(cacheBookId)),
            protectedActiveFileNames = protected
        )
    }

    private suspend fun readRotatedSingleChapterAlternate(
        chapter: SourceChapter,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        sourceIndex: Int
    ): CleanContent? {
        val waterfall = rememberBookContentWaterfall(chapter.book)
        loadPersistedTierIntoWaterfall(waterfall, tierShelfBookId(sourceBook))
        val primaryKey = sourceBookKey(chapter.book)
        val primarySourceKey = SourceEngineBookRoute.sourceKey(chapter.book)
        var alternateBooks = collectAlternateSourceBooksLightweight(waterfall, primaryKey, primarySourceKey)
        if (alternateBooks.isEmpty()) {
            refreshBookContentWaterfall(
                chapter.book,
                FallbackSearchPolicy.PERSONAL_THEN_GLOBAL,
                maxGlobalSources = MAX_TIER_GLOBAL_FALLBACK_SOURCES,
                globalTargetCandidates = MAX_TIER_GLOBAL_FALLBACK_TARGETS
            )
            persistCandidateRoutesToTierFile(waterfall, null, tierShelfBookId(sourceBook))
            alternateBooks = collectAlternateSourceBooksLightweight(waterfall, primaryKey, primarySourceKey)
        }
        if (alternateBooks.isEmpty()) return null
        val offset = (sourceIndex - 1).coerceAtLeast(0) % alternateBooks.size
        val rotated = alternateBooks.drop(offset) + alternateBooks.take(offset)
        val targetTitle = chapterNormalizer.normalize(chapter.name.ifBlank { bookChapter.title.orEmpty() })
        val expectedTitle = expectedChapterTitle(chapter, bookChapter)
        for (altBook in rotated) {
            val resolved = cachedResolvedBook(waterfall, altBook)
                ?: loadReadableBookWithTimeout(altBook, detailProbeEngine, CONTENT_FALLBACK_DETAIL_TIMEOUT_MS)?.also {
                    cacheResolvedBookInWaterfall(waterfall, it)
                }
                ?: continue
            val matched = matchingChapter(resolved.catalog, targetTitle, preferredChapterIndex = chapter.index)
                ?: continue
            val content = loadCleanContentInCurrentRequestWithTimeout(
                matched,
                CONTENT_FALLBACK_CONTENT_TIMEOUT_MS,
                fingerprint = null,
                expectedChapterTitle = expectedTitle
            )?.takeIf(::hasDisplayableContent) ?: continue
            val heading = leadingChapterHeading(expectedTitle, content.cleanedContent)
            if (heading is LeadingChapterHeading.Conflict && rotated.size > 1) {
                continue
            }
            return content
        }
        return null
    }

    private fun collectAlternateSourceBooksLightweight(
        waterfall: BookContentWaterfall,
        primaryKey: String,
        primarySourceKey: String
    ): List<SourceBook> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<SourceBook>()
        fun addIfCandidate(book: SourceBook) {
            val key = sourceBookKey(book)
            val sKey = SourceEngineBookRoute.sourceKey(book)
            if (key == primaryKey || sKey == primarySourceKey) return
            if (seen.add(sKey)) {
                result.add(book)
            }
        }
        verifiedBooksSnapshot(waterfall).forEach { addIfCandidate(it.book) }
        synchronized(waterfall.candidates) { waterfall.candidates.toList() }
            .sortedWith(contentWaterfallComparator)
            .forEach { addIfCandidate(it.book) }
        return result
    }

    private fun resolveEffectiveBookRouteId(
        bookId: String?,
        collBookBean: CollBookBean
    ): String? {
        bookId?.takeIf(SourceEngineBookRoute::isBookId)?.let { return it }
        collBookBean.bookIdInBiquge?.takeIf(SourceEngineBookRoute::isBookId)?.let { return it }
        collBookBean.get_id()?.takeIf(SourceEngineBookRoute::isBookId)?.let { return it }
        val firstChapterLink = collBookBean.getBookChapters()
            ?.firstOrNull { !it.link.isNullOrBlank() && SourceEngineBookRoute.isChapterId(it.link) }
            ?.link
            ?: return null
        val payload = runCatching { SourceEngineBookRoute.decodeChapterId(firstChapterLink) }.getOrNull()
            ?: return null
        val source = runCatching { sourceFinder(payload.sourceUrl) }.getOrNull() ?: return null
        val reconstructedBook = SourceBook(
            source = source,
            name = payload.bookName.ifBlank { collBookBean.title.orEmpty() },
            author = payload.author.ifBlank { collBookBean.author.orEmpty() },
            bookUrl = payload.bookUrl,
            coverUrl = collBookBean.cover.orEmpty(),
            intro = collBookBean.shortIntro.orEmpty(),
            kind = "",
            lastChapter = collBookBean.lastChapter.orEmpty()
        )
        return SourceEngineBookRoute.bookId(reconstructedBook)
    }

    suspend fun listCandidateBookSources(
        bookId: String?,
        collBookBean: CollBookBean
    ): List<BookCandidateSourceItem> = withSourceRequestScope("candidateSources", bookId) {
        withContext(activeSourceRequestDispatcher()) {
            val effectiveRouteId = requireNotNull(resolveEffectiveBookRouteId(bookId, collBookBean)) {
                "Unable to resolve source-engine book route"
            }
            val route = SourceEngineBookRoute.decodeBookId(effectiveRouteId)
            val source = sourceFinder(route.sourceUrl)
            val sourceBook = SourceEngineBookRoute.toSourceBook(source, route)
            val waterfall = rememberBookContentWaterfall(sourceBook)
            loadPersistedTierIntoWaterfall(waterfall, tierShelfBookId(collBookBean))
            val primaryKey = sourceBookKey(sourceBook)
            val primarySourceKey = SourceEngineBookRoute.sourceKey(sourceBook)
            var altBooks = collectAlternateSourceBooksLightweight(waterfall, primaryKey, primarySourceKey)
            if (altBooks.isEmpty()) {
                refreshBookContentWaterfall(
                    sourceBook,
                    FallbackSearchPolicy.PERSONAL_THEN_GLOBAL,
                    maxGlobalSources = MAX_TIER_GLOBAL_FALLBACK_SOURCES,
                    globalTargetCandidates = MAX_TIER_GLOBAL_FALLBACK_TARGETS
                )
                persistCandidateRoutesToTierFile(waterfall, cachedResolvedBook(waterfall, sourceBook), tierShelfBookId(collBookBean))
                altBooks = collectAlternateSourceBooksLightweight(waterfall, primaryKey, primarySourceKey)
            }
            val primaryResolved = cachedResolvedBook(waterfall, sourceBook)
            val primaryLast = SourceEngineMetadataCleaner.cleanText(
                primaryResolved?.catalog?.chapters?.lastOrNull()?.displayTitle
                    ?: primaryResolved?.detail?.lastChapter
                    ?: collBookBean.lastChapter
                    ?: sourceBook.lastChapter
            )
            val items = ArrayList<BookCandidateSourceItem>(altBooks.size + 1)
            items.add(
                BookCandidateSourceItem(
                    routeId = SourceEngineBookRoute.bookId(sourceBook),
                    sourceUrl = sourceBook.source.sourceUrl,
                    sourceName = sourceBook.source.sourceName.ifBlank { sourceBook.source.sourceUrl },
                    bookUrl = sourceBook.bookUrl,
                    lastChapter = primaryLast,
                    isCurrentPrimary = true
                )
            )
            for (alt in altBooks) {
                val cachedAlt = cachedResolvedBook(waterfall, alt)
                val last = SourceEngineMetadataCleaner.cleanText(
                    cachedAlt?.catalog?.chapters?.lastOrNull()?.displayTitle
                        ?: cachedAlt?.detail?.lastChapter
                        ?: alt.lastChapter
                )
                items.add(
                    BookCandidateSourceItem(
                        routeId = SourceEngineBookRoute.bookId(alt),
                        sourceUrl = alt.source.sourceUrl,
                        sourceName = alt.source.sourceName.ifBlank { alt.source.sourceUrl },
                        bookUrl = alt.bookUrl,
                        lastChapter = last,
                        isCurrentPrimary = false
                    )
                )
            }
            items
        }
    }

    suspend fun fetchSingleChapterFromSelectedSource(
        bookId: String?,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        targetBookRouteId: String
    ): String = withSourceRequestScope("singleChapterSwitch", targetBookRouteId) {
        withContext(activeSourceRequestDispatcher()) {
            val targetPayload = SourceEngineBookRoute.decodeBookId(targetBookRouteId)
            val targetSource = sourceFinder(targetPayload.sourceUrl)
            val targetBook = SourceEngineBookRoute.toSourceBook(targetSource, targetPayload)
            val waterfall = rememberBookContentWaterfall(targetBook)
            val targetResolved = cachedResolvedBook(waterfall, targetBook)
                ?: loadReadableBookWithTimeout(targetBook, engine, DETAIL_DIRECT_TIMEOUT_MS)?.also {
                    cacheResolvedBookInWaterfall(waterfall, it)
                }
                ?: error("Selected source catalog load failed: ${targetBook.source.sourceName}")
            val primaryTitle = bookChapter.title.orEmpty()
            val primaryNorm = chapterNormalizer.normalize(primaryTitle)
            val matched = matchingChapter(
                targetResolved.catalog,
                primaryNorm,
                preferredChapterIndex = bookChapter.start.toInt()
            ) ?: error("Selected source has no matching chapter: $primaryTitle")
            val content = loadCleanContentInCurrentRequestWithTimeout(
                matched,
                CONTENT_REQUEST_TOTAL_TIMEOUT_MS,
                fingerprint = null,
                expectedChapterTitle = matched.name
            )?.takeIf(::hasDisplayableContent)
                ?: error("Selected source chapter load failed: ${targetBook.source.sourceName} ${matched.name}")
            content.cleanedContent
        }
    }

    suspend fun remarkCachedChaptersOffline(
        bookId: String?,
        collBookBean: CollBookBean,
        reason: String = "manual-local-remark"
    ): Boolean {
        if (!wrongChapterAnalysisEnabled()) return false
        val resolved = buildOfflineResolvedBookFromCatalogBeans(bookId, collBookBean) ?: return false
        val waterfall = rememberBookContentWaterfall(resolved.book)
        val rawStoryChapters = extractStoryChapters(resolved)
        if (rawStoryChapters.isEmpty()) return false
        val storyChapters = if (rawStoryChapters.size >= 2 &&
            rawStoryChapters.first().index > rawStoryChapters.last().index &&
            rawStoryChapters.zipWithNext().count { (a, b) -> a.index > b.index } >= rawStoryChapters.size / 2
        ) {
            rawStoryChapters.sortedBy { it.index }
        } else {
            rawStoryChapters
        }
        val cacheBookIds = resolveChapterCacheBookIds(bookId, collBookBean, resolved)
        val cacheIdentity = v8MarkCacheIdentity(resolved)
        val validationKey = v8ValidationKey(resolved)
        val trackerKey = fullCatalogValidationTrackerKey(validationKey)
        val summary = runLocalCacheOnlyV9InferenceInternal(
            waterfall = waterfall,
            resolved = resolved,
            storyChapters = storyChapters,
            cacheBookIds = cacheBookIds,
            cacheIdentity = cacheIdentity,
            validationKey = validationKey,
            trackerKey = trackerKey,
            validationJob = null,
            sourceKey = sourceLabel(resolved.book),
            memorySourceKey = v9MemorySourceKey(resolved.book),
            wakeChannel = Channel<Unit>(Channel.CONFLATED).apply { close() },
            downloadDone = AtomicBoolean(true),
            reason = reason,
            diagnosticSink = V8DiagnosticSink { line -> traceV8Diagnostic(resolved, line) },
            allowIncrementalSweep = true
        )
        return summary.phase == SourceEngineV8ScanPhase.COMPLETED ||
            summary.phase == SourceEngineV8ScanPhase.CACHE_HIT
    }

    private fun buildOfflineResolvedBookFromCatalogBeans(
        bookId: String?,
        collBookBean: CollBookBean
    ): ResolvedSourceBook? {
        val effectiveRouteId = resolveEffectiveBookRouteId(bookId, collBookBean) ?: return null
        val route = runCatching { SourceEngineBookRoute.decodeBookId(effectiveRouteId) }.getOrNull() ?: return null
        val source = runCatching { sourceFinder(route.sourceUrl) }.getOrNull() ?: return null
        val sourceBook = SourceEngineBookRoute.toSourceBook(source, route)
        val waterfall = rememberBookContentWaterfall(sourceBook)
        cachedResolvedBook(waterfall, sourceBook)?.let { return it }
        val beans = collBookBean.getBookChapters().orEmpty()
        if (beans.isEmpty()) return null
        val canonical = beans.mapIndexedNotNull { idx, bean ->
            val link = bean.link?.takeIf(SourceEngineBookRoute::isChapterId) ?: return@mapIndexedNotNull null
            val payload = runCatching { SourceEngineBookRoute.decodeChapterId(link) }.getOrNull() ?: return@mapIndexedNotNull null
            val chSource = runCatching { sourceFinder(payload.sourceUrl) }.getOrNull() ?: source
            val ch = SourceEngineBookRoute.toSourceChapter(chSource, payload)
            CanonicalChapter(
                key = ch.chapterUrl,
                displayTitle = bean.title.orEmpty().ifBlank { ch.name },
                ordinal = chapterNormalizer.normalize(bean.title.orEmpty().ifBlank { ch.name }).ordinal ?: idx,
                sourceChapters = listOf(ch)
            )
        }
        if (canonical.isEmpty()) return null
        return ResolvedSourceBook(
            book = sourceBook,
            detail = SourceBookDetail(
                book = sourceBook,
                name = collBookBean.title.orEmpty().ifBlank { sourceBook.name },
                author = collBookBean.author.orEmpty().ifBlank { sourceBook.author },
                coverUrl = sourceBook.coverUrl,
                intro = sourceBook.intro,
                kind = sourceBook.kind,
                lastChapter = canonical.lastOrNull()?.displayTitle.orEmpty(),
                tocUrl = sourceBook.bookUrl
            ),
            catalog = CanonicalChapterList(
                chapters = canonical,
                duplicateCount = 0,
                missingOrdinalRanges = emptyList()
            ),
            routeId = SourceEngineBookRoute.bookId(sourceBook)
        )
    }

    private fun extractStoryChapters(resolved: ResolvedSourceBook): List<SourceChapter> {
        val rawSourceChapters = resolved.catalog.chapters.mapNotNull { chapter ->
            chapter.sourceChapters.firstOrNull()
        }
        if (rawSourceChapters.isEmpty()) return emptyList()
        val keptStoryFlags = V8CatalogTitleClassifier.filterStoryChaptersWithFallback(
            rawSourceChapters.map { chapter -> chapter.name }
        )
        return rawSourceChapters.filterIndexed { index, _ -> keptStoryFlags[index] }
    }

    fun updateReadingChapterFocus(
        bookId: String?,
        collBookBean: CollBookBean?,
        chapterIndex: Int
    ) {
        if (!wrongChapterAnalysisEnabled() || chapterIndex < 0) return
        val keys = readingFocusKeysForBook(bookId, collBookBean, null)
        keys.forEach { key ->
            readingFocusChapterIndexByBook[key] = chapterIndex
        }
        val route = runCatching {
            SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
        }.getOrNull()
        val normTitle = (route?.name ?: collBookBean?.title)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val normAuthor = (route?.author ?: collBookBean?.author)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (keys.isNotEmpty() || normTitle.isNotBlank()) {
            activeReadingBookPriority = ActiveReadingBookPriority(
                keys = keys.toSet(),
                normTitle = normTitle,
                normAuthor = normAuthor
            )
        }
    }

    fun clearActiveReadingBookFocus(
        bookId: String?,
        collBookBean: CollBookBean?
    ) {
        val current = activeReadingBookPriority ?: return
        val keys = readingFocusKeysForBook(bookId, collBookBean, null).toSet()
        val route = runCatching {
            SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
        }.getOrNull()
        val normTitle = (route?.name ?: collBookBean?.title)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val matchesKey = keys.any { it in current.keys }
        val matchesTitle = normTitle.isNotBlank() && normTitle == current.normTitle
        if (matchesKey || matchesTitle) {
            activeReadingBookPriority = null
        }
    }

    private fun isActiveReadingBook(resolved: ResolvedSourceBook, bookKey: String): Boolean {
        val current = activeReadingBookPriority ?: return false
        if (bookKey in current.keys || resolved.routeId in current.keys) return true
        val normTitle = resolved.detail.name.trim().lowercase(Locale.ROOT)
        val normAuthor = resolved.detail.author.trim().lowercase(Locale.ROOT)
        return current.normTitle.isNotBlank() &&
            normTitle == current.normTitle &&
            (current.normAuthor.isBlank() || normAuthor.isBlank() || normAuthor == current.normAuthor)
    }

    fun notifyLocalChapterCached(
        bookId: String?,
        collBookBean: CollBookBean?,
        chapterLink: String? = null
    ) {
        if (!wrongChapterAnalysisEnabled()) return
        val keys = readingFocusKeysForBook(bookId, collBookBean, null)
        val linkRouteKey = chapterLink
            ?.takeIf(SourceEngineBookRoute::isChapterId)
            ?.let { link ->
                runCatching {
                    val payload = SourceEngineBookRoute.decodeChapterId(link)
                    SourceEngineBookRoute.sourceBookKey(
                        SourceEngineBookRoute.BookPayload(
                            sourceUrl = payload.sourceUrl,
                            bookUrl = payload.bookUrl,
                            name = payload.bookName,
                            author = payload.author,
                            coverUrl = "",
                            intro = "",
                            kind = "",
                            lastChapter = ""
                        )
                    )
                }.getOrNull()
            }
        val wakeKeys = if (linkRouteKey.isNullOrBlank()) keys else (keys + linkRouteKey).distinct()
        wakeKeys.forEach { key ->
            activeLocalInferenceWakeChannels[key]?.forEach { channel ->
                channel.trySend(Unit)
            }
        }
    }

    private fun readingFocusKeysForBook(
        bookId: String?,
        collBookBean: CollBookBean?,
        resolved: ResolvedSourceBook? = null,
        sourceBook: SourceBook? = resolved?.book
    ): List<String> {
        return listOfNotNull(
            bookId?.takeIf { it.isNotBlank() },
            collBookBean?.get_id()?.takeIf { it.isNotBlank() },
            collBookBean?.bookIdInBiquge?.takeIf { it.isNotBlank() },
            tierShelfBookId(collBookBean)?.takeIf { it.isNotBlank() },
            resolved?.routeId?.takeIf { it.isNotBlank() },
            sourceBook?.let { SourceEngineBookRoute.bookId(it, emptyList()) }?.takeIf { it.isNotBlank() },
            sourceBook?.let { sourceBookKey(it) }?.takeIf { it.isNotBlank() },
            sourceBook?.let {
                BookIdentity.sourceEngineShelfId(it.name, it.author)
            }?.takeIf { it.isNotBlank() },
            resolved?.let {
                BookIdentity.sourceEngineShelfId(it.detail.name, it.detail.author)
            }?.takeIf { it.isNotBlank() },
            resolved?.let { v8ValidationKey(it) }?.takeIf { it.isNotBlank() }
        ).distinct()
    }

    private fun resolveReadingFocusChapterIndex(keys: List<String>): Int {
        for (key in keys) {
            readingFocusChapterIndexByBook[key]?.let { return it }
        }
        return -1
    }

    private fun registerLocalInferenceWakeChannel(keys: List<String>, channel: Channel<Unit>) {
        keys.forEach { key ->
            activeLocalInferenceWakeChannels
                .computeIfAbsent(key) { CopyOnWriteArrayList() }
                .addIfAbsent(channel)
        }
    }

    private fun unregisterLocalInferenceWakeChannel(keys: List<String>, channel: Channel<Unit>) {
        keys.forEach { key ->
            val list = activeLocalInferenceWakeChannels[key] ?: return@forEach
            list.remove(channel)
            if (list.isEmpty()) {
                activeLocalInferenceWakeChannels.remove(key, list)
            }
        }
    }

    private fun runV9ValidatorForDecoupledInference(request: V8SourceRunRequest): V8SourceRunResult {
        return runV9CognitiveValidatorForDecoupledInference(request, null, null).runResult
    }

    private fun runV9CognitiveValidatorForDecoupledInference(
        request: V8SourceRunRequest,
        initialSnapshotOverride: V9BookMemorySnapshot? = null,
        persistSnapshotOverride: Boolean? = null
    ): V9CognitiveRunResult {
        v9Validator?.let { customV9Validator ->
            val runResult = customV9Validator(request)
            val memKey = V9CognitiveChapterValidator.buildBookMemoryKey(
                sourceKey = request.memorySourceKey?.takeIf { it.isNotBlank() } ?: request.sourceKey,
                title = request.title,
                author = request.author
            )
            val snapshot = initialSnapshotOverride?.deepCopy()
                ?: runCatching { resolvedV9MemoryStore()?.load(memKey) }.getOrNull()
                ?: V9BookMemorySnapshot.empty()
            return V9CognitiveRunResult(
                runResult = runResult,
                diagnosticsByChapterIndex = emptyMap(),
                memorySnapshot = snapshot
            )
        }
        if (v8Validator !== DEFAULT_V8_VALIDATOR) {
            return V9CognitiveRunResult(
                runResult = v8Validator(request),
                diagnosticsByChapterIndex = emptyMap(),
                memorySnapshot = V9BookMemorySnapshot.empty()
            )
        }
        if (SourceEngineV8BgeModelProvider.isV9ModelBundled()) {
            return SourceEngineV8BgeModelProvider.useCognitiveValidatorRun(
                request = request,
                initialSnapshotOverride = initialSnapshotOverride,
                persistSnapshotOverride = persistSnapshotOverride
            )
        }
        if (v9AnalyzerProvider != null) {
            val analyzerResult = withV9Analyzer { analyzer ->
                cachedV9Thresholds = analyzer.thresholds
                V9CognitiveChapterValidator(
                    analyzer = analyzer,
                    memoryStore = resolvedV9MemoryStore()
                ).validateCognitive(
                    request = request,
                    initialSnapshotOverride = initialSnapshotOverride,
                    persistSnapshotOverride = persistSnapshotOverride
                )
            }
            if (analyzerResult != null) return analyzerResult
        }
        return V9CognitiveRunResult(
            runResult = v8Validator(request),
            diagnosticsByChapterIndex = emptyMap(),
            memorySnapshot = V9BookMemorySnapshot.empty()
        )
    }

    private fun shouldSkipPostP2SweepForHealthyProbe(
        cached: SourceEngineV8MarkCache.CachedMarks?
    ): Boolean {
        return cached != null &&
            cached.probeCompleted == true &&
            cached.earlyStoppedHealthy == true &&
            cached.marks.none { it.state.isBadForTail }
    }

    private fun hasUnevaluatedLocalCacheChapters(
        storyChapters: List<SourceChapter>,
        cached: SourceEngineV8MarkCache.CachedMarks?,
        cacheBookIds: List<String>
    ): Boolean {
        if (cacheBookIds.isEmpty() || storyChapters.isEmpty()) {
            return false
        }
        val coveredIndexes = cached?.targetChapterIndexes?.toSet().orEmpty()
        val fingerprintedIndexes = cached?.inputFingerprintsByChapterIndex?.keys.orEmpty()
        return storyChapters.any { ch ->
            (ch.index !in coveredIndexes || ch.index !in fingerprintedIndexes) &&
                isDiskChapterCached(cacheBookIds, ch)
        }
    }

    private fun hasDirtyEvaluatedLocalCacheChapters(
        resolved: ResolvedSourceBook,
        cached: SourceEngineV8MarkCache.CachedMarks?,
        cacheBookIds: List<String>
    ): Boolean {
        if (cached == null || cached.inputFingerprintsByChapterIndex.isEmpty() || cacheBookIds.isEmpty()) {
            return false
        }
        val storyChapters = extractStoryChapters(resolved)
        return storyChapters.any { ch ->
            val prevFp = cached.inputFingerprintsByChapterIndex[ch.index] ?: return@any false
            val text = readDiskCachedChapterText(
                cacheBookIds = cacheBookIds,
                chapterTitle = ch.name,
                chapterLink = SourceEngineBookRoute.chapterId(ch)
            ) ?: return@any false
            val input = V8ChapterInput(index = ch.index, title = ch.name, content = text)
            val curDigest = SourceEngineV8ValidationDigest.computeInputFingerprints(listOf(input))[ch.index]?.inputDigest
            curDigest != prevFp.inputDigest
        }
    }

    private fun resolveChapterCacheBookIds(
        bookId: String?,
        collBookBean: CollBookBean?,
        resolved: ResolvedSourceBook? = null,
        sourceBook: SourceBook? = resolved?.book
    ): List<String> {
        val derivedShelfId = sourceBook?.let { SourceEngineBookRoute.shelfBookId(it) }?.takeIf { it.isNotBlank() }
        val existingDerivedShelfId = derivedShelfId?.takeIf {
            runCatching { File(bookCacheFolderPath(it)).exists() }.getOrDefault(false)
        }
        return listOfNotNull(
            collBookBean?.get_id()?.takeIf { SourceEngineBookRoute.isShelfBookId(it) },
            bookId?.takeIf { SourceEngineBookRoute.isShelfBookId(it) },
            tierShelfBookId(collBookBean)?.takeIf { it.isNotBlank() },
            existingDerivedShelfId,
            collBookBean?.get_id()?.takeIf { it.isNotBlank() },
            bookId?.takeIf { it.isNotBlank() },
            resolved?.routeId?.takeIf { it.isNotBlank() },
            sourceBook?.let { SourceEngineBookRoute.bookId(it, emptyList()) }?.takeIf { it.isNotBlank() },
            collBookBean?.bookIdInBiquge?.takeIf { it.isNotBlank() },
            derivedShelfId
        ).distinct()
    }

    private fun resolveDiskChapterFile(
        cacheBookId: String,
        chapterTitle: String?,
        chapterLink: String?
    ): File? {
        if (cacheBookId.isBlank()) return null
        if (chapterLink.isNullOrBlank() && chapterTitle.isNullOrBlank()) return null
        val cacheName = runCatching {
            SourceEngineChapterContentCacheKey.fileName(cacheBookId, chapterTitle, chapterLink)
        }.getOrNull() ?: return null
        val folderPath = bookCacheFolderPath(cacheBookId)
        return File(folderPath, BookCacheKey.fileSegment(cacheName) + FileUtils.SUFFIX_CHAPTER_CACHE)
    }

    private fun isDiskChapterCached(
        cacheBookIds: List<String>,
        chapter: SourceChapter
    ): Boolean {
        val chapterLink = SourceEngineBookRoute.chapterId(chapter)
        return cacheBookIds.any { cid ->
            val file = resolveDiskChapterFile(cid, chapter.name, chapterLink)
            file != null && file.isFile && file.length() > 0L
        }
    }

    private fun writeDiskCachedChapterText(
        cacheBookId: String,
        chapter: SourceChapter,
        cleanText: String
    ): Boolean {
        return writeAtomicDiskChapterText(
            cacheBookId = cacheBookId,
            chapterTitle = chapter.name,
            chapterLink = SourceEngineBookRoute.chapterId(chapter),
            content = cleanText
        )
    }

    private fun writeAtomicDiskChapterText(
        cacheBookId: String?,
        chapterTitle: String?,
        chapterLink: String?,
        content: String
    ): Boolean {
        val bookId = cacheBookId?.takeIf { it.isNotBlank() } ?: return false
        if (content.isBlank()) return false
        val target = resolveDiskChapterFile(bookId, chapterTitle, chapterLink) ?: return false
        val folder = target.parentFile ?: return false
        if (!folder.exists() && !folder.mkdirs()) return false
        SourceEngineContentCachePolicy.markFreshForFolder(folder)
        val tmp = File(folder, "${target.name}.${System.nanoTime()}.tmp")
        return try {
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun effectiveV8ValidationScope(
        resolved: ResolvedSourceBook,
        reason: String,
        requestedScope: V8ValidationScope,
        currentCached: SourceEngineV8MarkCache.CachedMarks?
    ): V8ValidationScope {
        if (requestedScope != V8ValidationScope.READING_LIGHT) return requestedScope
        val cacheIdentity = currentCached?.identity ?: v8MarkCacheIdentity(resolved)
        val currentCatalogTitles = displayAnchorCatalogChapters(resolved).map { chapter ->
            chapter.displayTitle
        }
        val cachedMarksForBook = v8MarkCache.summariesForBook(resolved.detail.name, resolved.detail.author)
            .mapNotNull { summary -> v8MarkCache.load(summary.identity) }
        val recommendation = SourceEngineV8TailScopePolicy.recommendReadingTail(
            currentIdentity = cacheIdentity,
            currentCached = currentCached,
            cachedMarksForBook = cachedMarksForBook,
            currentCatalogTitles = currentCatalogTitles
        ) ?: return requestedScope
        val promotedScope = when (recommendation.reason) {
            SourceEngineV8TailScopePolicy.REASON_CATALOG_IDENTITY_CHANGED,
            SourceEngineV8TailScopePolicy.REASON_OLD_HIDDEN_TAIL_APPENDED -> V8ValidationScope.READING_CATALOG_CHANGED
            else -> V8ValidationScope.READING_TAIL
        }
        AiBridgeTrace.event(
            "source_catalog_v8_scope_promoted",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "trigger" to reason,
                "from" to requestedScope.traceName,
                "to" to promotedScope.traceName,
                "reason" to recommendation.reason,
                "oldCatalog" to recommendation.oldCatalogSize,
                "oldLast" to recommendation.oldLastTitle.orEmpty(),
                "oldHidden" to recommendation.oldHiddenTailMarks,
                "currentCatalog" to cacheIdentity.catalogSize,
                "currentLast" to cacheIdentity.lastTitle
            )
        )
        return promotedScope
    }

    private suspend fun runV8ValidationForResolvedBook(
        waterfall: BookContentWaterfall,
        resolved: ResolvedSourceBook,
        reason: String,
        allowSecondaryProbe: Boolean,
        scope: V8ValidationScope,
        progressTrackerKey: String = v8ValidationKey(resolved),
        progressOwnerJob: Job? = null,
        crossSourceWaterfall: BookContentWaterfall? = null
    ) {
        val validationKey = v8ValidationKey(resolved)
        val sourceKey = sourceLabel(resolved.book)
        val rawSourceChapters = resolved.catalog.chapters.mapNotNull { chapter ->
            chapter.sourceChapters.firstOrNull()
        }
        val keptStoryFlags = V8CatalogTitleClassifier.filterStoryChaptersWithFallback(
            rawSourceChapters.map { chapter -> chapter.name }
        )
        val sourceChapters = ArrayList<SourceChapter>(rawSourceChapters.size)
        val skippedCatalogChapters = ArrayList<SkippedCatalogChapter>()
        var firstEligibleRawPos: Int? = null
        rawSourceChapters.forEachIndexed { rawPos, chapter ->
            if (keptStoryFlags[rawPos]) {
                if (firstEligibleRawPos == null) firstEligibleRawPos = rawPos
                sourceChapters.add(chapter)
            } else {
                skippedCatalogChapters.add(SkippedCatalogChapter(rawPos, chapter))
            }
        }
        val skippedCatalogRows = skippedCatalogChapters.size
        if (skippedCatalogRows > 0) {
            AiBridgeTrace.event(
                "source_catalog_v8_catalog_title_filtered",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceKey,
                    "raw" to rawSourceChapters.size,
                    "kept" to sourceChapters.size,
                    "skipped" to skippedCatalogRows,
                    "firstSkipped" to skippedCatalogChapters.firstOrNull()?.chapter?.name.orEmpty()
                )
            )
        }
        if (sourceChapters.isEmpty()) {
            if (scope.scansFullCatalog) {
                v8ValidationTracker.updateFullCatalogProgress(
                    progressTrackerKey,
                    SourceEngineV8ScanProgress(SourceEngineV8ScanPhase.FAILED, processed = 0, target = 0),
                    expectedJob = progressOwnerJob
                )
            }
            AiBridgeTrace.event(
                "source_catalog_v8_epoch_failed",
                resolved.detail.name,
                AiBridgeTrace.fields("reason" to "empty_catalog", "trigger" to reason, "source" to sourceKey)
            )
            return
        }
        val rawContentByChapterIndex = ConcurrentHashMap<Int, V8ProbeContent>()
        val failedProbeIndexes = ConcurrentHashMap.newKeySet<Int>()
        val sourceChapterByIndex = sourceChapters.associateBy { chapter -> chapter.index }
        val diagnosticSink = V8DiagnosticSink { line -> traceV8Diagnostic(resolved, line) }
        val v8Fingerprint = if (scope != V8ValidationScope.FULL) {
            null
        } else {
            bookFingerprintForResolved(resolved)?.takeIf { fingerprint -> fingerprint.usable }
        }
        val prefetchConcurrency = engineFetcher
            .recommendedProbeConcurrency(resolved.book.source.sourceUrl, V8_PROBE_PREFETCH_CONCURRENCY)
            .coerceAtLeast(1)
        suspend fun probeContentFor(position: Int): V8ProbeContent {
            val sourceChapter = sourceChapters.getOrNull(position) ?: return V8ProbeContent()
            rawContentByChapterIndex[sourceChapter.index]?.let { content -> return content }
            val probe = loadSharedV8ProbeContentWithTimeout(
                chapter = sourceChapter,
                resolved = resolved,
                fingerprint = v8Fingerprint
            )
            if (probe.fetchFailed) {
                failedProbeIndexes.add(sourceChapter.index)
            } else {
                failedProbeIndexes.remove(sourceChapter.index)
                rawContentByChapterIndex[sourceChapter.index] = probe
            }
            return probe
        }
        suspend fun rawContentFor(position: Int): String {
            return probeContentFor(position).rawContent
        }
        val validationChapters = sourceChapters.map { chapter ->
            V8ValidationChapter(chapter.index, chapter.name)
        }
        if (sourceChapters.size < V8ValidationPlanner.MIN_USABLE_CONTEXT_CHAPTERS) {
            if (scope.scansFullCatalog) {
                v8ValidationTracker.updateFullCatalogProgress(
                    progressTrackerKey,
                    SourceEngineV8ScanProgress(
                        SourceEngineV8ScanPhase.COMPLETED,
                        processed = validationChapters.size,
                        target = validationChapters.size,
                        wrong = 0,
                        progressPercent = 100
                    ),
                    expectedJob = progressOwnerJob
                )
            }
            AiBridgeTrace.event(
                "source_catalog_v8_short_catalog_skipped",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "reason" to "short_catalog_skip",
                    "trigger" to reason,
                    "source" to sourceKey,
                    "chapters" to sourceChapters.size
                )
            )
            return
        }
        val initialContextChapters = v8ValidationPlanner
            .primaryContextCandidatePositions(validationChapters)
            .mapNotNull { position ->
                val ch = sourceChapters.getOrNull(position)
                if (ch != null && !rawContentByChapterIndex.containsKey(ch.index)) ch else null
            }
        val initialFailedIndexes = HashSet<Int>()
        if (initialContextChapters.isNotEmpty()) {
            val initialProbes = fetchV8ProbeContentsWithRetry(
                chapters = initialContextChapters,
                resolved = resolved,
                fingerprint = v8Fingerprint,
                concurrency = prefetchConcurrency
            )
            initialProbes.forEach { (idx, probe) ->
                if (probe.fetchFailed) {
                    failedProbeIndexes.add(idx)
                    initialFailedIndexes.add(idx)
                } else {
                    failedProbeIndexes.remove(idx)
                    rawContentByChapterIndex[idx] = probe
                }
            }
        }
        val plan = v8ValidationPlanner.selectChapters(
            chapters = validationChapters,
            diagnosticSink = diagnosticSink
        ) { position, _ ->
            val ch = sourceChapters.getOrNull(position)
            if (ch != null && ch.index in initialFailedIndexes) {
                ""
            } else {
                runBlocking { rawContentFor(position) }
            }
        }
        if (plan.usableContext < V8ValidationPlanner.MIN_USABLE_CONTEXT_CHAPTERS) {
            if (scope.scansFullCatalog) {
                v8ValidationTracker.updateFullCatalogProgress(
                    progressTrackerKey,
                    SourceEngineV8ScanProgress(
                        SourceEngineV8ScanPhase.FAILED,
                        processed = 0,
                        target = plan.targetIndexes.size
                    ),
                    expectedJob = progressOwnerJob
                )
            }
            AiBridgeTrace.event(
                "source_catalog_v8_epoch_failed",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "reason" to "insufficient_book_memory",
                    "trigger" to reason,
                    "source" to sourceKey,
                    "usableContext" to plan.usableContext
                )
            )
            return
        }
        val cacheIdentity = v8MarkCacheIdentity(resolved)
        val cachedMarks = v8MarkCache.load(cacheIdentity)
        val cachedReplayCandidates by lazy(LazyThreadSafetyMode.NONE) {
            Iterable {
                sequence {
                    cachedMarks?.let { cached -> yield(cached) }
                    yieldAll(
                        v8MarkCache.replayCandidates(cacheIdentity)
                            .asSequence()
                            .filterNot { cached -> cached.identity == cacheIdentity }
                    )
                }.iterator()
            }
        }
        val sourcePosByIndex = sourceChapters.withIndex().associate { (pos, ch) -> ch.index to pos }
        suspend fun runV8Epoch(
            phase: String,
            targetIndexes: Set<Int>,
            onFirstPrefetchDone: (() -> Unit)? = null
        ): V8ValidationEpoch {
            val futureNeighborCount = if (scope.scansFullCatalog) 0 else V8_VALIDATION_FUTURE_NEIGHBOR_CHAPTERS
            val baseAnalysisPositions = v8ValidationAnalysisPositions(
                plan = plan,
                sourceChapters = sourceChapters,
                targetIndexes = targetIndexes,
                futureNeighborCount = futureNeighborCount
            )
            val v8AnalysisPositions = if (scope.scansFullCatalog && phase == "tail_finalize") {
                val withCachedFutures = LinkedHashSet(baseAnalysisPositions)
                targetIndexes.forEach { targetIndex ->
                    val pos = sourcePosByIndex[targetIndex] ?: return@forEach
                    for (future in 1..V8_VALIDATION_FUTURE_NEIGHBOR_CHAPTERS) {
                        val futurePos = pos + future
                        val futureCh = sourceChapters.getOrNull(futurePos) ?: continue
                        if (rawContentByChapterIndex.containsKey(futureCh.index)) {
                            withCachedFutures.add(futurePos)
                        }
                    }
                }
                withCachedFutures.sorted()
            } else {
                baseAnalysisPositions
            }
            val uncachedChapters = v8AnalysisPositions.mapNotNull { position ->
                val ch = sourceChapters.getOrNull(position)
                if (ch != null && !rawContentByChapterIndex.containsKey(ch.index)) ch else null
            }
            val epochFailedProbes = LinkedHashMap<Int, V8ProbeContent>()
            if (uncachedChapters.isNotEmpty()) {
                val fetched = fetchV8ProbeContentsWithRetry(
                    chapters = uncachedChapters,
                    resolved = resolved,
                    fingerprint = v8Fingerprint,
                    concurrency = prefetchConcurrency
                )
                fetched.forEach { (idx, probe) ->
                    if (probe.fetchFailed) {
                        failedProbeIndexes.add(idx)
                        epochFailedProbes[idx] = probe
                    } else {
                        failedProbeIndexes.remove(idx)
                        rawContentByChapterIndex[idx] = probe
                    }
                }
            }
            onFirstPrefetchDone?.invoke()
            suspend fun buildEpochInputs(positions: List<Int>): List<V8ChapterInput> {
                return positions.mapNotNull { position ->
                    val sourceChapter = sourceChapters.getOrNull(position) ?: return@mapNotNull null
                    val probe = rawContentByChapterIndex[sourceChapter.index]
                        ?: epochFailedProbes[sourceChapter.index]
                        ?: probeContentFor(position)
                    V8ChapterInput(
                        index = sourceChapter.index,
                        title = sourceChapter.name,
                        content = probe.rawContent,
                        contentQualitySignal = probe.qualitySignal
                    )
                }
            }
            val inputs = buildEpochInputs(v8AnalysisPositions)
            AiBridgeTrace.event(
                "source_catalog_v8_validate_input_ready",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "trigger" to reason,
                    "source" to sourceKey,
                    "phase" to phase,
                    "scope" to scope.traceName,
                    "targetLimit" to scope.targetLimit,
                    "strategy" to "dynamic",
                    "analysis" to inputs.size,
                    "targets" to targetIndexes.size,
                    "plannedTargets" to plan.targetIndexes.size,
                    "memory" to plan.usableContext,
                    "chars" to inputs.sumOf { input -> input.content.length },
                    *runtimeHeapTraceFields()
                )
            )
            val contentDigest = v8ValidationContentDigest(inputs, targetIndexes)
            val inputFingerprintsByChapterIndex = SourceEngineV8ValidationDigest.computeInputFingerprints(inputs)
            if (
                cachedMarks != null &&
                cachedMarks.contentDigest == contentDigest &&
                cachedMarks.targetChapterIndexes == targetIndexes.sorted()
            ) {
                AiBridgeTrace.event(
                    "source_catalog_v8_cache_content_hit",
                    resolved.detail.name,
                    AiBridgeTrace.fields(
                        "trigger" to reason,
                        "source" to cachedMarks.sourceLabel,
                        "phase" to phase,
                        "scope" to scope.traceName,
                        "marks" to cachedMarks.marks.size,
                        "digest" to contentDigest.take(12)
                    )
                )
                return V8ValidationEpoch(
                    result = V8SourceRunResult(
                        title = resolved.detail.name,
                        author = resolved.detail.author,
                        sourceKey = cachedMarks.sourceLabel,
                        marks = cachedMarks.marks,
                        planningMarks = cachedMarks.marks
                    ),
                    inputs = inputs,
                    targetIndexes = targetIndexes,
                    contentDigest = contentDigest,
                    replayedFromCache = true
                )
            }
            SourceEngineV8ReplayCachePolicy.findReplay(
                identity = cacheIdentity,
                targetIndexes = targetIndexes,
                inputFingerprintsByChapterIndex = inputFingerprintsByChapterIndex,
                candidates = cachedReplayCandidates
            )?.let { replay ->
                AiBridgeTrace.event(
                    "source_catalog_v8_cache_replay_hit",
                    resolved.detail.name,
                    AiBridgeTrace.fields(
                        "trigger" to reason,
                        "source" to sourceKey,
                        "cachedSource" to replay.cached.sourceLabel,
                        "phase" to phase,
                        "scope" to scope.traceName,
                        "reason" to replay.reason,
                        "targets" to targetIndexes.size,
                        "cachedTargets" to replay.cached.targetChapterIndexes.size,
                        "marks" to replay.cached.marks.size,
                        "compared" to replay.comparedInputs,
                        "minSimilarity" to "%.4f".format(replay.minSimilarity),
                        "avgSimilarity" to "%.4f".format(replay.averageSimilarity)
                    )
                )
                return V8ValidationEpoch(
                    result = V8SourceRunResult(
                        title = resolved.detail.name,
                        author = resolved.detail.author,
                        sourceKey = sourceKey,
                        marks = replay.cached.marks,
                        planningMarks = replay.cached.marks
                    ),
                    inputs = inputs,
                    targetIndexes = replay.cached.targetChapterIndexes.toSet(),
                    contentDigest = contentDigest,
                    replayedFromCache = true
                )
            }
            suspend fun executeValidator(epochInputs: List<V8ChapterInput>): Pair<V8SourceRunResult, Long> {
                val startedAtMs = System.currentTimeMillis()
                val runResult = v9InferenceGate.withPermit(
                    highPriority = isActiveReadingBook(resolved, sourceBookKey(resolved.book))
                ) {
                    v8Validator(
                        V8SourceRunRequest(
                            title = resolved.detail.name,
                            author = resolved.detail.author,
                            sourceKey = sourceKey,
                            chapters = epochInputs,
                            markableChapterIndexes = targetIndexes,
                            contextChapterIndexes = plan.contextIndexes,
                            diagnosticSink = diagnosticSink,
                            memorySourceKey = v9MemorySourceKey(resolved.book)
                        )
                    )
                }
                return runResult to (System.currentTimeMillis() - startedAtMs)
            }
            var (result, validateMs) = executeValidator(inputs)
            var finalInputs = inputs
            var finalDigest = contentDigest
            if (scope.scansFullCatalog) {
                val pass1InputIndexes = inputs.mapTo(HashSet(inputs.size)) { it.index }
                val abnormalTargets = result.planningMarks
                    .asSequence()
                    .filter { it.state != V8ChapterMarkState.NORMAL }
                    .mapTo(HashSet()) { it.chapterIndex }
                val followUpFuturePositions = LinkedHashSet<Int>()
                for (targetIndex in targetIndexes) {
                    if (targetIndex !in result.needsFutureContextIndexes && targetIndex !in abnormalTargets) {
                        continue
                    }
                    val pos = sourcePosByIndex[targetIndex] ?: continue
                    for (future in 1..V8_VALIDATION_FUTURE_NEIGHBOR_CHAPTERS) {
                        val futurePos = pos + future
                        val futureCh = sourceChapters.getOrNull(futurePos) ?: continue
                        if (futureCh.index !in pass1InputIndexes) {
                            followUpFuturePositions.add(futurePos)
                        }
                    }
                }
                if (followUpFuturePositions.isNotEmpty()) {
                    val missingFutureChapters = followUpFuturePositions.mapNotNull { position ->
                        val ch = sourceChapters.getOrNull(position)
                        if (ch != null &&
                            !rawContentByChapterIndex.containsKey(ch.index) &&
                            ch.index !in epochFailedProbes
                        ) {
                            ch
                        } else {
                            null
                        }
                    }
                    if (missingFutureChapters.isNotEmpty()) {
                        val fetchedFuture = fetchV8ProbeContentsWithRetry(
                            chapters = missingFutureChapters,
                            resolved = resolved,
                            fingerprint = v8Fingerprint,
                            concurrency = prefetchConcurrency
                        )
                        fetchedFuture.forEach { (idx, probe) ->
                            if (probe.fetchFailed) {
                                failedProbeIndexes.add(idx)
                                epochFailedProbes[idx] = probe
                            } else {
                                failedProbeIndexes.remove(idx)
                                rawContentByChapterIndex[idx] = probe
                            }
                        }
                    }
                    val expandedPositions = (v8AnalysisPositions + followUpFuturePositions).distinct().sorted()
                    finalInputs = buildEpochInputs(expandedPositions)
                    finalDigest = v8ValidationContentDigest(finalInputs, targetIndexes)
                    val (pass2Result, pass2Ms) = executeValidator(finalInputs)
                    result = pass2Result
                    validateMs += pass2Ms
                }
            }
            val resultCounts = result.marks.groupingBy { mark -> mark.state }.eachCount()
            AiBridgeTrace.event(
                "source_catalog_v8_validate_finished",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "trigger" to reason,
                    "source" to sourceKey,
                    "phase" to phase,
                    "scope" to scope.traceName,
                    "strategy" to "dynamic",
                    "analysis" to finalInputs.size,
                    "targets" to targetIndexes.size,
                    "marks" to result.marks.size,
                    "planningMarks" to result.planningMarks.size,
                    "normal" to (resultCounts[V8ChapterMarkState.NORMAL] ?: 0),
                    "wrong" to (resultCounts[V8ChapterMarkState.WRONG] ?: 0),
                    "inconclusive" to (resultCounts[V8ChapterMarkState.INCONCLUSIVE] ?: 0),
                    "badTail" to result.firstBadTailOrdinal,
                    "durationMs" to validateMs,
                    "digest" to finalDigest.take(12),
                    *runtimeHeapTraceFields()
                )
            )
            return V8ValidationEpoch(result, finalInputs, targetIndexes, finalDigest)
        }

        if (scope.scansFullCatalog) {
            val eligibleChapters = validationChapters
                .filter { chapter -> chapter.index in plan.targetIndexes }
            val orderedTargetIndexes = eligibleChapters.map { chapter -> chapter.index }
            val allTargetSet = orderedTargetIndexes.toSet()
            val titleHints = v8ValidationPlanner.findCatalogTitleAnomalyPositions(eligibleChapters)
            val searchSession = V8TailBoundarySearchSession(
                chapters = eligibleChapters,
                cachedTargetIndexes = cachedMarks?.targetChapterIndexes.orEmpty().toSet(),
                cachedMarks = cachedMarks?.marks.orEmpty(),
                titleAnomalyHintPositions = titleHints,
                batchSize = V8_FULL_CATALOG_BATCH_SIZE
            )
            val cumulativeFingerprints = LinkedHashMap<Int, SourceEngineV8MarkCache.InputFingerprint>()
            cumulativeFingerprints.putAll(cachedMarks?.inputFingerprintsByChapterIndex.orEmpty())
            val cumulativeInputLengths = LinkedHashMap<Int, Int>()
            cachedMarks?.inputFingerprintsByChapterIndex?.forEach { (idx, fp) ->
                cumulativeInputLengths[idx] = fp.normalizedLength
            }
            val sourcePositionByChapterIndex = sourceChapters
                .mapIndexed { pos, chapter -> chapter.index to pos }
                .toMap()

            var maxPublishedRunningPct = 0
            fun publishScanProgress(
                scanPhase: SourceEngineV8ScanPhase,
                processedCount: Int,
                wrongCount: Int,
                minPercentOverride: Int = 0
            ) {
                val pct = when (scanPhase) {
                    SourceEngineV8ScanPhase.COMPLETED,
                    SourceEngineV8ScanPhase.CACHE_HIT -> 100
                    SourceEngineV8ScanPhase.RUNNING -> {
                        val rawPct = maxOf(searchSession.estimatedProgressPercent(), minPercentOverride)
                            .coerceIn(0, 99)
                        maxPublishedRunningPct = maxOf(maxPublishedRunningPct, rawPct).coerceIn(0, 99)
                        maxPublishedRunningPct
                    }
                    SourceEngineV8ScanPhase.CANCELLED,
                    SourceEngineV8ScanPhase.FAILED -> null
                }
                v8ValidationTracker.updateFullCatalogProgress(
                    progressTrackerKey,
                    SourceEngineV8ScanProgress(
                        phase = scanPhase,
                        processed = processedCount.coerceAtMost(orderedTargetIndexes.size),
                        target = orderedTargetIndexes.size,
                        wrong = wrongCount,
                        progressPercent = pct
                    ),
                    expectedJob = progressOwnerJob
                )
            }

            val contextLengthsSorted = plan.contextIndexes
                .mapNotNull { idx -> rawContentByChapterIndex[idx]?.rawContent?.length }
                .filter { it >= 300 }
                .sorted()
            val refMedianLength = if (contextLengthsSorted.size >= 4) {
                contextLengthsSorted[contextLengthsSorted.size / 2]
            } else {
                null
            }
            searchSession.recordChapterLengths(
                rawContentByChapterIndex.mapValues { (_, probe) -> probe.rawContent.length },
                referenceMedianLength = refMedianLength
            )

            publishScanProgress(
                SourceEngineV8ScanPhase.RUNNING,
                searchSession.probedTargetIndexes.size,
                searchSession.mergedPlanningMarks.count { mark -> mark.state.isBadForTail },
                minPercentOverride = 18
            )
            var batchNumber = 0
            while (true) {
                val step = searchSession.nextBatch() ?: break
                val batch = step.targetIndexes
                batchNumber += 1
                waitForForegroundNetworkIdle("v8-full-catalog-batch", resolved.detail.name)
                val epoch = runV8Epoch(
                    "tail_${step.phase.traceName}_$batchNumber",
                    batch,
                    onFirstPrefetchDone = if (batchNumber == 1) {
                        {
                            publishScanProgress(
                                SourceEngineV8ScanPhase.RUNNING,
                                searchSession.probedTargetIndexes.size,
                                searchSession.mergedPlanningMarks.count { mark -> mark.state.isBadForTail },
                                minPercentOverride = 55
                            )
                        }
                    } else {
                        null
                    }
                )
                searchSession.recordChapterLengths(
                    epoch.inputs.associate { input -> input.index to input.content.length },
                    referenceMedianLength = refMedianLength
                )
                val existingMarksByIndex = searchSession.mergedPlanningMarks.associateBy { it.chapterIndex }
                val probedTargetsNotYetBad = searchSession.probedTargetIndexes.filter { idx ->
                    existingMarksByIndex[idx]?.state?.isBadForTail != true
                }
                val cachedChaptersForDup = rawContentByChapterIndex.entries
                    .asSequence()
                    .mapNotNull { (idx, probe) ->
                        if (probe.fetchFailed || probe.rawContent.isBlank()) return@mapNotNull null
                        val ch = sourceChapterByIndex[idx] ?: return@mapNotNull null
                        V8ChapterInput(
                            index = idx,
                            title = ch.name,
                            content = probe.rawContent,
                            contentQualitySignal = probe.qualitySignal
                        )
                    }
                    .sortedBy { it.index }
                    .toList()
                val dupTargetIndexes = (batch + probedTargetsNotYetBad).toSet()
                val dupMatches = if (cachedChaptersForDup.size >= 2 && dupTargetIndexes.isNotEmpty()) {
                    synchronized(v8DuplicateValidator) {
                        v8DuplicateValidator.findExactDuplicateMatches(
                            chapters = cachedChaptersForDup,
                            targetChapterIndexes = dupTargetIndexes
                        )
                    }
                } else {
                    emptyMap()
                }
                val epochMarksByIndex = epoch.result.planningMarks.associateByTo(LinkedHashMap()) { it.chapterIndex }
                val updatedPriorMarks = ArrayList<V8ChapterMarkResult>()
                for ((dupIdx, earlierIdx) in dupMatches) {
                    if (dupIdx in batch) {
                        val existing = epochMarksByIndex[dupIdx]
                        val alreadyMarkedDuplicate = existing?.state == V8ChapterMarkState.WRONG &&
                            existing.reasons.any { r ->
                                r.contains("duplicateChapterOf=") || r.contains("duplicateSuffixOf=")
                            }
                        if (!alreadyMarkedDuplicate) {
                            epochMarksByIndex[dupIdx] = buildDuplicateChapterMark(
                                chapterIndex = dupIdx,
                                chapterTitle = existing?.chapterTitle ?: sourceChapterByIndex[dupIdx]?.name.orEmpty(),
                                earlierChapterIndex = earlierIdx,
                                existingQualityType = existing?.qualityType
                            )
                        }
                    } else if (dupIdx in probedTargetsNotYetBad) {
                        val priorMark = existingMarksByIndex[dupIdx]
                        updatedPriorMarks.add(
                            buildDuplicateChapterMark(
                                chapterIndex = dupIdx,
                                chapterTitle = priorMark?.chapterTitle ?: sourceChapterByIndex[dupIdx]?.name.orEmpty(),
                                earlierChapterIndex = earlierIdx,
                                existingQualityType = priorMark?.qualityType
                            )
                        )
                    }
                }
                searchSession.acceptBatch(batch, epochMarksByIndex.values.toList(), updatedPriorMarks)
                cumulativeFingerprints.putAll(
                    SourceEngineV8ValidationDigest.computeInputFingerprints(epoch.inputs)
                )
                epoch.inputs.forEach { input ->
                    cumulativeInputLengths[input.index] = input.content.length
                }
                val probedTargets = searchSession.probedTargetIndexes
                val interimMarks = V8TailBoundarySelector.stabilize(searchSession.mergedPlanningMarks)
                val interimHasDecisiveMark = interimMarks.any { mark -> mark.state != V8ChapterMarkState.INCONCLUSIVE }
                if (interimHasDecisiveMark) {
                    v8ChapterMarks[validationKey] = interimMarks.associateBy { mark -> mark.chapterIndex }
                    SourceEngineCatalogMarkRegistry.record(
                        sourceBookKey(resolved.book),
                        sourceKey,
                        resolved.book.source.sourceUrl,
                        resolved.detail.name,
                        resolved.detail.author,
                        interimMarks,
                        catalogIdentity = v8CatalogMarkIdentity(resolved, waterfall),
                        coveredChapterIndexes = probedTargets
                    )
                }
                val cacheableInterimMarks = SourceEngineV8MarkCachePolicy.cacheableMarks(
                    interimMarks,
                    cumulativeInputLengths
                )
                if (cacheableInterimMarks.isNotEmpty()) {
                    v8MarkCache.save(
                        identity = cacheIdentity,
                        sourceLabel = sourceKey,
                        marks = interimMarks,
                        contentDigest = fullCatalogCheckpointDigest(probedTargets, cumulativeFingerprints),
                        targetChapterIndexes = probedTargets.sorted(),
                        inputFingerprintsByChapterIndex = cumulativeFingerprints
                    )
                }
                val wrongSoFar = interimMarks.count { mark -> mark.state.isBadForTail }
                publishScanProgress(SourceEngineV8ScanPhase.RUNNING, probedTargets.size, wrongSoFar)
                AiBridgeTrace.state(
                    "source_catalog_v8_full_scan_progress",
                    resolved.detail.name,
                    AiBridgeTrace.fields(
                        "trigger" to reason,
                        "source" to sourceKey,
                        "processed" to probedTargets.size,
                        "target" to orderedTargetIndexes.size,
                        "wrong" to wrongSoFar,
                        "batch" to batchNumber,
                        "batchSize" to batch.size,
                        "searchPhase" to step.phase.traceName
                    )
                )
                val retainedProbeIndexes = LinkedHashSet<Int>()
                retainedProbeIndexes += plan.contextIndexes
                retainedProbeIndexes += probedTargets
                probedTargets.forEach { targetIndex ->
                    val pos = sourcePositionByChapterIndex[targetIndex] ?: return@forEach
                    for (future in 1..V8_VALIDATION_FUTURE_NEIGHBOR_CHAPTERS) {
                        sourceChapters.getOrNull(pos + future)?.index?.let(retainedProbeIndexes::add)
                    }
                }
                rawContentByChapterIndex.keys.retainAll(retainedProbeIndexes)
            }

            val initialStabilizedMarks = if (
                batchNumber > 0 &&
                !searchSession.earlyStoppedClean &&
                searchSession.hasAnyBadOrSuspectMark &&
                searchSession.probedTargetIndexes.size > 1
            ) {
                val finalized = runV8Epoch("tail_finalize", searchSession.probedTargetIndexes).result.marks
                val loopDupByIndex = searchSession.mergedPlanningMarks
                    .filter { mark ->
                        mark.state == V8ChapterMarkState.WRONG &&
                            mark.reasons.any { r ->
                                r.contains("duplicateChapterOf=") || r.contains("duplicateSuffixOf=")
                            }
                    }
                    .associateBy { it.chapterIndex }
                if (loopDupByIndex.isEmpty()) {
                    finalized
                } else {
                    val merged = finalized.map { mark ->
                        val dupMark = loopDupByIndex[mark.chapterIndex]
                        if (dupMark != null && mark.state != V8ChapterMarkState.WRONG) dupMark else mark
                    }
                    V8TailBoundarySelector.stabilize(merged)
                }
            } else {
                V8TailBoundarySelector.stabilize(searchSession.mergedPlanningMarks)
            }
            val initialFirstBadIndex = V8TailBoundarySelector.firstCredibleBadTailIndex(initialStabilizedMarks)
            val stabilizedMarks = if (crossSourceWaterfall != null && batchNumber > 0) {
                applyCrossSourceVerificationIfNeeded(
                    waterfall = crossSourceWaterfall,
                    resolved = resolved,
                    reason = reason,
                    stabilizedMarks = initialStabilizedMarks,
                    firstBadIndex = initialFirstBadIndex,
                    contextIndexes = plan.contextIndexes,
                    cachedInputs = emptyList(),
                    cachedRawByIndex = rawContentByChapterIndex,
                    sourceChapters = sourceChapters,
                    fetchPrimaryRaw = { position -> probeContentFor(position).rawContent }
                )
            } else {
                initialStabilizedMarks
            }
            val firstBadIndex = V8TailBoundarySelector.firstCredibleBadTailIndex(stabilizedMarks)
            val suffixExtrapolated = V8TailBoundarySelector.extrapolateBadTailSuffix(
                allChapters = eligibleChapters,
                marks = stabilizedMarks,
                boundaryIndex = firstBadIndex
            )
            val extrapolatedMarks = V8TailBoundarySelector.extrapolateInteriorBadBlocks(
                allChapters = eligibleChapters,
                marks = suffixExtrapolated
            )
            val extrapolatedCount = (extrapolatedMarks.size - stabilizedMarks.size).coerceAtLeast(0)
            val extraAuditedMarks = if (
                batchNumber > 0 &&
                skippedCatalogChapters.isNotEmpty() &&
                extrapolatedMarks.any { mark -> mark.state != V8ChapterMarkState.INCONCLUSIVE }
            ) {
                val contextInputs = plan.contextIndexes
                    .sorted()
                    .mapNotNull { idx ->
                        val ch = sourceChapterByIndex[idx] ?: return@mapNotNull null
                        val probe = rawContentByChapterIndex[idx]
                            ?.takeIf { !it.fetchFailed && it.rawContent.isNotBlank() }
                            ?: return@mapNotNull null
                        V8ChapterInput(
                            index = ch.index,
                            title = ch.name,
                            content = probe.rawContent,
                            contentQualitySignal = probe.qualitySignal
                        )
                    }
                auditSkippedCatalogChapters(
                    resolved = resolved,
                    sourceKey = sourceKey,
                    rawCatalogSize = rawSourceChapters.size,
                    firstEligibleRawPos = firstEligibleRawPos,
                    skippedCatalogChapters = skippedCatalogChapters,
                    extrapolatedMarks = extrapolatedMarks,
                    firstBadIndex = firstBadIndex,
                    contextInputs = contextInputs,
                    contextIndexes = plan.contextIndexes,
                    v8Fingerprint = v8Fingerprint,
                    prefetchConcurrency = prefetchConcurrency,
                    diagnosticSink = diagnosticSink
                )
            } else {
                emptyList()
            }
            val finalMarks = if (extraAuditedMarks.isEmpty()) {
                extrapolatedMarks
            } else {
                (extrapolatedMarks + extraAuditedMarks).sortedBy { mark -> mark.chapterIndex }
            }
            val finalCounts = finalMarks.groupingBy { mark -> mark.state }.eachCount()
            val probedTargets = searchSession.probedTargetIndexes
            val failedProbeCount = failedProbeIndexes.count { idx -> idx in probedTargets }
            val hasDecisiveMark = finalMarks.any { mark -> mark.state != V8ChapterMarkState.INCONCLUSIVE }
            val allProbedFailed = probedTargets.isNotEmpty() && failedProbeCount >= probedTargets.size
            if (!hasDecisiveMark || allProbedFailed) {
                rawContentByChapterIndex.clear()
                AiBridgeTrace.state(
                    "source_catalog_v8_full_scan_failed",
                    resolved.detail.name,
                    AiBridgeTrace.fields(
                        "trigger" to reason,
                        "source" to sourceKey,
                        "reason" to if (allProbedFailed) "all_probes_failed" else "all_inconclusive",
                        "probed" to probedTargets.size,
                        "failedProbes" to failedProbeCount,
                        "target" to orderedTargetIndexes.size,
                        "marks" to finalMarks.size
                    )
                )
                publishScanProgress(SourceEngineV8ScanPhase.FAILED, probedTargets.size, 0)
                return
            }
            val persistedTargets = (orderedTargetIndexes + extraAuditedMarks.map { it.chapterIndex })
                .distinct()
                .sorted()

            rawContentByChapterIndex.clear()
            v8ChapterMarks[validationKey] = finalMarks.associateBy { mark -> mark.chapterIndex }
            SourceEngineCatalogMarkRegistry.record(
                sourceBookKey(resolved.book),
                sourceKey,
                resolved.book.source.sourceUrl,
                resolved.detail.name,
                resolved.detail.author,
                finalMarks,
                catalogIdentity = v8CatalogMarkIdentity(resolved, waterfall),
                coveredChapterIndexes = persistedTargets.toSet()
            )
            v8MarkCache.save(
                identity = cacheIdentity,
                sourceLabel = sourceKey,
                marks = finalMarks,
                contentDigest = fullCatalogCheckpointDigest(allTargetSet, cumulativeFingerprints),
                targetChapterIndexes = persistedTargets,
                inputFingerprintsByChapterIndex = cumulativeFingerprints
            )
            if (finalMarks.isNotEmpty() && !strictSingleSourceLock()) {
                val latestObserved = finalMarks.maxOfOrNull { mark -> mark.chapterIndex + 1 } ?: 0
                val latestNormal = finalMarks
                    .filter { mark -> mark.state == V8ChapterMarkState.NORMAL }
                    .maxOfOrNull { mark -> mark.chapterIndex + 1 }
                    ?: 0
                sourceQualityRouter.recordV8ChapterMarks(
                    book = resolved.book,
                    latestObservedOrdinal = latestObserved,
                    latestNormalOrdinal = latestNormal,
                    firstBadTailOrdinal = firstBadIndex?.plus(1),
                    normalCount = finalCounts[V8ChapterMarkState.NORMAL] ?: 0,
                    wrongCount = finalCounts[V8ChapterMarkState.WRONG] ?: 0,
                    nonStoryCount = finalCounts[V8ChapterMarkState.NON_STORY] ?: 0,
                    badExtractionCount = finalCounts[V8ChapterMarkState.BAD_EXTRACTION] ?: 0,
                    inconclusiveCount = finalCounts[V8ChapterMarkState.INCONCLUSIVE] ?: 0
                )
            }
            val finalWrongCount = finalMarks.count { mark -> mark.state.isBadForTail }
            val scanCacheHit = batchNumber == 0 &&
                cachedMarks?.targetChapterIndexes.orEmpty().toSet().containsAll(allTargetSet)
            val terminalPhase = if (scanCacheHit) SourceEngineV8ScanPhase.CACHE_HIT else SourceEngineV8ScanPhase.COMPLETED
            publishScanProgress(terminalPhase, orderedTargetIndexes.size, finalWrongCount)
            traceV8MarkDetails(
                origin = if (scanCacheHit) "cache_replay_commit" else "v8_commit",
                bookName = resolved.detail.name,
                trigger = reason,
                phase = "full_catalog_commit",
                source = sourceKey,
                catalogSize = resolved.catalog.chapters.size,
                marks = finalMarks,
                targetIndexes = persistedTargets.toSet(),
                scope = scope
            )
            AiBridgeTrace.state(
                "source_catalog_v8_full_scan_finished",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "trigger" to reason,
                    "source" to sourceKey,
                    "processed" to orderedTargetIndexes.size,
                    "target" to orderedTargetIndexes.size,
                    "wrong" to finalWrongCount,
                    "cacheHit" to scanCacheHit,
                    "batches" to batchNumber,
                    "strategy" to "tail_first_binary",
                    "probed" to searchSession.probedTargetIndexes.size,
                    "extrapolated" to extrapolatedCount,
                    "failedProbes" to failedProbeCount,
                    "earlyStopped" to searchSession.earlyStoppedClean,
                    "badTail" to firstBadIndex?.plus(1)
                )
            )
            return
        }

        val initialTargetIndexes = scopedV8InitialTargetIndexes(scope, plan, validationChapters)
        var epoch = runV8Epoch("initial", initialTargetIndexes)
        var expandRound = 1
        if (!scope.allowExpansion) {
            AiBridgeTrace.event(
                "source_catalog_v8_validate_expand_skipped",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "trigger" to reason,
                    "source" to sourceKey,
                    "scope" to scope.traceName,
                    "targets" to epoch.targetIndexes.size,
                    "reason" to "scope_limited"
                )
            )
        }
        while (scope.allowExpansion) {
            val expandedTargetIndexes = v8ValidationPlanner.expandedTargetIndexes(
                chapters = validationChapters,
                currentTargetIndexes = epoch.targetIndexes,
                marks = epoch.result.planningMarks
            )
            if (expandedTargetIndexes.size <= epoch.targetIndexes.size) break
            AiBridgeTrace.event(
                "source_catalog_v8_validate_expand",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "trigger" to reason,
                    "source" to sourceKey,
                    "scope" to scope.traceName,
                    "strategy" to "dynamic",
                    "round" to expandRound,
                    "fromTargets" to epoch.targetIndexes.size,
                    "toTargets" to expandedTargetIndexes.size
                )
            )
            epoch = runV8Epoch("expanded_$expandRound", expandedTargetIndexes)
            expandRound++
        }
        val baseResult = epoch.result
        val initialStabilizedMarks = if (scope.allowExpansion) {
            V8TailBoundarySelector.stabilize(baseResult.marks)
        } else {
            baseResult.marks
        }
        val initialFirstBadIndex = if (scope.allowExpansion) {
            V8TailBoundarySelector.firstCredibleBadTailIndex(initialStabilizedMarks)
        } else {
            null
        }
        val verifiedMarks = if (crossSourceWaterfall != null && scope == V8ValidationScope.FULL && !epoch.replayedFromCache) {
            applyCrossSourceVerificationIfNeeded(
                waterfall = crossSourceWaterfall,
                resolved = resolved,
                reason = reason,
                stabilizedMarks = initialStabilizedMarks,
                firstBadIndex = initialFirstBadIndex,
                contextIndexes = plan.contextIndexes,
                cachedInputs = epoch.inputs,
                cachedRawByIndex = rawContentByChapterIndex,
                sourceChapters = sourceChapters,
                fetchPrimaryRaw = { position -> probeContentFor(position).rawContent }
            )
        } else {
            initialStabilizedMarks
        }
        val extrapolatedMarks = if (scope.allowExpansion) {
            V8TailBoundarySelector.extrapolateBadTailSuffix(validationChapters, verifiedMarks)
        } else {
            verifiedMarks
        }
        val result = if (extrapolatedMarks != baseResult.marks) {
            baseResult.copy(marks = extrapolatedMarks)
        } else {
            baseResult
        }
        val inputs = epoch.inputs
        val v8TargetIndexes = epoch.targetIndexes
        rawContentByChapterIndex.clear()
        v8ChapterMarks[validationKey] = result.marks.associateBy { mark -> mark.chapterIndex }
        SourceEngineCatalogMarkRegistry.record(
            sourceBookKey(resolved.book),
            sourceKey,
            resolved.book.source.sourceUrl,
            resolved.detail.name,
            resolved.detail.author,
            result.marks,
            catalogIdentity = v8CatalogMarkIdentity(resolved, waterfall),
            coveredChapterIndexes = v8TargetIndexes
        )
        traceV8MarkDetails(
            origin = if (epoch.replayedFromCache) "cache_replay_commit" else "v8_commit",
            bookName = resolved.detail.name,
            trigger = reason,
            phase = "commit",
            source = sourceKey,
            catalogSize = resolved.catalog.chapters.size,
            marks = result.marks,
            targetIndexes = v8TargetIndexes,
            scope = scope
        )
        val resultCounts = result.marks.groupingBy { mark -> mark.state }.eachCount()
        val shouldCommitQuality = result.marks.isNotEmpty()
        if (shouldCommitQuality && !strictSingleSourceLock()) {
            sourceQualityRouter.recordV8ChapterMarks(
                book = resolved.book,
                latestObservedOrdinal = result.latestObservedOrdinal,
                latestNormalOrdinal = result.latestNormalOrdinal,
                firstBadTailOrdinal = result.firstBadTailOrdinal,
                normalCount = resultCounts[V8ChapterMarkState.NORMAL] ?: 0,
                wrongCount = resultCounts[V8ChapterMarkState.WRONG] ?: 0,
                nonStoryCount = resultCounts[V8ChapterMarkState.NON_STORY] ?: 0,
                badExtractionCount = resultCounts[V8ChapterMarkState.BAD_EXTRACTION] ?: 0,
                inconclusiveCount = resultCounts[V8ChapterMarkState.INCONCLUSIVE] ?: 0
            )
        } else if (!shouldCommitQuality) {
            AiBridgeTrace.event(
                "source_catalog_v8_quality_commit_skipped",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceKey,
                    "reason" to "v8_probe_empty",
                    "marks" to result.marks.size
                )
            )
        }
        val inputLengthsByChapterIndex = inputs.associate { input -> input.index to input.content.length }
        val inputFingerprintsByChapterIndex = SourceEngineV8ValidationDigest.computeInputFingerprints(inputs)
        val fragileInconclusiveIndexes = SourceEngineV8MarkCachePolicy.fragileThinInconclusiveIndexes(
            result.marks,
            inputLengthsByChapterIndex
        )
        val cacheableMarks = SourceEngineV8MarkCachePolicy.cacheableMarks(
            result.marks,
            inputLengthsByChapterIndex
        )
        val shouldSaveV8Marks = SourceEngineV8MarkCachePolicy.shouldSave(
            result.marks,
            inputLengthsByChapterIndex
        )
        val cacheSaved = if (epoch.replayedFromCache) {
            AiBridgeTrace.event(
                "source_catalog_v8_cache_save_skipped",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceKey,
                    "reason" to "replay_hit"
                )
            )
            false
        } else if (shouldSaveV8Marks && cacheableMarks.isNotEmpty()) {
            if (fragileInconclusiveIndexes.isNotEmpty()) {
                AiBridgeTrace.event(
                    "source_catalog_v8_cache_fragile_marks_retained",
                    resolved.detail.name,
                    AiBridgeTrace.fields(
                        "source" to sourceKey,
                        "chapters" to fragileInconclusiveIndexes.joinToString(","),
                        "stableMarks" to cacheableMarks.size,
                        "savedMarks" to result.marks.size
                    )
                )
            }
            v8MarkCache.save(
                cacheIdentity,
                sourceKey,
                result.marks,
                epoch.contentDigest,
                v8TargetIndexes.sorted(),
                inputFingerprintsByChapterIndex
            )
        } else {
            AiBridgeTrace.event(
                "source_catalog_v8_cache_save_skipped",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceKey,
                    "reason" to if (shouldSaveV8Marks) "thin_inconclusive_probe" else "v8_probe_clean_partial",
                    "chapters" to fragileInconclusiveIndexes.joinToString(",")
                )
            )
            false
        }
        AiBridgeTrace.event(
            "source_catalog_v8_cache_saved",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "source" to sourceKey,
                "saved" to cacheSaved,
                "marks" to if (cacheSaved) result.marks.size else cacheableMarks.size,
                "catalog" to resolved.catalog.chapters.size
            )
        )
        AiBridgeTrace.state(
            "source_catalog_v8_epoch_committed",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "trigger" to reason,
                "source" to sourceKey,
                "scope" to scope.traceName,
                "analysis" to inputs.size,
                "memory" to plan.usableContext,
                "normal" to result.marks.count { mark -> mark.state == V8ChapterMarkState.NORMAL },
                "wrong" to result.marks.count { mark -> mark.state == V8ChapterMarkState.WRONG },
                "nonStory" to result.marks.count { mark -> mark.state == V8ChapterMarkState.NON_STORY },
                "badExtraction" to result.marks.count { mark -> mark.state == V8ChapterMarkState.BAD_EXTRACTION },
                "inconclusive" to result.marks.count { mark -> mark.state == V8ChapterMarkState.INCONCLUSIVE }
            )
        )
        if (allowSecondaryProbe) {
            maybeScheduleDissimilarSecondaryV8Validation(
                waterfall = waterfall,
                primary = resolved,
                primarySourceChapters = sourceChapters,
                primaryContentByIndex = inputs.associate { input -> input.index to input.content },
                badChapterIndexes = result.marks
                    .filter { mark ->
                        mark.chapterIndex in plan.targetIndexes &&
                            mark.chapterIndex in v8TargetIndexes &&
                            SourceEngineV8SecondaryProbePolicy.shouldProbeTailSecondary(mark)
                    }
                    .map { mark -> mark.chapterIndex },
                reason = reason
            )
        }
    }

    private suspend fun maybeScheduleDissimilarSecondaryV8Validation(
        waterfall: BookContentWaterfall,
        primary: ResolvedSourceBook,
        primarySourceChapters: List<SourceChapter>,
        primaryContentByIndex: Map<Int, String>,
        badChapterIndexes: List<Int>,
        reason: String
    ) {
        val primaryKey = sourceBookKey(primary.book)
        val anchor = badChapterIndexes.minOrNull()
        if (anchor == null) {
            AiBridgeTrace.event(
                "source_catalog_v8_secondary_skipped",
                primary.detail.name,
                AiBridgeTrace.fields(
                    "reason" to "no_bad_target_marks",
                    "trigger" to reason,
                    "source" to sourceLabel(primary.book)
                )
            )
            return
        }
        val primaryChapterByIndex = primarySourceChapters.associateBy { chapter -> chapter.index }
        val sampleIndexes = ((anchor - V8_SECONDARY_SIMILARITY_RADIUS)..(anchor + V8_SECONDARY_SIMILARITY_RADIUS))
            .filter { index -> index >= 0 }
        val candidates = verifiedBooksSnapshot(waterfall)
            .filter { candidate -> sourceBookKey(candidate.book) != primaryKey }
            .filter { candidate -> !v8ValidationTracker.isActive(v8ValidationKey(candidate)) }
            .take(V8_SECONDARY_SOURCE_CANDIDATE_LIMIT)
        if (candidates.isEmpty()) {
            AiBridgeTrace.event(
                "source_catalog_v8_secondary_skipped",
                primary.detail.name,
                AiBridgeTrace.fields(
                    "reason" to "no_candidate",
                    "trigger" to reason,
                    "source" to sourceLabel(primary.book),
                    "anchor" to anchor
                )
            )
            return
        }

        for (candidate in candidates) {
            restoreCachedV8MarksForResolvedBook(
                resolved = candidate,
                reason = reason,
                phase = "secondary-candidate",
                waterfall = waterfall
            )
            val pairs = ArrayList<Pair<String, String>>()
            val matchedIndexes = ArrayList<Int>()
            for (index in sampleIndexes) {
                val primaryChapter = primaryChapterByIndex[index] ?: continue
                val primaryContent = primaryContentByIndex[index]?.takeIf { content -> content.isNotBlank() }
                    ?: loadV8ProbeContentWithTimeout(primaryChapter, primary, fingerprint = null).rawContent
                        .takeIf { content -> content.isNotBlank() }
                    ?: continue
                val candidateChapter = matchingChapter(
                    candidate.catalog,
                    chapterNormalizer.normalize(primaryChapter.name),
                    preferredChapterIndex = primaryChapter.index
                )
                    ?: continue
                val candidateContent = loadV8ProbeContentWithTimeout(candidateChapter, candidate, fingerprint = null).rawContent
                    .takeIf { content -> content.isNotBlank() }
                    ?: continue
                pairs.add(primaryContent to candidateContent)
                matchedIndexes.add(index)
            }
            val decision = V8SourceTextSimilarity.allClearlyDissimilar(pairs)
            AiBridgeTrace.event(
                "source_catalog_v8_secondary_similarity",
                primary.detail.name,
                AiBridgeTrace.fields(
                    "trigger" to reason,
                    "primary" to sourceLabel(primary.book),
                    "candidate" to sourceLabel(candidate.book),
                    "anchor" to anchor,
                    "samples" to decision.sampleCount,
                    "indexes" to matchedIndexes.joinToString(","),
                    "max" to "%.4f".format(decision.maxScore),
                    "avg" to "%.4f".format(decision.averageScore),
                    "dissimilar" to decision.clearlyDissimilar
                )
            )
            if (decision.clearlyDissimilar) {
                scheduleV8ValidationForResolvedBooks(
                    waterfall = waterfall,
                    resolvedBooks = listOf(candidate),
                    reason = "v8-cross-source-dissimilar",
                    allowSecondaryProbe = false
                )
                return
            }
        }

        AiBridgeTrace.event(
            "source_catalog_v8_secondary_skipped",
            primary.detail.name,
            AiBridgeTrace.fields(
                "reason" to "similar_or_insufficient_samples",
                "trigger" to reason,
                "source" to sourceLabel(primary.book),
                "anchor" to anchor,
                "candidates" to candidates.size
            )
        )
    }

    private suspend fun fetchV8ProbeContentsWithRetry(
        chapters: List<SourceChapter>,
        resolved: ResolvedSourceBook,
        fingerprint: BookContentFingerprint?,
        concurrency: Int,
        purpose: String = "v8"
    ): Map<Int, V8ProbeContent> {
        if (chapters.isEmpty()) return emptyMap()
        val effectiveConcurrency = concurrency.coerceAtLeast(1)
        val results = LinkedHashMap<Int, V8ProbeContent>(chapters.size)
        val failedChapters = ArrayList<SourceChapter>()
        if (chapters.size == 1 || effectiveConcurrency == 1) {
            for (chapter in chapters) {
                coroutineContext.ensureActive()
                val probe = loadSharedV8ProbeContentWithTimeout(
                    chapter = chapter,
                    resolved = resolved,
                    fingerprint = fingerprint,
                    purpose = purpose
                )
                results[chapter.index] = probe
                if (probe.fetchFailed) {
                    failedChapters.add(chapter)
                }
            }
        } else {
            val outcomes = coroutineScope {
                val prefetchSemaphore = Semaphore(effectiveConcurrency)
                chapters.map { chapter ->
                    async {
                        prefetchSemaphore.withPermit {
                            chapter to loadSharedV8ProbeContentWithTimeout(
                                chapter = chapter,
                                resolved = resolved,
                                fingerprint = fingerprint,
                                purpose = purpose
                            )
                        }
                    }
                }.awaitAll()
            }
            for ((chapter, probe) in outcomes) {
                results[chapter.index] = probe
                if (probe.fetchFailed) {
                    failedChapters.add(chapter)
                }
            }
        }
        if (failedChapters.isNotEmpty()) {
            for (chapter in failedChapters) {
                if (!coroutineContext.isActive) {
                    coroutineContext.ensureActive()
                }
                val retryProbe = loadSharedV8ProbeContentWithTimeout(
                    chapter = chapter,
                    resolved = resolved,
                    fingerprint = fingerprint,
                    purpose = purpose
                )
                results[chapter.index] = retryProbe
            }
        }
        return results
    }

    private fun buildDuplicateChapterMark(
        chapterIndex: Int,
        chapterTitle: String,
        earlierChapterIndex: Int,
        existingQualityType: V8ChapterQualityType? = null
    ): V8ChapterMarkResult {
        return V8ChapterMarkResult(
            chapterIndex = chapterIndex,
            chapterTitle = chapterTitle,
            state = V8ChapterMarkState.WRONG,
            confidence = 0.95,
            qualityType = existingQualityType,
            suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
            action = V8CleanAction.MARK_ONLY,
            reasons = listOf(
                "v8 status=${V8PsbmtStatus.WRONG_CONFIRMED} type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT} offset=null",
                "v8 duplicateChapterOf=$earlierChapterIndex",
                "v8 dualStrongWrong=true"
            )
        )
    }

    private suspend fun auditSkippedCatalogChapters(
        resolved: ResolvedSourceBook,
        sourceKey: String,
        rawCatalogSize: Int,
        firstEligibleRawPos: Int?,
        skippedCatalogChapters: List<SkippedCatalogChapter>,
        extrapolatedMarks: List<V8ChapterMarkResult>,
        firstBadIndex: Int?,
        contextInputs: List<V8ChapterInput>,
        contextIndexes: Set<Int>,
        v8Fingerprint: BookContentFingerprint?,
        prefetchConcurrency: Int,
        diagnosticSink: V8DiagnosticSink
    ): List<V8ChapterMarkResult> {
        if (skippedCatalogChapters.isEmpty()) return emptyList()
        val existingMarkIndexes = extrapolatedMarks.mapTo(HashSet(extrapolatedMarks.size)) { it.chapterIndex }
        val badMarks = extrapolatedMarks.filter { it.state.isBadForTail }
        val sortedBoundaryMarks = extrapolatedMarks
            .filter { it.state.isBadForTail || it.state == V8ChapterMarkState.NORMAL }
            .sortedBy { it.chapterIndex }
        val tailWindowStart = (rawCatalogSize - V8_SKIPPED_AUDIT_TAIL_WINDOW).coerceAtLeast(0)

        data class AuditCandidate(
            val skipped: SkippedCatalogChapter,
            val insideOrAdjacentToWrongRun: Boolean,
            val nearAnyBadOrFlanked: Boolean,
            val inTailWindow: Boolean
        )

        val candidates = skippedCatalogChapters.mapNotNull { skipped ->
            val chIndex = skipped.chapter.index
            if (chIndex in existingMarkIndexes) return@mapNotNull null
            if (firstEligibleRawPos != null && skipped.rawPosition < firstEligibleRawPos) {
                return@mapNotNull null
            }
            val nearFirstBad = firstBadIndex != null && chIndex >= firstBadIndex - 2
            val nearAnyBad = badMarks.any { mark -> abs(chIndex - mark.chapterIndex) <= 2 }
            val leftMark = sortedBoundaryMarks.lastOrNull { mark -> mark.chapterIndex < chIndex }
            val rightMark = sortedBoundaryMarks.firstOrNull { mark -> mark.chapterIndex > chIndex }
            val flankedByBad = leftMark != null &&
                rightMark != null &&
                leftMark.state.isBadForTail &&
                rightMark.state.isBadForTail
            val insideOrAdjacent = nearFirstBad || nearAnyBad || flankedByBad
            val inTailWindow = skipped.rawPosition >= tailWindowStart
            if (!insideOrAdjacent && !inTailWindow) return@mapNotNull null
            AuditCandidate(
                skipped = skipped,
                insideOrAdjacentToWrongRun = insideOrAdjacent,
                nearAnyBadOrFlanked = nearAnyBad || flankedByBad,
                inTailWindow = inTailWindow
            )
        }.sortedWith(
            compareBy<AuditCandidate> { candidate ->
                when {
                    candidate.inTailWindow && candidate.nearAnyBadOrFlanked -> 0
                    candidate.inTailWindow -> 1
                    candidate.nearAnyBadOrFlanked -> 2
                    else -> 3
                }
            }.thenBy { candidate ->
                if (firstBadIndex != null) abs(candidate.skipped.chapter.index - firstBadIndex) else 0
            }.thenByDescending { candidate ->
                candidate.skipped.rawPosition
            }
        ).take(V8_SKIPPED_AUDIT_MAX_CANDIDATES)
            .sortedBy { candidate -> candidate.skipped.rawPosition }

        if (candidates.isEmpty()) return emptyList()
        val probesByIndex = fetchV8ProbeContentsWithRetry(
            chapters = candidates.map { candidate -> candidate.skipped.chapter },
            resolved = resolved,
            fingerprint = v8Fingerprint,
            concurrency = prefetchConcurrency,
            purpose = "v8_skipped_audit"
        )
        val qualityGate = V8ChapterQualityGate()
        val auditedMarks = ArrayList<V8ChapterMarkResult>(candidates.size)
        val usableCandidates = ArrayList<Pair<AuditCandidate, V8ChapterInput>>()
        for (candidate in candidates) {
            val chapter = candidate.skipped.chapter
            val probe = probesByIndex[chapter.index] ?: continue
            if (probe.fetchFailed || probe.rawContent.isBlank()) continue
            val input = V8ChapterInput(
                index = chapter.index,
                title = chapter.name,
                content = probe.rawContent,
                contentQualitySignal = probe.qualitySignal
            )
            val quality = qualityGate.inspect(input)
            when {
                quality.type == V8ChapterQualityType.NON_STORY -> {
                    auditedMarks.add(
                        V8ChapterMarkResult(
                            chapterIndex = chapter.index,
                            chapterTitle = chapter.name,
                            state = V8ChapterMarkState.NON_STORY,
                            confidence = quality.confidence,
                            qualityType = quality.type,
                            suggestionState = V8NovelStateOutputType.NON_STORY,
                            action = V8CleanAction.MARK_ONLY,
                            reasons = (quality.reasons + "v8 skipped-title-audit=NON_STORY").distinct().take(12)
                        )
                    )
                }
                quality.type == V8ChapterQualityType.BAD_EXTRACTION && candidate.insideOrAdjacentToWrongRun -> {
                    auditedMarks.add(
                        V8ChapterMarkResult(
                            chapterIndex = chapter.index,
                            chapterTitle = chapter.name,
                            state = V8ChapterMarkState.BAD_EXTRACTION,
                            confidence = quality.confidence,
                            qualityType = quality.type,
                            suggestionState = V8NovelStateOutputType.BAD_EXTRACTION,
                            action = V8CleanAction.MARK_ONLY,
                            reasons = (quality.reasons + "v8 skipped-title-audit=BAD_EXTRACTION").distinct().take(12)
                        )
                    )
                }
                quality.usableForStory -> {
                    usableCandidates.add(candidate to input)
                }
                else -> {
                    auditedMarks.add(
                        V8ChapterMarkResult(
                            chapterIndex = chapter.index,
                            chapterTitle = chapter.name,
                            state = V8ChapterMarkState.NON_STORY,
                            confidence = quality.confidence,
                            qualityType = V8ChapterQualityType.NON_STORY,
                            suggestionState = V8NovelStateOutputType.NON_STORY,
                            action = V8CleanAction.MARK_ONLY,
                            reasons = (quality.reasons + "v8 skipped-title-audit=NON_STORY").distinct().take(12)
                        )
                    )
                }
            }
        }
        if (usableCandidates.isNotEmpty()) {
            val usableInputs = usableCandidates.map { (_, input) -> input }
            val usableIndexes = usableInputs.mapTo(LinkedHashSet()) { input -> input.index }
            val runResult = v9InferenceGate.withPermit(
                highPriority = isActiveReadingBook(resolved, sourceBookKey(resolved.book))
            ) {
                v8Validator(
                    V8SourceRunRequest(
                        title = resolved.detail.name,
                        author = resolved.detail.author,
                        sourceKey = sourceKey,
                        chapters = (contextInputs + usableInputs).distinctBy { it.index }.sortedBy { it.index },
                        markableChapterIndexes = usableIndexes,
                        contextChapterIndexes = contextIndexes,
                        diagnosticSink = diagnosticSink,
                        memorySourceKey = v9MemorySourceKey(resolved.book)
                    )
                )
            }
            val resultByIndex = runResult.marks.associateBy { mark -> mark.chapterIndex }
            for ((candidate, input) in usableCandidates) {
                val mark = resultByIndex[input.index]
                val hasFragmentSoup = mark?.reasons?.any { r ->
                    r.trim() == "v8 fragmentSoup=true"
                } == true
                val hasDualStrongWrong = mark?.reasons?.any { r ->
                    r.trim() == "v8 dualStrongWrong=true"
                } == true
                val acceptWrong = mark != null &&
                    mark.state == V8ChapterMarkState.WRONG &&
                    if (candidate.insideOrAdjacentToWrongRun) {
                        hasFragmentSoup || hasDualStrongWrong
                    } else {
                        hasFragmentSoup
                    }
                if (acceptWrong) {
                    auditedMarks.add(mark!!)
                } else {
                    auditedMarks.add(
                        V8ChapterMarkResult(
                            chapterIndex = input.index,
                            chapterTitle = input.title,
                            state = V8ChapterMarkState.NON_STORY,
                            confidence = 0.88,
                            qualityType = V8ChapterQualityType.NON_STORY,
                            suggestionState = V8NovelStateOutputType.NON_STORY,
                            action = V8CleanAction.MARK_ONLY,
                            reasons = listOf("v8 skipped-title-audit=NON_STORY")
                        )
                    )
                }
            }
        }
        if (auditedMarks.isNotEmpty()) {
            AiBridgeTrace.event(
                "source_catalog_v8_skipped_title_audit",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceKey,
                    "candidates" to candidates.size,
                    "audited" to auditedMarks.size,
                    "wrong" to auditedMarks.count { it.state.isBadForTail },
                    "nonStory" to auditedMarks.count { it.state == V8ChapterMarkState.NON_STORY }
                )
            )
        }
        return auditedMarks
    }

    internal fun sharedProbeCacheHits(): Long = v8SharedProbeCacheHits.get()

    internal fun sharedProbeCoalescedHits(): Long = v8SharedProbeCoalescedHits.get()

    internal fun clearSharedProbeCacheForTest() {
        synchronized(v8SharedProbeLock) {
            v8SharedProbeCache.clear()
            v8SharedProbeChars = 0
        }
        v8InFlightProbes.clear()
        v8SharedProbeCacheHits.set(0L)
        v8SharedProbeCoalescedHits.set(0L)
    }

    private suspend fun loadSharedV8ProbeContentWithTimeout(
        chapter: SourceChapter,
        resolved: ResolvedSourceBook,
        fingerprint: BookContentFingerprint?,
        timeoutMs: Long = V8_VALIDATION_CONTENT_TIMEOUT_MS,
        purpose: String = "v8"
    ): V8ProbeContent {
        val cacheKey = listOf(
            sourceBookKey(resolved.book),
            chapter.index.toString(),
            chapter.chapterUrl
        ).joinToString("\n")
        val now = System.currentTimeMillis()
        synchronized(v8SharedProbeLock) {
            val cached = v8SharedProbeCache[cacheKey]
            if (cached != null) {
                if (now - cached.cachedAtMs <= V8_PROBE_CACHE_TTL_MS) {
                    v8SharedProbeCacheHits.incrementAndGet()
                    return cached.probe
                }
                v8SharedProbeCache.remove(cacheKey)
                v8SharedProbeChars = (v8SharedProbeChars - cached.probe.estimatedChars()).coerceAtLeast(0)
            }
        }
        var ownerDeferred: CompletableDeferred<V8ProbeContent>? = null
        val existing = v8InFlightProbes[cacheKey]
        val activeDeferred = if (existing != null) {
            v8SharedProbeCoalescedHits.incrementAndGet()
            existing
        } else {
            val created = CompletableDeferred<V8ProbeContent>()
            val racer = v8InFlightProbes.putIfAbsent(cacheKey, created)
            if (racer != null) {
                v8SharedProbeCoalescedHits.incrementAndGet()
                racer
            } else {
                ownerDeferred = created
                created
            }
        }
        if (ownerDeferred == null) {
            return try {
                activeDeferred.await()
            } catch (t: Throwable) {
                coroutineContext.ensureActive()
                loadV8ProbeContentWithTimeout(chapter, resolved, fingerprint, timeoutMs, purpose)
            }
        }
        return try {
            val probe = loadV8ProbeContentWithTimeout(chapter, resolved, fingerprint, timeoutMs, purpose)
            if (!probe.fetchFailed && (probe.rawContent.isNotEmpty() || !probe.readableCleanedContent.isNullOrEmpty())) {
                val entry = V8CachedProbeEntry(probe = probe, cachedAtMs = System.currentTimeMillis())
                synchronized(v8SharedProbeLock) {
                    val previous = v8SharedProbeCache.put(cacheKey, entry)
                    if (previous != null) {
                        v8SharedProbeChars = (v8SharedProbeChars - previous.probe.estimatedChars()).coerceAtLeast(0)
                    }
                    v8SharedProbeChars += probe.estimatedChars()
                    val iter = v8SharedProbeCache.entries.iterator()
                    while (iter.hasNext() &&
                        (v8SharedProbeCache.size > V8_PROBE_CACHE_MAX_ENTRIES ||
                            v8SharedProbeChars > V8_PROBE_CACHE_MAX_CHARS)
                    ) {
                        val evicted = iter.next().value
                        iter.remove()
                        v8SharedProbeChars = (v8SharedProbeChars - evicted.probe.estimatedChars()).coerceAtLeast(0)
                    }
                }
            }
            ownerDeferred.complete(probe)
            probe
        } catch (t: Throwable) {
            ownerDeferred.completeExceptionally(t)
            throw t
        } finally {
            v8InFlightProbes.remove(cacheKey, ownerDeferred)
        }
    }

    private suspend fun loadV8ProbeContentWithTimeout(
        chapter: SourceChapter,
        resolved: ResolvedSourceBook,
        fingerprint: BookContentFingerprint?,
        timeoutMs: Long = V8_VALIDATION_CONTENT_TIMEOUT_MS,
        purpose: String = "v8"
    ): V8ProbeContent {
        val startedAt = System.currentTimeMillis()
        val content = loadCleanContentWithTimeout(chapter, timeoutMs, fingerprint, purpose)
        AiBridgeTrace.event(
            "source_catalog_v8_probe_fetched",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "source" to sourceLabel(resolved.book),
                "chapter" to chapter.name,
                "index" to chapter.index,
                "ok" to (content != null),
                "rawLength" to (content?.rawContent?.length ?: 0),
                "cleanedLength" to (content?.report?.cleanedLength ?: 0),
                "score" to (content?.report?.qualityScore ?: 0),
                "coherence" to (content?.report?.coherenceScore ?: 0),
                "warnings" to content?.report?.warnings?.joinToString(",").orEmpty(),
                "fingerprint" to (fingerprint != null),
                "durationMs" to (System.currentTimeMillis() - startedAt)
            )
        )
        if (content == null) {
            Log.w(
                TAG,
                "operation=sourceV8ProbeFetchFailed provider=$providerName title=${resolved.detail.name} " +
                    "source=${sourceLabel(resolved.book)} chapter=${chapter.name} index=${chapter.index} " +
                    "durationMs=${System.currentTimeMillis() - startedAt}"
            )
            AiBridgeTrace.event(
                "source_catalog_v8_probe_fetch_failed",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceLabel(resolved.book),
                    "chapter" to chapter.name,
                    "index" to chapter.index,
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
        }
        return V8ProbeContent(
            rawContent = content?.rawContent.orEmpty(),
            qualitySignal = content?.report?.let { report ->
                V8ContentQualitySignal(
                    qualityScore = report.qualityScore,
                    coherenceScore = report.coherenceScore,
                    cleanedLength = report.cleanedLength,
                    warnings = report.warnings
                )
            },
            readableCleanedContent = content?.takeIf { isReadableContent(it) }?.cleanedContent,
            fetchFailed = (content == null)
        )
    }

    private suspend fun resolveLazyCrossSourceAlternates(
        resolved: ResolvedSourceBook,
        primarySourceKey: String,
        primaryHost: String,
        primarySourceName: String
    ): List<ResolvedSourceBook> {
        val providedBooks = if (v8CrossSourceAltBookProvider != null) {
            try {
                v8CrossSourceAltBookProvider.invoke(
                    resolved.detail.name,
                    resolved.detail.author,
                    resolved.book.source
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                emptyList()
            }
        } else {
            val targetTitleKey = searchRanker.canonicalTitleKey(resolved.book)
            val seenSearchHosts = HashSet<String>()
            val seenSearchStems = HashSet<String>()
            val seenSearchBrands = HashSet<String>()
            val candidateSources = sourceProvider()
                .asSequence()
                .filter { src ->
                    src.enabled &&
                        src.sourceType == BookSourceType.TEXT &&
                        !src.searchUrl.isNullOrBlank() &&
                        !V8CrossSourceVerifier.areLikelyMirrorSources(
                            primaryHost = primaryHost,
                            altHost = src.sourceUrl,
                            primarySourceName = primarySourceName,
                            altSourceName = src.sourceName
                        )
                }
                .filter { src ->
                    val host = V8CrossSourceVerifier.normalizeHost(src.sourceUrl)
                    val stem = V8CrossSourceVerifier.hostCoreStem(src.sourceUrl)
                    val brand = V8CrossSourceVerifier.sourceBrandStem(src.sourceName)
                    host.isNotBlank() &&
                        seenSearchHosts.add(host) &&
                        (stem.length < 4 || seenSearchStems.add(stem)) &&
                        (brand.length < 2 || seenSearchBrands.add(brand))
                }
                .take(V8_CROSS_SOURCE_ALT_SEARCH_SOURCES)
                .toList()
            if (candidateSources.isEmpty()) {
                emptyList()
            } else {
                try {
                    withTimeoutOrNull(V8_CROSS_SOURCE_ALT_SEARCH_TIMEOUT_MS) {
                        coroutineScope {
                            candidateSources.map { src ->
                                async(SourceNetworkDispatchers.background) {
                                    when (
                                        val res = searchEngine.search(
                                            sources = listOf(src),
                                            keyword = resolved.detail.name,
                                            maxSources = 1,
                                            maxResultsPerSource = MAX_RESULTS_PER_SOURCE
                                        )
                                    ) {
                                        is EngineResult.Success -> res.value.books.filter { hit ->
                                            targetTitleKey.isNotBlank() &&
                                                searchRanker.canonicalTitleKey(hit) == targetTitleKey
                                        }
                                        is EngineResult.Failure -> emptyList()
                                    }
                                }
                            }.awaitAll().flatten()
                        }
                    }.orEmpty()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        }
        if (providedBooks.isEmpty()) return emptyList()

        val seenHosts = HashSet<String>()
        val seenStems = HashSet<String>()
        val seenBrands = HashSet<String>()
        val pickedBooks = providedBooks
            .asSequence()
            .filter { book -> sourceBookKey(book) != primarySourceKey }
            .filter { book ->
                !V8CrossSourceVerifier.areLikelyMirrorSources(
                    primaryHost = primaryHost,
                    altHost = book.source.sourceUrl,
                    primarySourceName = primarySourceName,
                    altSourceName = book.source.sourceName
                )
            }
            .filter { book ->
                val host = V8CrossSourceVerifier.normalizeHost(book.source.sourceUrl)
                val stem = V8CrossSourceVerifier.hostCoreStem(book.source.sourceUrl)
                val brand = V8CrossSourceVerifier.sourceBrandStem(book.source.sourceName)
                host.isNotBlank() &&
                    seenHosts.add(host) &&
                    (stem.length < 4 || seenStems.add(stem)) &&
                    (brand.length < 2 || seenBrands.add(brand))
            }
            .take(V8_CROSS_SOURCE_ALT_RESOLVE_MAX)
            .toList()
        if (pickedBooks.isEmpty()) return emptyList()

        return try {
            coroutineScope {
                pickedBooks.map { altBook ->
                    async {
                        try {
                            loadReadableBookWithTimeout(
                                altBook,
                                detailProbeEngine,
                                V8_CROSS_SOURCE_ALT_RESOLVE_TIMEOUT_MS
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private suspend fun applyCrossSourceVerificationIfNeeded(
        waterfall: BookContentWaterfall,
        resolved: ResolvedSourceBook,
        reason: String,
        stabilizedMarks: List<V8ChapterMarkResult>,
        firstBadIndex: Int?,
        contextIndexes: Set<Int>,
        cachedInputs: List<V8ChapterInput>,
        cachedRawByIndex: Map<Int, V8ProbeContent>,
        sourceChapters: List<SourceChapter>,
        fetchPrimaryRaw: suspend (Int) -> String
    ): List<V8ChapterMarkResult> {
        if (stabilizedMarks.isEmpty()) return stabilizedMarks

        fun isSuspectMark(mark: V8ChapterMarkResult): Boolean {
            return mark.state == V8ChapterMarkState.INCONCLUSIVE &&
                (mark.suggestionState == V8NovelStateOutputType.UNCERTAIN ||
                    mark.reasons.any { r -> r.contains("SUSPECT_RECHECK_REQUIRED") })
        }

        if (stabilizedMarks.none { it.state == V8ChapterMarkState.WRONG || isSuspectMark(it) }) {
            return stabilizedMarks
        }

        val badMarkedIndexes = stabilizedMarks
            .filter { it.state.isBadForTail }
            .mapTo(HashSet()) { it.chapterIndex }
        val contextTexts = contextIndexes
            .filterNot { it in badMarkedIndexes }
            .sorted()
            .mapNotNull { idx ->
                cachedInputs.firstOrNull { it.index == idx }?.content
                    ?: cachedRawByIndex[idx]?.rawContent
            }
            .filter { text -> text.length >= 300 }
        val bookCastProfile = if (contextTexts.size >= 2) {
            V8BookCastProfile.build(contextTexts, resolved.detail.name).takeIf { it.reliable }
        } else {
            null
        }
        val bookSalientProfile = if (contextTexts.size >= 2) {
            V8SalientNgramProfile.build(contextTexts).takeIf { it.reliable }
        } else {
            null
        }
        val sortedContextLengths = contextTexts.map { text ->
            V8CrossSourceVerifier.cleanedLength(text)
        }.sorted()
        val peerMedianLength = if (sortedContextLengths.size >= 4) {
            sortedContextLengths[sortedContextLengths.size / 2]
        } else {
            null
        }

        fun rawTextForIndex(idx: Int): String? {
            return cachedInputs.firstOrNull { it.index == idx }?.content?.takeIf { it.isNotBlank() }
                ?: cachedRawByIndex[idx]?.rawContent?.takeIf { it.isNotBlank() }
        }

        fun isDuplicateChapterMark(mark: V8ChapterMarkResult): Boolean {
            return mark.reasons.any { reason ->
                reason.contains("duplicateChapterOf=") || reason.contains("duplicateSuffixOf=")
            }
        }

        fun isCoherentNonSoupWrong(mark: V8ChapterMarkResult): Boolean {
            if (mark.state != V8ChapterMarkState.WRONG || isDuplicateChapterMark(mark)) return false
            val raw = rawTextForIndex(mark.chapterIndex) ?: return false
            return V8CrossSourceVerifier.isCoherentFullStoryForCrossSource(
                chapterTitle = mark.chapterTitle,
                rawContent = raw,
                reasons = mark.reasons,
                bookCastProfile = bookCastProfile,
                peerMedianLength = peerMedianLength
            )
        }

        fun isBorderlineMark(mark: V8ChapterMarkResult): Boolean {
            if (isDuplicateChapterMark(mark)) return false
            if (isSuspectMark(mark)) {
                val raw = rawTextForIndex(mark.chapterIndex)
                if (raw != null && V8CrossSourceVerifier.cleanedLength(raw, mark.chapterTitle) < V8CrossSourceVerifier.MIN_PRIMARY_CLEANED_CHARS) {
                    return false
                }
                return true
            }
            if (mark.state == V8ChapterMarkState.WRONG && firstBadIndex != null) {
                val nearBoundary = abs(mark.chapterIndex - firstBadIndex) <= V8_CROSS_SOURCE_BOUNDARY_RADIUS
                if (nearBoundary && (mark.confidence < V8_CROSS_SOURCE_BORDERLINE_CONFIDENCE || firstBadIndex <= 3)) {
                    return true
                }
            }
            return false
        }

        val borderlineTargets = stabilizedMarks
            .filter(::isBorderlineMark)
            .sortedWith(
                compareBy<V8ChapterMarkResult> { mark ->
                    when {
                        firstBadIndex != null && mark.chapterIndex == firstBadIndex -> 0
                        isSuspectMark(mark) -> 1
                        else -> 2
                    }
                }.thenBy { mark -> mark.chapterIndex }
            )
            .take(V8_CROSS_SOURCE_MAX_BORDERLINE_CHAPTERS)

        val coherentNonSoupWrong = stabilizedMarks
            .filter(::isCoherentNonSoupWrong)
            .sortedBy { it.chapterIndex }
        val coherentNonSoupWrongSet = coherentNonSoupWrong.mapTo(HashSet()) { it.chapterIndex }

        val nonSoupClusters = ArrayList<List<V8ChapterMarkResult>>()
        if (coherentNonSoupWrong.isNotEmpty()) {
            var currentCluster = ArrayList<V8ChapterMarkResult>()
            coherentNonSoupWrong.forEach { mark ->
                if (currentCluster.isEmpty() ||
                    mark.chapterIndex - currentCluster.last().chapterIndex <= V8_CROSS_SOURCE_CLUSTER_GAP_CHAPTERS
                ) {
                    currentCluster.add(mark)
                } else {
                    nonSoupClusters.add(currentCluster)
                    currentCluster = ArrayList<V8ChapterMarkResult>().apply { add(mark) }
                }
            }
            if (currentCluster.isNotEmpty()) {
                nonSoupClusters.add(currentCluster)
            }
        }

        val nonSoupAnchorTargets = if (coherentNonSoupWrong.size <= V8_CROSS_SOURCE_MAX_NON_SOUP_CLUSTER_PROBES) {
            coherentNonSoupWrong
        } else {
            val quotaByCluster = IntArray(nonSoupClusters.size)
            var remainingBudget = V8_CROSS_SOURCE_MAX_NON_SOUP_CLUSTER_PROBES
            val multiClusters = nonSoupClusters.indices
                .filter { nonSoupClusters[it].size > 1 }
                .sortedByDescending { nonSoupClusters[it].size }
            if (multiClusters.isNotEmpty()) {
                val primaryClusterIdx = multiClusters.first()
                val singleReserve = minOf(nonSoupClusters[primaryClusterIdx].size, V8_CROSS_SOURCE_CLUSTER_MIN_ANCHORS_FOR_PROPAGATION)
                for (idx in nonSoupClusters.indices) {
                    if (nonSoupClusters[idx].size == 1 && remainingBudget > singleReserve) {
                        quotaByCluster[idx] = 1
                        remainingBudget -= 1
                    }
                }
                val activeMulti = multiClusters.filter { nonSoupClusters[it].size > quotaByCluster[it] }
                var pass = 0
                while (remainingBudget > 0 && pass < 20) {
                    var allocatedAny = false
                    for (cIdx in activeMulti) {
                        if (remainingBudget <= 0) break
                        val minWanted = if (quotaByCluster[cIdx] == 0) {
                            minOf(nonSoupClusters[cIdx].size, V8_CROSS_SOURCE_CLUSTER_MIN_ANCHORS_FOR_PROPAGATION)
                        } else {
                            quotaByCluster[cIdx] + 1
                        }
                        if (quotaByCluster[cIdx] == 0 && remainingBudget >= minWanted) {
                            quotaByCluster[cIdx] = minWanted
                            remainingBudget -= minWanted
                            allocatedAny = true
                        } else if (quotaByCluster[cIdx] in 1 until nonSoupClusters[cIdx].size) {
                            quotaByCluster[cIdx] += 1
                            remainingBudget -= 1
                            allocatedAny = true
                        }
                    }
                    if (!allocatedAny) break
                    pass += 1
                }
            } else {
                for (i in 0 until minOf(remainingBudget, nonSoupClusters.size)) {
                    quotaByCluster[i] = 1
                }
            }
            buildList {
                nonSoupClusters.forEachIndexed { cIdx, cluster ->
                    val quota = quotaByCluster[cIdx]
                    when {
                        quota <= 0 -> Unit
                        quota >= cluster.size -> addAll(cluster)
                        quota == 1 -> add(cluster.first())
                        else -> {
                            val lastIdx = cluster.lastIndex
                            val chosen = (0 until quota)
                                .map { step -> ((lastIdx.toLong() * step) / (quota - 1)).toInt() }
                                .distinct()
                            chosen.forEach { pos -> add(cluster[pos]) }
                        }
                    }
                }
            }
        }

        val probeTargets = (borderlineTargets + nonSoupAnchorTargets).distinctBy { it.chapterIndex }
        if (probeTargets.isEmpty()) return stabilizedMarks

        val primaryChapterUrlSet = sourceChapters
            .mapTo(HashSet(sourceChapters.size)) { it.chapterUrl.substringBefore('#').trim().trimEnd('/') }
        val primaryChapterHost = sourceChapters
            .firstNotNullOfOrNull { V8CrossSourceVerifier.normalizeHost(it.chapterUrl).takeIf(String::isNotBlank) }
        val primarySourceKey = sourceBookKey(resolved.book)
        val primaryHost = V8CrossSourceVerifier.normalizeHost(resolved.book.source.sourceUrl)
        val primarySourceName = resolved.book.source.sourceName
        val alternateBooks = collectCrossSourceAlternateBooks(
            waterfall = waterfall,
            resolved = resolved,
            primarySourceKey = primarySourceKey,
            primaryHost = primaryHost,
            primarySourceName = primarySourceName
        )
        if (alternateBooks.isEmpty()) return stabilizedMarks

        data class AltChapterIndex(
            val alt: ResolvedSourceBook,
            val altHost: String,
            val altChapterHost: String,
            val altSize: Int,
            val bySubtitle: Map<String, List<SourceChapter>>,
            val byOrdinal: Map<Int, List<SourceChapter>>,
            val byIndex: Map<Int, SourceChapter>
        )

        val primarySize = maxOf(1, sourceChapters.size)
        val seenAltChapterHosts = HashSet<String>()
        val altChapterLookups = alternateBooks.mapNotNull { alt ->
            val altUrl = alt.book.source.sourceUrl
            val flattened = alt.catalog.chapters.flatMap { canonical ->
                val matching = canonical.sourceChapters.filter { it.source.sourceUrl == altUrl }
                val picks = if (matching.isNotEmpty()) matching else canonical.sourceChapters
                picks.map { src -> canonical to src }
            }
            val altFirstChapterHost = flattened
                .firstNotNullOfOrNull { (_, src) ->
                    V8CrossSourceVerifier.normalizeHost(src.chapterUrl).takeIf(String::isNotBlank)
                }
                .orEmpty()
            if (primaryChapterHost != null && altFirstChapterHost.isNotBlank() &&
                V8CrossSourceVerifier.areLikelyMirrorSources(
                    primaryHost = primaryChapterHost,
                    altHost = altFirstChapterHost,
                    primarySourceName = primarySourceName,
                    altSourceName = alt.book.source.sourceName
                )
            ) {
                return@mapNotNull null
            }
            val normalizedAltChapKey = altFirstChapterHost.takeIf { it.isNotBlank() }
                ?.let { V8CrossSourceVerifier.hostCoreStem(it).takeIf { st -> st.length >= 4 } ?: it }
            if (normalizedAltChapKey != null && !seenAltChapterHosts.add(normalizedAltChapKey)) {
                return@mapNotNull null
            }
            val bySubtitle = LinkedHashMap<String, MutableList<SourceChapter>>(flattened.size)
            val byOrdinal = LinkedHashMap<Int, MutableList<SourceChapter>>(flattened.size)
            val byIndex = LinkedHashMap<Int, SourceChapter>(flattened.size)
            val seenChapterUrls = HashSet<String>(flattened.size)
            var altCount = 0
            flattened.forEach { (_, src) ->
                if (!seenChapterUrls.add("${src.index}\u0000${src.chapterUrl}")) return@forEach
                altCount += 1
                val norm = chapterNormalizer.normalize(src.name)
                norm.ordinal?.let { ord ->
                    byOrdinal.getOrPut(ord) { ArrayList(2) }.add(src)
                }
                val subKey = V8CrossSourceVerifier.extractSubtitleKey(src.name)
                if (subKey.length >= 2) {
                    bySubtitle.getOrPut(subKey) { ArrayList(2) }.add(src)
                }
                byIndex.putIfAbsent(src.index, src)
            }
            AltChapterIndex(
                alt = alt,
                altHost = V8CrossSourceVerifier.normalizeHost(alt.book.source.sourceUrl),
                altChapterHost = altFirstChapterHost.ifBlank { V8CrossSourceVerifier.normalizeHost(alt.book.source.sourceUrl) },
                altSize = maxOf(1, altCount),
                bySubtitle = bySubtitle,
                byOrdinal = byOrdinal,
                byIndex = byIndex
            )
        }
        if (altChapterLookups.isEmpty()) return stabilizedMarks
        val updatesByIndex = LinkedHashMap<Int, V8ChapterMarkResult>()
        val markStateByIndex = stabilizedMarks.associate { it.chapterIndex to it.state }
        val probedVerdicts = LinkedHashMap<Int, Pair<V8CrossSourceVerdictResult, String>>()
        val sourceKey = sourceLabel(resolved.book)
        val memorySourceKey = v9MemorySourceKey(resolved.book)
        val hasV9Analyzer = isV9AnalyzerAvailable()
        val v9BookSnapshot = if (hasV9Analyzer) {
            runCatching {
                resolvedV9MemoryStore()?.load(
                    V9CognitiveChapterValidator.buildBookMemoryKey(
                        sourceKey = memorySourceKey,
                        title = resolved.detail.name,
                        author = resolved.detail.author
                    )
                )
            }.getOrNull()
        } else {
            null
        }

        fun pickClosestByRelativePosition(
            candidates: List<SourceChapter>,
            targetIndex: Int,
            altSize: Int
        ): SourceChapter {
            if (candidates.size == 1) return candidates.first()
            val targetRel = targetIndex.toDouble() / primarySize.toDouble()
            return candidates.minBy { cand ->
                abs((cand.index.toDouble() / altSize.toDouble()) - targetRel)
            }
        }

        data class ProbeOutcome(
            val targetMark: V8ChapterMarkResult,
            val effectiveVerdict: V8CrossSourceVerdictResult,
            val allowGenuineRescue: Boolean,
            val allowWrongUpgrade: Boolean,
            val primaryRaw: String
        )

        val probeOutcomes = coroutineScope {
            val probeSemaphore = Semaphore(V8_CROSS_SOURCE_PROBE_CONCURRENCY)
            probeTargets.map { targetMark ->
                async {
                    probeSemaphore.withPermit {
                        val targetNorm = chapterNormalizer.normalize(targetMark.chapterTitle)
                        val targetSub = V8CrossSourceVerifier.extractSubtitleKey(targetMark.chapterTitle)
                        val targetRel = targetMark.chapterIndex.toDouble() / primarySize.toDouble()
                        val seenPerTargetChHosts = HashSet<String>()
                        val seenPerTargetChStems = HashSet<String>()
                        val matchedAlts = altChapterLookups
                            .asSequence()
                            .mapNotNull { lookup ->
                                val subtitleMatches = if (targetSub.length >= 2) lookup.bySubtitle[targetSub].orEmpty() else emptyList()
                                val matchPair = when {
                                    subtitleMatches.isNotEmpty() -> {
                                        pickClosestByRelativePosition(subtitleMatches, targetMark.chapterIndex, lookup.altSize) to true
                                    }
                                    targetNorm.ordinal != null && !lookup.byOrdinal[targetNorm.ordinal].isNullOrEmpty() -> {
                                        val ordMatches = lookup.byOrdinal.getValue(targetNorm.ordinal!!)
                                        val sameSub = if (targetSub.length >= 2) {
                                            ordMatches.filter { src ->
                                                val altSub = V8CrossSourceVerifier.extractSubtitleKey(src.name)
                                                altSub.length >= 2 && (altSub == targetSub || altSub.contains(targetSub) || targetSub.contains(altSub))
                                            }
                                        } else {
                                            emptyList()
                                        }
                                        if (sameSub.isNotEmpty()) {
                                            pickClosestByRelativePosition(sameSub, targetMark.chapterIndex, lookup.altSize) to true
                                        } else {
                                            val cand = pickClosestByRelativePosition(ordMatches, targetMark.chapterIndex, lookup.altSize)
                                            val altSub = V8CrossSourceVerifier.extractSubtitleKey(cand.name)
                                            val relDiff = abs((cand.index.toDouble() / lookup.altSize.toDouble()) - targetRel)
                                            val subtitlesConflict = targetSub.length >= 2 &&
                                                altSub.length >= 2 &&
                                                altSub != targetSub &&
                                                !altSub.contains(targetSub) &&
                                                !targetSub.contains(altSub)
                                            val aligned = if (ordMatches.size == 1) {
                                                !subtitlesConflict || relDiff <= 0.12
                                            } else {
                                                !subtitlesConflict && relDiff <= 0.08
                                            }
                                            cand to aligned
                                        }
                                    }
                                    else -> {
                                        val rawMatch = lookup.byIndex[targetMark.chapterIndex]
                                            ?: (
                                                if (hasV9Analyzer) {
                                                    ((targetMark.chapterIndex - V9_CROSS_SOURCE_WINDOW_RADIUS)..
                                                        (targetMark.chapterIndex + V9_CROSS_SOURCE_WINDOW_RADIUS))
                                                        .mapNotNull { idx -> lookup.byIndex[idx] }
                                                        .minByOrNull { cand -> abs(cand.index - targetMark.chapterIndex) }
                                                } else {
                                                    null
                                                }
                                                )
                                            ?: return@mapNotNull null
                                        val altNorm = chapterNormalizer.normalize(rawMatch.name)
                                        val altSub = V8CrossSourceVerifier.extractSubtitleKey(rawMatch.name)
                                        val subtitlesConflict = targetSub.length >= 2 &&
                                            altSub.length >= 2 &&
                                            altSub != targetSub &&
                                            !altSub.contains(targetSub) &&
                                            !targetSub.contains(altSub)
                                        val aligned = when {
                                            targetSub.length >= 2 && altSub.length >= 2 && altSub == targetSub -> true
                                            !subtitlesConflict &&
                                                targetNorm.ordinal != null &&
                                                altNorm.ordinal != null &&
                                                targetNorm.ordinal == altNorm.ordinal &&
                                                lookup.byOrdinal[targetNorm.ordinal!!]?.size == 1 -> true
                                            else -> false
                                        }
                                        rawMatch to aligned
                                    }
                                }
                                val altChapterUrlNorm = matchPair.first.chapterUrl.substringBefore('#').trim().trimEnd('/')
                                if (altChapterUrlNorm in primaryChapterUrlSet) return@mapNotNull null
                                val altChHost = V8CrossSourceVerifier.normalizeHost(matchPair.first.chapterUrl)
                                    .ifBlank { lookup.altChapterHost }
                                if (primaryChapterHost != null && altChHost.isNotBlank() &&
                                    V8CrossSourceVerifier.areLikelyMirrorSources(
                                        primaryHost = primaryChapterHost,
                                        altHost = altChHost,
                                        primarySourceName = primarySourceName,
                                        altSourceName = lookup.alt.book.source.sourceName
                                    )
                                ) {
                                    return@mapNotNull null
                                }
                                Triple(lookup.altHost, lookup.alt, matchPair)
                            }
                            .sortedByDescending { (_, _, matchPair) -> if (matchPair.second) 1 else 0 }
                            .distinctBy { (host, _, _) -> host }
                            .filter { (_, altBook, matchPair) ->
                                val altChHost = V8CrossSourceVerifier.normalizeHost(matchPair.first.chapterUrl)
                                    .ifBlank { V8CrossSourceVerifier.normalizeHost(altBook.book.source.sourceUrl) }
                                val altChStem = V8CrossSourceVerifier.hostCoreStem(altChHost)
                                (altChHost.isBlank() || seenPerTargetChHosts.add(altChHost)) &&
                                    (altChStem.length < 4 || seenPerTargetChStems.add(altChStem))
                            }
                            .take(V8_CROSS_SOURCE_MAX_ALTS_PER_CHAPTER)
                            .toList()
                        if (matchedAlts.isEmpty()) return@withPermit null

                        val isHighConfidenceWrong = targetMark.state == V8ChapterMarkState.WRONG &&
                            targetMark.confidence >= V8_CROSS_SOURCE_BORDERLINE_CONFIDENCE
                        val verdictAndAlignment = try {
                            withTimeoutOrNull(V8_CROSS_SOURCE_TIMEOUT_MS) {
                                val primaryRaw = rawTextForIndex(targetMark.chapterIndex)
                                    ?: run {
                                        val pos = sourceChapters.indexOfFirst { it.index == targetMark.chapterIndex }
                                        if (pos >= 0) fetchPrimaryRaw(pos) else ""
                                    }
                                if (primaryRaw.isBlank()) return@withTimeoutOrNull null

                                val fetchedPairs = coroutineScope {
                                    matchedAlts.map { (_, altBook, matchPair) ->
                                        async {
                                            val (altChapter, titleOrNumberAligned) = matchPair
                                            val altRaw = try {
                                                loadCleanContentWithTimeout(
                                                    altChapter,
                                                    V8_CROSS_SOURCE_PER_ALT_TIMEOUT_MS,
                                                    fingerprint = null,
                                                    purpose = "v8_cross_source",
                                                    expectedChapterTitle = altChapter.name
                                                )?.rawContent.orEmpty()
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (_: Throwable) {
                                                ""
                                            }
                                            if (altRaw.isBlank()) {
                                                null
                                            } else {
                                                V8CrossSourceCandidate(
                                                    sourceHost = altBook.book.source.sourceUrl,
                                                    chapterTitle = altChapter.name,
                                                    content = altRaw,
                                                    sourceName = altBook.book.source.sourceName
                                                ) to titleOrNumberAligned
                                            }
                                        }
                                    }.awaitAll().filterNotNull()
                                }
                                if (fetchedPairs.isEmpty()) return@withTimeoutOrNull null

                                val allCandidates = fetchedPairs.map { it.first }
                                val alignedCandidates = fetchedPairs.filter { it.second }.map { it.first }
                                val spliceOffset = targetMark.reasons.firstNotNullOfOrNull { line ->
                                    V8_CROSS_SOURCE_OFFSET_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                                }
                                if (hasV9Analyzer) {
                                    // V9 offset-tolerant cross-source verifier (±5 chapter window + subtitle/ordinal alignment).
                                    val extraWindowAlts = matchedAlts.flatMap { (_, altBook, primaryMatchPair) ->
                                        val lookup = altChapterLookups.firstOrNull {
                                            sourceBookKey(it.alt.book) == sourceBookKey(altBook.book)
                                        } ?: return@flatMap emptyList()
                                        val primaryCand = primaryMatchPair.first
                                        val windowRange = (targetMark.chapterIndex - V9_CROSS_SOURCE_WINDOW_RADIUS)..
                                            (targetMark.chapterIndex + V9_CROSS_SOURCE_WINDOW_RADIUS)
                                        windowRange
                                            .mapNotNull { idx -> lookup.byIndex[idx] }
                                            .filter { cand -> cand.chapterUrl != primaryCand.chapterUrl }
                                            .sortedBy { cand -> abs(cand.index - targetMark.chapterIndex) }
                                            .take(V9_CROSS_SOURCE_EXTRA_WINDOW_PER_HOST)
                                            .map { cand -> altBook to cand }
                                    }
                                    val extraFetched = if (extraWindowAlts.isEmpty()) {
                                        emptyList()
                                    } else {
                                        coroutineScope {
                                            extraWindowAlts.map { (altBook, altCh) ->
                                                async {
                                                    val altRaw = try {
                                                        loadCleanContentWithTimeout(
                                                            altCh,
                                                            V8_CROSS_SOURCE_PER_ALT_TIMEOUT_MS,
                                                            fingerprint = null,
                                                            purpose = "v9_cross_source_window",
                                                            expectedChapterTitle = altCh.name
                                                        )?.rawContent.orEmpty()
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (_: Throwable) {
                                                        ""
                                                    }
                                                    if (altRaw.isBlank()) {
                                                        null
                                                    } else {
                                                        val paras = V9CognitiveChapterValidator.splitCleanParagraphs(altRaw)
                                                        V9AlternateChapterCandidate(
                                                            sourceHost = altBook.book.source.sourceUrl,
                                                            chapterIndex = altCh.index,
                                                            chapterTitle = altCh.name,
                                                            paragraphs = paras,
                                                            sourceName = altBook.book.source.sourceName,
                                                            chapterOrdinal = chapterNormalizer.normalize(altCh.name).ordinal
                                                        )
                                                    }
                                                }
                                            }.awaitAll().filterNotNull()
                                        }
                                    }
                                    val primaryAltCandidates = matchedAlts.zip(fetchedPairs).mapNotNull { (matchTriple, fetchedPair) ->
                                        val (_, altBook, matchPair) = matchTriple
                                        val altCh = matchPair.first
                                        val paras = V9CognitiveChapterValidator.splitCleanParagraphs(fetchedPair.first.content)
                                        if (paras.isEmpty()) return@mapNotNull null
                                        V9AlternateChapterCandidate(
                                            sourceHost = altBook.book.source.sourceUrl,
                                            chapterIndex = altCh.index,
                                            chapterTitle = altCh.name,
                                            paragraphs = paras,
                                            sourceName = altBook.book.source.sourceName,
                                            chapterOrdinal = chapterNormalizer.normalize(altCh.name).ordinal
                                        )
                                    }
                                    val cutParaHint = targetMark.reasons.firstNotNullOfOrNull { line ->
                                        V9_CROSS_SOURCE_CUT_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                                    }
                                    val targetPos = sourceChapters.indexOfFirst { it.index == targetMark.chapterIndex }
                                    val prevIdx = sourceChapters.getOrNull(targetPos - 1)?.index
                                    val primaryPrevTail = if (
                                        prevIdx != null &&
                                        markStateByIndex[prevIdx] != V8ChapterMarkState.WRONG
                                    ) {
                                        rawTextForIndex(prevIdx)
                                            ?.takeLast(V9CognitiveChapterValidator.DEFAULT_CONTEXT_SNIPPET_CHARS)
                                    } else {
                                        null
                                    }
                                    val v9Result = withV9Analyzer { analyzer ->
                                        V9CrossSourceVerifier.verify(
                                            primaryHost = resolved.book.source.sourceUrl,
                                            primarySourceName = primarySourceName,
                                            primaryChapterIndex = targetMark.chapterIndex,
                                            primaryTitle = targetMark.chapterTitle,
                                            primaryOrdinal = targetNorm.ordinal,
                                            primaryContent = primaryRaw,
                                            alternateCandidates = primaryAltCandidates + extraFetched,
                                            analyzer = analyzer,
                                            bookSalientProfile = bookSalientProfile,
                                            primaryPrevTail = primaryPrevTail,
                                            primaryNextHead = null,
                                            suspectCutParaIndex = cutParaHint,
                                            memStyleIn = v9BookSnapshot?.memStyle ?: FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
                                            memPlotIn = v9BookSnapshot?.memPlot ?: FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE)
                                        )
                                    }
                                    if (v9Result != null) {
                                        val bridgedVerdict = V8CrossSourceVerdictResult(
                                            verdict = v9Result.verdict,
                                            pairedDifferentHostCount = v9Result.pairedDifferentHostCount,
                                            bestWholeSalientCos = v9Result.bestWholeSalientCos,
                                            bestTailSalientCos = v9Result.bestTailSalientCos,
                                            bestCastOverlapRatio = v9Result.bestAnchorScore,
                                            altBookOwnMatchScore = v9Result.bestAnchorScore,
                                            reason = v9Result.reason
                                        )
                                        val allowGenuineRescue = v9Result.verdict == V8CrossSourceVerdict.CONFIRMED_GENUINE &&
                                            v9Result.alignedHostCount >= 1 &&
                                            (!isHighConfidenceWrong || targetMark.chapterIndex in coherentNonSoupWrongSet)
                                        val allowWrongUpgrade = v9Result.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG &&
                                            v9Result.alignedHostCount >= 1
                                        return@withTimeoutOrNull Triple(
                                            bridgedVerdict,
                                            Pair(allowGenuineRescue, allowWrongUpgrade),
                                            primaryRaw
                                        )
                                    }
                                }

                                val primaryFragmentRisk = targetMark.reasons.any { it.contains("fragmentSoup") }
                                val allVerdict = V8CrossSourceVerifier.verify(
                                    primaryHost = resolved.book.source.sourceUrl,
                                    primaryTitle = targetMark.chapterTitle,
                                    primaryContent = primaryRaw,
                                    alternateCandidates = allCandidates,
                                    bookCastProfile = bookCastProfile,
                                    bookSalientProfile = bookSalientProfile,
                                    suspectSpliceOffset = spliceOffset,
                                    peerMedianLength = peerMedianLength,
                                    primaryFragmentRisk = primaryFragmentRisk,
                                    primarySourceName = primarySourceName
                                )
                                val alignedVerdict = if (alignedCandidates.isEmpty()) {
                                    null
                                } else if (alignedCandidates.size == allCandidates.size) {
                                    allVerdict
                                } else {
                                    V8CrossSourceVerifier.verify(
                                        primaryHost = resolved.book.source.sourceUrl,
                                        primaryTitle = targetMark.chapterTitle,
                                        primaryContent = primaryRaw,
                                        alternateCandidates = alignedCandidates,
                                        bookCastProfile = bookCastProfile,
                                        bookSalientProfile = bookSalientProfile,
                                        suspectSpliceOffset = spliceOffset,
                                        peerMedianLength = peerMedianLength,
                                        primaryFragmentRisk = primaryFragmentRisk,
                                        primarySourceName = primarySourceName
                                    )
                                }
                                val allowGenuineRescue = if (isHighConfidenceWrong) {
                                    targetMark.chapterIndex in coherentNonSoupWrongSet &&
                                        alignedVerdict?.verdict == V8CrossSourceVerdict.CONFIRMED_GENUINE
                                } else {
                                    allVerdict.verdict == V8CrossSourceVerdict.CONFIRMED_GENUINE
                                }
                                val allowWrongUpgrade = allVerdict.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG &&
                                    alignedVerdict?.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG
                                val effectiveVerdict = if (isHighConfidenceWrong && alignedVerdict != null) alignedVerdict else allVerdict
                                Triple(effectiveVerdict, Pair(allowGenuineRescue, allowWrongUpgrade), primaryRaw)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Throwable) {
                            null
                        } ?: return@withPermit null
                        ProbeOutcome(
                            targetMark = targetMark,
                            effectiveVerdict = verdictAndAlignment.first,
                            allowGenuineRescue = verdictAndAlignment.second.first,
                            allowWrongUpgrade = verdictAndAlignment.second.second,
                            primaryRaw = verdictAndAlignment.third
                        )
                    }
                }
            }.awaitAll().filterNotNull().sortedBy { it.targetMark.chapterIndex }
        }

        for (outcome in probeOutcomes) {
            val targetMark = outcome.targetMark
            val verdictResult = outcome.effectiveVerdict
            val allowGenuineRescue = outcome.allowGenuineRescue
            val allowWrongUpgrade = outcome.allowWrongUpgrade
            val primaryRaw = outcome.primaryRaw
            probedVerdicts[targetMark.chapterIndex] = verdictResult to primaryRaw

            AiBridgeTrace.event(
                "source_catalog_v8_cross_source",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "trigger" to reason,
                    "source" to sourceKey,
                    "chapterIndex" to targetMark.chapterIndex,
                    "fromState" to targetMark.state.name,
                    "verdict" to verdictResult.verdict.name,
                    "alignedGenuine" to allowGenuineRescue,
                    "alignedWrong" to allowWrongUpgrade,
                    "alts" to verdictResult.pairedDifferentHostCount,
                    "wholeCos" to "%.3f".format(verdictResult.bestWholeSalientCos),
                    "tailCos" to "%.3f".format(verdictResult.bestTailSalientCos),
                    "reason" to verdictResult.reason
                )
            )

            when (verdictResult.verdict) {
                V8CrossSourceVerdict.CONFIRMED_GENUINE -> {
                    if (allowGenuineRescue && targetMark.state != V8ChapterMarkState.NORMAL) {
                        updatesByIndex[targetMark.chapterIndex] = targetMark.copy(
                            state = V8ChapterMarkState.NORMAL,
                            confidence = maxOf(targetMark.confidence, 0.85),
                            suggestionState = V8NovelStateOutputType.NORMAL,
                            action = V8CleanAction.KEEP,
                            reasons = (targetMark.reasons.take(11) + "cross_source=CONFIRMED_GENUINE(${verdictResult.reason})")
                        )
                    }
                }
                V8CrossSourceVerdict.CONFIRMED_WRONG -> {
                    if (allowWrongUpgrade && targetMark.state != V8ChapterMarkState.WRONG) {
                        updatesByIndex[targetMark.chapterIndex] = targetMark.copy(
                            state = V8ChapterMarkState.WRONG,
                            confidence = maxOf(targetMark.confidence, 0.90),
                            suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
                            action = V8CleanAction.MARK_ONLY,
                            reasons = (targetMark.reasons.take(11) + "cross_source=CONFIRMED_WRONG(${verdictResult.reason})")
                        )
                    }
                }
                V8CrossSourceVerdict.UNDECIDED -> Unit
            }
        }

        // Propagate genuine consensus within uniform non-soup clusters (>=3 probed anchors, 100% CONFIRMED_GENUINE)
        for (cluster in nonSoupClusters) {
            if (cluster.size < V8_CROSS_SOURCE_CLUSTER_MIN_ANCHORS_FOR_PROPAGATION) continue
            val clusterStart = cluster.first().chapterIndex
            val clusterEnd = cluster.last().chapterIndex
            val probedInSpan = probedVerdicts.entries.filter { (idx, _) -> idx in clusterStart..clusterEnd }
            if (probedInSpan.size < V8_CROSS_SOURCE_CLUSTER_MIN_ANCHORS_FOR_PROPAGATION) continue
            if (!probedInSpan.all { (idx, pair) ->
                    pair.first.verdict == V8CrossSourceVerdict.CONFIRMED_GENUINE &&
                        idx in updatesByIndex &&
                        updatesByIndex[idx]?.state == V8ChapterMarkState.NORMAL
                }
            ) {
                continue
            }
            val firstConfirmed = probedInSpan.minOf { it.key }
            val lastConfirmed = probedInSpan.maxOf { it.key }
            val anchors = ArrayList<V8CrossSourceClusterAnchor>(probedInSpan.size)
            for ((idx, pair) in probedInSpan) {
                val mark = stabilizedMarks.firstOrNull { it.chapterIndex == idx } ?: continue
                anchors.add(V8CrossSourceVerifier.buildClusterAnchor(mark.chapterTitle, pair.second))
            }
            if (anchors.isEmpty()) continue
            val expandedAnchors = anchors.toMutableList()
            repeat(2) {
                var addedInPass = 0
                for (mark in stabilizedMarks) {
                    if (mark.chapterIndex !in firstConfirmed..lastConfirmed) continue
                    if (mark.chapterIndex in updatesByIndex || isDuplicateChapterMark(mark)) continue
                    val eligible = (mark.state == V8ChapterMarkState.WRONG &&
                        mark.chapterIndex in coherentNonSoupWrongSet) ||
                        (isSuspectMark(mark) &&
                            rawTextForIndex(mark.chapterIndex)?.let { raw ->
                                V8CrossSourceVerifier.isCoherentFullStoryForCrossSource(
                                    chapterTitle = mark.chapterTitle,
                                    rawContent = raw,
                                    reasons = mark.reasons,
                                    bookCastProfile = bookCastProfile,
                                    peerMedianLength = peerMedianLength
                                )
                            } == true)
                    if (!eligible) continue
                    val raw = rawTextForIndex(mark.chapterIndex) ?: continue
                    if (V8CrossSourceVerifier.matchesConfirmedCluster(
                            chapterTitle = mark.chapterTitle,
                            rawContent = raw,
                            anchors = expandedAnchors,
                            peerMedianLength = peerMedianLength
                        )
                    ) {
                        updatesByIndex[mark.chapterIndex] = mark.copy(
                            state = V8ChapterMarkState.NORMAL,
                            confidence = maxOf(mark.confidence, 0.82),
                            suggestionState = V8NovelStateOutputType.NORMAL,
                            action = V8CleanAction.KEEP,
                            reasons = (mark.reasons.take(11) + "cross_source=CLUSTER_COHERENT_GENUINE")
                        )
                        expandedAnchors.add(V8CrossSourceVerifier.buildClusterAnchor(mark.chapterTitle, raw))
                        addedInPass += 1
                    }
                }
                if (addedInPass == 0) return@repeat
            }
        }

        if (updatesByIndex.isEmpty()) return stabilizedMarks
        val updated = stabilizedMarks.map { mark -> updatesByIndex[mark.chapterIndex] ?: mark }
        return V8TailBoundarySelector.stabilize(updated)
    }

    private fun traceV8Diagnostic(resolved: ResolvedSourceBook, line: String) {
        Log.i(
            TAG,
            "operation=sourceV8Validation provider=$providerName title=${resolved.detail.name} " +
                "source=${sourceLabel(resolved.book)} $line"
        )
        AiBridgeTrace.event(
            "source_catalog_v8_diagnostic",
            resolved.detail.name,
            "source_${sourceLabel(resolved.book).debugToken()}_${line.debugToken()}"
        )
    }

    private fun runtimeHeapTraceFields(): Array<Pair<String, Any?>> {
        val runtime = Runtime.getRuntime()
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / BYTES_PER_MIB
        val totalMb = runtime.totalMemory() / BYTES_PER_MIB
        val maxMb = runtime.maxMemory() / BYTES_PER_MIB
        return arrayOf(
            "heapUsedMb" to usedMb,
            "heapTotalMb" to totalMb,
            "heapMaxMb" to maxMb
        )
    }

    private fun v8ValidationContentDigest(
        inputs: List<V8ChapterInput>,
        targetIndexes: Set<Int>
    ): String {
        return SourceEngineV8ValidationDigest.compute(inputs, targetIndexes)
    }

    private fun fullCatalogCheckpointDigest(
        processedTargetIndexes: Set<Int>,
        fingerprints: Map<Int, SourceEngineV8MarkCache.InputFingerprint>
    ): String {
        val value = buildString {
            append("full-catalog-v1\n")
            processedTargetIndexes.sorted().forEach { index -> append(index).append(',') }
            append('\n')
            fingerprints.toSortedMap().forEach { (index, fingerprint) ->
                append(index).append(':').append(fingerprint.inputDigest).append('\n')
            }
        }
        return MD5Utils.strToMd5By32(value).orEmpty()
    }

    private fun v8ValidationAnalysisPositions(
        plan: V8ValidationPlan,
        sourceChapters: List<SourceChapter>,
        targetIndexes: Set<Int>,
        futureNeighborCount: Int = V8_VALIDATION_FUTURE_NEIGHBOR_CHAPTERS
    ): List<Int> {
        if (sourceChapters.isEmpty() || targetIndexes.isEmpty()) return emptyList()
        val selected = LinkedHashSet<Int>()
        selected.addAll(plan.contextPositions)
        sourceChapters.forEachIndexed { position, chapter ->
            if (chapter.index !in targetIndexes) return@forEachIndexed
            val previousStart = (position - V8_VALIDATION_REFERENCE_NEIGHBOR_CHAPTERS).coerceAtLeast(0)
            for (previous in previousStart until position) selected.add(previous)
            selected.add(position)
            if (futureNeighborCount > 0) {
                for (future in 1..futureNeighborCount) {
                    val futurePosition = position + future
                    if (futurePosition in sourceChapters.indices) selected.add(futurePosition)
                }
            }
        }
        return selected.filter { position -> position in sourceChapters.indices }.sorted()
    }

    private fun v8ValidationScopeForContentTier(mode: SourceContentTierMode): V8ValidationScope {
        return when (mode) {
            SourceContentTierMode.FULL -> V8ValidationScope.FULL
            SourceContentTierMode.READING_LIGHT -> V8ValidationScope.READING_LIGHT
            SourceContentTierMode.CATALOG_FULL_SCAN -> V8ValidationScope.CATALOG_FULL_SCAN
        }
    }

    private fun scopedV8InitialTargetIndexes(
        scope: V8ValidationScope,
        plan: V8ValidationPlan,
        chapters: List<V8ValidationChapter>
    ): Set<Int> {
        val initial = v8ValidationPlanner.initialTargetIndexes(plan, chapters)
        return SourceEngineV8InitialTargetPolicy.selectTailTargets(
            chapters = chapters,
            initialTargetIndexes = initial,
            allTargetIndexes = plan.targetIndexes,
            targetLimit = scope.targetLimit
        )
    }

    private fun v8MarkCacheIdentity(resolved: ResolvedSourceBook): SourceEngineV8MarkCache.Identity {
        val chapters = resolved.catalog.chapters
        val tailTitleDigest = v8CatalogTailTitleDigest(chapters)
        return SourceEngineV8MarkCache.Identity(
            sourceBookKey = sourceBookKey(resolved.book),
            sourceUrl = resolved.book.source.sourceUrl,
            bookUrl = resolved.book.bookUrl,
            bookName = resolved.detail.name,
            author = resolved.detail.author,
            catalogSize = chapters.size,
            firstTitle = chapters.firstOrNull()?.displayTitle.orEmpty(),
            lastTitle = chapters.lastOrNull()?.displayTitle.orEmpty(),
            tailTitleDigest = tailTitleDigest
        )
    }

    private fun v8CatalogMarkIdentity(
        resolved: ResolvedSourceBook,
        waterfall: BookContentWaterfall? = null
    ): SourceEngineCatalogMarkRegistry.CatalogIdentity {
        val chapters = if (waterfall == null) {
            displayAnchorCatalogChapters(resolved)
        } else {
            displayAnchorCatalogChapters(resolved, waterfall)
        }
        return SourceEngineCatalogMarkRegistry.CatalogIdentity(
            catalogSize = chapters.size,
            firstTitle = chapters.firstOrNull()?.displayTitle.orEmpty(),
            lastTitle = chapters.lastOrNull()?.displayTitle.orEmpty(),
            tailTitleDigest = v8CatalogTailTitleDigest(chapters)
        )
    }

    private fun restoreCachedV8MarksForResolvedBook(
        resolved: ResolvedSourceBook,
        reason: String,
        phase: String,
        waterfall: BookContentWaterfall? = null,
        scope: V8ValidationScope = V8ValidationScope.FULL,
        cachedOverride: SourceEngineV8MarkCache.CachedMarks? = null,
        requiredTargetIndexes: Set<Int>? = null
    ): Boolean {
        val cached = cachedOverride ?: v8MarkCache.load(v8MarkCacheIdentity(resolved)) ?: return false
        if (!recordCachedV8Marks(cached, reason, phase, v8CatalogMarkIdentity(resolved, waterfall))) return false
        val targetCount = cached.targetChapterIndexes.distinct().size
        val hasDecisiveMark = cached.marks.any { mark -> mark.state != V8ChapterMarkState.INCONCLUSIVE }
        val canSkip = cachedV8MarksCanSkip(cached, scope, requiredTargetIndexes)
        if (!canSkip) {
            AiBridgeTrace.event(
                "source_catalog_v8_cache_restore_insufficient",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "trigger" to reason,
                    "phase" to phase,
                    "scope" to scope.traceName,
                    "cachedTargets" to targetCount,
                    "requiredTargets" to (requiredTargetIndexes?.size ?: scope.cacheSkipMinTargets),
                    "decisive" to hasDecisiveMark,
                    "source" to cached.sourceLabel
                )
            )
        }
        return canSkip
    }

    private fun cachedV8MarksCanSkip(
        cached: SourceEngineV8MarkCache.CachedMarks,
        scope: V8ValidationScope,
        requiredTargetIndexes: Set<Int>? = null
    ): Boolean {
        val coveredTargets = cached.targetChapterIndexes.toSet()
        val hasDecisiveMark = cached.marks.any { mark -> mark.state != V8ChapterMarkState.INCONCLUSIVE }
        if (!hasDecisiveMark) return false
        if (requiredTargetIndexes != null) {
            return requiredTargetIndexes.isNotEmpty() && coveredTargets.containsAll(requiredTargetIndexes)
        }
        return coveredTargets.size >= scope.cacheSkipMinTargets
    }

    private fun recordCachedV8Marks(
        cached: SourceEngineV8MarkCache.CachedMarks,
        reason: String,
        phase: String
    ): Boolean = recordCachedV8Marks(cached, reason, phase, catalogIdentityOverride = null)

    private fun recordCachedV8Marks(
        cached: SourceEngineV8MarkCache.CachedMarks,
        reason: String,
        phase: String,
        catalogIdentityOverride: SourceEngineCatalogMarkRegistry.CatalogIdentity?
    ): Boolean {
        if (cached.marks.isEmpty()) return false
        val registryCatalogIdentity = catalogIdentityOverride ?: SourceEngineCatalogMarkRegistry.CatalogIdentity(
            catalogSize = cached.identity.catalogSize,
            firstTitle = cached.identity.firstTitle,
            lastTitle = cached.identity.lastTitle,
            tailTitleDigest = cached.identity.tailTitleDigest
        )
        SourceEngineCatalogMarkRegistry.record(
            cached.identity.sourceBookKey,
            cached.sourceLabel,
            cached.identity.sourceUrl,
            cached.identity.bookName,
            cached.identity.author,
            cached.marks,
            catalogIdentity = registryCatalogIdentity,
            coveredChapterIndexes = cached.targetChapterIndexes
        )
        catalogMarksPersister(
            cached.identity.sourceBookKey,
            cached.identity.bookName,
            cached.identity.author,
            cached.marks,
            registryCatalogIdentity
        )
        AiBridgeTrace.event(
            "source_catalog_v8_cache_marks_restored",
            cached.identity.bookName,
            AiBridgeTrace.fields(
                "trigger" to reason,
                "phase" to phase,
                "source" to cached.sourceLabel,
                "marks" to cached.marks.size,
                "catalog" to cached.identity.catalogSize,
                "createdAtMs" to cached.createdAtMs
            )
        )
        traceV8MarkDetails(
            origin = "cache_restore",
            bookName = cached.identity.bookName,
            trigger = reason,
            phase = phase,
            source = cached.sourceLabel,
            catalogSize = cached.identity.catalogSize,
            marks = cached.marks,
            targetIndexes = cached.targetChapterIndexes
        )
        return true
    }

    private fun traceV8MarkDetails(
        origin: String,
        bookName: String,
        trigger: String,
        phase: String,
        source: String,
        catalogSize: Int,
        marks: List<V8ChapterMarkResult>,
        targetIndexes: Collection<Int> = emptyList(),
        scope: V8ValidationScope? = null
    ) {
        if (marks.isEmpty()) return
        val counts = marks.groupingBy { mark -> mark.state }.eachCount()
        val sortedTargets = targetIndexes.distinct().sorted()
        val sample = marks
            .sortedBy { mark -> mark.chapterIndex }
            .take(V8_MARK_DETAIL_SAMPLE_LIMIT)
            .joinToString("|") { mark ->
                "${mark.chapterIndex}:${mark.state.name}:${mark.chapterTitle.take(V8_MARK_DETAIL_TITLE_LIMIT)}"
            }
        val fields = mutableListOf<Pair<String, Any?>>(
            "o" to origin,
            "p" to phase,
            "cat" to catalogSize,
            "m" to marks.size,
            "h" to marks.count { mark -> mark.state.isBadForTail },
            "n" to (counts[V8ChapterMarkState.NORMAL] ?: 0),
            "w" to (counts[V8ChapterMarkState.WRONG] ?: 0),
            "ns" to (counts[V8ChapterMarkState.NON_STORY] ?: 0),
            "be" to (counts[V8ChapterMarkState.BAD_EXTRACTION] ?: 0),
            "i" to (counts[V8ChapterMarkState.INCONCLUSIVE] ?: 0),
            "tg" to sortedTargets.size,
            "idx" to sortedTargets.take(V8_MARK_DETAIL_SAMPLE_LIMIT).joinToString(","),
            "sample" to sample,
            "tr" to trigger,
            "src" to source
        )
        scope?.let { fields += "scope" to it.traceName }
        AiBridgeTrace.event(
            "source_catalog_v8_mark_details",
            bookName,
            v8MarkDetailFields(fields)
        )
    }

    private fun v8MarkDetailFields(fields: List<Pair<String, Any?>>): String {
        return fields.joinToString("_") { (name, value) ->
            "${name}_${value.v8MarkDetailToken()}"
        }
    }

    private fun Any?.v8MarkDetailToken(): String {
        return toString()
            .replace(Regex("""[\s=:/\\#]+"""), "_")
            .take(V8_MARK_DETAIL_VALUE_LIMIT)
    }

    fun restoreCachedV8MarksForBook(
        bookId: String?,
        collBookBean: CollBookBean?,
        reason: String
    ): Int {
        if (!wrongChapterAnalysisEnabled()) return 0
        val route = runCatching {
            SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
        }.getOrNull()
        val bookName = route?.name ?: collBookBean?.title
        val author = route?.author ?: collBookBean?.author
        val cachedMarks = v8MarkCache.summariesForBook(bookName, author)
            .mapNotNull { summary -> v8MarkCache.load(summary.identity) }
        var restored = 0
        cachedMarks.forEach { cached ->
            if (recordCachedV8Marks(cached, reason, "book-cache-replay")) {
                restored += 1
            }
        }
        AiBridgeTrace.event(
            "source_catalog_v8_book_cache_replayed",
            bookName.orEmpty(),
            AiBridgeTrace.fields(
                "trigger" to reason,
                "restored" to restored,
                "candidates" to cachedMarks.size,
                "author" to author.orEmpty()
            )
        )
        return restored
    }

    fun hasActiveV8ValidationForBook(
        bookId: String?,
        collBookBean: CollBookBean?
    ): Boolean {
        if (!wrongChapterAnalysisEnabled()) return false
        val route = runCatching {
            SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
        }.getOrNull()
        val sourceBookKeys = linkedSetOf<String>()
        route?.let { payload ->
            sourceBookKeys += SourceEngineBookRoute.sourceBookKey(payload)
        }
        val bookName = route?.name ?: collBookBean?.title
        val author = route?.author ?: collBookBean?.author
        return v8ValidationTracker.hasActiveBook(sourceBookKeys, bookName, author)
    }

    fun fullCatalogV8ProgressForBook(
        bookId: String?,
        collBookBean: CollBookBean?
    ): SourceEngineV8ScanProgress? {
        if (!wrongChapterAnalysisEnabled()) return null
        val route = runCatching {
            SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
        }.getOrNull()
        val sourceBookKeys = linkedSetOf<String>()
        route?.let { payload ->
            sourceBookKeys += SourceEngineBookRoute.sourceBookKey(payload)
        }
        val bookName = route?.name ?: collBookBean?.title
        val author = route?.author ?: collBookBean?.author
        return v8ValidationTracker.latestFullCatalogProgress(sourceBookKeys, bookName, author)
    }

    fun cancelV8ValidationForBook(
        bookId: String?,
        collBookBean: CollBookBean?,
        reason: String
    ): Int {
        val route = runCatching {
            SourceEngineBookRoute.decodeBookId(requireNotNull(bookId))
        }.getOrNull()
        val sourceBookKeys = linkedSetOf<String>()
        route?.let { payload ->
            sourceBookKeys += SourceEngineBookRoute.sourceBookKey(payload)
        }
        val bookName = route?.name ?: collBookBean?.title
        val author = route?.author ?: collBookBean?.author
        val normName = bookName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val normAuthor = author?.trim()?.lowercase(Locale.ROOT).orEmpty()
        activeP2DownloadJobsByBook.entries.toList().forEach { (key, entry) ->
            val matchesKey = key in sourceBookKeys || entry.sourceBookKey in sourceBookKeys
            val matchesTitle = normName.isNotBlank() &&
                entry.bookName.trim().lowercase(Locale.ROOT) == normName &&
                (normAuthor.isBlank() || entry.author.trim().lowercase(Locale.ROOT) == normAuthor)
            if (matchesKey || matchesTitle) {
                activeP2DownloadJobsByBook.remove(key, entry)
                entry.job.cancel(CancellationException("cancelV8ValidationForBook:$reason"))
            }
        }
        val markCancelled = reason != "view-model-cleared" &&
            reason != "view-model-cancelled" &&
            reason != "whole-book-source-switch" &&
            !reason.startsWith("replaced:")
        return v8ValidationTracker.cancelBook(
            sourceBookKeys = sourceBookKeys,
            bookName = bookName,
            author = author,
            cause = CancellationException("cancelV8ValidationForBook:$reason"),
            markCancelled = markCancelled
        )
    }

    private fun v8ValidationKey(resolved: ResolvedSourceBook): String {
        val chapters = resolved.catalog.chapters
        return listOf(
            sourceBookKey(resolved.book),
            chapters.size.toString(),
            chapters.firstOrNull()?.displayTitle.orEmpty(),
            chapters.lastOrNull()?.displayTitle.orEmpty(),
            v8CatalogTailTitleDigest(chapters)
        ).joinToString("\n")
    }

    private fun fullCatalogEligibleChapterIndexes(resolved: ResolvedSourceBook): Set<Int> {
        val rawChapters = resolved.catalog.chapters
            .mapNotNull { chapter -> chapter.sourceChapters.firstOrNull() }
        val keptStoryFlags = V8CatalogTitleClassifier.filterStoryChaptersWithFallback(
            rawChapters.map { chapter -> chapter.name }
        )
        return rawChapters
            .filterIndexed { index, _ -> keptStoryFlags[index] }
            .mapTo(LinkedHashSet()) { chapter -> chapter.index }
    }

    private fun fullCatalogValidationTrackerKey(validationKey: String): String {
        return "$validationKey\nscope=full-catalog"
    }

    private fun v8CatalogTailTitleDigest(chapters: List<CanonicalChapter>): String {
        val tailTitles = chapters.takeLast(V8ValidationPlanner.TAIL_RISK_WINDOW_CHAPTERS)
            .joinToString("\n") { chapter -> chapter.displayTitle }
        return MD5Utils.strToMd5By32(tailTitles).orEmpty()
    }

    private suspend fun readFirstDisplayChapterContent(
        chapter: SourceChapter,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        sourceIndex: Int = 0
    ): CleanContent? {
        val waterfall = rememberBookContentWaterfall(chapter.book)
        loadPersistedTierIntoWaterfall(waterfall, tierShelfBookId(sourceBook))
        val targetTitle = chapterNormalizer.normalize(chapter.name)
        val expectedChapterTitle = expectedChapterTitle(chapter, bookChapter)
        val excludeAnchor = sourceIndex > 0 || hasHiddenSourceIntegrityMark(bookChapter)
        val baseExcludedKeys = if (excludeAnchor) {
            setOf(sourceBookKey(chapter.book), SourceEngineBookRoute.sourceKey(chapter.book))
        } else {
            emptySet()
        }
        val trusted = ArrayList<TrustedChapterContent>()
        val rotationOffset = (sourceIndex - 1).coerceAtLeast(0)
        var rotatedInTier = false

        trusted.addAll(
            readFromBookContentTier(
                waterfall,
                chapter,
                targetTitle,
                baseExcludedKeys,
                FIRST_DISPLAY_TRUSTED_SOURCE_COUNT,
                expectedChapterTitle = expectedChapterTitle,
                rotationOffset = rotationOffset,
                onRotated = { rotatedInTier = true }
            )
        )
        val initialDistinctTrusted = trusted.distinctBy { item -> sourceBookKey(item.resolved.book) }
        if (!shouldDeferSingleTrustedContentForHiddenMark(bookChapter, initialDistinctTrusted)) {
            immediateSingleTrustedContent(
                waterfall,
                sourceBook,
                bookChapter,
                chapter,
                initialDistinctTrusted
            )?.let { return it }
        } else {
            traceSingleTrustedContentDeferred(sourceBook, bookChapter, chapter, initialDistinctTrusted.single())
        }

        if (trusted.size < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT) {
            val existingCandidateCount = synchronized(waterfall.candidates) { waterfall.candidates.size }
            if (existingCandidateCount > 0) {
                AiBridgeTrace.event(
                    "source_content_existing_candidates_started",
                    sourceBook.title ?: chapter.book.name,
                    AiBridgeTrace.fields(
                        "chapter" to bookChapter.title.orEmpty(),
                        "candidates" to existingCandidateCount,
                        "trusted" to trusted.size,
                        "required" to FIRST_DISPLAY_TRUSTED_SOURCE_COUNT
                    )
                )
                if (sourceIndex == 0) {
                    (
                        readFastDisplayFromContentCandidates(
                            waterfall,
                            chapter,
                            bookChapter,
                            targetTitle,
                            baseExcludedKeys + trusted.mapTo(mutableSetOf()) { item -> sourceBookKey(item.resolved.book) },
                            FallbackSearchPolicy.PERSONAL_ONLY
                        ) ?: readFastDisplayFromContentCandidates(
                            waterfall,
                            chapter,
                            bookChapter,
                            targetTitle,
                            baseExcludedKeys + trusted.mapTo(mutableSetOf()) { item -> sourceBookKey(item.resolved.book) },
                            FallbackSearchPolicy.PERSONAL_THEN_GLOBAL
                        )
                        )?.let { return it }
                }
                trusted.addAll(
                    readFromContentCandidates(
                        waterfall,
                        chapter,
                        targetTitle,
                        baseExcludedKeys + trusted.mapTo(mutableSetOf()) { item -> sourceBookKey(item.resolved.book) },
                        FIRST_DISPLAY_TRUSTED_SOURCE_COUNT - trusted.size,
                        expectedChapterTitle = expectedChapterTitle
                    )
                )
                immediateSingleTrustedContent(
                    waterfall,
                    sourceBook,
                    bookChapter,
                    chapter,
                    trusted.distinctBy { item -> sourceBookKey(item.resolved.book) }
                )?.let { return it }
            }
        }

        if (trusted.size < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT &&
            !isRouteChapterRequest(bookChapter) &&
            (!excludeAnchor || trusted.isEmpty())
        ) {
            readDirectChapterContent(waterfall, sourceBook, bookChapter, chapter)?.let { direct ->
                direct.displayable?.let { return it }
                direct.trusted?.let { trusted.add(it) }
            }
            val directDistinctTrusted = trusted.distinctBy { item -> sourceBookKey(item.resolved.book) }
            if (!shouldDeferSingleTrustedContentForHiddenMark(bookChapter, directDistinctTrusted)) {
                immediateSingleTrustedContent(
                    waterfall,
                    sourceBook,
                    bookChapter,
                    chapter,
                    directDistinctTrusted
                )?.let { return it }
            } else {
                traceSingleTrustedContentDeferred(sourceBook, bookChapter, chapter, directDistinctTrusted.single())
            }
        }

        if (trusted.size < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT) {
            val existingCandidateCount = synchronized(waterfall.candidates) { waterfall.candidates.size }
            if (existingCandidateCount > 0) {
                AiBridgeTrace.event(
                    "source_content_global_refresh_skipped",
                    sourceBook.title ?: chapter.book.name,
                    AiBridgeTrace.fields(
                        "chapter" to bookChapter.title.orEmpty(),
                        "reason" to "existing_candidates_exhausted",
                        "candidates" to existingCandidateCount,
                        "trusted" to trusted.size
                    )
                )
            } else {
                if (excludeAnchor) {
                    refreshBookContentWaterfall(
                        chapter.book,
                        FallbackSearchPolicy.PERSONAL_THEN_GLOBAL,
                        maxGlobalSources = MAX_TIER_GLOBAL_FALLBACK_SOURCES,
                        globalTargetCandidates = MAX_TIER_GLOBAL_FALLBACK_TARGETS
                    )
                } else {
                    refreshBookContentWaterfall(chapter.book, FallbackSearchPolicy.PERSONAL_ONLY)
                }
                if (sourceIndex == 0) {
                    (
                        readFastDisplayFromContentCandidates(
                            waterfall,
                            chapter,
                            bookChapter,
                            targetTitle,
                            baseExcludedKeys + trusted.mapTo(mutableSetOf()) { item -> sourceBookKey(item.resolved.book) },
                            FallbackSearchPolicy.PERSONAL_ONLY
                        ) ?: readFastDisplayFromContentCandidates(
                            waterfall,
                            chapter,
                            bookChapter,
                            targetTitle,
                            baseExcludedKeys + trusted.mapTo(mutableSetOf()) { item -> sourceBookKey(item.resolved.book) },
                            FallbackSearchPolicy.PERSONAL_THEN_GLOBAL
                        )
                        )?.let { return it }
                }
                trusted.addAll(
                    readFromContentCandidates(
                        waterfall,
                        chapter,
                        targetTitle,
                        baseExcludedKeys + trusted.mapTo(mutableSetOf()) { item -> sourceBookKey(item.resolved.book) },
                        FIRST_DISPLAY_TRUSTED_SOURCE_COUNT - trusted.size,
                        expectedChapterTitle = expectedChapterTitle
                    )
                )
            }
        }

        val distinctTrusted = trusted.distinctBy { item -> sourceBookKey(item.resolved.book) }
        if (distinctTrusted.size < FIRST_DISPLAY_TRUSTED_SOURCE_COUNT) {
            Log.w(
                TAG,
                "operation=contentFirstDisplayMissing provider=$providerName book=${sourceBook.title} " +
                    "chapter=${bookChapter.title} trusted=${distinctTrusted.size}"
            )
            AiBridgeTrace.state(
                "source_content_missing_trusted",
                sourceBook.title ?: chapter.book.name,
                "chapter_${bookChapter.title.orEmpty().debugToken()}_trusted_${distinctTrusted.size}" +
                    "_required_${FIRST_DISPLAY_TRUSTED_SOURCE_COUNT}_verified_${verifiedBookCount(waterfall)}" +
                    "_candidates_${synchronized(waterfall.candidates) { waterfall.candidates.size }}"
            )
            return immediateSingleTrustedContent(waterfall, sourceBook, bookChapter, chapter, distinctTrusted)
        }

        distinctTrusted.forEach { item ->
            promoteResolvedBookInWaterfall(waterfall, item.resolved)
            recordTrustedFingerprintContent(item.chapter, item.content)
            sourceQualityRouter.recordContentResolved(item.chapter, item.content)
        }
        persistVerifiedTier(waterfall, tierShelfBookId(sourceBook))
        val ordered = if (!rotatedInTier && sourceIndex > 0 && distinctTrusted.size > 1) {
            distinctTrusted.sortedWith(
                compareByDescending<TrustedChapterContent> { it.content.report.qualityScore }
                    .thenByDescending { it.content.report.cleanedLength }
                    .thenBy { sourceBookKey(it.resolved.book) }
            )
        } else {
            distinctTrusted.sortedWith(trustedChapterContentComparator)
        }
        val best = if (!rotatedInTier && sourceIndex > 0 && ordered.size > 1) {
            ordered[(sourceIndex - 1) % ordered.size]
        } else {
            ordered.first()
        }
        recordDisplayedContentSource(
            waterfall,
            bookChapter,
            best.resolved,
            best.chapter,
            "reading-current-content"
        )
        Log.i(
            TAG,
            "operation=contentFirstDisplayResolved provider=$providerName book=${sourceBook.title} " +
                "chapter=${bookChapter.title} trusted=${distinctTrusted.size} source=${sourceLabel(best.resolved.book)} " +
                "score=${best.content.report.qualityScore} coherence=${best.content.report.coherenceScore} " +
                "cleaned=${best.content.report.cleanedLength}"
        )
        AiBridgeTrace.event(
            "source_content_resolved",
            sourceBook.title ?: chapter.book.name,
            "chapter_${bookChapter.title.orEmpty().debugToken()}_trusted_${distinctTrusted.size}" +
                "_score_${best.content.report.qualityScore}_coherence_${best.content.report.coherenceScore}" +
                "_cleaned_${best.content.report.cleanedLength}"
        )
        AiBridgeTrace.state(
            "source_content_trusted_sources",
            "${sourceBook.title ?: chapter.book.name}#${bookChapter.title.orEmpty()}",
            "chapter_${bookChapter.title.orEmpty().debugToken()}_sources_${
                distinctTrusted.joinToString("|") { item -> sourceLabel(item.resolved.book).debugToken() }
            }"
        )
        markDisplayedChapterReadable(
            sourceBook,
            bookChapter,
            best.content,
            sourceLabel(best.resolved.book),
            distinctTrusted.size
        )
        return best.content
    }

    private suspend fun readFastRoutedChapterContent(
        chapter: SourceChapter,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter
    ): CleanContent? {
        val displayIndex = bookChapter.start
        val firstChapterFast = displayIndex <= 0L || chapter.index <= FIRST_CHAPTER_FAST_MAX_INDEX
        val routeChapterFast = isRouteChapterRequest(bookChapter)
        val currentReadFast = bookChapter.sourceEngineCurrentReadRequest
        if (!firstChapterFast && !routeChapterFast && !currentReadFast) return null
        val startedAt = System.currentTimeMillis()
        val eventPrefix = when {
            currentReadFast -> "source_content_current_chapter_fast"
            routeChapterFast -> "source_content_route_chapter_fast"
            else -> "source_content_first_chapter_fast"
        }
        AiBridgeTrace.event(
            "${eventPrefix}_started",
            sourceBook.title ?: chapter.book.name,
            "chapter_${bookChapter.title.orEmpty().debugToken()}_index_${chapter.index}" +
                "_displayIndex_${displayIndex}" +
                "_source_${sourceLabel(chapter.book).debugToken()}"
        )
        val content = loadCleanContentInCurrentRequestWithTimeout(
            chapter,
            FIRST_CHAPTER_FAST_CONTENT_TIMEOUT_MS,
            fingerprint = null,
            expectedChapterTitle = expectedChapterTitle(chapter, bookChapter)
        ) ?: run {
            AiBridgeTrace.event(
                "${eventPrefix}_rejected",
                sourceBook.title ?: chapter.book.name,
                "chapter_${bookChapter.title.orEmpty().debugToken()}_reason_null" +
                    "_durationMs_${System.currentTimeMillis() - startedAt}"
            )
            return null
        }
        if (!hasDisplayableContent(content)) {
            AiBridgeTrace.event(
                "${eventPrefix}_rejected",
                sourceBook.title ?: chapter.book.name,
                "chapter_${bookChapter.title.orEmpty().debugToken()}_reason_empty_content" +
                    "_score_${content.report.qualityScore}_coherence_${content.report.coherenceScore}" +
                    "_cleaned_${content.report.cleanedLength}" +
                    "_durationMs_${System.currentTimeMillis() - startedAt}"
            )
            return null
        }
        val heading = if (routeChapterFast || currentReadFast && !firstChapterFast) {
            leadingChapterHeading(bookChapter.title, content.cleanedContent)
        } else {
            LeadingChapterHeading.Match(bookChapter.title.orEmpty())
        }
        if (heading is LeadingChapterHeading.Conflict) {
            AiBridgeTrace.event(
                "${eventPrefix}_rejected",
                sourceBook.title ?: chapter.book.name,
                AiBridgeTrace.fields(
                    "chapter" to bookChapter.title.orEmpty(),
                    "reason" to "heading_conflict",
                    "heading" to heading.line,
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
            return null
        }
        val readable = isReadableContent(content)
        if (heading is LeadingChapterHeading.None && !readable) {
            AiBridgeTrace.event(
                "${eventPrefix}_rejected",
                sourceBook.title ?: chapter.book.name,
                "chapter_${bookChapter.title.orEmpty().debugToken()}_reason_missing_heading_low_quality" +
                    "_score_${content.report.qualityScore}_coherence_${content.report.coherenceScore}" +
                    "_cleaned_${content.report.cleanedLength}" +
                    "_durationMs_${System.currentTimeMillis() - startedAt}"
            )
            return null
        }
        if (!readable) {
            AiBridgeTrace.event(
                "${eventPrefix}_quality_diagnostic",
                sourceBook.title ?: chapter.book.name,
                "chapter_${bookChapter.title.orEmpty().debugToken()}_score_${content.report.qualityScore}" +
                    "_coherence_${content.report.coherenceScore}_cleaned_${content.report.cleanedLength}" +
                    "_warnings_${content.report.warnings.joinToString(",").debugToken()}" +
                    "_durationMs_${System.currentTimeMillis() - startedAt}"
            )
        }
        sourceQualityRouter.recordContentResolved(chapter, content)
        AiBridgeTrace.event(
            "${eventPrefix}_trusted",
            sourceBook.title ?: chapter.book.name,
            "chapter_${bookChapter.title.orEmpty().debugToken()}_score_${content.report.qualityScore}" +
                "_coherence_${content.report.coherenceScore}_cleaned_${content.report.cleanedLength}" +
                "_displayIndex_${displayIndex}" +
                "_durationMs_${System.currentTimeMillis() - startedAt}"
        )
        return content
    }

    private fun immediateSingleTrustedContent(
        waterfall: BookContentWaterfall,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        chapter: SourceChapter,
        trusted: List<TrustedChapterContent>
    ): CleanContent? {
        if (trusted.size >= FIRST_DISPLAY_TRUSTED_SOURCE_COUNT) return null
        val singleTrusted = trusted.sortedWith(trustedChapterContentComparator).firstOrNull() ?: return null
        promoteResolvedBookInWaterfall(waterfall, singleTrusted.resolved)
        recordTrustedFingerprintContent(singleTrusted.chapter, singleTrusted.content)
        sourceQualityRouter.recordContentResolved(singleTrusted.chapter, singleTrusted.content)
        persistVerifiedTier(waterfall, tierShelfBookId(sourceBook))
        recordDisplayedContentSource(
            waterfall,
            bookChapter,
            singleTrusted.resolved,
            singleTrusted.chapter,
            "reading-single-trusted-content"
        )
        AiBridgeTrace.event(
            "source_content_single_trusted_display",
            sourceBook.title ?: chapter.book.name,
            "chapter_${bookChapter.title.orEmpty().debugToken()}" +
                "_source_${sourceLabel(singleTrusted.resolved.book).debugToken()}" +
                "_score_${singleTrusted.content.report.qualityScore}" +
                "_coherence_${singleTrusted.content.report.coherenceScore}" +
                "_cleaned_${singleTrusted.content.report.cleanedLength}" +
                "_trusted_${trusted.size}_required_${FIRST_DISPLAY_TRUSTED_SOURCE_COUNT}"
        )
        markDisplayedChapterReadable(
            sourceBook,
            bookChapter,
            singleTrusted.content,
            sourceLabel(singleTrusted.resolved.book),
            trusted.size
        )
        return singleTrusted.content
    }

    private fun shouldDeferSingleTrustedContentForHiddenMark(
        bookChapter: TxtChapter,
        trusted: List<TrustedChapterContent>
    ): Boolean {
        if (trusted.size != 1) return false
        if (!hasHiddenSourceIntegrityMark(bookChapter)) return false
        val content = trusted.single().content
        if (!hasDisplayableContent(content)) return false
        val heading = leadingChapterHeading(bookChapter.title, content.cleanedContent)
        return heading !is LeadingChapterHeading.Match
    }

    private fun traceSingleTrustedContentDeferred(
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        chapter: SourceChapter,
        trusted: TrustedChapterContent
    ) {
        AiBridgeTrace.event(
            "source_content_single_trusted_deferred",
            sourceBook.title ?: chapter.book.name,
            AiBridgeTrace.fields(
                "chapter" to bookChapter.title.orEmpty(),
                "source" to sourceLabel(trusted.resolved.book),
                "reason" to "hidden-mark-needs-second-source",
                "score" to trusted.content.report.qualityScore,
                "coherence" to trusted.content.report.coherenceScore,
                "cleaned" to trusted.content.report.cleanedLength
            )
        )
    }

    private fun recordDisplayedContentSource(
        waterfall: BookContentWaterfall,
        bookChapter: TxtChapter,
        resolved: ResolvedSourceBook,
        chapter: SourceChapter,
        reason: String
    ) {
        val changed = SourceEngineCatalogMarkRegistry.recordDisplayedContentSource(
            bookChapter,
            chapter,
            sourceLabel(resolved.book)
        )
        val analysisEnabled = wrongChapterAnalysisEnabled()
        val restored = if (analysisEnabled) {
            restoreCachedV8MarksForResolvedBook(
                resolved = resolved,
                reason = reason,
                phase = "displayed-content",
                waterfall = waterfall,
                scope = V8ValidationScope.READING_LIGHT
            )
        } else {
            false
        }
        if (analysisEnabled && !restored) {
            scheduleV8ValidationForResolvedBooks(
                waterfall = waterfall,
                resolvedBooks = listOf(resolved),
                reason = reason,
                priority = V8ValidationPriority.BACKGROUND,
                scope = V8ValidationScope.READING_LIGHT
            )
        }
        AiBridgeTrace.event(
            "source_content_display_source_recorded",
            resolved.detail.name,
            AiBridgeTrace.fields(
                "chapter" to bookChapter.title.orEmpty(),
                "source" to sourceLabel(resolved.book),
                "changed" to changed,
                "cachedMarksRestored" to restored,
                "trigger" to reason
            )
        )
    }

    private fun markDisplayedChapterReadable(
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        content: CleanContent,
        resolvedSourceLabel: String,
        trustedEvidenceCount: Int
    ) {
        if (!hasDisplayableContent(content)) return
        val heading = leadingChapterHeading(bookChapter.title, content.cleanedContent)
        val skipReason = when {
            !hasHiddenSourceIntegrityMark(bookChapter) -> "not-hidden-mark"
            heading is LeadingChapterHeading.Match -> null
            heading is LeadingChapterHeading.Conflict -> "heading-conflict-without-strong-evidence"
            else -> "missing-heading"
        }
        if (skipReason != null) {
            AiBridgeTrace.event(
                "source_content_chapter_mark_verify_skipped",
                sourceBook.title.orEmpty(),
                AiBridgeTrace.fields(
                    "chapter" to bookChapter.title.orEmpty(),
                    "reason" to skipReason,
                    "state" to bookChapter.sourceIntegrityState.orEmpty(),
                    "source" to resolvedSourceLabel,
                    "score" to content.report.qualityScore,
                    "coherence" to content.report.coherenceScore,
                    "cleaned" to content.report.cleanedLength,
                    "trustedEvidence" to trustedEvidenceCount
                )
            )
            return
        }
        val changed = SourceEngineCatalogMarkRegistry.recordReadableContent(bookChapter)
        AiBridgeTrace.event(
            "source_content_chapter_mark_verified",
            sourceBook.title.orEmpty(),
            AiBridgeTrace.fields(
                "chapter" to bookChapter.title.orEmpty(),
                "changed" to changed,
                "state" to bookChapter.sourceIntegrityState.orEmpty(),
                "source" to resolvedSourceLabel,
                "score" to content.report.qualityScore,
                "coherence" to content.report.coherenceScore,
                "cleaned" to content.report.cleanedLength,
                "trustedEvidence" to trustedEvidenceCount
            )
        )
    }

    private fun hasHiddenSourceIntegrityMark(bookChapter: TxtChapter): Boolean {
        return SourceEngineCatalogMarkRegistry.hasHiddenSourceIntegrityMark(bookChapter)
    }

    private fun isV9AnalyzerAvailable(): Boolean {
        return v9AnalyzerProvider != null || SourceEngineV8BgeModelProvider.isV9ModelBundled()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <R> withV9Analyzer(block: (V9ChapterAnalyzer) -> R): R? {
        val provider = v9AnalyzerProvider
        if (provider != null) {
            return provider.invoke { analyzer ->
                cachedV9Thresholds = analyzer.thresholds
                block(analyzer)
            } as R?
        }
        if (!SourceEngineV8BgeModelProvider.isV9ModelBundled()) return null
        return runCatching {
            SourceEngineV8BgeModelProvider.useChapterAnalyzer { analyzer ->
                cachedV9Thresholds = analyzer.thresholds
                block(analyzer)
            }
        }.getOrNull()
    }

    private fun resolvedV9MemoryStore(): V9BookMemoryStore? {
        return v9BookMemoryStore ?: SourceEngineV8BgeModelProvider.appContextOrNull()?.let(::V9BookMemoryFileStore)
    }

    private data class V9SurgicalRepairOutcome(
        val repaired: Boolean,
        val text: String,
        val progressivePrefix: Boolean
    )

    private suspend fun tryRepairMarkedChapterWithV9(
        bookId: String?,
        chapter: SourceChapter,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        primaryCleanText: String
    ): String? {
        val outcome = runV9ChapterSurgicalRepair(
            bookId = bookId,
            chapter = chapter,
            sourceBook = sourceBook,
            bookChapter = bookChapter,
            primaryCleanText = primaryCleanText,
            forceHiddenRepair = true
        ) ?: return null
        return if (outcome.repaired) outcome.text else null
    }

    private suspend fun runV9ChapterSurgicalRepair(
        bookId: String?,
        chapter: SourceChapter,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        primaryCleanText: String,
        forceHiddenRepair: Boolean
    ): V9SurgicalRepairOutcome? {
        if (!wrongChapterAnalysisEnabled()) return null
        val paragraphs = V9CognitiveChapterValidator.splitCleanParagraphs(primaryCleanText)
        if (paragraphs.isEmpty()) return null

        val bookTitle = (chapter.book.name.takeIf { it.isNotBlank() } ?: sourceBook.title.orEmpty()).trim()
        val bookAuthor = (chapter.book.author.takeIf { it.isNotBlank() } ?: sourceBook.author.orEmpty()).trim()
        val memoryKey = V9CognitiveChapterValidator.buildBookMemoryKey(
            sourceKey = v9MemorySourceKey(chapter.book),
            title = bookTitle,
            author = bookAuthor
        )
        val snapshot = runCatching { resolvedV9MemoryStore()?.load(memoryKey) }.getOrNull()
        val memStyleIn = snapshot?.memStyle ?: FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE)
        val memPlotIn = snapshot?.memPlot ?: FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE)

        val prevTail = readVerifiedCleanPrevTailForV9(
            bookId = bookId,
            sourceBook = sourceBook,
            chapter = chapter,
            bookChapter = bookChapter
        )

        val cachedDiag = v9ParagraphDiagnostics[sourceBookKey(chapter.book)]?.get(chapter.index)
            ?.takeIf { it.paraContamProbs.size == paragraphs.size }
        if (cachedDiag != null) {
            if (!forceHiddenRepair && cachedDiag.branchState != V9BranchState.CIRCUIT_BROKEN) {
                AiBridgeTrace.event(
                    "source_v9_foreground_repair_diag_reused",
                    bookTitle,
                    AiBridgeTrace.fields(
                        "chapter" to chapter.index,
                        "branch" to cachedDiag.branchState.name,
                        "action" to "skip_clean"
                    )
                )
                return null
            }
            if (cachedDiag.branchState == V9BranchState.CIRCUIT_BROKEN) {
                val v9Thresholds = cachedV9Thresholds ?: withV9Analyzer { it.thresholds } ?: V9ModelThresholds.V10_CALIBRATED
                val hasContamRun = V9CognitiveChapterValidator.maxContiguousContamRun(
                    cachedDiag.paraContamProbs,
                    v9Thresholds.paraContamThreshold
                ) >= maxOf(2, paragraphs.size / 4)
                val useSpliceCut = cachedDiag.hasMidSplice || (cachedDiag.cutParaIndex != null && hasContamRun)
                val effectiveParaContamProbs = if (useSpliceCut) {
                    cachedDiag.paraContamProbs
                } else {
                    FloatArray(paragraphs.size)
                }
                val stitcher = V9SurgicalChapterStitcher(V9StitcherConfig.fromThresholds(v9Thresholds))
                val repairPlan = stitcher.planRepair(
                    paragraphs = paragraphs,
                    paraContamProbs = effectiveParaContamProbs,
                    cutParaIndex = if (useSpliceCut) cachedDiag.cutParaIndex else null,
                    soupIndex = cachedDiag.soupProb,
                    chapterState = V9BranchState.CIRCUIT_BROKEN
                )
                AiBridgeTrace.event(
                    "source_v9_foreground_repair_diag_reused",
                    bookTitle,
                    AiBridgeTrace.fields(
                        "chapter" to chapter.index,
                        "branch" to cachedDiag.branchState.name,
                        "action" to repairPlan.action.name,
                        "cut" to cachedDiag.cutParaIndex
                    )
                )
                if (repairPlan.action == V9RepairAction.NONE) {
                    return null
                }
                val prefixEnd = repairPlan.healthyPrefixEndPara
                val healthyPrefixText = if (
                    repairPlan.action == V9RepairAction.SUFFIX_GRAFT &&
                    prefixEnd != null &&
                    prefixEnd in 3..paragraphs.size
                ) {
                    paragraphs.subList(0, prefixEnd).joinToString("\n")
                } else {
                    null
                }
                val hotReplaceListener = v9ChapterHotReplacedListener
                val canProgressivelyStreamPrefix = enableV9ProgressivePrefixDisplay &&
                    hotReplaceListener != null &&
                    bookChapter.sourceEngineCurrentReadRequest &&
                    repairPlan.action == V9RepairAction.SUFFIX_GRAFT &&
                    healthyPrefixText != null
                if (canProgressivelyStreamPrefix) {
                    val targetBookId = sourceBook.get_id()?.takeIf { it.isNotBlank() } ?: bookId
                    v8BackgroundScope.launch {
                        val asyncOutcome = executeV9AlternateStitch(
                            stitcher = stitcher,
                            paragraphs = paragraphs,
                            repairPlan = repairPlan,
                            chapter = chapter,
                            sourceBook = sourceBook,
                            bookChapter = bookChapter,
                            memStyleIn = memStyleIn,
                            memPlotIn = memPlotIn,
                            prevTail = prevTail
                        ) ?: return@launch
                        val stitched = asyncOutcome.stitchResult.stitchedText ?: return@launch
                        if (asyncOutcome.stitchResult.status == V9StitchStatus.SUFFIX_GRAFTED ||
                            asyncOutcome.stitchResult.status == V9StitchStatus.REPLACED_WHOLE_CHAPTER
                        ) {
                            finalizeRepairedChapter(
                                bookId = targetBookId,
                                sourceBook = sourceBook,
                                bookChapter = bookChapter,
                                stitchedText = stitched,
                                outcome = asyncOutcome,
                                hotReplaceListener = hotReplaceListener
                            )
                        }
                    }
                    return V9SurgicalRepairOutcome(
                        repaired = true,
                        text = healthyPrefixText!!,
                        progressivePrefix = true
                    )
                }
                val syncOutcome = executeV9AlternateStitch(
                    stitcher = stitcher,
                    paragraphs = paragraphs,
                    repairPlan = repairPlan,
                    chapter = chapter,
                    sourceBook = sourceBook,
                    bookChapter = bookChapter,
                    memStyleIn = memStyleIn,
                    memPlotIn = memPlotIn,
                    prevTail = prevTail
                ) ?: return null
                val stitched = syncOutcome.stitchResult.stitchedText
                return if ((syncOutcome.stitchResult.status == V9StitchStatus.SUFFIX_GRAFTED ||
                        syncOutcome.stitchResult.status == V9StitchStatus.REPLACED_WHOLE_CHAPTER) &&
                    stitched != null
                ) {
                    finalizeRepairedChapter(
                        bookId = bookId,
                        sourceBook = sourceBook,
                        bookChapter = bookChapter,
                        stitchedText = stitched,
                        outcome = syncOutcome,
                        hotReplaceListener = null
                    )
                    V9SurgicalRepairOutcome(repaired = true, text = stitched, progressivePrefix = false)
                } else {
                    null
                }
            }
        }

        // Cold-restart fast path: reuse persisted V10 spliceCut/WHOLE_CHAPTER_FOREIGN_TEXT metadata
        // without re-running a redundant ~450 ms primary ONNX pass.
        if (forceHiddenRepair) {
            val persistedPlan = parsePersistedV10RepairPlan(bookChapter.sourceIntegrityReason, paragraphs)
            if (persistedPlan != null && persistedPlan.action != V9RepairAction.NONE) {
                val v9Thresholds = cachedV9Thresholds ?: withV9Analyzer { it.thresholds } ?: V9ModelThresholds.V10_CALIBRATED
                val stitcher = V9SurgicalChapterStitcher(V9StitcherConfig.fromThresholds(v9Thresholds))
                AiBridgeTrace.event(
                    "source_v9_foreground_repair_persisted_plan_reused",
                    bookTitle,
                    AiBridgeTrace.fields(
                        "chapter" to chapter.index,
                        "action" to persistedPlan.action.name,
                        "cut" to persistedPlan.cutParaIndex,
                        "prefixEnd" to persistedPlan.healthyPrefixEndPara
                    )
                )
                val prefixEnd = persistedPlan.healthyPrefixEndPara
                val healthyPrefixText = if (
                    persistedPlan.action == V9RepairAction.SUFFIX_GRAFT &&
                    prefixEnd != null &&
                    prefixEnd in 3..paragraphs.size
                ) {
                    paragraphs.subList(0, prefixEnd).joinToString("\n")
                } else {
                    null
                }
                val hotReplaceListener = v9ChapterHotReplacedListener
                val canProgressivelyStreamPrefix = enableV9ProgressivePrefixDisplay &&
                    hotReplaceListener != null &&
                    bookChapter.sourceEngineCurrentReadRequest &&
                    persistedPlan.action == V9RepairAction.SUFFIX_GRAFT &&
                    healthyPrefixText != null
                if (canProgressivelyStreamPrefix) {
                    val targetBookId = sourceBook.get_id()?.takeIf { it.isNotBlank() } ?: bookId
                    v8BackgroundScope.launch {
                        val asyncOutcome = executeV9AlternateStitch(
                            stitcher = stitcher,
                            paragraphs = paragraphs,
                            repairPlan = persistedPlan,
                            chapter = chapter,
                            sourceBook = sourceBook,
                            bookChapter = bookChapter,
                            memStyleIn = memStyleIn,
                            memPlotIn = memPlotIn,
                            prevTail = prevTail
                        ) ?: return@launch
                        val stitched = asyncOutcome.stitchResult.stitchedText ?: return@launch
                        if (asyncOutcome.stitchResult.status == V9StitchStatus.SUFFIX_GRAFTED ||
                            asyncOutcome.stitchResult.status == V9StitchStatus.REPLACED_WHOLE_CHAPTER
                        ) {
                            finalizeRepairedChapter(
                                bookId = targetBookId,
                                sourceBook = sourceBook,
                                bookChapter = bookChapter,
                                stitchedText = stitched,
                                outcome = asyncOutcome,
                                hotReplaceListener = hotReplaceListener
                            )
                        }
                    }
                    return V9SurgicalRepairOutcome(
                        repaired = true,
                        text = healthyPrefixText!!,
                        progressivePrefix = true
                    )
                }
                val syncOutcome = executeV9AlternateStitch(
                    stitcher = stitcher,
                    paragraphs = paragraphs,
                    repairPlan = persistedPlan,
                    chapter = chapter,
                    sourceBook = sourceBook,
                    bookChapter = bookChapter,
                    memStyleIn = memStyleIn,
                    memPlotIn = memPlotIn,
                    prevTail = prevTail
                ) ?: return null
                val stitched = syncOutcome.stitchResult.stitchedText
                return if ((syncOutcome.stitchResult.status == V9StitchStatus.SUFFIX_GRAFTED ||
                        syncOutcome.stitchResult.status == V9StitchStatus.REPLACED_WHOLE_CHAPTER) &&
                    stitched != null
                ) {
                    finalizeRepairedChapter(
                        bookId = bookId,
                        sourceBook = sourceBook,
                        bookChapter = bookChapter,
                        stitchedText = stitched,
                        outcome = syncOutcome,
                        hotReplaceListener = null
                    )
                    V9SurgicalRepairOutcome(repaired = true, text = stitched, progressivePrefix = false)
                } else {
                    null
                }
            }
        }

        val inspection = withV9Analyzer { analyzer ->
            val analysis = analyzer.analyzeChapter(
                prevTail = prevTail,
                paragraphs = paragraphs,
                nextHead = null,
                memStyleIn = memStyleIn,
                memPlotIn = memPlotIn
            )
            val gate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
                chapterIndex = chapter.index,
                cleanText = primaryCleanText,
                analysis = analysis,
                thresholds = analyzer.thresholds,
                snapshot = snapshot
            )
            Triple(analysis, gate, analyzer.thresholds)
        } ?: return null

        val (analysis, gate, v9Thresholds) = inspection
        if (!forceHiddenRepair && !gate.shouldTriggerRepair) {
            return null
        }

        val stitcher = V9SurgicalChapterStitcher(V9StitcherConfig.fromThresholds(v9Thresholds))
        val hasConfirmedSplice = gate.observationEval.observation.hasMidSplice
        val effectiveParaContamProbs = if (hasConfirmedSplice) {
            analysis.paraContamProbs
        } else {
            FloatArray(paragraphs.size)
        }
        val repairPlan = stitcher.planRepair(
            paragraphs = paragraphs,
            paraContamProbs = effectiveParaContamProbs,
            cutParaIndex = if (hasConfirmedSplice) analysis.cutParaIndex else null,
            soupIndex = analysis.soupProb,
            chapterState = if (gate.shouldTriggerRepair || forceHiddenRepair) {
                V9BranchState.CIRCUIT_BROKEN
            } else {
                gate.branchState
            }
        )
        if (repairPlan.action == V9RepairAction.NONE) {
            return null
        }

        val prefixEnd = repairPlan.healthyPrefixEndPara
        val healthyPrefixText = if (
            repairPlan.action == V9RepairAction.SUFFIX_GRAFT &&
            prefixEnd != null &&
            prefixEnd in 3..paragraphs.size
        ) {
            paragraphs.subList(0, prefixEnd).joinToString("\n")
        } else {
            null
        }

        val hotReplaceListener = v9ChapterHotReplacedListener
        val canProgressivelyStreamPrefix = enableV9ProgressivePrefixDisplay &&
            hotReplaceListener != null &&
            bookChapter.sourceEngineCurrentReadRequest &&
            repairPlan.action == V9RepairAction.SUFFIX_GRAFT &&
            healthyPrefixText != null

        if (canProgressivelyStreamPrefix) {
            val targetBookId = sourceBook.get_id()?.takeIf { it.isNotBlank() } ?: bookId
            v8BackgroundScope.launch {
                val asyncOutcome = executeV9AlternateStitch(
                    stitcher = stitcher,
                    paragraphs = paragraphs,
                    repairPlan = repairPlan,
                    chapter = chapter,
                    sourceBook = sourceBook,
                    bookChapter = bookChapter,
                    memStyleIn = memStyleIn,
                    memPlotIn = memPlotIn,
                    prevTail = prevTail
                ) ?: return@launch
                val stitched = asyncOutcome.stitchResult.stitchedText ?: return@launch
                if (asyncOutcome.stitchResult.status == V9StitchStatus.SUFFIX_GRAFTED ||
                    asyncOutcome.stitchResult.status == V9StitchStatus.REPLACED_WHOLE_CHAPTER
                ) {
                    finalizeRepairedChapter(
                        bookId = targetBookId,
                        sourceBook = sourceBook,
                        bookChapter = bookChapter,
                        stitchedText = stitched,
                        outcome = asyncOutcome,
                        hotReplaceListener = hotReplaceListener
                    )
                }
            }
            return V9SurgicalRepairOutcome(
                repaired = true,
                text = healthyPrefixText!!,
                progressivePrefix = true
            )
        }

        val syncOutcome = executeV9AlternateStitch(
            stitcher = stitcher,
            paragraphs = paragraphs,
            repairPlan = repairPlan,
            chapter = chapter,
            sourceBook = sourceBook,
            bookChapter = bookChapter,
            memStyleIn = memStyleIn,
            memPlotIn = memPlotIn,
            prevTail = prevTail
        ) ?: return null

        val stitched = syncOutcome.stitchResult.stitchedText
        return if ((syncOutcome.stitchResult.status == V9StitchStatus.SUFFIX_GRAFTED ||
                syncOutcome.stitchResult.status == V9StitchStatus.REPLACED_WHOLE_CHAPTER) &&
            stitched != null
        ) {
            finalizeRepairedChapter(
                bookId = bookId,
                sourceBook = sourceBook,
                bookChapter = bookChapter,
                stitchedText = stitched,
                outcome = syncOutcome,
                hotReplaceListener = null
            )
            V9SurgicalRepairOutcome(repaired = true, text = stitched, progressivePrefix = false)
        } else {
            null
        }
    }

    private data class V9AlternateStitchOutcome(
        val stitchResult: V9StitchResult,
        val matchedResolved: ResolvedSourceBook?,
        val matchedChapter: SourceChapter?
    )

    private fun readCachedCleanChapterText(
        bookId: String?,
        sourceBook: CollBookBean,
        currentChapter: SourceChapter,
        currentBookChapter: TxtChapter,
        targetChapterIndex: Int
    ): String? {
        if (targetChapterIndex < 0) return null
        val cacheBookIds = resolveChapterCacheBookIds(
            bookId = bookId,
            collBookBean = sourceBook,
            sourceBook = currentChapter.book
        )
        val bookChapters = sourceBook.getBookChapters().orEmpty()
        val neighborBean = findNeighborBookChapterBean(
            bookChapters = bookChapters,
            currentChapter = currentChapter,
            currentBookChapter = currentBookChapter,
            targetChapterIndex = targetChapterIndex
        )
        if (neighborBean != null && neighborBean.link != currentBookChapter.link) {
            val contiguous = V9CognitiveChapterValidator.areChaptersOrdinalContiguous(
                prevTitle = neighborBean.title.orEmpty(),
                prevIndex = targetChapterIndex,
                currentTitle = currentChapter.name,
                currentIndex = currentChapter.index
            )
            if (!contiguous) return null
            val blockedByUnrepairedMark = neighborBean.sourceIntegrityState in setOf(
                V8ChapterMarkState.WRONG.name,
                V8ChapterMarkState.NON_STORY.name,
                V8ChapterMarkState.BAD_EXTRACTION.name,
                V8ChapterMarkState.INCONCLUSIVE.name
            ) && !SourceEngineCatalogMarkRegistry.isRuntimeReadableContent(neighborBean.link)
            if (blockedByUnrepairedMark) return null
            readDiskCachedChapterText(cacheBookIds, neighborBean.title, neighborBean.link)?.let { return it }
            val payload = neighborBean.link
                ?.takeIf(SourceEngineBookRoute::isChapterId)
                ?.let { link -> runCatching { SourceEngineBookRoute.decodeChapterId(link) }.getOrNull() }
            if (payload != null) {
                val probeKey = listOf(
                    payload.sourceUrl.trim() + "\n" + payload.bookUrl.trim(),
                    payload.index.toString(),
                    payload.chapterUrl
                ).joinToString("\n")
                readSharedProbeCachedCleanText(probeKey)?.let { return it }
            }
        }

        val currentSourceBookKey = sourceBookKey(currentChapter.book)
        val waterfall = bookContentWaterfallCache[bookWaterfallKey(currentChapter.book)]
        val resolved = waterfall?.let { wf ->
            synchronized(wf.resolvedBooks) { wf.resolvedBooks[currentSourceBookKey] }
                ?: verifiedBooksSnapshot(wf).firstOrNull { sourceBookKey(it.book) == currentSourceBookKey }
        }
        val neighborSourceChapter = resolved?.let { res ->
            findNeighborSourceChapter(res, currentChapter, targetChapterIndex)
        }
        if (neighborSourceChapter != null && neighborSourceChapter.chapterUrl != currentChapter.chapterUrl) {
            val contiguous = V9CognitiveChapterValidator.areChaptersOrdinalContiguous(
                prevTitle = neighborSourceChapter.name,
                prevIndex = neighborSourceChapter.index,
                currentTitle = currentChapter.name,
                currentIndex = currentChapter.index
            )
            if (!contiguous) return null
            val neighborLink = SourceEngineBookRoute.chapterId(neighborSourceChapter)
            val neighborMarkState = resolved.let { res ->
                v8ChapterMarks[v8ValidationKey(res)]?.get(neighborSourceChapter.index)?.state
            }
            val blockedByUnrepairedMark = neighborMarkState != null &&
                neighborMarkState != V8ChapterMarkState.NORMAL &&
                !SourceEngineCatalogMarkRegistry.isRuntimeReadableContent(neighborLink)
            if (blockedByUnrepairedMark) return null
            readDiskCachedChapterText(cacheBookIds, neighborSourceChapter.name, neighborLink)?.let { return it }
            val probeKey = listOf(
                sourceBookKey(neighborSourceChapter.book),
                neighborSourceChapter.index.toString(),
                neighborSourceChapter.chapterUrl
            ).joinToString("\n")
            readSharedProbeCachedCleanText(probeKey)?.let { return it }
        }

        return null
    }

    private fun findNeighborBookChapterBean(
        bookChapters: List<BookChapterBean>,
        currentChapter: SourceChapter,
        currentBookChapter: TxtChapter,
        targetChapterIndex: Int
    ): BookChapterBean? {
        if (bookChapters.isEmpty()) return null
        bookChapters.firstOrNull { bean ->
            val link = bean.link ?: return@firstOrNull false
            SourceEngineBookRoute.isChapterId(link) &&
                runCatching { SourceEngineBookRoute.decodeChapterId(link).index }.getOrNull() == targetChapterIndex
        }?.let { return it }
        return bookChapters.firstOrNull { bean ->
            val link = bean.link
            val decodedIndex = link
                ?.takeIf(SourceEngineBookRoute::isChapterId)
                ?.let { runCatching { SourceEngineBookRoute.decodeChapterId(it).index }.getOrNull() }
            decodedIndex == null && bean.start.toInt() == targetChapterIndex
        }
    }

    private fun findNeighborSourceChapter(
        resolved: ResolvedSourceBook,
        currentChapter: SourceChapter,
        targetChapterIndex: Int
    ): SourceChapter? {
        val preferredSourceUrl = currentChapter.source.sourceUrl
        val flattened = resolved.catalog.chapters.mapNotNull { canonical ->
            canonical.sourceChapters.firstOrNull { it.source.sourceUrl == preferredSourceUrl }
                ?: canonical.sourceChapters.firstOrNull()
        }
        return flattened.firstOrNull { it.index == targetChapterIndex }
    }

    private fun readDiskCachedChapterText(
        cacheBookIds: List<String>,
        chapterTitle: String?,
        chapterLink: String?
    ): String? {
        if (chapterLink.isNullOrBlank() && chapterTitle.isNullOrBlank()) return null
        for (cid in cacheBookIds) {
            val file = resolveDiskChapterFile(cid, chapterTitle, chapterLink) ?: continue
            if (file.isFile && file.length() > 0L) {
                val text = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull()
                if (!text.isNullOrBlank()) return text
            }
        }
        return null
    }

    private fun readSharedProbeCachedCleanText(cacheKey: String): String? {
        val now = System.currentTimeMillis()
        synchronized(v8SharedProbeLock) {
            val entry = v8SharedProbeCache[cacheKey] ?: return null
            if (now - entry.cachedAtMs > V8_PROBE_CACHE_TTL_MS || entry.probe.fetchFailed) return null
            return entry.probe.readableCleanedContent?.trim()?.takeIf { it.isNotBlank() }
        }
    }

    private fun readSharedProbeCachedCleanTextByPrefix(keyPrefix: String): String? {
        val now = System.currentTimeMillis()
        synchronized(v8SharedProbeLock) {
            for ((key, entry) in v8SharedProbeCache) {
                if (!key.startsWith(keyPrefix)) continue
                if (now - entry.cachedAtMs > V8_PROBE_CACHE_TTL_MS || entry.probe.fetchFailed) continue
                val clean = entry.probe.readableCleanedContent?.trim()
                if (!clean.isNullOrBlank()) return clean
            }
            return null
        }
    }

    private suspend fun executeV9AlternateStitch(
        stitcher: V9SurgicalChapterStitcher,
        paragraphs: List<String>,
        repairPlan: com.ldp.reader.sourceengine.content.v9.V9RepairPlan,
        chapter: SourceChapter,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        memStyleIn: FloatArray,
        memPlotIn: FloatArray,
        prevTail: String? = null
    ): V9AlternateStitchOutcome? {
        val waterfall = rememberBookContentWaterfall(chapter.book)
        loadPersistedTierIntoWaterfall(waterfall, tierShelfBookId(sourceBook))
        val primarySourceKey = sourceBookKey(chapter.book)
        val primaryHost = V8CrossSourceVerifier.normalizeHost(chapter.book.source.sourceUrl)
        val primarySourceName = chapter.book.source.sourceName
        val primaryResolved = synchronized(waterfall.resolvedBooks) {
            waterfall.resolvedBooks[primarySourceKey]
        } ?: ResolvedSourceBook(
            book = chapter.book,
            detail = SourceBookDetail(
                book = chapter.book,
                name = sourceBook.title ?: chapter.book.name,
                author = sourceBook.author ?: chapter.book.author,
                coverUrl = chapter.book.coverUrl,
                intro = chapter.book.intro,
                kind = chapter.book.kind,
                lastChapter = chapter.book.lastChapter,
                tocUrl = chapter.book.bookUrl
            ),
            catalog = CanonicalChapterList(
                chapters = listOf(
                    CanonicalChapter(
                        key = chapter.chapterUrl,
                        displayTitle = chapter.name,
                        ordinal = chapterNormalizer.normalize(chapter.name).ordinal,
                        sourceChapters = listOf(chapter)
                    )
                ),
                duplicateCount = 0,
                missingOrdinalRanges = emptyList()
            ),
            routeId = SourceEngineBookRoute.bookId(chapter.book, emptyList())
        )
        val alternateBooks = collectCrossSourceAlternateBooks(
            waterfall = waterfall,
            resolved = primaryResolved,
            primarySourceKey = primarySourceKey,
            primaryHost = primaryHost,
            primarySourceName = primarySourceName
        )
        if (alternateBooks.isEmpty()) return null

        val primaryTitle = chapter.name.ifBlank { bookChapter.title.orEmpty() }
        val primaryNorm = chapterNormalizer.normalize(primaryTitle)
        val primarySub = V8CrossSourceVerifier.extractSubtitleKey(primaryTitle)
        val primaryOrdinal = primaryNorm.ordinal

        data class CandidateFetchTarget(
            val resolved: ResolvedSourceBook,
            val altChapter: SourceChapter,
            val proxyIndex: Int,
            val priority: Int
        )

        val fetchTargets = ArrayList<CandidateFetchTarget>()
        for (alt in alternateBooks.take(V9_STITCH_MAX_ALT_BOOKS)) {
            val altChapters = alt.catalog.chapters.flatMap { canonical ->
                val url = alt.book.source.sourceUrl
                canonical.sourceChapters.filter { it.source.sourceUrl == url }.ifEmpty { canonical.sourceChapters }
            }
            val selectedForHost = LinkedHashMap<String, CandidateFetchTarget>()
            altChapters.forEach { altCh ->
                val sub = V8CrossSourceVerifier.extractSubtitleKey(altCh.name)
                val ord = chapterNormalizer.normalize(altCh.name).ordinal
                val inIndexWindow = abs(altCh.index - chapter.index) <= V9_CROSS_SOURCE_WINDOW_RADIUS
                val subMatch = primarySub.length >= 2 && sub.length >= 2 &&
                    (sub == primarySub || sub.contains(primarySub) || primarySub.contains(sub))
                val ordMatch = primaryOrdinal != null && ord != null &&
                    abs(ord - primaryOrdinal) <= V9_CROSS_SOURCE_WINDOW_RADIUS
                if (inIndexWindow || subMatch || ordMatch) {
                    val priority = when {
                        subMatch && ord == primaryOrdinal && primaryOrdinal != null -> 0
                        subMatch && ordMatch -> 1 + abs((ord ?: altCh.index) - (primaryOrdinal ?: chapter.index))
                        subMatch -> 20
                        ord == primaryOrdinal && primaryOrdinal != null -> 25
                        altCh.index == chapter.index -> 30
                        else -> 40 + abs(altCh.index - chapter.index)
                    }
                    val proxyIdx = if ((subMatch || ordMatch) && ord != null) ord else altCh.index
                    val existing = selectedForHost[altCh.chapterUrl]
                    if (existing == null || priority < existing.priority) {
                        selectedForHost[altCh.chapterUrl] = CandidateFetchTarget(alt, altCh, proxyIdx, priority)
                    }
                }
            }
            fetchTargets.addAll(
                selectedForHost.values
                    .sortedBy { it.priority }
                    .take(V9_STITCH_CANDIDATES_PER_HOST)
            )
        }
        if (fetchTargets.isEmpty()) return null

        val fetchedCandidates = coroutineScope {
            fetchTargets.map { target ->
                async {
                    val clean = try {
                        loadCleanContentInCurrentRequestWithTimeout(
                            target.altChapter,
                            V8_CROSS_SOURCE_PER_ALT_TIMEOUT_MS,
                            fingerprint = null,
                            expectedChapterTitle = target.altChapter.name
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        null
                    }
                    val text = clean?.takeIf(::hasDisplayableContent)?.cleanedContent ?: return@async null
                    val paras = V9CognitiveChapterValidator.splitCleanParagraphs(text)
                    if (paras.isEmpty()) return@async null
                    val candidate = V9AlternateChapterCandidate(
                        sourceHost = target.resolved.book.source.sourceUrl,
                        chapterIndex = target.proxyIndex,
                        chapterTitle = target.altChapter.name,
                        paragraphs = paras,
                        sourceName = target.resolved.book.source.sourceName,
                        chapterOrdinal = chapterNormalizer.normalize(target.altChapter.name).ordinal
                    )
                    Triple(target.resolved, target.altChapter, candidate)
                }
            }.awaitAll().filterNotNull()
        }
        if (fetchedCandidates.isEmpty()) return null

        val healthyPrefixParas = repairPlan.healthyPrefixEndPara?.let { end ->
            if (end in 1..paragraphs.size) paragraphs.subList(0, end) else emptyList()
        }.orEmpty()

        val effectiveAlignOrdinal = if (primaryOrdinal != null) primaryOrdinal else chapter.index
        val anchorMatch = stitcher.alignAlternateChapter(
            healthyPrefixParagraphs = healthyPrefixParas,
            primaryTitle = primaryTitle,
            primaryOrdinal = effectiveAlignOrdinal,
            candidateChapters = fetchedCandidates.map { it.third },
            primaryHost = primaryHost,
            primarySourceName = primarySourceName
        ) ?: return null

        val matchedTriple = fetchedCandidates.firstOrNull { (_, _, cand) -> cand === anchorMatch.candidateChapter }
        val stitchResult = stitcher.stitchAndVerify(
            primaryParagraphs = paragraphs,
            repairPlan = repairPlan,
            alternateParagraphs = anchorMatch.candidateChapter.paragraphs,
            anchorMatch = anchorMatch,
            seamVerifier = { seamWindowParas ->
                val flankWholeChapter = repairPlan.action == V9RepairAction.WHOLE_CHAPTER_REPLACE
                verifyV9SeamWindow(
                    seamParagraphs = seamWindowParas,
                    memStyleIn = memStyleIn,
                    memPlotIn = memPlotIn,
                    prevTail = if (flankWholeChapter) prevTail else null,
                    nextHead = null
                )
            }
        )
        return V9AlternateStitchOutcome(
            stitchResult = stitchResult,
            matchedResolved = matchedTriple?.first,
            matchedChapter = matchedTriple?.second
        )
    }

    private fun verifyV9SeamWindow(
        seamParagraphs: List<String>,
        memStyleIn: FloatArray,
        memPlotIn: FloatArray,
        prevTail: String? = null,
        nextHead: String? = null
    ): V9SeamVerification {
        val (analysis, th) = withV9Analyzer { analyzer ->
            analyzer.analyzeChapter(
                prevTail = prevTail,
                paragraphs = seamParagraphs,
                nextHead = null,
                memStyleIn = memStyleIn,
                memPlotIn = memPlotIn
            ) to analyzer.thresholds
        } ?: return V9SeamVerification(
            seamContamProb = 1f,
            soupIndex = 1f,
            cutTriggered = true,
            reason = "v9_analyzer_unavailable"
        )
        val maxContam = analysis.paraContamProbs.maxOrNull() ?: 0f
        val contamRun = V9CognitiveChapterValidator.maxContiguousContamRun(
            analysis.paraContamProbs,
            th.paraContamThreshold
        )
        val hasContamRun = analysis.paraContamProbs.isNotEmpty() &&
            contamRun >= maxOf(2, analysis.paraContamProbs.size / 4)
        val structProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] +
            analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
        val storyAnomProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] + structProb
        val cutTriggered = V9CognitiveChapterValidator.isCutTriggeringMidSplice(analysis, th) ||
            hasContamRun ||
            analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] >= th.foreignChapterProbThreshold ||
            analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] >= th.midSpliceProbThreshold ||
            storyAnomProb >= th.storyAnomalyProbThreshold
        val seamContamProb = maxOf(
            analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE],
            if (hasContamRun) maxContam else 0f
        )
        val soupIdx = maxOf(
            analysis.soupProb,
            analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
        )
        return V9SeamVerification(
            seamContamProb = seamContamProb,
            soupIndex = soupIdx,
            cutTriggered = cutTriggered,
            reason = if (cutTriggered) "v9_seam_cut_or_contam" else "v9_seam_clean"
        )
    }

    private fun finalizeRepairedChapter(
        bookId: String?,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        stitchedText: String,
        outcome: V9AlternateStitchOutcome,
        hotReplaceListener: ((SourceChapterHotReplaceEvent) -> Unit)?
    ) {
        val cacheBookId = bookId?.takeIf { it.isNotBlank() }
            ?: sourceBook.get_id()?.takeIf { it.isNotBlank() }
            ?: tierShelfBookId(sourceBook)
        overwriteRepairedChapterCache(cacheBookId, bookChapter, stitchedText)
        SourceEngineCatalogMarkRegistry.recordReadableContent(bookChapter)
        evictRepairedV9ParagraphDiagnostic(bookChapter)
        if (outcome.stitchResult.status == V9StitchStatus.REPLACED_WHOLE_CHAPTER &&
            outcome.matchedChapter != null &&
            outcome.matchedResolved != null
        ) {
            SourceEngineCatalogMarkRegistry.recordDisplayedContentSource(
                bookChapter,
                outcome.matchedChapter,
                sourceLabel(outcome.matchedResolved.book)
            )
        }
        AiBridgeTrace.state(
            "source_v9_chapter_repaired",
            sourceBook.title.orEmpty(),
            AiBridgeTrace.fields(
                "chapter" to bookChapter.title.orEmpty(),
                "status" to outcome.stitchResult.status.name,
                "cutPara" to outcome.stitchResult.cutParaIndex,
                "seamScore" to outcome.stitchResult.seamScore,
                "altHost" to outcome.stitchResult.sourceHost.orEmpty(),
                "asyncHotReplace" to (hotReplaceListener != null)
            )
        )
        hotReplaceListener?.invoke(
            SourceChapterHotReplaceEvent(
                bookId = cacheBookId,
                chapterIndex = bookChapter.start.toInt(),
                chapterLink = bookChapter.link,
                chapterTitle = bookChapter.title,
                updatedText = stitchedText,
                sourceHost = outcome.stitchResult.sourceHost
            )
        )
    }

    private fun readVerifiedCleanPrevTailForV9(
        bookId: String?,
        sourceBook: CollBookBean,
        chapter: SourceChapter,
        bookChapter: TxtChapter
    ): String? {
        val prevIdx = chapter.index - 1
        if (prevIdx < 0) return null
        val bookKey = sourceBookKey(chapter.book)
        val prevDiag = v9ParagraphDiagnostics[bookKey]?.get(prevIdx)
        if (prevDiag?.branchState == V9BranchState.CIRCUIT_BROKEN) {
            return null
        }
        val prevKnownMark = v8ChapterMarks.entries.firstOrNull { (k, _) ->
            k == bookKey || k.startsWith("$bookKey\n") || k.contains(chapter.book.bookUrl)
        }?.value?.get(prevIdx)
        if (prevKnownMark != null &&
            (prevKnownMark.state == V8ChapterMarkState.WRONG || prevKnownMark.state == V8ChapterMarkState.BAD_EXTRACTION)
        ) {
            return null
        }
        return readCachedCleanChapterText(
            bookId = bookId,
            sourceBook = sourceBook,
            currentChapter = chapter,
            currentBookChapter = bookChapter,
            targetChapterIndex = prevIdx
        )?.takeLast(V9CognitiveChapterValidator.DEFAULT_CONTEXT_SNIPPET_CHARS)
    }

    private fun parsePersistedV10RepairPlan(
        persistedReason: String?,
        paragraphs: List<String>
    ): V9RepairPlan? {
        val reason = persistedReason ?: return null
        if (!isCurrentSourceIntegrityReason(reason) || !reason.contains("v9 branch=CIRCUIT_BROKEN")) {
            return null
        }
        val spliceMatch = V9_SPLICE_CUT_REGEX.find(reason)
        if (spliceMatch != null) {
            val cutPara = spliceMatch.groupValues.getOrNull(1)?.toIntOrNull()
            val prefixEnd = spliceMatch.groupValues.getOrNull(2)?.toIntOrNull()
            if (cutPara != null && prefixEnd != null &&
                cutPara in 1..paragraphs.size && prefixEnd in 0..paragraphs.size
            ) {
                val nonBlankPrefix = paragraphs.subList(0, prefixEnd).count { it.isNotBlank() }
                return if (prefixEnd >= 3 && nonBlankPrefix >= 3 && prefixEnd < paragraphs.size) {
                    V9RepairPlan(
                        action = V9RepairAction.SUFFIX_GRAFT,
                        healthyPrefixEndPara = prefixEnd,
                        cutParaIndex = cutPara,
                        reason = "persisted_v10_splice_cut"
                    )
                } else {
                    V9RepairPlan(
                        action = V9RepairAction.WHOLE_CHAPTER_REPLACE,
                        healthyPrefixEndPara = null,
                        cutParaIndex = cutPara,
                        reason = "persisted_v10_splice_insufficient_prefix"
                    )
                }
            }
        }
        if (reason.contains("type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT.name}")) {
            return V9RepairPlan(
                action = V9RepairAction.WHOLE_CHAPTER_REPLACE,
                healthyPrefixEndPara = null,
                cutParaIndex = null,
                reason = "persisted_v10_whole_chapter_broken"
            )
        }
        return null
    }

    private fun evictRepairedV9ParagraphDiagnostic(bookChapter: TxtChapter) {
        val link = bookChapter.link?.takeIf(SourceEngineBookRoute::isChapterId) ?: return
        val payload = runCatching { SourceEngineBookRoute.decodeChapterId(link) }.getOrNull() ?: return
        val key = SourceEngineBookRoute.sourceBookKey(
            SourceEngineBookRoute.BookPayload(
                sourceUrl = payload.sourceUrl,
                bookUrl = payload.bookUrl,
                name = payload.bookName,
                author = payload.author,
                coverUrl = "",
                intro = "",
                kind = "",
                lastChapter = ""
            )
        )
        v9ParagraphDiagnostics[key]?.remove(payload.index)
    }

    private fun scheduleAsyncV10SuspendedArbitration(
        bookId: String?,
        chapter: SourceChapter,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        primaryCleanText: String
    ) {
        val dedupKey = "${sourceBookKey(chapter.book)}#${chapter.index}#${bookChapter.link.orEmpty()}"
        if (!activeV9SuspendedArbitrations.add(dedupKey)) return
        val targetBookId = sourceBook.get_id()?.takeIf { it.isNotBlank() } ?: bookId
        val primaryReason = bookChapter.sourceIntegrityReason.orEmpty()
        v8BackgroundScope.launch {
            try {
                if (!wrongChapterAnalysisEnabled()) return@launch
                val primaryParagraphs = V9CognitiveChapterValidator.splitCleanParagraphs(primaryCleanText)
                if (primaryParagraphs.isEmpty()) return@launch
                val waterfall = rememberBookContentWaterfall(chapter.book)
                loadPersistedTierIntoWaterfall(waterfall, tierShelfBookId(sourceBook))
                val primarySourceKey = sourceBookKey(chapter.book)
                val primaryHost = V8CrossSourceVerifier.normalizeHost(chapter.book.source.sourceUrl)
                val primarySourceName = chapter.book.source.sourceName
                val primaryResolved = synchronized(waterfall.resolvedBooks) {
                    waterfall.resolvedBooks[primarySourceKey]
                } ?: ResolvedSourceBook(
                    book = chapter.book,
                    detail = SourceBookDetail(
                        book = chapter.book,
                        name = sourceBook.title ?: chapter.book.name,
                        author = sourceBook.author ?: chapter.book.author,
                        coverUrl = chapter.book.coverUrl,
                        intro = chapter.book.intro,
                        kind = chapter.book.kind,
                        lastChapter = chapter.book.lastChapter,
                        tocUrl = chapter.book.bookUrl
                    ),
                    catalog = CanonicalChapterList(
                        chapters = listOf(
                            CanonicalChapter(
                                key = chapter.chapterUrl,
                                displayTitle = chapter.name,
                                ordinal = chapterNormalizer.normalize(chapter.name).ordinal,
                                sourceChapters = listOf(chapter)
                            )
                        ),
                        duplicateCount = 0,
                        missingOrdinalRanges = emptyList()
                    ),
                    routeId = SourceEngineBookRoute.bookId(chapter.book, emptyList())
                )
                val alternateBooks = collectCrossSourceAlternateBooks(
                    waterfall = waterfall,
                    resolved = primaryResolved,
                    primarySourceKey = primarySourceKey,
                    primaryHost = primaryHost,
                    primarySourceName = primarySourceName
                )
                if (alternateBooks.isEmpty()) return@launch

                val primaryTitle = chapter.name.ifBlank { bookChapter.title.orEmpty() }
                val primaryNorm = chapterNormalizer.normalize(primaryTitle)
                val primarySub = V8CrossSourceVerifier.extractSubtitleKey(primaryTitle)
                val primaryOrdinal = primaryNorm.ordinal

                data class ArbFetchTarget(
                    val resolved: ResolvedSourceBook,
                    val altChapter: SourceChapter,
                    val proxyIndex: Int,
                    val priority: Int
                )

                val fetchTargets = ArrayList<ArbFetchTarget>()
                for (alt in alternateBooks.take(V9_STITCH_MAX_ALT_BOOKS)) {
                    val altChapters = alt.catalog.chapters.flatMap { canonical ->
                        val url = alt.book.source.sourceUrl
                        canonical.sourceChapters.filter { it.source.sourceUrl == url }.ifEmpty { canonical.sourceChapters }
                    }
                    val selectedForHost = LinkedHashMap<String, ArbFetchTarget>()
                    altChapters.forEach { altCh ->
                        val sub = V8CrossSourceVerifier.extractSubtitleKey(altCh.name)
                        val ord = chapterNormalizer.normalize(altCh.name).ordinal
                        val inIndexWindow = abs(altCh.index - chapter.index) <= V9_CROSS_SOURCE_WINDOW_RADIUS
                        val subMatch = primarySub.length >= 2 && sub.length >= 2 &&
                            (sub == primarySub || sub.contains(primarySub) || primarySub.contains(sub))
                        val ordMatch = primaryOrdinal != null && ord != null &&
                            abs(ord - primaryOrdinal) <= V9_CROSS_SOURCE_WINDOW_RADIUS
                        if (inIndexWindow || subMatch || ordMatch) {
                            val priority = when {
                                subMatch && ord == primaryOrdinal && primaryOrdinal != null -> 0
                                subMatch && ordMatch -> 1 + abs((ord ?: altCh.index) - (primaryOrdinal ?: chapter.index))
                                subMatch -> 20
                                ord == primaryOrdinal && primaryOrdinal != null -> 25
                                altCh.index == chapter.index -> 30
                                else -> 40 + abs(altCh.index - chapter.index)
                            }
                            val proxyIdx = if ((subMatch || ordMatch) && ord != null) ord else altCh.index
                            val existing = selectedForHost[altCh.chapterUrl]
                            if (existing == null || priority < existing.priority) {
                                selectedForHost[altCh.chapterUrl] = ArbFetchTarget(alt, altCh, proxyIdx, priority)
                            }
                        }
                    }
                    fetchTargets.addAll(
                        selectedForHost.values
                            .sortedBy { it.priority }
                            .take(V9_STITCH_CANDIDATES_PER_HOST)
                    )
                }
                if (fetchTargets.isEmpty()) return@launch

                val fetchedCandidates = coroutineScope {
                    fetchTargets.map { target ->
                        async {
                            val clean = try {
                                loadCleanContentWithTimeout(
                                    target.altChapter,
                                    V8_CROSS_SOURCE_PER_ALT_TIMEOUT_MS,
                                    fingerprint = null,
                                    purpose = "v10_suspended_arbitration",
                                    expectedChapterTitle = target.altChapter.name
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Throwable) {
                                null
                            }
                            val text = clean?.takeIf(::hasDisplayableContent)?.cleanedContent ?: return@async null
                            val paras = V9CognitiveChapterValidator.splitCleanParagraphs(text)
                            if (paras.isEmpty()) return@async null
                            Triple(
                                target.resolved,
                                target.altChapter,
                                V9AlternateChapterCandidate(
                                    sourceHost = target.resolved.book.source.sourceUrl,
                                    chapterIndex = target.proxyIndex,
                                    chapterTitle = target.altChapter.name,
                                    paragraphs = paras,
                                    sourceName = target.resolved.book.source.sourceName,
                                    chapterOrdinal = chapterNormalizer.normalize(target.altChapter.name).ordinal
                                )
                            )
                        }
                    }.awaitAll().filterNotNull()
                }
                if (fetchedCandidates.isEmpty()) return@launch

                val bookTitle = (chapter.book.name.takeIf { it.isNotBlank() } ?: sourceBook.title.orEmpty()).trim()
                val bookAuthor = (chapter.book.author.takeIf { it.isNotBlank() } ?: sourceBook.author.orEmpty()).trim()
                val memoryKey = V9CognitiveChapterValidator.buildBookMemoryKey(
                    sourceKey = v9MemorySourceKey(chapter.book),
                    title = bookTitle,
                    author = bookAuthor
                )
                val snapshot = runCatching { resolvedV9MemoryStore()?.load(memoryKey) }.getOrNull()
                val memStyleIn = snapshot?.memStyle ?: FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE)
                val memPlotIn = snapshot?.memPlot ?: FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE)
                val prevTail = readVerifiedCleanPrevTailForV9(
                    bookId = targetBookId,
                    sourceBook = sourceBook,
                    chapter = chapter,
                    bookChapter = bookChapter
                )
                val cutParaHint = V9_CROSS_SOURCE_CUT_REGEX.find(primaryReason)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val arbEval = withV9Analyzer { analyzer ->
                    val primaryAnalysis = analyzer.analyzeChapter(
                        prevTail = prevTail,
                        paragraphs = primaryParagraphs,
                        nextHead = null,
                        memStyleIn = memStyleIn,
                        memPlotIn = memPlotIn
                    )
                    val verdict = V9CrossSourceVerifier.verify(
                        primaryHost = chapter.book.source.sourceUrl,
                        primarySourceName = primarySourceName,
                        primaryChapterIndex = chapter.index,
                        primaryTitle = primaryTitle,
                        primaryOrdinal = primaryOrdinal,
                        primaryContent = primaryCleanText,
                        alternateCandidates = fetchedCandidates.map { it.third },
                        analyzer = analyzer,
                        primaryAnalysis = primaryAnalysis,
                        primaryPrevTail = prevTail,
                        primaryNextHead = null,
                        suspectCutParaIndex = cutParaHint,
                        memStyleIn = memStyleIn,
                        memPlotIn = memPlotIn
                    )
                    Triple(primaryAnalysis, verdict, analyzer.thresholds)
                } ?: return@launch

                val (primaryAnalysis, verdict, thresholds) = arbEval
                AiBridgeTrace.event(
                    "source_v10_suspended_arbitration",
                    bookTitle,
                    AiBridgeTrace.fields(
                        "chapter" to chapter.index,
                        "verdict" to verdict.verdict.name,
                        "aligned" to verdict.alignedHostCount,
                        "reason" to verdict.reason
                    )
                )
                if (verdict.verdict == V8CrossSourceVerdict.CONFIRMED_GENUINE && verdict.alignedHostCount >= 1) {
                    SourceEngineCatalogMarkRegistry.recordReadableContent(bookChapter)
                    return@launch
                }
                if (verdict.verdict != V8CrossSourceVerdict.CONFIRMED_WRONG || verdict.alignedHostCount < 1) {
                    return@launch
                }
                // Reuse the already-fetched alternates for immediate surgical repair (zero duplicate HTTP requests!).
                val stitcher = V9SurgicalChapterStitcher(V9StitcherConfig.fromThresholds(thresholds))
                val effectiveCut = if (cutParaHint != null ||
                    V9CognitiveChapterValidator.isCutTriggeringMidSplice(primaryAnalysis, thresholds)
                ) {
                    cutParaHint ?: primaryAnalysis.cutParaIndex
                } else {
                    null
                }
                val repairPlan = stitcher.planRepair(
                    paragraphs = primaryParagraphs,
                    paraContamProbs = if (effectiveCut != null) primaryAnalysis.paraContamProbs else FloatArray(primaryParagraphs.size),
                    cutParaIndex = effectiveCut,
                    soupIndex = primaryAnalysis.soupProb,
                    chapterState = V9BranchState.CIRCUIT_BROKEN
                )
                if (repairPlan.action == V9RepairAction.NONE) return@launch
                val healthyPrefixParas = repairPlan.healthyPrefixEndPara?.let { end ->
                    if (end in 1..primaryParagraphs.size) primaryParagraphs.subList(0, end) else emptyList()
                }.orEmpty()
                val anchorMatch = stitcher.alignAlternateChapter(
                    healthyPrefixParagraphs = healthyPrefixParas,
                    primaryTitle = primaryTitle,
                    primaryOrdinal = primaryOrdinal ?: chapter.index,
                    candidateChapters = fetchedCandidates.map { it.third },
                    primaryHost = primaryHost,
                    primarySourceName = primarySourceName
                ) ?: return@launch
                val matchedTriple = fetchedCandidates.firstOrNull { (_, _, cand) -> cand === anchorMatch.candidateChapter }
                val stitchResult = stitcher.stitchAndVerify(
                    primaryParagraphs = primaryParagraphs,
                    repairPlan = repairPlan,
                    alternateParagraphs = anchorMatch.candidateChapter.paragraphs,
                    anchorMatch = anchorMatch,
                    seamVerifier = { seamWindowParas ->
                        verifyV9SeamWindow(
                            seamParagraphs = seamWindowParas,
                            memStyleIn = memStyleIn,
                            memPlotIn = memPlotIn,
                            prevTail = if (repairPlan.action == V9RepairAction.WHOLE_CHAPTER_REPLACE) prevTail else null,
                            nextHead = null
                        )
                    }
                )
                val stitched = stitchResult.stitchedText ?: return@launch
                if (stitchResult.status == V9StitchStatus.SUFFIX_GRAFTED ||
                    stitchResult.status == V9StitchStatus.REPLACED_WHOLE_CHAPTER
                ) {
                    finalizeRepairedChapter(
                        bookId = targetBookId,
                        sourceBook = sourceBook,
                        bookChapter = bookChapter,
                        stitchedText = stitched,
                        outcome = V9AlternateStitchOutcome(
                            stitchResult = stitchResult,
                            matchedResolved = matchedTriple?.first,
                            matchedChapter = matchedTriple?.second
                        ),
                        hotReplaceListener = v9ChapterHotReplacedListener
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Non-blocking background arbitration must never disrupt foreground reading.
            } finally {
                activeV9SuspendedArbitrations.remove(dedupKey)
            }
        }
    }

    private fun overwriteRepairedChapterCache(
        cacheBookId: String?,
        bookChapter: TxtChapter,
        repairedText: String
    ) {
        writeAtomicDiskChapterText(
            cacheBookId = cacheBookId,
            chapterTitle = bookChapter.title,
            chapterLink = bookChapter.link,
            content = repairedText
        )
    }

    private suspend fun collectCrossSourceAlternateBooks(
        waterfall: BookContentWaterfall,
        resolved: ResolvedSourceBook,
        primarySourceKey: String,
        primaryHost: String,
        primarySourceName: String
    ): List<ResolvedSourceBook> {
        val seenAltHosts = HashSet<String>()
        val seenAltStems = HashSet<String>()
        val seenAltBrands = HashSet<String>()
        val existing = (verifiedBooksSnapshot(waterfall) +
            synchronized(waterfall.resolvedBooks) { waterfall.resolvedBooks.values.toList() })
            .asSequence()
            .distinctBy { alt -> sourceBookKey(alt.book) }
            .filter { alt -> sourceBookKey(alt.book) != primarySourceKey }
            .filter { alt ->
                !V8CrossSourceVerifier.areLikelyMirrorSources(
                    primaryHost = primaryHost,
                    altHost = alt.book.source.sourceUrl,
                    primarySourceName = primarySourceName,
                    altSourceName = alt.book.source.sourceName
                )
            }
            .filter { alt ->
                val host = V8CrossSourceVerifier.normalizeHost(alt.book.source.sourceUrl)
                val stem = V8CrossSourceVerifier.hostCoreStem(alt.book.source.sourceUrl)
                val brand = V8CrossSourceVerifier.sourceBrandStem(alt.book.source.sourceName)
                host.isNotBlank() &&
                    seenAltHosts.add(host) &&
                    (stem.length < 4 || seenAltStems.add(stem)) &&
                    (brand.length < 2 || seenAltBrands.add(brand))
            }
            .toList()
        return existing.ifEmpty {
            resolveLazyCrossSourceAlternates(
                resolved = resolved,
                primarySourceKey = primarySourceKey,
                primaryHost = primaryHost,
                primarySourceName = primarySourceName
            )
        }
    }

    private fun leadingChapterHeading(expectedTitle: String?, contentText: String): LeadingChapterHeading {
        val expected = chapterNormalizer.normalize(expectedTitle.orEmpty())
        if (expected.displayTitle.isBlank()) return LeadingChapterHeading.None
        val expectedSuffix = chapterTitleSuffixKey(expected.displayTitle)
        val leadingLines = contentText
            .lineSequence()
            .map { line -> line.trim() }
            .filter { line -> line.isNotBlank() }
            .take(READABLE_MARK_HEADING_SCAN_LINES)
        for (line in leadingLines) {
            val candidate = line.take(READABLE_MARK_HEADING_SCAN_CHARS).trim()
            if (!CHAPTER_TITLE_ORDINAL_PATTERN.containsMatchIn(candidate)) continue
            val actual = chapterNormalizer.normalize(candidate)
            val sameKey = actual.key == expected.key
            val sameOrdinal = expected.ordinal != null && actual.ordinal == expected.ordinal
            if (sameKey || sameOrdinal && chapterTitleSuffixCompatible(expectedSuffix, actual.displayTitle)) {
                return LeadingChapterHeading.Match(candidate)
            }
            if (actual.ordinal != null || expected.ordinal != null) {
                return LeadingChapterHeading.Conflict(candidate)
            }
        }
        return LeadingChapterHeading.None
    }

    private suspend fun readDirectChapterContent(
        waterfall: BookContentWaterfall,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        chapter: SourceChapter
    ): DirectChapterContent? {
        val startedAt = System.currentTimeMillis()
        AiBridgeTrace.event(
            "source_content_direct_started",
            chapter.book.name,
            "chapter_${chapter.name.debugToken()}_source_${sourceLabel(chapter.book).debugToken()}"
        )
        val resolved = loadReadableBookWithTimeout(
            chapter.book,
            detailProbeEngine,
            FINGERPRINT_PROFILE_RESOLVE_TIMEOUT_MS
        ) ?: run {
            AiBridgeTrace.event(
                "source_content_direct_rejected",
                chapter.book.name,
                "chapter_${chapter.name.debugToken()}_reason_detail" +
                    "_durationMs_${System.currentTimeMillis() - startedAt}"
            )
            return null
        }
        val trustedBook = isTrustedResolvedBook(resolved)
        if (!trustedBook && !shouldReadDirectCurrentChapter(bookChapter)) {
            markResolvedBookFailed(waterfall, resolved.book)
            AiBridgeTrace.event(
                "source_content_direct_rejected",
                chapter.book.name,
                "chapter_${chapter.name.debugToken()}_reason_untrusted_book" +
                    "_durationMs_${System.currentTimeMillis() - startedAt}"
            )
            return null
        }
        val fingerprint = if (trustedBook) contentFingerprintForResolved(resolved) else null
        if (trustedBook && fingerprint == null && !canReadWithoutBookFingerprint(resolved)) {
            AiBridgeTrace.event(
                "source_content_direct_rejected",
                chapter.book.name,
                "chapter_${chapter.name.debugToken()}_reason_fingerprint" +
                    "_durationMs_${System.currentTimeMillis() - startedAt}"
            )
            return null
        }
        val content = loadCleanContentWithTimeout(
            chapter,
            CONTENT_FALLBACK_CONTENT_TIMEOUT_MS,
            fingerprint,
            expectedChapterTitle = expectedChapterTitle(chapter, bookChapter)
        )
            ?: run {
                AiBridgeTrace.event(
                    "source_content_direct_rejected",
                    chapter.book.name,
                    "chapter_${chapter.name.debugToken()}_reason_content_null" +
                        "_durationMs_${System.currentTimeMillis() - startedAt}"
                )
                return null
            }
        if (!hasDisplayableContent(content)) {
            AiBridgeTrace.event(
                "source_content_direct_rejected",
                chapter.book.name,
                "chapter_${chapter.name.debugToken()}_reason_empty_content_score_${content.report.qualityScore}" +
                    "_coherence_${content.report.coherenceScore}_warnings_${content.report.warnings.joinToString(",").debugToken()}" +
                    "_durationMs_${System.currentTimeMillis() - startedAt}"
            )
            return null
        }
        if (!trustedBook) {
            val heading = leadingChapterHeading(bookChapter.title, content.cleanedContent)
            if (heading !is LeadingChapterHeading.Match) {
                markResolvedBookFailed(waterfall, resolved.book)
                AiBridgeTrace.event(
                    "source_content_direct_rejected",
                    chapter.book.name,
                    AiBridgeTrace.fields(
                        "chapter" to bookChapter.title.orEmpty(),
                        "reason" to "untrusted_heading",
                        "heading" to when (heading) {
                            is LeadingChapterHeading.Conflict -> heading.line
                            is LeadingChapterHeading.Match -> heading.line
                            LeadingChapterHeading.None -> ""
                        },
                        "durationMs" to (System.currentTimeMillis() - startedAt)
                    )
                )
                return null
            }
            if (!isReadableContent(content)) {
                AiBridgeTrace.event(
                    "source_content_direct_quality_diagnostic",
                    chapter.book.name,
                    "chapter_${chapter.name.debugToken()}_score_${content.report.qualityScore}" +
                        "_coherence_${content.report.coherenceScore}_cleaned_${content.report.cleanedLength}" +
                        "_warnings_${content.report.warnings.joinToString(",").debugToken()}" +
                        "_durationMs_${System.currentTimeMillis() - startedAt}"
                )
            }
            AiBridgeTrace.event(
                "source_content_direct_current_display",
                sourceBook.title ?: chapter.book.name,
                AiBridgeTrace.fields(
                    "chapter" to bookChapter.title.orEmpty(),
                    "source" to sourceLabel(resolved.book),
                    "score" to content.report.qualityScore,
                    "coherence" to content.report.coherenceScore,
                    "cleaned" to content.report.cleanedLength,
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
            return DirectChapterContent(displayable = content)
        }
        if (!isReadableContent(content)) {
            AiBridgeTrace.event(
                "source_content_direct_quality_diagnostic",
                chapter.book.name,
                "chapter_${chapter.name.debugToken()}_score_${content.report.qualityScore}" +
                    "_coherence_${content.report.coherenceScore}_cleaned_${content.report.cleanedLength}" +
                    "_warnings_${content.report.warnings.joinToString(",").debugToken()}" +
                    "_durationMs_${System.currentTimeMillis() - startedAt}"
            )
        }
        promoteResolvedBookInWaterfall(waterfall, resolved)
        recordDisplayedContentSource(
            waterfall,
            bookChapter,
            resolved,
            chapter,
            "reading-direct-trusted-content"
        )
        AiBridgeTrace.event(
            "source_content_direct_trusted",
            chapter.book.name,
            "chapter_${chapter.name.debugToken()}_score_${content.report.qualityScore}" +
                "_coherence_${content.report.coherenceScore}_cleaned_${content.report.cleanedLength}" +
                "_durationMs_${System.currentTimeMillis() - startedAt}"
        )
        return DirectChapterContent(trusted = TrustedChapterContent(0, resolved, chapter, content))
    }

    private fun shouldReadDirectCurrentChapter(bookChapter: TxtChapter): Boolean {
        return bookChapter.sourceEngineCurrentReadRequest
    }

    private fun isRouteChapterRequest(bookChapter: TxtChapter): Boolean {
        return SourceEngineBookRoute.isChapterId(bookChapter.link)
    }

    private fun expectedChapterTitle(chapter: SourceChapter, bookChapter: TxtChapter): String {
        return bookChapter.title.takeUnless { title -> title.isNullOrBlank() } ?: chapter.name
    }

    private suspend fun findReadableContentFallback(
        chapter: SourceChapter,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        rejectedContent: CleanContent?
    ): CleanContent? {
        val waterfall = ensureBookContentWaterfall(chapter.book)
        val targetTitle = chapterNormalizer.normalize(chapter.name)
        val expectedTitle = expectedChapterTitle(chapter, bookChapter)
        readFromBookContentTier(
            waterfall,
            chapter,
            targetTitle,
            emptySet(),
            CONTENT_FALLBACK_SUCCESS_LIMIT,
            expectedChapterTitle = expectedTitle
        )
            .firstOrNull()
            ?.let { return it.content }
        val candidates = contentFallbackCandidatesFor(chapter.book, waterfall)
        if (candidates.isEmpty()) return null
        Log.i(
            TAG,
            "operation=contentFallbackCandidates provider=$providerName book=${sourceBook.title} " +
                "chapter=${bookChapter.title} rejectedScore=${rejectedContent?.report?.qualityScore} " +
                "rejectedCoherence=${rejectedContent?.report?.coherenceScore} candidates=${candidates.size}"
        )
        val probeScope = CoroutineScope(activeSourceRequestDispatcher() + SupervisorJob() + activeSourceRequestContext())
        val semaphore = Semaphore(MAX_CONTENT_FALLBACK_CONCURRENT_PROBES)
        return try {
            val probes = candidates.mapIndexed { order, candidate ->
                probeScope.async {
                    semaphore.withPermit {
                        val resolved = resolveContentFallbackBook(waterfall, candidate) ?: return@withPermit null
                        if (!isTrustedResolvedBook(resolved)) {
                            markResolvedBookFailed(waterfall, resolved.book)
                            return@withPermit null
                        }
                        val fallbackChapter = matchingChapter(
                            resolved.catalog,
                            targetTitle,
                            preferredChapterIndex = chapter.index
                        ) ?: return@withPermit null
                        val fingerprint = contentFingerprintForResolved(resolved)
                        if (fingerprint == null && !canReadWithoutBookFingerprint(resolved)) return@withPermit null
                        val content = runDetachedWithTimeout(CONTENT_FALLBACK_CONTENT_TIMEOUT_MS) {
                            when (
                                val value = engine.getCleanContent(
                                    fallbackChapter,
                                    bookFingerprint = fingerprint,
                                    expectedChapterTitle = expectedTitle
                                )
                            ) {
                                is EngineResult.Success -> value.value
                                is EngineResult.Failure -> null
                            }
                        } ?: return@withPermit null
                        if (!hasDisplayableContent(content)) return@withPermit null
                        if (!isReadableContent(content)) {
                            traceContentFallbackQualityDiagnostic(
                                "source_content_fallback_quality_diagnostic",
                                chapter,
                                resolved.book,
                                content
                            )
                        }
                        ContentFallback(order, resolved, fallbackChapter, content)
                    }
                }
            }
            val resolved = awaitFinishedValuesWithinLimit(
                probes,
                CONTENT_FALLBACK_TOTAL_TIMEOUT_MS,
                CONTENT_FALLBACK_SUCCESS_LIMIT
            )
            val best = resolved.sortedWith(contentFallbackComparator).firstOrNull()
            if (best != null) {
                promoteResolvedBookInWaterfall(waterfall, best.resolved)
                recordTrustedFingerprintContent(best.chapter, best.content)
                sourceQualityRouter.recordContentResolved(best.chapter, best.content)
                Log.i(
                    TAG,
                    "operation=contentFallbackResolved provider=$providerName book=${sourceBook.title} " +
                        "chapter=${bookChapter.title} source=${sourceLabel(best.resolved.book)} " +
                        "score=${best.content.report.qualityScore} coherence=${best.content.report.coherenceScore} " +
                        "cleaned=${best.content.report.cleanedLength}"
                )
            } else {
                Log.w(
                    TAG,
                    "operation=contentFallbackMissing provider=$providerName book=${sourceBook.title} " +
                        "chapter=${bookChapter.title} candidates=${candidates.size}"
                )
            }
            best?.content
        } finally {
            probeScope.coroutineContext.cancelChildren()
        }
    }

    private suspend fun ensureBookContentWaterfall(
        sourceBook: SourceBook,
        policy: FallbackSearchPolicy = FallbackSearchPolicy.PERSONAL_THEN_GLOBAL
    ): BookContentWaterfall {
        val key = bookWaterfallKey(sourceBook)
        bookContentWaterfallCache[key]?.let { return it }
        val candidates = fallbackCandidatesFor(sourceBook, policy)
        return rememberBookContentWaterfall(sourceBook, candidates)
    }

    private suspend fun refreshBookContentWaterfall(
        sourceBook: SourceBook,
        policy: FallbackSearchPolicy = FallbackSearchPolicy.PERSONAL_THEN_GLOBAL,
        globalSearchWhenPersonalBelow: Int = 1,
        globalSearchNames: List<String> = emptyList(),
        maxGlobalSources: Int = MAX_DETAIL_FALLBACK_SOURCES,
        globalTargetCandidates: Int = 0
    ): BookContentWaterfall {
        val candidates = fallbackCandidatesFor(
            sourceBook,
            policy,
            globalSearchWhenPersonalBelow,
            globalSearchNames,
            maxGlobalSources = maxGlobalSources,
            globalTargetCandidates = globalTargetCandidates
        )
        return rememberBookContentWaterfall(sourceBook, candidates)
    }

    private fun rememberBookContentWaterfall(sourceBook: SourceBook): BookContentWaterfall {
        return rememberBookContentWaterfall(sourceBook, emptyList())
    }

    private fun rememberBookContentWaterfall(
        sourceBook: SourceBook,
        candidates: List<RankedSearchBook>
    ): BookContentWaterfall {
        val key = bookWaterfallKey(sourceBook)
        bookContentWaterfallCache[key]?.let { existing ->
            mergeWaterfallCandidates(existing, candidates)
            absorbIdentityProfileWaterfalls(sourceBook, existing)
            return existing
        }
        val waterfall = BookContentWaterfall(sourceBook, ArrayList(candidates))
        bookContentWaterfallCache[key] = waterfall
        absorbIdentityProfileWaterfalls(sourceBook, waterfall)
        Log.i(
            TAG,
            "operation=bookContentWaterfallPrepared provider=$providerName " +
                "title=${sourceBook.name} author=${sourceBook.author} candidates=${candidates.size}"
        )
        AiBridgeTrace.state(
            "source_content_waterfall_prepared",
            "${sourceBook.name}#${sourceBook.author}",
            "candidates_${candidates.size}_author_${sourceBook.author.debugToken()}"
        )
        return waterfall
    }

    private fun absorbIdentityProfileWaterfalls(
        sourceBook: SourceBook,
        waterfall: BookContentWaterfall
    ) {
        val profile = bookIdentityProfileFor(sourceBook) ?: return
        val aliasKeys = synchronized(bookIdentityProfileLock) {
            profile.rawWaterfallKeys.toList()
        }
        aliasKeys.forEach { aliasKey ->
            if (aliasKey == profile.waterfallKey) return@forEach
            val aliasWaterfall = bookContentWaterfallCache.remove(aliasKey) ?: return@forEach
            if (aliasWaterfall === waterfall) return@forEach
            mergeBookContentWaterfall(waterfall, aliasWaterfall)
            AiBridgeTrace.event(
                "source_content_waterfall_profile_absorbed",
                sourceBook.name,
                AiBridgeTrace.fields(
                    "aliasKey" to aliasKey.debugToken(),
                    "canonicalKey" to profile.waterfallKey.debugToken(),
                    "candidates" to synchronized(waterfall.candidates) { waterfall.candidates.size },
                    "trusted" to verifiedBookCount(waterfall)
                )
            )
        }
    }

    private fun mergeBookContentWaterfall(
        target: BookContentWaterfall,
        incoming: BookContentWaterfall
    ) {
        mergeWaterfallCandidates(
            target,
            synchronized(incoming.candidates) { incoming.candidates.toList() }
        )
        synchronized(incoming.resolvedBooks) {
            incoming.resolvedBooks.values.toList()
        }.forEach { resolved -> cacheResolvedBookInWaterfall(target, resolved) }
        synchronized(incoming.verifiedBooks) {
            incoming.verifiedBooks.toList()
        }.forEach { resolved -> promoteResolvedBookInWaterfall(target, resolved) }
        val failed = synchronized(incoming.failedBooks) { incoming.failedBooks.toSet() }
        synchronized(target.failedBooks) {
            target.failedBooks.addAll(failed)
        }
    }

    private fun mergeWaterfallCandidates(
        waterfall: BookContentWaterfall,
        candidates: List<RankedSearchBook>
    ) {
        synchronized(waterfall.candidates) {
            candidates.forEach { incoming ->
                val key = sourceBookKey(incoming.book)
                val index = waterfall.candidates.indexOfFirst { existing -> sourceBookKey(existing.book) == key }
                if (index < 0) {
                    waterfall.candidates.add(incoming)
                    return@forEach
                }
                val existing = waterfall.candidates[index]
                val merged = when {
                    incoming.evidence == PERSISTED_TIER_EVIDENCE &&
                        existing.evidence != PERSISTED_TIER_EVIDENCE -> {
                        existing.copy(
                            evidence = PERSISTED_TIER_EVIDENCE,
                            score = maxOf(existing.score, incoming.score)
                        )
                    }
                    existing.evidence == PERSISTED_TIER_EVIDENCE &&
                        incoming.evidence != PERSISTED_TIER_EVIDENCE -> {
                        incoming.copy(
                            evidence = PERSISTED_TIER_EVIDENCE,
                            score = maxOf(existing.score, incoming.score)
                        )
                    }
                    else -> existing
                }
                waterfall.candidates[index] = merged
            }
        }
    }

    private suspend fun fillBookContentTierOnce(
        waterfall: BookContentWaterfall,
        targetSize: Int,
        timeoutMs: Long,
        policy: FallbackSearchPolicy = FallbackSearchPolicy.PERSONAL_THEN_GLOBAL,
        batchSize: Int = BOOK_CONTENT_TIER_FILL_BATCH_SIZE,
        mode: SourceContentTierMode = SourceContentTierMode.FULL,
        onTrustedResolved: (ResolvedSourceBook) -> Unit = {}
    ): SourceContentTierPrepareResult {
        val startedAt = System.currentTimeMillis()
        if (isTrustedTierReady(waterfall, targetSize)) {
            AiBridgeTrace.event(
                "source_content_tier_fill_skipped",
                waterfall.sourceBook.name,
                AiBridgeTrace.fields(
                    "reason" to "already_ready",
                    "target" to targetSize,
                    "trusted" to verifiedBookCount(waterfall),
                    "hasCover" to hasTrustedCover(waterfall)
                )
            )
            return SourceContentTierPrepareResult.READY
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        var round = 0
        var exhausted = false
        while (!isTrustedTierReady(waterfall, targetSize)) {
            round += 1
            val remainingMs = deadline - System.currentTimeMillis()
            if (remainingMs <= 0) break
            val needed = targetSize - verifiedBookCount(waterfall)
            val candidates = contentFallbackCandidatesFor(waterfall.sourceBook, waterfall, policy)
                .filter { candidate -> !hasVerifiedBook(waterfall, candidate.book) }
                .take(batchSize.coerceAtLeast(1))
            AiBridgeTrace.event(
                "source_content_tier_fill_round",
                waterfall.sourceBook.name,
                AiBridgeTrace.fields(
                    "round" to round,
                    "policy" to policy.name.lowercase(),
                    "target" to targetSize,
                    "trusted" to verifiedBookCount(waterfall),
                    "needed" to needed,
                    "batch" to candidates.size,
                    "batchLimit" to batchSize,
                    "remainingMs" to remainingMs
                )
            )
            if (candidates.isEmpty()) {
                exhausted = true
                break
            }
            val probeScope = CoroutineScope(activeSourceRequestDispatcher() + SupervisorJob() + activeSourceRequestContext())
            val semaphore = Semaphore(MAX_CONTENT_FALLBACK_CONCURRENT_PROBES)
            try {
                val probes = candidates.map { candidate ->
                    probeScope.async {
                        semaphore.withPermit {
                            val resolved = resolveContentFallbackBook(waterfall, candidate) ?: return@withPermit null
                            if (!promoteTrustedResolvedBookInWaterfall(waterfall, resolved, mode)) return@withPermit null
                            onTrustedResolved(resolved)
                            resolved
                        }
                    }
                }
                awaitFinishedValuesWithinLimit(
                    probes,
                    remainingMs,
                    needed
                )
            } finally {
                probeScope.coroutineContext.cancelChildren()
            }
        }
        val ready = isTrustedTierReady(waterfall, targetSize)
        val result = when {
            ready -> SourceContentTierPrepareResult.READY
            exhausted -> SourceContentTierPrepareResult.EXHAUSTED
            else -> SourceContentTierPrepareResult.RETRY_LATER
        }
        AiBridgeTrace.state(
            "source_content_tier_fill_finished",
            waterfall.sourceBook.name,
            AiBridgeTrace.fields(
                "ready" to ready,
                "status" to result.name.lowercase(),
                "policy" to policy.name.lowercase(),
                "target" to targetSize,
                "trusted" to verifiedBookCount(waterfall),
                "hasCover" to hasTrustedCover(waterfall),
                "rounds" to round,
                "durationMs" to (System.currentTimeMillis() - startedAt)
            )
        )
        return result
    }

    private fun contentTierTargetSize(mode: SourceContentTierMode): Int {
        return when (mode) {
            SourceContentTierMode.FULL -> BOOK_CONTENT_TIER_TARGET_SIZE
            SourceContentTierMode.READING_LIGHT,
            SourceContentTierMode.CATALOG_FULL_SCAN -> READING_CONTENT_TIER_TARGET_SIZE
        }
    }

    private fun contentTierBatchSize(mode: SourceContentTierMode): Int {
        return when (mode) {
            SourceContentTierMode.FULL -> BOOK_CONTENT_TIER_FILL_BATCH_SIZE
            SourceContentTierMode.READING_LIGHT,
            SourceContentTierMode.CATALOG_FULL_SCAN -> READING_CONTENT_TIER_FILL_BATCH_SIZE
        }
    }

    private fun contentFallbackCandidatesFor(
        sourceBook: SourceBook,
        waterfall: BookContentWaterfall,
        policy: FallbackSearchPolicy = FallbackSearchPolicy.PERSONAL_THEN_GLOBAL
    ): List<RankedSearchBook> {
        val currentBookKey = sourceBookKey(sourceBook)
        val personalSourceKeys = if (policy == FallbackSearchPolicy.PERSONAL_ONLY) {
            personalSourceKeysForBook(sourceBook)
        } else {
            emptySet()
        }
        val persistedCandidates = synchronized(waterfall.candidates) { waterfall.candidates.toList() }
            .filter { candidate -> candidate.evidence == PERSISTED_TIER_EVIDENCE }
        if (
            policy == FallbackSearchPolicy.PERSONAL_ONLY &&
            personalSourceKeys.isEmpty() &&
            persistedCandidates.isEmpty()
        ) {
            AiBridgeTrace.event(
                "source_content_waterfall_candidates",
                sourceBook.name,
                AiBridgeTrace.fields(
                    "policy" to policy.name.lowercase(),
                    "raw" to synchronized(waterfall.candidates) { waterfall.candidates.size },
                    "usable" to 0,
                    "first" to ""
                )
            )
            return emptyList()
        }
        val candidates = synchronized(waterfall.candidates) { waterfall.candidates.toList() }
            .filter { candidate -> sourceBookKey(candidate.book) != currentBookKey }
            .filter { candidate -> !hasFailedBook(waterfall, candidate.book) }
            .filter { candidate ->
                policy != FallbackSearchPolicy.PERSONAL_ONLY ||
                    sourceKey(candidate.book.source) in personalSourceKeys ||
                    candidate.evidence == PERSISTED_TIER_EVIDENCE
            }
            .sortedWith(contentWaterfallComparator)
        AiBridgeTrace.event(
            "source_content_waterfall_candidates",
            sourceBook.name,
            AiBridgeTrace.fields(
                "policy" to policy.name.lowercase(),
                "raw" to synchronized(waterfall.candidates) { waterfall.candidates.size },
                "usable" to candidates.size,
                "first" to candidates.take(8).joinToString("|") { candidate -> sourceLabel(candidate.book).debugToken() }
            )
        )
        return candidates
    }

    private fun contentTierGlobalSearchNames(waterfall: BookContentWaterfall): List<String> {
        val names = linkedSetOf<String>()
        fun addName(name: String?) {
            val clean = name?.trim().orEmpty()
            if (clean.isNotBlank()) names.add(clean)
        }
        addName(waterfall.sourceBook.name)
        synchronized(waterfall.candidates) {
            waterfall.candidates.toList()
        }.forEach { candidate -> addName(candidate.book.name) }
        synchronized(waterfall.resolvedBooks) {
            waterfall.resolvedBooks.values.toList()
        }.forEach { resolved -> addName(resolved.book.name) }
        synchronized(waterfall.verifiedBooks) {
            waterfall.verifiedBooks.toList()
        }.forEach { resolved -> addName(resolved.book.name) }
        return names.toList()
    }

    private fun personalSourceKeysForBook(sourceBook: SourceBook): Set<String> {
        return personalSourceKeysForBook(sourceProvider(), sourceBook)
    }

    private fun personalSourceKeysForBook(
        sources: List<BookSource>,
        sourceBook: SourceBook
    ): Set<String> {
        return personalWaterfallSourcesForBook(sources, sourceBook)
            .mapTo(mutableSetOf()) { source -> sourceKey(source) }
    }

    private fun personalWaterfallSourcesForBook(
        sources: List<BookSource>,
        sourceBook: SourceBook
    ): List<BookSource> {
        val output = linkedMapOf<String, BookSource>()
        personalTierBookNamesFor(sourceBook).forEach { bookName ->
            sourceQualityRouter.personalWaterfallSourcesForBook(sources, bookName).forEach { source ->
                output.putIfAbsent(sourceKey(source), source)
            }
        }
        return output.values.toList()
    }

    private fun globalWaterfallSourcesForBook(
        sources: List<BookSource>,
        sourceBook: SourceBook
    ): List<BookSource> {
        val personalSourceKeys = personalSourceKeysForBook(sources, sourceBook)
        val routed = sourceQualityRouter.waterfallSources(
            sources.filterNot { source -> sourceKey(source) in personalSourceKeys }
        )
        val healthy = routed.filterNot { source ->
            searchHealthTracker.isCircuitOpen(searchSourceIdentityKey(source))
        }
        val pool = if (healthy.isNotEmpty()) healthy else routed.take(MAX_FALLBACK_PROBATION_SOURCES)
        return pool.sortedBy { source ->
            searchHealthTracker.orderingPenalty(searchSourceIdentityKey(source))
        }
    }

    private fun personalTierBookNamesFor(sourceBook: SourceBook): List<String> {
        val bookNames = linkedSetOf(sourceBook.name)
        val profile = bookIdentityProfileFor(sourceBook) ?: return bookNames.filter { name -> name.isNotBlank() }
        synchronized(bookIdentityProfileLock) {
            profile.rawWaterfallKeys
                .map { key -> key.substringBefore('\n') }
                .filter { name -> name.isNotBlank() }
                .forEach { name -> bookNames.add(name) }
        }
        return bookNames.filter { name -> name.isNotBlank() }
    }

    private suspend fun readFromBookContentTier(
        waterfall: BookContentWaterfall,
        currentChapter: SourceChapter,
        targetTitle: NormalizedChapterTitle,
        excludedBookKeys: Set<String>,
        limit: Int,
        expectedChapterTitle: String = currentChapter.name,
        rotationOffset: Int = 0,
        onRotated: () -> Unit = {}
    ): List<TrustedChapterContent> {
        if (limit <= 0) return emptyList()
        val currentBookKey = sourceBookKey(currentChapter.book)
        val trusted = ArrayList<TrustedChapterContent>()
        val rawResolvedBooks = verifiedBooksSnapshot(waterfall)
            .filter { resolved ->
                val key = sourceBookKey(resolved.book)
                val sKey = SourceEngineBookRoute.sourceKey(resolved.book)
                key != currentBookKey && key !in excludedBookKeys && sKey !in excludedBookKeys
            }
        val effectiveRotation = if (rotationOffset > 0 && rawResolvedBooks.size > limit) {
            rotationOffset % rawResolvedBooks.size
        } else {
            0
        }
        val resolvedBooks = if (effectiveRotation > 0) {
            onRotated()
            rawResolvedBooks.drop(effectiveRotation) + rawResolvedBooks.take(effectiveRotation)
        } else {
            rawResolvedBooks
        }
        AiBridgeTrace.event(
            "source_content_tier_lookup_started",
            waterfall.sourceBook.name,
            AiBridgeTrace.fields(
                "chapter" to currentChapter.name,
                "resolvedBooks" to resolvedBooks.size,
                "limit" to limit,
                "excluded" to excludedBookKeys.size
            )
        )
        for ((resolvedIndex, resolved) in resolvedBooks.withIndex()) {
            val fallbackChapter = matchingChapter(
                resolved.catalog,
                targetTitle,
                preferredChapterIndex = currentChapter.index
            )
            if (fallbackChapter == null) {
                traceContentFallbackRejected("source_content_tier_rejected", currentChapter, resolved.book, "missing_chapter")
                continue
            }
            val fingerprint = contentFingerprintForResolved(resolved)
            if (fingerprint == null && !canReadWithoutBookFingerprint(resolved)) {
                traceContentFallbackRejected("source_content_tier_rejected", currentChapter, resolved.book, "fingerprint")
                continue
            }
            val content = loadCleanContentWithTimeout(
                fallbackChapter,
                CONTENT_FALLBACK_CONTENT_TIMEOUT_MS,
                fingerprint,
                expectedChapterTitle = expectedChapterTitle
            )
            if (content == null) {
                traceContentFallbackRejected("source_content_tier_rejected", currentChapter, resolved.book, "content_null")
                continue
            }
            if (!hasDisplayableContent(content)) {
                traceContentFallbackRejected(
                    "source_content_tier_rejected",
                    currentChapter,
                    resolved.book,
                    "empty_content",
                    content
                )
                continue
            }
            val heading = leadingChapterHeading(expectedChapterTitle, content.cleanedContent)
            if (heading is LeadingChapterHeading.Conflict && (trusted.isNotEmpty() || resolvedIndex < resolvedBooks.lastIndex)) {
                traceContentFallbackRejected(
                    "source_content_tier_rejected",
                    currentChapter,
                    resolved.book,
                    "heading_conflict",
                    content
                )
                continue
            }
            if (!isReadableContent(content)) {
                traceContentFallbackQualityDiagnostic(
                    "source_content_tier_quality_diagnostic",
                    currentChapter,
                    resolved.book,
                    content
                )
            }
            Log.i(
                TAG,
                "operation=contentTierResolved provider=$providerName " +
                    "book=${waterfall.sourceBook.name} chapter=${currentChapter.name} " +
                    "source=${sourceLabel(resolved.book)} score=${content.report.qualityScore} " +
                    "coherence=${content.report.coherenceScore} cleaned=${content.report.cleanedLength}"
            )
            trusted.add(TrustedChapterContent(trusted.size + 1, resolved, fallbackChapter, content))
            AiBridgeTrace.event(
                "source_content_tier_trusted",
                waterfall.sourceBook.name,
                "chapter_${currentChapter.name.debugToken()}_source_${sourceLabel(resolved.book).debugToken()}" +
                    "_score_${content.report.qualityScore}_coherence_${content.report.coherenceScore}"
            )
            if (trusted.size >= limit) break
        }
        AiBridgeTrace.state(
            "source_content_tier_lookup_finished",
            waterfall.sourceBook.name,
            AiBridgeTrace.fields(
                "chapter" to currentChapter.name,
                "trusted" to trusted.size,
                "limit" to limit,
                "resolvedBooks" to resolvedBooks.size
            )
        )
        return trusted
    }

    private suspend fun readFromContentCandidates(
        waterfall: BookContentWaterfall,
        currentChapter: SourceChapter,
        targetTitle: NormalizedChapterTitle,
        excludedBookKeys: Set<String>,
        limit: Int,
        expectedChapterTitle: String = currentChapter.name
    ): List<TrustedChapterContent> {
        if (limit <= 0) return emptyList()
        val trusted = ArrayList<TrustedChapterContent>()
        val candidates = contentFallbackCandidatesFor(currentChapter.book, waterfall)
            .filter { candidate ->
                val key = sourceBookKey(candidate.book)
                val sKey = SourceEngineBookRoute.sourceKey(candidate.book)
                key !in excludedBookKeys && sKey !in excludedBookKeys && !hasVerifiedBook(waterfall, candidate.book)
            }
            .take(MAX_CONTENT_FALLBACK_CANDIDATES)
        AiBridgeTrace.event(
            "source_content_candidate_lookup_started",
            currentChapter.book.name,
            AiBridgeTrace.fields(
                "chapter" to currentChapter.name,
                "candidates" to candidates.size,
                "limit" to limit,
                "excluded" to excludedBookKeys.size
            )
        )
        candidates.chunked(CONTENT_FALLBACK_BATCH_SIZE).forEachIndexed { batchIndex, batch ->
            if (trusted.size >= limit) return@forEachIndexed
            AiBridgeTrace.event(
                "source_content_candidate_batch_started",
                currentChapter.book.name,
                AiBridgeTrace.fields(
                    "chapter" to currentChapter.name,
                    "batch" to batchIndex,
                    "size" to batch.size,
                    "trusted" to trusted.size
                )
            )
            val probeScope = CoroutineScope(activeSourceRequestDispatcher() + SupervisorJob() + activeSourceRequestContext())
            val semaphore = Semaphore(MAX_CONTENT_FALLBACK_CONCURRENT_PROBES)
            try {
                val probes = batch.mapIndexed { order, candidate ->
                    probeScope.async {
                        semaphore.withPermit {
                            val resolved = resolveContentFallbackBook(waterfall, candidate) ?: run {
                                traceContentFallbackRejected(
                                    "source_content_candidate_rejected",
                                    currentChapter,
                                    candidate.book,
                                    "detail"
                                )
                                return@withPermit null
                            }
                            if (!promoteTrustedResolvedBookInWaterfall(waterfall, resolved)) {
                                traceContentFallbackRejected(
                                    "source_content_candidate_rejected",
                                    currentChapter,
                                    resolved.book,
                                    "untrusted_book"
                                )
                                return@withPermit null
                            }
                            val fallbackChapter = matchingChapter(
                                resolved.catalog,
                                targetTitle,
                                preferredChapterIndex = currentChapter.index
                            )
                                ?: run {
                                    traceContentFallbackRejected(
                                        "source_content_candidate_rejected",
                                        currentChapter,
                                        resolved.book,
                                        "missing_chapter"
                                    )
                                    return@withPermit null
                                }
                            val fingerprint = contentFingerprintForResolved(resolved)
                            if (fingerprint == null && !canReadWithoutBookFingerprint(resolved)) {
                                traceContentFallbackRejected(
                                    "source_content_candidate_rejected",
                                    currentChapter,
                                    resolved.book,
                                    "fingerprint"
                                )
                                return@withPermit null
                            }
                            val content = loadCleanContentWithTimeout(
                                fallbackChapter,
                                CONTENT_FALLBACK_CONTENT_TIMEOUT_MS,
                                fingerprint,
                                expectedChapterTitle = expectedChapterTitle
                            ) ?: run {
                                traceContentFallbackRejected(
                                    "source_content_candidate_rejected",
                                    currentChapter,
                                    resolved.book,
                                    "content_null"
                                )
                                return@withPermit null
                            }
                            if (!hasDisplayableContent(content)) {
                                traceContentFallbackRejected(
                                    "source_content_candidate_rejected",
                                    currentChapter,
                                    resolved.book,
                                    "empty_content",
                                    content
                                )
                                return@withPermit null
                            }
                            val heading = leadingChapterHeading(expectedChapterTitle, content.cleanedContent)
                            val hasAlternativeCandidate = trusted.isNotEmpty() ||
                                batch.size > 1 ||
                                (batchIndex + 1) * CONTENT_FALLBACK_BATCH_SIZE < candidates.size
                            if (heading is LeadingChapterHeading.Conflict && hasAlternativeCandidate) {
                                traceContentFallbackRejected(
                                    "source_content_candidate_rejected",
                                    currentChapter,
                                    resolved.book,
                                    "heading_conflict",
                                    content
                                )
                                return@withPermit null
                            }
                            if (!isReadableContent(content)) {
                                traceContentFallbackQualityDiagnostic(
                                    "source_content_candidate_quality_diagnostic",
                                    currentChapter,
                                    resolved.book,
                                    content
                                )
                            }
                            AiBridgeTrace.event(
                                "source_content_candidate_trusted",
                                currentChapter.book.name,
                                "chapter_${currentChapter.name.debugToken()}_source_${sourceLabel(resolved.book).debugToken()}" +
                                    "_score_${content.report.qualityScore}_coherence_${content.report.coherenceScore}"
                            )
                            TrustedChapterContent(
                                batchIndex * CONTENT_FALLBACK_BATCH_SIZE + order + 1,
                                resolved,
                                fallbackChapter,
                                content
                            )
                        }
                    }
                }
                trusted.addAll(
                    awaitFinishedValuesWithinLimit(
                        probes,
                        CONTENT_FALLBACK_TOTAL_TIMEOUT_MS,
                        limit - trusted.size
                    )
                )
                AiBridgeTrace.state(
                    "source_content_candidate_batch_finished",
                    currentChapter.book.name,
                    AiBridgeTrace.fields(
                        "chapter" to currentChapter.name,
                        "batch" to batchIndex,
                        "trusted" to trusted.size,
                        "limit" to limit
                    )
                )
            } finally {
                probeScope.coroutineContext.cancelChildren()
            }
        }
        AiBridgeTrace.state(
            "source_content_candidate_lookup_finished",
            currentChapter.book.name,
            AiBridgeTrace.fields(
                "chapter" to currentChapter.name,
                "trusted" to trusted.size,
                "candidates" to candidates.size,
                "limit" to limit
            )
        )
        return trusted
    }

    private suspend fun readFastDisplayFromContentCandidates(
        waterfall: BookContentWaterfall,
        currentChapter: SourceChapter,
        bookChapter: TxtChapter,
        targetTitle: NormalizedChapterTitle,
        excludedBookKeys: Set<String>,
        policy: FallbackSearchPolicy
    ): CleanContent? {
        if (!bookChapter.sourceEngineCurrentReadRequest && !isRouteChapterRequest(bookChapter)) return null
        val candidates = contentFallbackCandidatesFor(currentChapter.book, waterfall, policy)
            .filter { candidate ->
                val key = sourceBookKey(candidate.book)
                val sKey = SourceEngineBookRoute.sourceKey(candidate.book)
                key !in excludedBookKeys && sKey !in excludedBookKeys && !hasVerifiedBook(waterfall, candidate.book)
            }
            .take(MAX_FAST_DISPLAY_CANDIDATES)
        if (candidates.isEmpty()) return null
        AiBridgeTrace.event(
            "source_content_candidate_fast_display_started",
            currentChapter.book.name,
            AiBridgeTrace.fields(
                "chapter" to currentChapter.name,
                "policy" to policy.name.lowercase(),
                "candidates" to candidates.size,
                "excluded" to excludedBookKeys.size
            )
        )
        val probeScope = CoroutineScope(activeSourceRequestDispatcher() + SupervisorJob() + activeSourceRequestContext())
        val semaphore = Semaphore(MAX_FAST_DISPLAY_CONCURRENT_PROBES)
        val expectedTitle = expectedChapterTitle(currentChapter, bookChapter)
        return try {
            val probes = candidates.mapIndexed { order, candidate ->
                probeScope.async {
                    semaphore.withPermit {
                        val resolved = resolveContentFallbackBookInCurrentRequest(waterfall, candidate) ?: run {
                            traceContentFallbackRejected(
                                "source_content_candidate_fast_display_rejected",
                                currentChapter,
                                candidate.book,
                                "detail"
                            )
                            return@withPermit null
                        }
                        val fallbackChapter = matchingChapter(
                            resolved.catalog,
                            targetTitle,
                            preferredChapterIndex = currentChapter.index
                        )
                            ?: run {
                                traceContentFallbackRejected(
                                    "source_content_candidate_fast_display_rejected",
                                    currentChapter,
                                    resolved.book,
                                    "missing_chapter"
                                )
                                return@withPermit null
                            }
                        val content = loadCleanContentInCurrentRequestWithTimeout(
                            fallbackChapter,
                            FAST_DISPLAY_CONTENT_TIMEOUT_MS,
                            fingerprint = null,
                            purpose = "fast-display",
                            expectedChapterTitle = expectedTitle
                        ) ?: run {
                            traceContentFallbackRejected(
                                "source_content_candidate_fast_display_rejected",
                                currentChapter,
                                resolved.book,
                                "content_null"
                            )
                            return@withPermit null
                        }
                        if (!hasDisplayableContent(content)) {
                            traceContentFallbackRejected(
                                "source_content_candidate_fast_display_rejected",
                                currentChapter,
                                resolved.book,
                                "empty_content",
                                content
                            )
                            return@withPermit null
                        }
                        val heading = leadingChapterHeading(expectedTitle, content.cleanedContent)
                        if (heading is LeadingChapterHeading.Conflict) {
                            traceContentFallbackRejected(
                                "source_content_candidate_fast_display_rejected",
                                currentChapter,
                                resolved.book,
                                "heading_conflict",
                                content
                            )
                            return@withPermit null
                        }
                        val readable = isReadableContent(content)
                        if (heading is LeadingChapterHeading.None && !readable) {
                            traceContentFallbackRejected(
                                "source_content_candidate_fast_display_rejected",
                                currentChapter,
                                resolved.book,
                                "missing_heading_low_quality",
                                content
                            )
                            return@withPermit null
                        }
                        if (!readable) {
                            traceContentFallbackQualityDiagnostic(
                                "source_content_candidate_fast_display_quality_diagnostic",
                                currentChapter,
                                resolved.book,
                                content
                            )
                        }
                        ContentFallback(order, resolved, fallbackChapter, content)
                    }
                }
            }
            val best = awaitFinishedValuesWithinLimit(
                probes,
                FAST_DISPLAY_TOTAL_TIMEOUT_MS,
                FAST_DISPLAY_SUCCESS_LIMIT
            ).sortedWith(contentFallbackComparator).firstOrNull()
            if (best == null) {
                AiBridgeTrace.event(
                    "source_content_candidate_fast_display_missing",
                    currentChapter.book.name,
                    AiBridgeTrace.fields(
                        "chapter" to currentChapter.name,
                        "policy" to policy.name.lowercase(),
                        "candidates" to candidates.size
                    )
                )
                null
            } else {
                recordDisplayedContentSource(
                    waterfall,
                    bookChapter,
                    best.resolved,
                    best.chapter,
                    "fast-display-content"
                )
                AiBridgeTrace.event(
                    "source_content_candidate_fast_display",
                    currentChapter.book.name,
                    AiBridgeTrace.fields(
                        "chapter" to currentChapter.name,
                        "policy" to policy.name.lowercase(),
                        "source" to sourceLabel(best.resolved.book),
                        "score" to best.content.report.qualityScore,
                        "coherence" to best.content.report.coherenceScore,
                        "cleaned" to best.content.report.cleanedLength
                    )
                )
                best.content
            }
        } finally {
            probeScope.coroutineContext.cancelChildren()
        }
    }

    private fun traceContentFallbackRejected(
        eventName: String,
        currentChapter: SourceChapter,
        candidateBook: SourceBook,
        reason: String,
        content: CleanContent? = null
    ) {
        AiBridgeTrace.event(
            eventName,
            currentChapter.book.name,
            AiBridgeTrace.fields(
                "chapter" to currentChapter.name,
                "source" to sourceLabel(candidateBook),
                "reason" to reason,
                "score" to content?.report?.qualityScore,
                "coherence" to content?.report?.coherenceScore,
                "cleaned" to content?.report?.cleanedLength,
                "warnings" to content?.report?.warnings?.joinToString(",").orEmpty()
            )
        )
    }

    private fun traceContentFallbackQualityDiagnostic(
        eventName: String,
        currentChapter: SourceChapter,
        candidateBook: SourceBook,
        content: CleanContent
    ) {
        AiBridgeTrace.event(
            eventName,
            currentChapter.book.name,
            AiBridgeTrace.fields(
                "chapter" to currentChapter.name,
                "source" to sourceLabel(candidateBook),
                "score" to content.report.qualityScore,
                "coherence" to content.report.coherenceScore,
                "cleaned" to content.report.cleanedLength,
                "warnings" to content.report.warnings.joinToString(",")
            )
        )
    }

    private suspend fun resolveContentFallbackBook(
        waterfall: BookContentWaterfall,
        candidate: RankedSearchBook
    ): ResolvedSourceBook? {
        val key = sourceBookKey(candidate.book)
        synchronized(waterfall.resolvedBooks) {
            if (waterfall.resolvedBooks.containsKey(key)) {
                return waterfall.resolvedBooks[key]
            }
        }
        val resolved = loadReadableBookWithTimeout(
            candidate.book,
            detailProbeEngine,
            CONTENT_FALLBACK_DETAIL_TIMEOUT_MS
        )
        if (resolved != null) {
            cacheResolvedBookInWaterfall(waterfall, resolved)
        } else {
            markResolvedBookFailed(waterfall, candidate.book)
        }
        return resolved
    }

    private suspend fun resolveContentFallbackBookInCurrentRequest(
        waterfall: BookContentWaterfall,
        candidate: RankedSearchBook
    ): ResolvedSourceBook? {
        val key = sourceBookKey(candidate.book)
        synchronized(waterfall.resolvedBooks) {
            if (waterfall.resolvedBooks.containsKey(key)) {
                return waterfall.resolvedBooks[key]
            }
        }
        val resolved = loadReadableBookInCurrentRequestWithTimeout(
            candidate.book,
            detailProbeEngine,
            CONTENT_FALLBACK_DETAIL_TIMEOUT_MS
        )
        if (resolved != null) {
            cacheResolvedBookInWaterfall(waterfall, resolved)
        } else {
            markResolvedBookFailed(waterfall, candidate.book)
        }
        return resolved
    }

    private suspend fun isTrustedResolvedBook(
        resolved: ResolvedSourceBook,
        mode: SourceContentTierMode = SourceContentTierMode.FULL
    ): Boolean {
        probeCatalogTail(resolved, mode)
        val chapterCount = resolved.catalog.chapters.size
        if (chapterCount < MIN_SEARCH_READABLE_CATALOG_CHAPTERS) return false
        if (canReadWithoutBookFingerprint(resolved)) return true
        if (mode.usesLightweightTier) {
            val trusted = chapterCount >= minReadableChapterCountFor(resolved.catalog.chapters.size)
            AiBridgeTrace.event(
                "source_quality_trusted_lightweight",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceLabel(resolved.book),
                    "chapters" to chapterCount,
                    "trusted" to trusted,
                    "reason" to "reading_light_skip_fingerprint"
                )
            )
            return trusted
        }
        return chapterCount >= minReadableChapterCountFor(resolved.catalog.chapters.size) &&
            bookFingerprintForResolved(resolved) != null
    }

    private suspend fun promoteTrustedResolvedBookInWaterfall(
        waterfall: BookContentWaterfall,
        resolved: ResolvedSourceBook,
        mode: SourceContentTierMode = SourceContentTierMode.FULL
    ): Boolean {
        if (!isTrustedResolvedBook(resolved, mode)) {
            markResolvedBookFailed(waterfall, resolved.book)
            return false
        }
        if (promoteResolvedBookInWaterfall(waterfall, resolved)) {
            recordTrustedResolvedBookQuality(resolved, "reading-tier-trusted")
        }
        return true
    }

    private fun recordTrustedResolvedBookQuality(
        resolved: ResolvedSourceBook,
        reason: String
    ) {
        val chapterCount = resolved.catalog.chapters.size
        if (chapterCount <= 0) return
        sourceQualityRouter.recordTrustedCatalogResolved(
            book = resolved.book,
            chapterCount = chapterCount,
            rawChapterCount = chapterCount
        )
        AiBridgeTrace.event(
            "source_quality_trusted_resolved",
            resolved.book.name,
            AiBridgeTrace.fields(
                "source" to sourceLabel(resolved.book.source),
                "chapters" to chapterCount,
                "reason" to reason
            )
        )
    }

    private fun cacheResolvedBookInWaterfall(
        waterfall: BookContentWaterfall,
        resolved: ResolvedSourceBook
    ) {
        val key = sourceBookKey(resolved.book)
        synchronized(waterfall.resolvedBooks) {
            waterfall.resolvedBooks[key] = resolved
        }
    }

    private fun promoteResolvedBookInWaterfall(
        waterfall: BookContentWaterfall,
        resolved: ResolvedSourceBook
    ): Boolean {
        cacheResolvedBookInWaterfall(waterfall, resolved)
        val key = sourceBookKey(resolved.book)
        return synchronized(waterfall.verifiedBooks) {
            if (waterfall.verifiedBooks.none { existing -> sourceBookKey(existing.book) == key }) {
                waterfall.verifiedBooks.add(resolved)
                true
            } else {
                false
            }
        }
    }

    private fun hasResolvedBook(waterfall: BookContentWaterfall, book: SourceBook): Boolean {
        val key = sourceBookKey(book)
        return synchronized(waterfall.resolvedBooks) {
            waterfall.resolvedBooks.containsKey(key)
        }
    }

    private fun cachedResolvedBook(waterfall: BookContentWaterfall, book: SourceBook): ResolvedSourceBook? {
        val key = sourceBookKey(book)
        return synchronized(waterfall.resolvedBooks) {
            waterfall.resolvedBooks[key]
        }
    }

    private fun hasVerifiedBook(waterfall: BookContentWaterfall, book: SourceBook): Boolean {
        val key = sourceBookKey(book)
        return synchronized(waterfall.verifiedBooks) {
            waterfall.verifiedBooks.any { existing -> sourceBookKey(existing.book) == key }
        }
    }

    private fun hasFailedBook(waterfall: BookContentWaterfall, book: SourceBook): Boolean {
        val key = sourceBookKey(book)
        return synchronized(waterfall.failedBooks) {
            key in waterfall.failedBooks
        }
    }

    private fun markResolvedBookFailed(waterfall: BookContentWaterfall, book: SourceBook) {
        val key = sourceBookKey(book)
        synchronized(waterfall.failedBooks) {
            waterfall.failedBooks.add(key)
        }
    }

    private fun isTrustedDisplayReady(waterfall: BookContentWaterfall, targetSize: Int): Boolean {
        return isTrustedTierReady(waterfall, targetSize) && hasTrustedCover(waterfall)
    }

    private fun isTrustedTierReady(waterfall: BookContentWaterfall, targetSize: Int): Boolean {
        return verifiedBookCount(waterfall) >= targetSize
    }

    private fun hasTrustedCover(waterfall: BookContentWaterfall): Boolean {
        return verifiedBooksSnapshot(waterfall).any { resolved ->
            inspectCoverUrl(selectVerifiedCover(resolved.detail.coverUrl, resolved.book.coverUrl)).usable
        }
    }

    private suspend fun bestFirstDisplayBook(waterfall: BookContentWaterfall): ResolvedSourceBook? {
        val ranked = verifiedBooksSnapshot(waterfall).mapIndexed { index, resolved ->
            readableResolvedBook(index, resolved)
        }.sortedWith(readableResolvedBookComparator)
        val best = ranked.firstOrNull() ?: return null
        AiBridgeTrace.event(
            "source_first_display_best",
            waterfall.sourceBook.name,
            "source_${sourceLabel(best.resolved.book).debugToken()}" +
                "_readable_${best.readableChapterCount}" +
                "_lastOrdinal_${best.lastReadableOrdinal}" +
                "_tailGaps_${best.tailOrdinalGapCount}" +
                "_tailScore_${best.tailContinuityScore}" +
                "_raw_${best.resolved.catalog.chapters.size}" +
                "_trusted_${ranked.size}"
        )
        return best.resolved
    }

    private fun loadPersistedTierIntoWaterfall(
        waterfall: BookContentWaterfall,
        shelfBookId: String?
    ) {
        val file = persistedTierFile(shelfBookId) ?: run {
            AiBridgeTrace.event(
                "source_content_tier_persisted_load",
                waterfall.sourceBook.name,
                AiBridgeTrace.fields("loaded" to 0, "reason" to "missing_shelf_id")
            )
            return
        }
        if (!file.exists()) {
            AiBridgeTrace.event(
                "source_content_tier_persisted_load",
                waterfall.sourceBook.name,
                AiBridgeTrace.fields("loaded" to 0, "reason" to "missing_file", "shelf" to shelfBookId.orEmpty())
            )
            return
        }
        val beforeCandidates = synchronized(waterfall.candidates) { waterfall.candidates.size }
        val candidates = distinctPersistedTierRouteIds(
            file.readLines()
                .map { line -> line.trim() }
                .filter { routeId -> SourceEngineBookRoute.isBookId(routeId) }
        )
            .mapNotNull { routeId ->
                runCatching {
                    val route = SourceEngineBookRoute.decodeBookId(routeId)
                    val source = sourceFinder(route.sourceUrl)
                    SourceEngineBookRoute.toSourceBook(source, route)
                }.getOrNull()
            }
            .mapIndexed { index, book ->
                RankedSearchBook(
                    book = book,
                    score = MAX_SOURCE_SCORE,
                    evidence = PERSISTED_TIER_EVIDENCE,
                    sourceIndex = index,
                    resultIndex = 0
                )
            }
        if (candidates.isNotEmpty()) {
            rememberBookIdentityProfileFromEvidence(
                waterfall.sourceBook,
                listOf(waterfall.sourceBook) + candidates.map { candidate -> candidate.book }
            )
        }
        mergeWaterfallCandidates(waterfall, candidates)
        AiBridgeTrace.event(
            "source_content_tier_persisted_load",
            waterfall.sourceBook.name,
            AiBridgeTrace.fields(
                "loaded" to candidates.size,
                "shelf" to shelfBookId.orEmpty(),
                "candidatesBefore" to beforeCandidates,
                "candidatesAfter" to synchronized(waterfall.candidates) { waterfall.candidates.size },
                "sources" to candidates.take(5).joinToString("|") { candidate -> sourceLabel(candidate.book) }
            )
        )
    }

    private fun persistVerifiedTier(
        waterfall: BookContentWaterfall,
        shelfBookId: String?
    ) {
        val file = persistedTierFile(shelfBookId) ?: return
        val resolvedBooks = verifiedBooksSnapshot(waterfall).take(BOOK_CONTENT_TIER_TARGET_SIZE)
        val routeIds = resolvedBooks
            .take(BOOK_CONTENT_TIER_TARGET_SIZE)
            .map { resolved -> SourceEngineBookRoute.bookId(resolved.book) }
            .let(::distinctPersistedTierRouteIds)
        val existingRouteIds = if (file.exists()) {
            distinctPersistedTierRouteIds(
                file.readLines()
                    .map { line -> line.trim() }
                    .filter { routeId -> SourceEngineBookRoute.isBookId(routeId) }
            )
        } else {
            emptyList()
        }
        // Rounds that verified nothing still run the health cull, otherwise a tier whose
        // routes have all gone bad can never evict them.
        if (routeIds.isEmpty() && existingRouteIds.isEmpty()) return
        val failedExistingRouteIds = existingRouteIds
            .filter { routeId -> persistedTierRouteFailed(routeId, waterfall) }
            .toSet()
        val healthDecision = SourceContentTierHealthPolicy.evaluate(
            tierSize = existingRouteIds.size,
            failedRoutes = failedExistingRouteIds.size
        )
        val retainedExistingRouteIds = if (healthDecision.cullFailedRoutes) {
            existingRouteIds.filterNot { routeId -> routeId in failedExistingRouteIds }
        } else {
            existingRouteIds
        }
        val mergedRouteIds = distinctPersistedTierRouteIds(routeIds + retainedExistingRouteIds)
            .take(BOOK_CONTENT_TIER_TARGET_SIZE)
        if (mergedRouteIds == existingRouteIds) return
        file.parentFile?.mkdirs()
        file.writeText(mergedRouteIds.joinToString("\n"))
        AiBridgeTrace.event(
            "source_content_tier_persisted_save",
            waterfall.sourceBook.name,
            AiBridgeTrace.fields(
                "saved" to mergedRouteIds.size,
                "current" to routeIds.size,
                "existing" to existingRouteIds.size,
                "failedExisting" to failedExistingRouteIds.size,
                "evictedExisting" to if (healthDecision.cullFailedRoutes) failedExistingRouteIds.size else 0,
                "failureThreshold" to healthDecision.threshold,
                "healthAction" to if (healthDecision.cullFailedRoutes) "cull_failed" else "keep",
                "shelf" to shelfBookId.orEmpty(),
                "trusted" to verifiedBookCount(waterfall),
                "sources" to resolvedBooks.take(5).joinToString("|") { resolved -> sourceLabel(resolved.book) }
            )
        )
    }

    private fun persistedTierFile(shelfBookId: String?): File? {
        if (shelfBookId.isNullOrBlank()) return null
        return File(bookCacheFolderPath(shelfBookId), SOURCE_ENGINE_TIER_FILE_NAME)
    }

    /**
     * A reading-triggered full fill is pending while the tier is below target and the pool
     * has changed since the last completed global pass. Books whose whole source universe is
     * smaller than the target record the pool size when a global pass runs to completion, so
     * they are not re-searched on every open; a cull (or any external pool change) re-arms
     * the fill.
     */
    fun isPersistedTierFillPending(collBookBean: CollBookBean): Boolean {
        val shelfBookId = tierShelfBookId(collBookBean)
        val routes = persistedTierRouteCount(shelfBookId)
        if (routes >= BOOK_CONTENT_TIER_TARGET_SIZE) return false
        val completedRoutes = completedTierFillRouteCount(shelfBookId) ?: return true
        return routes != completedRoutes
    }

    private fun persistedTierRouteCount(shelfBookId: String?): Int {
        val file = persistedTierFile(shelfBookId) ?: return 0
        if (!file.exists()) return 0
        return distinctPersistedTierRouteIds(
            file.readLines()
                .map { line -> line.trim() }
                .filter { routeId -> SourceEngineBookRoute.isBookId(routeId) }
        ).size
    }

    private fun completedTierFillRouteCount(shelfBookId: String?): Int? {
        val file = tierFillMarkerFile(shelfBookId) ?: return null
        if (!file.isFile) return null
        return file.readText().trim().toIntOrNull()
    }

    private fun recordCompletedTierFill(shelfBookId: String?, status: SourceContentTierPrepareResult) {
        val file = tierFillMarkerFile(shelfBookId) ?: return
        val routes = persistedTierRouteCount(shelfBookId)
        file.parentFile?.mkdirs()
        file.writeText(routes.toString())
        AiBridgeTrace.event(
            "source_content_tier_full_fill_recorded",
            shelfBookId.orEmpty(),
            AiBridgeTrace.fields(
                "routes" to routes,
                "status" to status.name.lowercase()
            )
        )
    }

    private fun tierFillMarkerFile(shelfBookId: String?): File? {
        if (shelfBookId.isNullOrBlank()) return null
        return File(bookCacheFolderPath(shelfBookId), SOURCE_ENGINE_TIER_FILL_MARKER_FILE_NAME)
    }

    /**
     * Canonical per-book tier storage key. Shelf books already carry the shelf id, while
     * search and detail sessions carry the route id as `_id`; both must resolve to the same
     * tier file so a tier built during search or detail is visible when the same book is
     * later read from the shelf.
     */
    private fun tierShelfBookId(collBookBean: CollBookBean?): String? {
        val id = collBookBean?.get_id()
        if (SourceEngineBookRoute.isShelfBookId(id)) return id
        val title = collBookBean?.title?.trim().orEmpty()
        if (title.isBlank()) return id
        return BookIdentity.sourceEngineShelfId(title, collBookBean?.author)
    }

    private fun persistedTierRouteFailed(routeId: String, waterfall: BookContentWaterfall): Boolean {
        val key = runCatching {
            SourceEngineBookRoute.sourceBookKey(SourceEngineBookRoute.decodeBookId(routeId))
        }.getOrNull() ?: return false
        return synchronized(waterfall.failedBooks) {
            key in waterfall.failedBooks
        }
    }

    private fun distinctPersistedTierRouteIds(routeIds: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        return routeIds.filter { routeId ->
            val key = persistedTierRouteKey(routeId) ?: routeId
            seen.add(key)
        }
    }

    private fun persistedTierRouteKey(routeId: String): String? {
        return runCatching {
            SourceEngineBookRoute.sourceKey(SourceEngineBookRoute.decodeBookId(routeId))
        }.getOrNull()
    }

    private fun verifiedBookCount(waterfall: BookContentWaterfall): Int {
        return synchronized(waterfall.verifiedBooks) {
            waterfall.verifiedBooks.size
        }
    }

    private fun verifiedBooksSnapshot(waterfall: BookContentWaterfall): List<ResolvedSourceBook> {
        return synchronized(waterfall.verifiedBooks) {
            waterfall.verifiedBooks.toList()
        }.sortedWith(
            compareByDescending<ResolvedSourceBook> { sourceQualityRouter.bookSourceScore(it.book) }
                .thenByDescending { it.catalog.chapters.size }
                .thenBy { sourcePriorityIndex(it.book.source, it.book.name) }
        )
    }

    private fun v8ValidationResolvedBookForContentTier(
        waterfall: BookContentWaterfall,
        collBookBean: CollBookBean?,
        mode: SourceContentTierMode
    ): ResolvedSourceBook? {
        val ranked = verifiedBooksSnapshot(waterfall)
        if (mode != SourceContentTierMode.CATALOG_FULL_SCAN) return ranked.firstOrNull()
        val visibleChapters = collBookBean?.getBookChapters().orEmpty()
        if (visibleChapters.isEmpty()) return ranked.firstOrNull()
        val visibleCatalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(
            visibleChapters.map { chapter -> chapter.title.orEmpty() }
        )
        val visibleSourceBookKey = visibleChapters.mapNotNull { chapter ->
            val payload = chapter.link
                ?.takeIf(SourceEngineBookRoute::isChapterId)
                ?.let { link ->
                    runCatching { SourceEngineBookRoute.decodeChapterId(link) }.getOrNull()
                }
                ?: return@mapNotNull null
            SourceEngineCatalogMarkRegistry.sourceBookKey(payload.sourceUrl, payload.bookUrl)
        }.distinct().singleOrNull()
        fun matchesVisibleCatalog(resolved: ResolvedSourceBook): Boolean {
            return v8CatalogMarkIdentity(resolved, waterfall) == visibleCatalogIdentity
        }
        return ranked.firstOrNull { resolved ->
            visibleSourceBookKey != null &&
                sourceBookKey(resolved.book) == visibleSourceBookKey &&
                matchesVisibleCatalog(resolved)
        } ?: ranked.firstOrNull(::matchesVisibleCatalog)
    }

    private fun bookWaterfallKey(book: SourceBook): String {
        bookIdentityProfileFor(book)?.let { profile -> return profile.waterfallKey }
        return rawBookWaterfallKey(book)
    }

    private fun rawBookWaterfallKey(book: SourceBook): String {
        val author = normalizedAuthor(book.author)
        return normalizeHint(book.name) + "\n" + author
    }

    private fun sourceBookKey(book: SourceBook): String {
        return SourceEngineBookRoute.sourceBookKey(book)
    }

    internal fun matchingChapter(
        catalog: CanonicalChapterList,
        targetTitle: NormalizedChapterTitle,
        preferredChapterIndex: Int = -1
    ): SourceChapter? {
        val chapters = catalog.chapters
        if (chapters.isEmpty()) return null
        val targetKey = targetTitle.key
        val targetOrdinal = targetTitle.ordinal
        if (targetOrdinal == null) {
            val exactMatches = chapters.withIndex().filter { (_, chapter) ->
                chapter.key == targetKey || chapterNormalizer.normalize(chapter.displayTitle).key == targetKey
            }
            if (exactMatches.isNotEmpty()) {
                return selectBestIndexedChapterMatch(exactMatches, preferredChapterIndex)
            }
            val compatibleMatches = chapters.withIndex().filter { (_, chapter) ->
                chapterTitleSuffixCompatible(targetKey, chapter.displayTitle)
            }
            return selectBestIndexedChapterMatch(compatibleMatches, preferredChapterIndex)
        }
        val targetSuffix = chapterTitleSuffixKey(targetTitle.displayTitle)
        val rankedMatches = ArrayList<Pair<Int, IndexedValue<CanonicalChapter>>>()
        chapters.withIndex().forEach { indexed ->
            val chapter = indexed.value
            if (chapter.ordinal != targetOrdinal) return@forEach
            val candidateSuffix = chapterTitleSuffixKey(chapter.displayTitle)
            val tier = when {
                targetSuffix.isNotBlank() && candidateSuffix == targetSuffix -> 0
                targetSuffix.isNotBlank() &&
                    candidateSuffix.isNotBlank() &&
                    (targetSuffix.contains(candidateSuffix) || candidateSuffix.contains(targetSuffix)) -> 1
                targetSuffix.isBlank() || candidateSuffix.isBlank() -> 2
                else -> -1
            }
            if (tier >= 0) {
                rankedMatches.add(tier to indexed)
            }
        }
        if (rankedMatches.isEmpty()) return null
        val bestTier = rankedMatches.minOf { (tier, _) -> tier }
        val tierMatches = rankedMatches
            .filter { (tier, _) -> tier == bestTier }
            .map { (_, indexed) -> indexed }
        return selectBestIndexedChapterMatch(tierMatches, preferredChapterIndex)
    }

    private fun selectBestIndexedChapterMatch(
        matches: List<IndexedValue<CanonicalChapter>>,
        preferredChapterIndex: Int
    ): SourceChapter? {
        if (matches.isEmpty()) return null
        val selected = if (preferredChapterIndex >= 0) {
            matches.minWithOrNull(
                compareBy<IndexedValue<CanonicalChapter>> { kotlin.math.abs(it.index - preferredChapterIndex) }
                    .thenBy { it.index }
            )
        } else {
            matches.first()
        }
        return selected?.value?.sourceChapters?.firstOrNull()
    }

    private fun chapterTitleSuffixCompatible(
        normalizedTarget: String,
        candidateTitle: String
    ): Boolean {
        val targetSuffix = if (normalizedTarget.startsWith("n:")) {
            ""
        } else {
            chapterTitleSuffixKey(normalizedTarget)
        }
        val candidateSuffix = chapterTitleSuffixKey(candidateTitle)
        if (targetSuffix.isBlank() || candidateSuffix.isBlank()) return true
        return targetSuffix == candidateSuffix ||
            targetSuffix.contains(candidateSuffix) ||
            candidateSuffix.contains(targetSuffix)
    }

    private fun chapterTitleSuffixKey(title: String): String {
        val displayTitle = chapterNormalizer.normalize(title).displayTitle
        val chapterMatch = CHAPTER_TITLE_ORDINAL_PATTERN.findAll(displayTitle)
            .filter { match -> match.groupValues[2] != "卷" }
            .lastOrNull()
        val suffix = if (chapterMatch != null) {
            displayTitle.substring(chapterMatch.range.last + 1)
        } else {
            NUMERIC_CHAPTER_TITLE_PREFIX.replace(displayTitle, "")
        }
        return normalizeHint(
            SEARCH_NOISE_PARENTHESIS.replace(suffix, "")
        )
    }

    private suspend fun bookFingerprintForChapter(chapter: SourceChapter): BookContentFingerprint? {
        val stableBookKey = sourceBookKey(chapter.book)
        bookFingerprintCache[stableBookKey]?.snapshot?.let { return it.takeIf { fingerprint -> fingerprint.usable } }
        SourceEngineBookRoute.bookId(chapter.book).let { routeId ->
            bookFingerprintCache[routeId]?.snapshot?.let { return it.takeIf { fingerprint -> fingerprint.usable } }
        }
        val resolved = loadReadableBookWithTimeout(
            chapter.book,
            detailProbeEngine,
            FINGERPRINT_PROFILE_RESOLVE_TIMEOUT_MS
        ) ?: return null
        return bookFingerprintForResolved(resolved)
    }

    private suspend fun bookFingerprintForResolved(resolved: ResolvedSourceBook): BookContentFingerprint? {
        return bookFingerprintProfileForResolved(resolved)?.snapshot?.takeIf { fingerprint -> fingerprint.usable }
    }

    private suspend fun contentFingerprintForResolved(resolved: ResolvedSourceBook): BookContentFingerprint? {
        return if (canReadWithoutBookFingerprint(resolved)) {
            null
        } else {
            bookFingerprintForResolved(resolved)
        }
    }

    private fun canReadWithoutBookFingerprint(resolved: ResolvedSourceBook): Boolean {
        return resolved.catalog.chapters.size >= MIN_SEARCH_READABLE_CATALOG_CHAPTERS &&
            trustedFingerprintUpperExclusive(resolved.catalog.chapters.size) < MIN_USABLE_FINGERPRINT_TRUSTED_CHAPTERS
    }

    private fun minReadableChapterCountFor(catalogChapterCount: Int): Int {
        return if (catalogChapterCount < MIN_READABLE_CATALOG_CHAPTERS) {
            MIN_SEARCH_READABLE_CATALOG_CHAPTERS
        } else {
            MIN_READABLE_CATALOG_CHAPTERS
        }
    }

    private suspend fun bookFingerprintProfileForResolved(resolved: ResolvedSourceBook): BookContentFingerprintProfile? {
        val cacheKey = fingerprintCacheKey(resolved)
        cachedFingerprintProfile(resolved, cacheKey)?.let { return it }
        val lock = synchronized(bookFingerprintBuildLocks) {
            bookFingerprintBuildLocks.getOrPut(cacheKey) { Mutex() }
        }
        return lock.withLock {
            cachedFingerprintProfile(resolved, cacheKey)?.let { return@withLock it }
            val trustedUpperExclusive = trustedFingerprintUpperExclusive(resolved.catalog.chapters.size)
            val profile = BookContentFingerprintProfile(bookContentFingerprinter, MAX_FINGERPRINT_PROFILE_CONTENTS)
            val startedAt = System.currentTimeMillis()
            val chapters = trustedFingerprintChapters(resolved.catalog.chapters)
            AiBridgeTrace.event(
                "source_book_fingerprint_build_started",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "source" to sourceLabel(resolved.book),
                    "catalog" to resolved.catalog.chapters.size,
                    "trustedWindow" to chapters.size,
                    "trustedUpperExclusive" to trustedUpperExclusive
                )
            )
            val contents = withTimeoutOrNull(FINGERPRINT_BUILD_TOTAL_TIMEOUT_MS) {
                if (chapters.size < MIN_FINGERPRINT_TRUSTED_CHAPTERS) return@withTimeoutOrNull emptyList()
                supervisorScope {
                    val semaphore = Semaphore(MAX_FINGERPRINT_CONCURRENT_CONTENT_PROBES)
                    chapters.map { chapter ->
                        async {
                            semaphore.withPermit {
                                loadSharedV8ProbeContentWithTimeout(
                                    chapter = chapter,
                                    resolved = resolved,
                                    fingerprint = null,
                                    timeoutMs = FINGERPRINT_CONTENT_TIMEOUT_MS,
                                    purpose = "fingerprint"
                                ).readableCleanedContent
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
            }
            contents?.let { profile.addTrustedContents(it) }
            cacheFingerprintProfile(resolved, cacheKey, profile, trustedUpperExclusive)
            Log.i(
                TAG,
                "operation=bookFingerprintBuilt provider=$providerName title=${resolved.detail.name} " +
                    "usable=${profile.snapshot.usable} trusted=${profile.snapshot.trustedChapterCount} " +
                    "characters=${profile.snapshot.characterTerms.size} environments=${profile.snapshot.environmentTerms.size}"
            )
            AiBridgeTrace.state(
                "source_book_fingerprint_built",
                resolved.detail.name,
                fingerprintTraceValue(profile.snapshot) +
                    "_inputChapters_${chapters.size}_contents_${contents?.size ?: 0}" +
                    "_timeout_${contents == null}_durationMs_${System.currentTimeMillis() - startedAt}"
            )
            profile
        }
    }

    private fun cachedFingerprintProfile(
        resolved: ResolvedSourceBook,
        cacheKey: String = fingerprintCacheKey(resolved)
    ): BookContentFingerprintProfile? {
        val stableBookKey = sourceBookKey(resolved.book)
        val profile = bookFingerprintCache[cacheKey]
            ?: bookFingerprintCache[resolved.routeId]
            ?: bookFingerprintCache[stableBookKey]?.takeIf { cached -> cached.snapshot.usable }
            ?: run {
                val shared = bookFingerprintCache[stableBookKey]
                if (shared != null && !shared.snapshot.usable) {
                    AiBridgeTrace.event(
                        "source_book_fingerprint_cache_ignored",
                        resolved.detail.name,
                        "source_${sourceLabel(resolved.book).debugToken()}" +
                            "_reason_unusable_shared_trusted_${shared.snapshot.trustedChapterCount}"
                    )
                }
                return null
            }
        bookFingerprintCache[cacheKey] = profile
        bookFingerprintCache[resolved.routeId] = profile
        if (profile.snapshot.usable) {
            bookFingerprintCache[stableBookKey] = profile
        }
        val trustedUpperExclusive = bookFingerprintTrustedUpperCache[cacheKey]
            ?: bookFingerprintTrustedUpperCache[resolved.routeId]
            ?: bookFingerprintTrustedUpperCache[stableBookKey]?.takeIf { profile.snapshot.usable }
        if (trustedUpperExclusive != null) {
            bookFingerprintTrustedUpperCache[cacheKey] = trustedUpperExclusive
            bookFingerprintTrustedUpperCache[resolved.routeId] = trustedUpperExclusive
            if (profile.snapshot.usable) {
                bookFingerprintTrustedUpperCache[stableBookKey] = trustedUpperExclusive
            }
        }
        return profile
    }

    private fun cacheFingerprintProfile(
        resolved: ResolvedSourceBook,
        cacheKey: String,
        profile: BookContentFingerprintProfile,
        trustedUpperExclusive: Int
    ) {
        val stableBookKey = sourceBookKey(resolved.book)
        listOf(cacheKey, resolved.routeId).forEach { key ->
            bookFingerprintCache[key] = profile
            bookFingerprintTrustedUpperCache[key] = trustedUpperExclusive
        }
        if (profile.snapshot.usable) {
            bookFingerprintCache[stableBookKey] = profile
            bookFingerprintTrustedUpperCache[stableBookKey] = trustedUpperExclusive
        }
    }

    private fun recordTrustedFingerprintContent(
        chapter: SourceChapter,
        content: CleanContent
    ) {
        if (!isReadableContent(content)) return
        val routeId = SourceEngineBookRoute.bookId(chapter.book)
        val stableBookKey = sourceBookKey(chapter.book)
        val profile = bookFingerprintCache[routeId]
            ?: bookFingerprintCache[stableBookKey]?.takeIf { cached -> cached.snapshot.usable }
            ?: return
        val trustedUpperExclusive = bookFingerprintTrustedUpperCache[routeId]
            ?: bookFingerprintTrustedUpperCache[stableBookKey]?.takeIf { profile.snapshot.usable }
            ?: return
        if (chapter.index >= trustedUpperExclusive) return
        val before = profile.snapshot
        val after = profile.addTrustedContent(content.cleanedContent)
        if (after.usable) {
            bookFingerprintCache[stableBookKey] = profile
            bookFingerprintTrustedUpperCache[stableBookKey] = trustedUpperExclusive
        }
        if (after.trustedChapterCount != before.trustedChapterCount) {
            Log.i(
                TAG,
                "operation=bookFingerprintUpdated provider=$providerName title=${chapter.book.name} " +
                    "chapter=${chapter.name} trusted=${after.trustedChapterCount} " +
                    "characters=${after.characterTerms.size} environments=${after.environmentTerms.size}"
            )
            AiBridgeTrace.event(
                "source_book_fingerprint_updated",
                chapter.book.name,
                "chapter_${chapter.name.debugToken()}_trusted_${after.trustedChapterCount}" +
                    "_characters_${after.characterTerms.size}_environments_${after.environmentTerms.size}"
            )
            AiBridgeTrace.state(
                "source_book_fingerprint_snapshot",
                chapter.book.name,
                fingerprintTraceValue(after)
            )
        }
    }

    private fun fingerprintTraceValue(fingerprint: BookContentFingerprint): String {
        val characters = fingerprint.characterProfiles.take(8).joinToString(",") { term ->
            "${term.term}:${term.category}:${term.chapterHitCount}/${term.totalHitCount}/${term.weight}"
        }.debugToken()
        val environments = fingerprint.environmentProfiles.take(10).joinToString(",") { term ->
            "${term.term}:${term.category}:${term.chapterHitCount}/${term.totalHitCount}/${term.weight}"
        }.debugToken()
        return "usable_${fingerprint.usable}_trusted_${fingerprint.trustedChapterCount}" +
            "_characters_${fingerprint.characterTerms.size}_environments_${fingerprint.environmentTerms.size}" +
            "_topCharacters_$characters" +
            "_topEnvironments_$environments"
    }

    private fun trustedFingerprintChapters(chapters: List<CanonicalChapter>): List<SourceChapter> {
        if (chapters.isEmpty()) return emptyList()
        val trustedUpperExclusive = trustedFingerprintUpperExclusive(chapters.size)
        if (trustedUpperExclusive <= 0) return emptyList()
        val indexes = linkedSetOf<Int>()
        repeat(minOf(FINGERPRINT_TRUSTED_HEAD_CHAPTERS, trustedUpperExclusive)) { index ->
            indexes.add(index)
        }
        val fractions = listOf(0.10, 0.20, 0.35, 0.50, 0.65, 0.80, 0.90)
        fractions.forEach { fraction ->
            val index = (trustedUpperExclusive * fraction).toInt().coerceIn(0, trustedUpperExclusive - 1)
            indexes.add(index)
        }
        if (trustedUpperExclusive > FINGERPRINT_TRUSTED_HEAD_CHAPTERS) {
            indexes.add((trustedUpperExclusive - 1).coerceAtLeast(0))
        }
        return indexes
            .sorted()
            .take(MAX_FINGERPRINT_TRUSTED_CHAPTERS)
            .mapNotNull { index -> chapters.getOrNull(index)?.sourceChapters?.firstOrNull() }
    }

    private fun trustedFingerprintUpperExclusive(chapterCount: Int): Int {
        val excludedTail = when {
            chapterCount >= 100 -> FINGERPRINT_EXCLUDED_TAIL_CHAPTERS
            chapterCount >= 30 -> maxOf(FINGERPRINT_MIN_EXCLUDED_TAIL_CHAPTERS, chapterCount / 4)
            else -> FINGERPRINT_MIN_EXCLUDED_TAIL_CHAPTERS
        }.coerceAtMost(chapterCount)
        return (chapterCount - excludedTail).coerceAtLeast(0)
    }

    private fun fingerprintCacheKey(resolved: ResolvedSourceBook): String {
        return listOf(
            sourceBookKey(resolved.book),
            resolved.catalog.chapters.size.toString(),
            resolved.catalog.chapters.firstOrNull()?.displayTitle.orEmpty(),
            resolved.catalog.chapters.lastOrNull()?.displayTitle.orEmpty()
        ).joinToString("\n")
    }

    private suspend fun probeCatalogTail(
        resolved: ResolvedSourceBook,
        mode: SourceContentTierMode = SourceContentTierMode.FULL
    ): CatalogTailProbeResult {
        val chapters = resolved.catalog.chapters
        if (chapters.isEmpty()) {
            return CatalogTailProbeResult(keepUntil = 0, checkedCount = 0, method = "empty")
        }
        if (mode.usesLightweightTier) {
            AiBridgeTrace.event(
                "source_catalog_tail_probe_skipped",
                resolved.detail.name,
                AiBridgeTrace.fields(
                    "raw" to chapters.size,
                    "method" to "reading-light",
                    "reason" to "skip_content_probe"
                )
            )
            return CatalogTailProbeResult(
                keepUntil = chapters.size,
                checkedCount = 0,
                method = "reading-light-skip"
            )
        }
        if (!enableLegacyTailProbeOnly) {
            return CatalogTailProbeResult(
                keepUntil = chapters.size,
                checkedCount = 0,
                method = "disabled-probe-only"
            )
        }
        val cacheKey = tailProbeCacheKey(resolved)
        catalogTailProbeCache[cacheKey]?.let { result -> return result }
        val lock = synchronized(catalogTailProbeLocks) {
            catalogTailProbeLocks.getOrPut(cacheKey) { Mutex() }
        }
        return lock.withLock {
            catalogTailProbeCache[cacheKey]?.let { result ->
                return@withLock result
            }

            val fingerprint = if (mode.usesLightweightTier) {
                null
            } else {
                contentFingerprintForResolved(resolved)
            }
            val probe = withTimeoutOrNull(CATALOG_TAIL_TOTAL_TIMEOUT_MS) {
                locateCatalogTailBoundary(chapters, fingerprint)
            } ?: CatalogTailProbeResult(
                keepUntil = chapters.size,
                checkedCount = 0,
                method = "timeout"
            )
            val keepUntil = probe.keepUntil.coerceIn(0, chapters.size)
            val result = probe.copy(keepUntil = keepUntil)

            if (keepUntil < chapters.size) {
                traceTailProbeSamples(chapters, keepUntil, fingerprint)
                Log.w(
                    TAG,
                    "operation=catalogTailProbeDetected provider=$providerName title=${resolved.detail.name} " +
                        "rawChapters=${chapters.size} suggestedKeepUntil=$keepUntil " +
                        "suspect=${chapters.size - keepUntil} " +
                        "checked=${probe.checkedCount} method=${probe.method} " +
                        "lastTrusted=${chapters.getOrNull(keepUntil - 1)?.displayTitle} " +
                        "firstSuspect=${chapters.getOrNull(keepUntil)?.displayTitle}"
                )
                AiBridgeTrace.event(
                    "source_catalog_tail_probe_detected",
                    resolved.detail.name,
                    "raw_${chapters.size}_suggestedKeepUntil_${keepUntil}_suspect_${chapters.size - keepUntil}" +
                        "_method_${probe.method.debugToken()}_lastTrusted_${chapters.getOrNull(keepUntil - 1)?.displayTitle.orEmpty().debugToken()}" +
                        "_firstSuspect_${chapters.getOrNull(keepUntil)?.displayTitle.orEmpty().debugToken()}" +
                        "_action_probe_only"
                )
            } else {
                if (probe.checkedCount > 0) {
                    AiBridgeTrace.event(
                        "source_catalog_tail_probe_clean",
                        resolved.detail.name,
                        "raw_${chapters.size}_checked_${probe.checkedCount}_method_${probe.method.debugToken()}" +
                            "_action_probe_only"
                    )
                }
            }
            catalogTailProbeCache[cacheKey] = result
            result
        }
    }

    private fun dropLeadingCatalogFrontMatter(
        bookName: String,
        chapters: List<CanonicalChapter>
    ): List<CanonicalChapter> {
        if (chapters.size < 2) return chapters
        if (!isCatalogFrontMatterTitle(chapters.first().displayTitle)) return chapters
        val firstStoryIndex = chapters.indexOfFirst { chapter ->
            isStoryCatalogTitle(chapter.displayTitle)
        }
        if (firstStoryIndex <= 0) return chapters
        val frontMatter = chapters.take(firstStoryIndex)
        AiBridgeTrace.event(
            "source_catalog_display_head_trimmed",
            bookName,
            "raw_${chapters.size}_kept_${chapters.size - firstStoryIndex}_removed_${firstStoryIndex}" +
                "_firstRemoved_${frontMatter.firstOrNull()?.displayTitle.orEmpty().debugToken()}" +
                "_firstKept_${chapters.getOrNull(firstStoryIndex)?.displayTitle.orEmpty().debugToken()}"
        )
        return chapters.drop(firstStoryIndex)
    }

    private fun isStoryCatalogTitle(title: String): Boolean {
        val trimmed = title.trim()
        return CHAPTER_TITLE_ORDINAL_PATTERN.containsMatchIn(trimmed) ||
            trimmed.startsWith("序章") ||
            trimmed.startsWith("楔子")
    }

    private fun isCatalogFrontMatterTitle(title: String): Boolean {
        val normalized = normalizeHint(title)
        return normalized == "资料" ||
            normalized.matches(CATALOG_FRONT_MATTER_DATA_PATTERN) ||
            normalized in CATALOG_FRONT_MATTER_TITLES
    }

    private suspend fun traceTailProbeSamples(
        chapters: List<CanonicalChapter>,
        keepUntil: Int,
        fingerprint: BookContentFingerprint?
    ) {
        val start = keepUntil.coerceAtMost(chapters.size)
        chapters
            .subList(start, minOf(chapters.size, start + MAX_CATALOG_TAIL_REJECTION_TRACE_CHAPTERS))
            .forEach { canonical ->
                val chapter = canonical.sourceChapters.firstOrNull() ?: return@forEach
                val content = loadCleanContentWithTimeout(chapter, CATALOG_TAIL_CONTENT_TIMEOUT_MS, fingerprint)
                if (content == null) {
                    AiBridgeTrace.event(
                        "source_catalog_tail_probe_rejected",
                        chapter.book.name,
                        "chapter_${chapter.name.debugToken()}_content_null_fingerprint_${fingerprint != null}"
                    )
                } else if (!isReadableContent(content)) {
                    traceTailProbeRejected(chapter, content, fingerprint)
                } else {
                    AiBridgeTrace.event(
                        "source_catalog_tail_probe_sample_readable",
                        chapter.book.name,
                        "chapter_${chapter.name.debugToken()}_score_${content.report.qualityScore}" +
                            "_coherence_${content.report.coherenceScore}_fingerprint_${fingerprint != null}"
                    )
                }
            }
    }

    private suspend fun locateCatalogTailBoundary(
        chapters: List<CanonicalChapter>,
        fingerprint: BookContentFingerprint?
    ): CatalogTailProbeResult {
        val lengthSamples = mutableMapOf<Int, Int?>()
        return tailBoundaryLocator.locate(chapters.size) { index ->
            val sourceChapter = chapters[index].sourceChapters.firstOrNull()
            if (sourceChapter == null) {
                false
            } else {
                val content = loadCleanContentWithTimeout(sourceChapter, CATALOG_TAIL_CONTENT_TIMEOUT_MS, fingerprint)
                val readable = content?.let { isReadableContent(it) } == true
                if (content != null && !readable) {
                    traceTailProbeRejected(sourceChapter, content, fingerprint)
                }
                if (!readable) {
                    lengthSamples[index] = null
                    false
                } else {
                    val previousLengths = tailAverageLengthSamplesBefore(index, chapters, fingerprint, lengthSamples)
                    val tooShort = isTailChapterTooShortAgainstAverage(content.report.cleanedLength, previousLengths)
                    if (tooShort) {
                        traceTailProbeTooShort(sourceChapter, content, previousLengths)
                        lengthSamples[index] = null
                        false
                    } else {
                        lengthSamples[index] = content.report.cleanedLength
                        true
                    }
                }
            }
        }
    }

    private suspend fun tailAverageLengthSamplesBefore(
        index: Int,
        chapters: List<CanonicalChapter>,
        fingerprint: BookContentFingerprint?,
        lengthSamples: MutableMap<Int, Int?>
    ): List<Int> {
        val start = (index - CATALOG_TAIL_LENGTH_AVERAGE_LOOKBACK_CHAPTERS).coerceAtLeast(0)
        return (start until index).mapNotNull { sampleIndex ->
            if (!lengthSamples.containsKey(sampleIndex)) {
                val chapter = chapters.getOrNull(sampleIndex)?.sourceChapters?.firstOrNull()
                val length = chapter
                    ?.let { loadCleanContentWithTimeout(it, CATALOG_TAIL_CONTENT_TIMEOUT_MS, fingerprint) }
                    ?.takeIf { content -> isReadableContent(content) }
                    ?.report
                    ?.cleanedLength
                lengthSamples[sampleIndex] = length
            }
            lengthSamples[sampleIndex]
        }
    }

    internal fun isTailChapterTooShortAgainstAverage(
        cleanedLength: Int,
        previousCleanedLengths: List<Int>
    ): Boolean {
        if (previousCleanedLengths.size < MIN_CATALOG_TAIL_LENGTH_AVERAGE_SAMPLES) return false
        val averageLength = previousCleanedLengths.average()
        return cleanedLength * CATALOG_TAIL_SHORT_LENGTH_DIVISOR <= averageLength
    }

    private fun traceTailProbeRejected(
        chapter: SourceChapter,
        content: CleanContent,
        fingerprint: BookContentFingerprint?
    ) {
        val markers = content.report.coherenceMarkers.joinToString().ifBlank { "none" }
        Log.w(
            TAG,
            "operation=catalogTailProbeRejected provider=$providerName title=${chapter.book.name} " +
                "chapter=${chapter.name} source=${sourceLabel(chapter.book)} url=${chapter.chapterUrl} " +
                "score=${content.report.qualityScore} " +
                "coherence=${content.report.coherenceScore} cleaned=${content.report.cleanedLength} " +
                "fingerprint=${fingerprint != null} markers=$markers"
        )
        AiBridgeTrace.event(
            "source_catalog_tail_probe_rejected",
            chapter.book.name,
            "chapter_${chapter.name.debugToken()}_score_${content.report.qualityScore}" +
            "_coherence_${content.report.coherenceScore}_cleaned_${content.report.cleanedLength}" +
                "_fingerprint_${fingerprint != null}_source_${sourceLabel(chapter.book).debugToken()}" +
                "_url_${chapter.chapterUrl.debugToken()}_markers_${markers.debugToken()}"
        )
    }

    private fun traceTailProbeTooShort(
        chapter: SourceChapter,
        content: CleanContent,
        previousCleanedLengths: List<Int>
    ) {
        val averageLength = previousCleanedLengths.average().toInt()
        Log.w(
            TAG,
            "operation=catalogTailProbeRejected provider=$providerName title=${chapter.book.name} " +
                "chapter=${chapter.name} score=${content.report.qualityScore} " +
                "coherence=${content.report.coherenceScore} cleaned=${content.report.cleanedLength} " +
                "average=$averageLength markers=tail-average-body-too-short"
        )
        AiBridgeTrace.event(
            "source_catalog_tail_probe_rejected",
            chapter.book.name,
            "chapter_${chapter.name.debugToken()}_score_${content.report.qualityScore}" +
                "_coherence_${content.report.coherenceScore}_cleaned_${content.report.cleanedLength}" +
                "_average_${averageLength}_markers_tail-average-body-too-short"
        )
    }

    private fun tailProbeCacheKey(resolved: ResolvedSourceBook): String {
        val chapters = resolved.catalog.chapters
        return listOf(
            sourceBookKey(resolved.book),
            chapters.size.toString(),
            chapters.firstOrNull()?.displayTitle.orEmpty(),
            chapters.lastOrNull()?.displayTitle.orEmpty()
        ).joinToString("\n")
    }

    private suspend fun loadCleanContentWithTimeout(
        chapter: SourceChapter,
        timeoutMs: Long,
        fingerprint: BookContentFingerprint? = null,
        purpose: String = "content",
        expectedChapterTitle: String = chapter.name
    ): CleanContent? {
        val startedAt = System.currentTimeMillis()
        var failureReason: String? = null
        val content = runDetachedWithTimeout(timeoutMs) {
            when (
                val value = engine.getCleanContent(
                    chapter,
                    bookFingerprint = fingerprint,
                    expectedChapterTitle = expectedChapterTitle
                )
            ) {
                is EngineResult.Success -> value.value
                is EngineResult.Failure -> {
                    failureReason = value.failure.toString()
                    null
                }
            }
        }
        if (content == null) {
            recordContentLoadFailure(
                chapter = chapter,
                purpose = purpose,
                timeoutMs = timeoutMs,
                fingerprint = fingerprint,
                reason = failureReason ?: "timeout_or_empty",
                durationMs = System.currentTimeMillis() - startedAt
            )
        }
        return content
    }

    private suspend fun loadCleanContentInCurrentRequestWithTimeout(
        chapter: SourceChapter,
        timeoutMs: Long,
        fingerprint: BookContentFingerprint? = null,
        purpose: String = "current-content",
        expectedChapterTitle: String = chapter.name
    ): CleanContent? {
        val startedAt = System.currentTimeMillis()
        var failureReason: String? = null
        val content = withTimeoutOrNull(timeoutMs) {
            when (
                val value = engine.getCleanContent(
                    chapter,
                    bookFingerprint = fingerprint,
                    expectedChapterTitle = expectedChapterTitle
                )
            ) {
                is EngineResult.Success -> value.value
                is EngineResult.Failure -> {
                    failureReason = value.failure.toString()
                    null
                }
            }
        }
        if (content == null) {
            recordContentLoadFailure(
                chapter = chapter,
                purpose = purpose,
                timeoutMs = timeoutMs,
                fingerprint = fingerprint,
                reason = failureReason ?: "timeout_or_empty",
                durationMs = System.currentTimeMillis() - startedAt
            )
        }
        return content
    }

    private fun recordContentLoadFailure(
        chapter: SourceChapter,
        purpose: String,
        timeoutMs: Long,
        fingerprint: BookContentFingerprint?,
        reason: String,
        durationMs: Long
    ) {
        val key = listOf(sourceBookKey(chapter.book), chapter.index.toString(), purpose).joinToString("\n")
        val count = synchronized(contentLoadFailureCounts) {
            contentLoadFailureCounts.getOrPut(key) { AtomicInteger(0) }.incrementAndGet()
        }
        Log.w(
            TAG,
            "operation=sourceContentLoadFailed provider=$providerName purpose=$purpose " +
                "book=${chapter.book.name} source=${sourceLabel(chapter.book)} chapter=${chapter.name} " +
                "index=${chapter.index} count=$count timeoutMs=$timeoutMs durationMs=$durationMs reason=$reason"
        )
        AiBridgeTrace.event(
            "source_content_load_failed",
            chapter.book.name,
            AiBridgeTrace.fields(
                "purpose" to purpose,
                "source" to sourceLabel(chapter.book),
                "chapter" to chapter.name,
                "index" to chapter.index,
                "count" to count,
                "timeoutMs" to timeoutMs,
                "durationMs" to durationMs,
                "fingerprint" to (fingerprint != null),
                "reason" to reason
            )
        )
        if (count >= CONTENT_LOAD_REPEATED_FAILURE_THRESHOLD) {
            AiBridgeTrace.state(
                "source_content_load_repeated_failed",
                chapter.book.name,
                AiBridgeTrace.fields(
                    "purpose" to purpose,
                    "source" to sourceLabel(chapter.book),
                    "chapter" to chapter.name,
                    "index" to chapter.index,
                    "count" to count,
                    "timeoutMs" to timeoutMs
                )
            )
        }
    }

    internal suspend fun <T : Any> awaitFinishedValuesWithin(
        deferreds: List<Deferred<T?>>,
        timeoutMs: Long
    ): List<T> {
        if (deferreds.isEmpty()) return emptyList()
        val values = Collections.synchronizedList(ArrayList<T>())
        try {
            withTimeoutOrNull(timeoutMs) {
                supervisorScope {
                    deferreds.map { deferred ->
                        async {
                            try {
                                deferred.await()?.let { value -> values.add(value) }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Throwable) {
                            }
                        }
                    }.awaitAll()
                }
            }
        } finally {
            deferreds.forEach { deferred ->
                if (!deferred.isCompleted) deferred.cancel()
            }
        }
        return synchronized(values) { values.toList() }
    }

    internal suspend fun <T : Any> awaitFinishedValuesWithinLimit(
        deferreds: List<Deferred<T?>>,
        timeoutMs: Long,
        limit: Int
    ): List<T> {
        if (deferreds.isEmpty() || limit <= 0) return emptyList()
        val values = ArrayList<T>(limit)
        withTimeoutOrNull(timeoutMs) {
            supervisorScope {
                val watchers = deferreds.map { deferred ->
                    async {
                        try {
                            deferred.await()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Throwable) {
                            null
                        }
                    }
                }.toMutableList()
                try {
                    while (watchers.isNotEmpty() && values.size < limit) {
                        val result = select<Pair<Deferred<T?>, T?>> {
                            watchers.forEach { watcher ->
                                watcher.onAwait { value -> watcher to value }
                            }
                        }
                        watchers.remove(result.first)
                        result.second?.let { value -> values.add(value) }
                    }
                    if (values.size >= limit) {
                        deferreds.forEach { deferred ->
                            if (!deferred.isCompleted) deferred.cancel()
                        }
                    }
                } finally {
                    watchers.forEach { watcher ->
                        if (!watcher.isCompleted) watcher.cancel()
                    }
                    deferreds.forEach { deferred ->
                        if (!deferred.isCompleted) deferred.cancel()
                    }
                }
            }
        }
        return values.toList()
    }

    private data class ValidatedSearchCandidate(
        val ranked: RankedSearchBook,
        val book: SourceBook,
        val score: Int,
        val chapterCount: Int,
        val freshnessHint: Int,
        val duplicateCount: Int,
        val coverQuality: CoverQuality,
        val authorConsensus: Int,
        val validation: String,
        val resolved: ResolvedSourceBook?,
        val pageCatalog: Boolean,
        val coverCandidates: List<String> = emptyList()
    ) {
        fun debugLabel(): String {
                return "${book.name}/${book.author}/${book.source.sourceName}" +
                "/score=$score/sources=${ranked.sourceCount}/authorConsensus=$authorConsensus" +
                "/chapters=$chapterCount" +
                "/cover=${coverQuality.usable}(${coverQuality.width}x${coverQuality.height},${coverQuality.reason})" +
                "/coverUrl=${book.coverUrl}/$validation" +
                "/pageCatalog=$pageCatalog"
        }
    }

    private data class SearchSourceRequestTrace(
        val source: String,
        val sourceIndex: Int,
        val query: String,
        val durationMs: Long,
        val success: Boolean,
        val resultCount: Int,
        val acceptedCount: Int,
        val firstAccepted: String
    ) {
        fun debugValue(): String {
            return "source_${token(source)}" +
                "_idx_${sourceIndex}" +
                "_query_${token(query)}" +
                "_durationMs_${durationMs}" +
                "_success_${success}" +
                "_results_${resultCount}" +
                "_accepted_${acceptedCount}" +
                "_first_${token(firstAccepted)}"
        }

        private fun token(value: String): String {
            return value.replace(Regex("""[\s=:/\\#]+"""), "_").take(180)
        }
    }

    private data class IndexedSearchSource(
        val index: Int,
        val source: BookSource
    )

    private data class SearchSourceWave(
        val tier: Int,
        val sources: List<IndexedSearchSource>
    )

    private data class SearchSourceWaveRuntime(
        val requestScope: SourceRequestScope,
        val coroutineScope: CoroutineScope
    )

    private data class SearchSourceRequestResult(
        val accepted: Int,
        val completed: Boolean,
        val success: Boolean
    )

    private data class SearchValidationCandidateBatch(
        val label: String,
        val candidates: List<RankedSearchBook>
    )

    private data class SearchValidationCandidateTask(
        val requestScope: SourceRequestScope,
        val deferred: Deferred<ValidatedSearchCandidate>
    )

    private data class SearchValidationOrderSnapshot(
        val ranked: RankedSearchBook,
        val identityPriority: Int,
        val hasPositiveHint: Boolean = false,
        val sourcePriority: Int,
        val score: Int,
        val sourceIndex: Int,
        val resultIndex: Int,
        val name: String,
        val originalIndex: Int
    )

    private enum class SearchRankMode(
        val progressive: Boolean,
        val allowDisplayPreview: Boolean
    ) {
        EXACT_PROGRESS(progressive = true, allowDisplayPreview = true),
        READINESS_PROGRESS(progressive = true, allowDisplayPreview = false),
        PROGRESS(progressive = true, allowDisplayPreview = true),
        COMPLETED(progressive = false, allowDisplayPreview = false)
    }

    private data class SearchTailContentProbeResult(
        val readableContent: Int,
        val pending: Boolean
    )

    private data class ReadingCandidateSignal(
        val candidate: ValidatedSearchCandidate,
        val readableChapterCount: Int,
        val lastReadableOrdinal: Int,
        val tailOrdinalGapCount: Int,
        val tailContinuityScore: Int
    )

    private data class CoverQuality(
        val usable: Boolean,
        val width: Int,
        val height: Int,
        val reason: String
    )

    private data class PreparedReadableBook(
        val book: SourceBook,
        val detail: SourceBookDetail
    )

    private class RequestCatalogMaterializationMemo {
        private val pinned = Collections.synchronizedMap(mutableMapOf<String, ResolvedSourceBook>())
        private val recent = Collections.synchronizedMap(
            object : LinkedHashMap<String, ResolvedSourceBook>(MAX_REQUEST_CATALOG_MEMO_RECENT, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<String, ResolvedSourceBook>?
                ): Boolean = size > MAX_REQUEST_CATALOG_MEMO_RECENT
            }
        )
        private val locks = Collections.synchronizedMap(mutableMapOf<String, Mutex>())

        suspend fun resolve(
            key: String,
            pin: Boolean,
            materialize: suspend () -> ResolvedSourceBook?
        ): ResolvedSourceBook? {
            cached(key)?.let { value ->
                if (pin) pin(key, value)
                return value
            }
            val lock = synchronized(locks) { locks.getOrPut(key) { Mutex() } }
            return lock.withLock {
                cached(key)?.let { value ->
                    if (pin) pin(key, value)
                    return@withLock value
                }
                materialize()?.also { value ->
                    if (pin) pin(key, value) else recent[key] = value
                }
            }
        }

        private fun cached(key: String): ResolvedSourceBook? = pinned[key] ?: recent[key]

        private fun pin(key: String, value: ResolvedSourceBook) {
            recent.remove(key)
            pinned[key] = value
        }
    }

    private data class FastCatalogBookChapterResult(
        val chapters: List<BookChapterBean>? = null,
        val staleResolved: ResolvedSourceBook? = null
    )

    private data class ReadableResolvedSourceBook(
        val order: Int,
        val resolved: ResolvedSourceBook,
        val readableChapterCount: Int,
        val lastReadableOrdinal: Int,
        val tailOrdinalGapCount: Int,
        val tailContinuityScore: Int
    )

    private data class DetailFallbackProbeStageResult(
        val best: ReadableResolvedSourceBook? = null,
        val completedBookKeys: Set<String> = emptySet(),
        val timedOut: Boolean = false
    )

    private data class DetailFallbackProbeTask(
        val requestScope: SourceRequestScope,
        val deferred: Deferred<Pair<Int, ResolvedSourceBook>?>
    )

    private data class CatalogAnchorSignal(
        val resolved: ResolvedSourceBook,
        val readableChapterCount: Int,
        val lastReadableOrdinal: Int,
        val tailOrdinalGapCount: Int,
        val tailContinuityScore: Int
    )

    private data class CatalogFreshnessSignal(
        val chapterCount: Int,
        val lastReadableOrdinal: Int,
        val lastTitle: String
    )

    private data class CatalogStalenessComparison(
        val existing: CatalogFreshnessSignal,
        val anchor: CatalogFreshnessSignal
    )

    private data class DetailPreviewResolved(
        val resolved: ResolvedSourceBook,
        val mode: String
    )

    private sealed class DetailResolutionOutcome {
        data class Direct(val value: ReadableResolvedSourceBook?) : DetailResolutionOutcome()
        data class Fallback(val value: ReadableResolvedSourceBook?) : DetailResolutionOutcome()
    }

    private data class ContentFallback(
        val order: Int,
        val resolved: ResolvedSourceBook,
        val chapter: SourceChapter,
        val content: CleanContent
    )

    private data class TrustedChapterContent(
        val order: Int,
        val resolved: ResolvedSourceBook,
        val chapter: SourceChapter,
        val content: CleanContent
    )

    private data class DirectChapterContent(
        val trusted: TrustedChapterContent? = null,
        val displayable: CleanContent? = null
    )

    private data class BookIdentityProfile(
        val displayTitle: String,
        val displayAuthor: String,
        val waterfallKey: String,
        val titleKeys: MutableSet<String> = linkedSetOf(),
        val authorNames: MutableSet<String> = linkedSetOf(),
        val sourceBookKeys: MutableSet<String> = linkedSetOf(),
        val rawWaterfallKeys: MutableSet<String> = linkedSetOf()
    )

    private sealed class LeadingChapterHeading {
        data class Match(val line: String) : LeadingChapterHeading()
        data class Conflict(val line: String) : LeadingChapterHeading()
        object None : LeadingChapterHeading()
    }

    private data class V8ProbeContent(
        val rawContent: String = "",
        val qualitySignal: V8ContentQualitySignal? = null,
        val readableCleanedContent: String? = null,
        val fetchFailed: Boolean = false
    ) {
        fun estimatedChars(): Int = rawContent.length + (readableCleanedContent?.length ?: 0)
    }

    private data class SkippedCatalogChapter(
        val rawPosition: Int,
        val chapter: SourceChapter
    )

    private data class V8CachedProbeEntry(
        val probe: V8ProbeContent,
        val cachedAtMs: Long
    )

    private data class V8ValidationEpoch(
        val result: V8SourceRunResult,
        val inputs: List<V8ChapterInput>,
        val targetIndexes: Set<Int>,
        val contentDigest: String,
        val replayedFromCache: Boolean = false
    )

    private data class V8MaintenanceBook(
        val book: CollBookBean,
        val cache: V8MaintenanceCacheSnapshot
    ) {
        val cacheState: V8MaintenanceCacheState = cache.state
        val cacheCatalogSize: Int? = cache.cacheCatalogSize
        val cacheMarkCount: Int? = cache.cacheMarkCount
    }

    private data class V8MaintenanceCacheSnapshot(
        val state: V8MaintenanceCacheState,
        val cacheCatalogSize: Int? = null,
        val cacheLastTitle: String? = null,
        val cacheMarkCount: Int? = null,
        val cacheCreatedAtMs: Long = 0L,
        val cacheIdentity: SourceEngineV8MarkCache.Identity? = null
    )

    private data class BookContentWaterfall(
        val sourceBook: SourceBook,
        val candidates: MutableList<RankedSearchBook>,
        val resolvedBooks: MutableMap<String, ResolvedSourceBook> = Collections.synchronizedMap(mutableMapOf()),
        val verifiedBooks: MutableList<ResolvedSourceBook> = Collections.synchronizedList(ArrayList()),
        val failedBooks: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    )

    private data class CoverFallback(
        val order: Int,
        val ranked: RankedSearchBook,
        val coverUrl: String
    )

    private enum class V8ValidationPriority {
        BACKGROUND
    }

    private enum class V8ValidationScope(
        val traceName: String,
        val targetLimit: Int?,
        val allowExpansion: Boolean,
        val allowSecondaryProbe: Boolean,
        val cacheSkipMinTargets: Int
    ) {
        FULL(
            traceName = "full",
            targetLimit = null,
            allowExpansion = true,
            allowSecondaryProbe = true,
            cacheSkipMinTargets = 8
        ),
        READING_LIGHT(
            traceName = "reading_light",
            targetLimit = 2,
            allowExpansion = false,
            allowSecondaryProbe = false,
            cacheSkipMinTargets = 1
        ),
        READING_TAIL(
            traceName = "reading_tail",
            targetLimit = 16,
            allowExpansion = false,
            allowSecondaryProbe = false,
            cacheSkipMinTargets = 8
        ),
        READING_CATALOG_CHANGED(
            traceName = "reading_catalog_changed",
            targetLimit = V8ValidationPlanner.TAIL_RISK_WINDOW_CHAPTERS,
            allowExpansion = true,
            allowSecondaryProbe = true,
            cacheSkipMinTargets = 32
        ),
        CATALOG_FULL_SCAN(
            traceName = "catalog_full_scan",
            targetLimit = null,
            allowExpansion = false,
            allowSecondaryProbe = false,
            cacheSkipMinTargets = Int.MAX_VALUE
        );

        val scansFullCatalog: Boolean
            get() = this == CATALOG_FULL_SCAN
    }

    private enum class V8MaintenanceCacheState(val sortOrder: Int) {
        STALE(0),
        MISSING(1),
        CURRENT(2)
    }

    private enum class FallbackSearchPolicy {
        PERSONAL_ONLY,
        PERSONAL_THEN_GLOBAL
    }

    companion object {
        private const val TAG = "BookContentProvider"
        private const val V9_LOCAL_DOWNLOAD_DEFAULT_CONCURRENCY = 4
        private val DEFAULT_V8_VALIDATOR: (V8SourceRunRequest) -> V8SourceRunResult = { request ->
            SourceEngineV8BgeModelProvider.useValidator(request)
        }
        private const val MAX_SEARCH_SOURCES = 400
        private const val MAX_SEARCH_RESULTS = 30
        private const val MAX_RESULTS_PER_SOURCE = 24
        private const val MAX_KEYWORD_SUGGESTIONS = 8
        private const val MIN_COMPLETION_QUERY_CHARS = 2
        // A search job parses its response synchronously. Keep a prioritized head wide enough
        // for source consensus without making dozens of rule evaluators compete at once.
        private const val MAX_CONCURRENT_SEARCHES = 16
        private const val MAX_SEARCH_VALIDATION_CACHE_ENTRIES = 192
        private const val MAX_MISSING_COVER_CACHE_ENTRIES = 256
        private const val MAX_BACKGROUND_COROUTINE_IDLE_WAIT_MS = 10_000L
        private const val MAX_BACKGROUND_LOW_COROUTINE_IDLE_WAIT_MS = 20_000L
        private const val MAX_REQUEST_CATALOG_MEMO_RECENT = 2
        private const val SEARCH_TIMEOUT_MS = 20_000L
        private const val SEARCH_PROGRESSIVE_TOTAL_TIMEOUT_MS = 180_000L
        private const val SEARCH_PROGRESS_POLL_INTERVAL_MS = 500L
        private const val SEARCH_PROGRESS_EXACT_RANK_TIMEOUT_MS = 8_000L
        private const val SEARCH_PROGRESS_READINESS_RANK_TIMEOUT_MS = 12_000L
        private const val MAX_SEARCH_PROGRESS_READINESS_PROMOTIONS = 2
        private const val SEARCH_PROGRESS_READINESS_RETRY_MIN_NEW_SOURCES = 2
        private const val SEARCH_PROGRESS_RANK_TIMEOUT_MS = 6_000L
        private const val SEARCH_VISIBLE_COMPLETED_RANK_TIMEOUT_MS = 20_000L
        private const val SEARCH_PROGRESS_GROUPS_VALIDATION_TOTAL_TIMEOUT_MS = 5_000L
        private const val SEARCH_PROGRESS_EXACT_GROUPS_VALIDATION_TOTAL_TIMEOUT_MS = 15_000L
        // Lane unlock waits (measured from when a static lane unlocked; probation waits from drain). Unlocking never cancels work.
        private const val SEARCH_TIER_ONE_SETTLE_TIMEOUT_MS = 4_000L
        private const val SEARCH_TIER_TWO_SETTLE_TIMEOUT_MS = 6_000L
        private const val SEARCH_TIER_THREE_SETTLE_TIMEOUT_MS = 8_000L
        private const val SEARCH_SOURCE_REQUEST_HARD_TIMEOUT_MS = 9_000L
        private const val SEARCH_TIER_ONE_READY_RANK_TIMEOUT_MS = 12_000L
        private const val SEARCH_TIER_TWO_READY_RANK_TIMEOUT_MS = 20_000L
        private const val SEARCH_TIER_THREE_READY_RANK_TIMEOUT_MS = 30_000L
        private const val SEARCH_TIER_READY_RANK_PREPARATION_ALLOWANCE_MS = 15_000L
        private const val SEARCH_PROGRESS_RESULT_TARGET = 2
        private const val FIRST_PROGRESS_MIN_CANDIDATES = 2
        private const val MIN_SEARCH_LONG_CATALOG_CHAPTERS = 50
        private const val SHORT_CATALOG_CONSENSUS_SOURCE_COUNT = 4
        private const val SEARCH_SHORT_CATALOG_COMPARE_CHAPTERS = 8
        private const val MIN_SEARCH_SHORT_CATALOG_MATCH_CHAPTERS = 2
        private const val MIN_SEARCH_SHORT_CATALOG_MATCH_PERCENT = 60
        private const val MIN_SEARCH_READABLE_CATALOG_CHAPTERS = 1
        private const val MIN_EXACT_GROUP_ONLY_QUERY_CHARS = 4
        private const val MIN_PAGE_CATALOG_CHAPTERS = 20
        private const val MIN_PAGE_CATALOG_PERCENT = 80
        private const val DETAIL_PREVIEW_TIMEOUT_MS = 8_000L
        private const val DETAIL_DIRECT_TIMEOUT_MS = 20_000L
        private const val DETAIL_PROBE_TIMEOUT_MS = 15_000L
        private const val DETAIL_FALLBACK_SEARCH_TIMEOUT_MS = 25_000L
        private const val DETAIL_FALLBACK_PROBE_TIMEOUT_MS = 35_000L
        private const val CATALOG_MATERIALIZATION_DRAIN_TIMEOUT_MS = 2_000L
        private const val DETAIL_FALLBACK_TAIL_RANK_TIMEOUT_MS = 90_000L
        private const val MAX_DETAIL_FALLBACK_SOURCES = 10_000
        private const val MAX_DETAIL_FALLBACK_CANDIDATES = 32
        private const val MAX_DETAIL_FALLBACK_RESULTS_PER_SOURCE = 16
        private const val MAX_DETAIL_FALLBACK_CONCURRENT_SEARCHES = 12
        private const val MAX_FALLBACK_PROBATION_SOURCES = 8
        private const val MAX_COVER_FALLBACK_SEARCH_SOURCES = 12
        private const val MAX_COVER_FALLBACK_SEARCH_TARGETS = 6
        private const val MAX_TIER_GLOBAL_FALLBACK_SOURCES = 36
        private const val MAX_TIER_GLOBAL_FALLBACK_TARGETS = 16
        // A full detail probe materializes and normalizes the candidate's entire catalog.
        // Keeping dozens of those catalogs live at once can exhaust the native ICU/regex heap
        // before the first fresh candidate is selected.
        private const val MAX_DETAIL_FALLBACK_CONCURRENT_PROBES = 2
        private const val MAX_DETAIL_FALLBACK_TAIL_RANK_CONCURRENT_PROBES = 8
        private const val MAX_DETAIL_FALLBACK_EARLY_TAIL_RANK_CANDIDATES = 3
        private const val MAX_CONTENT_FALLBACK_SEARCH_NAMES = 4
        private const val MAX_CONTENT_FALLBACK_CONCURRENT_PROBES = 5
        private const val MAX_FAST_DISPLAY_CONCURRENT_PROBES = 3
        private const val BYTES_PER_MIB = 1024L * 1024L
        private const val FIRST_DISPLAY_TRUSTED_SOURCE_COUNT = 2
        private const val SMALL_CATALOG_CONTIGUITY_SCAN_CHAPTERS = 30
        private const val FIRST_DISPLAY_TIER_FILL_TIMEOUT_MS = 30_000L
        private const val BOOK_CONTENT_TIER_TARGET_SIZE = 32
        private const val READING_CONTENT_TIER_TARGET_SIZE = 2
        private const val BOOK_CONTENT_TIER_GLOBAL_SEARCH_PERSONAL_THRESHOLD = 8
        private const val BOOK_CONTENT_TIER_FILL_TIMEOUT_MS = 45_000L
        private const val BOOK_CONTENT_TIER_FILL_BATCH_SIZE = 32
        private const val READING_CONTENT_TIER_FILL_BATCH_SIZE = 2
        private const val CONTENT_FALLBACK_BATCH_SIZE = 32
        private const val MAX_CONTENT_FALLBACK_CANDIDATES = 32
        private const val MAX_FAST_DISPLAY_CANDIDATES = 8
        private const val FAST_DISPLAY_SUCCESS_LIMIT = 1
        private const val CONTENT_FALLBACK_SUCCESS_LIMIT = 1
        private const val READABLE_MARK_HEADING_SCAN_LINES = 4
        private const val READABLE_MARK_HEADING_SCAN_CHARS = 120
        private const val CONTENT_FALLBACK_DETAIL_TIMEOUT_MS = 15_000L
        private const val CONTENT_FALLBACK_CONTENT_TIMEOUT_MS = 15_000L
        private const val CATALOG_ANCHOR_CONTENT_TIMEOUT_MS = 8_000L
        private const val CONTENT_FALLBACK_TOTAL_TIMEOUT_MS = 45_000L
        private const val FAST_DISPLAY_CONTENT_TIMEOUT_MS = 8_000L
        private const val FAST_DISPLAY_TOTAL_TIMEOUT_MS = 12_000L
        private const val CONTENT_REQUEST_TOTAL_TIMEOUT_MS = 45_000L
        private const val V8_VALIDATION_MAX_CONCURRENT_EPOCHS = 1
        private const val V8_FULL_CATALOG_BATCH_SIZE = 16
        private const val V8_VALIDATION_CONTENT_TIMEOUT_MS = 15_000L
        private const val V8_VALIDATION_TOTAL_TIMEOUT_MS = 1_800_000L
        private const val V8_CROSS_SOURCE_MAX_BORDERLINE_CHAPTERS = 4
        private const val V8_CROSS_SOURCE_MAX_NON_SOUP_CLUSTER_PROBES = 12
        private const val V8_CROSS_SOURCE_PROBE_CONCURRENCY = 3
        private const val V8_CROSS_SOURCE_CLUSTER_GAP_CHAPTERS = 80
        private const val V8_CROSS_SOURCE_CLUSTER_MIN_ANCHORS_FOR_PROPAGATION = 3
        private const val V8_CROSS_SOURCE_MAX_ALTS_PER_CHAPTER = 2
        private const val V8_CROSS_SOURCE_TIMEOUT_MS = 6_500L
        private const val V8_CROSS_SOURCE_PER_ALT_TIMEOUT_MS = 3_000L
        private const val V8_CROSS_SOURCE_ALT_SEARCH_SOURCES = 8
        private const val V8_CROSS_SOURCE_ALT_SEARCH_TIMEOUT_MS = 5_000L
        private const val V8_CROSS_SOURCE_ALT_RESOLVE_MAX = 2
        private const val V8_CROSS_SOURCE_ALT_RESOLVE_TIMEOUT_MS = 10_000L
        private const val V8_CROSS_SOURCE_BOUNDARY_RADIUS = 3
        private const val V8_CROSS_SOURCE_BORDERLINE_CONFIDENCE = 0.90
        private const val V9_CROSS_SOURCE_WINDOW_RADIUS = 5
        private const val V9_CROSS_SOURCE_EXTRA_WINDOW_PER_HOST = 4
        private const val V9_STITCH_MAX_ALT_BOOKS = 4
        private const val V9_STITCH_CANDIDATES_PER_HOST = 3
        private val V9_CROSS_SOURCE_CUT_REGEX = Regex("""\bcut=(\d+)\b""")
        private val V9_SPLICE_CUT_REGEX = Regex("""\bv9 spliceCut=(\d+)\s+prefixEnd=(\d+)\b""")
        private const val V8_PROBE_CACHE_MAX_ENTRIES = 192
        private const val V8_PROBE_CACHE_MAX_CHARS = 4 * 1024 * 1024
        private const val V8_PROBE_CACHE_TTL_MS = 5 * 60_000L
        private const val V8_PROBE_PREFETCH_CONCURRENCY = 6
        private const val V8_SKIPPED_AUDIT_TAIL_WINDOW = 6
        private const val V8_SKIPPED_AUDIT_MAX_CANDIDATES = 16
        private val V8_CROSS_SOURCE_OFFSET_REGEX = Regex("""\boffset=(\d+)\b""")
        private const val V8_MAINTENANCE_INITIAL_DELAY_MS = 30_000L
        private const val V8_MAINTENANCE_INTERVAL_MS = 15 * 60_000L
        private const val V8_MAINTENANCE_P1_BOOK_TIMEOUT_MS = 10 * 60_000L
        private const val V8_MAINTENANCE_BOOK_TIMEOUT_MS = 30 * 60_000L
        private const val V8_MAINTENANCE_BETWEEN_BOOK_DELAY_MS = 2_000L
        private const val V8_MAINTENANCE_CACHED_BOOK_CONCURRENCY = 4
        private const val LOW_PRIORITY_NETWORK_POLL_INTERVAL_MS = 500L
        private const val V8_VALIDATION_REFERENCE_NEIGHBOR_CHAPTERS = 0
        private const val V8_VALIDATION_FUTURE_NEIGHBOR_CHAPTERS = 1
        private const val V8_SECONDARY_SOURCE_CANDIDATE_LIMIT = 2
        private const val V8_SECONDARY_SIMILARITY_RADIUS = 2
        private const val V8_MARK_DETAIL_SAMPLE_LIMIT = 4
        private const val V8_MARK_DETAIL_TITLE_LIMIT = 14
        private const val V8_MARK_DETAIL_VALUE_LIMIT = 96
        private const val CONTENT_LOAD_REPEATED_FAILURE_THRESHOLD = 2
        private const val FIRST_CHAPTER_FAST_MAX_INDEX = 0
        private const val FIRST_CHAPTER_FAST_CONTENT_TIMEOUT_MS = 8_000L
        private const val MAX_COVER_FALLBACK_CANDIDATES = 24
        private const val MAX_COVER_FALLBACK_CONCURRENT_PROBES = 16
        private const val COVER_FALLBACK_DETAIL_TIMEOUT_MS = 10_000L
        private const val COVER_FALLBACK_TOTAL_TIMEOUT_MS = 20_000L
        private const val MAX_SEARCH_COVER_FILL_RESULTS = 4
        private const val MAX_SEARCH_COVER_FILL_CONCURRENT = 4
        private const val SEARCH_COVER_FILL_ITEM_TIMEOUT_MS = 10_000L
        private const val SEARCH_COVER_FILL_TOTAL_TIMEOUT_MS = 15_000L
        private const val SEARCH_COVER_TRACE_RESULT_LIMIT = 5
        private const val MAX_BACKGROUND_COVER_REFRESH_RESULTS = 8
        private const val BACKGROUND_COVER_REFRESH_ITEM_TIMEOUT_MS = 10_000L
        private const val MAX_CATALOG_TAIL_BACKTRACK_CHAPTERS = 2048
        private const val CATALOG_TAIL_CONTENT_TIMEOUT_MS = 15_000L
        private const val CATALOG_TAIL_TOTAL_TIMEOUT_MS = 180_000L
        private const val MAX_CATALOG_TAIL_REJECTION_TRACE_CHAPTERS = 2
        private const val CATALOG_TAIL_LENGTH_AVERAGE_LOOKBACK_CHAPTERS = 4
        private const val MIN_CATALOG_TAIL_LENGTH_AVERAGE_SAMPLES = 2
        private const val CATALOG_TAIL_SHORT_LENGTH_DIVISOR = 4
        private const val MIN_USABLE_FINGERPRINT_TRUSTED_CHAPTERS = 5
        private const val MIN_FINGERPRINT_TRUSTED_CHAPTERS = 2
        private const val FINGERPRINT_TRUSTED_HEAD_CHAPTERS = 6
        private const val MAX_FINGERPRINT_TRUSTED_CHAPTERS = 16
        private const val FINGERPRINT_EXCLUDED_TAIL_CHAPTERS = 50
        private const val FINGERPRINT_MIN_EXCLUDED_TAIL_CHAPTERS = 3
        private const val MAX_FINGERPRINT_PROFILE_CONTENTS = 64
        private const val MAX_FINGERPRINT_CONCURRENT_CONTENT_PROBES = 8
        private const val FINGERPRINT_CONTENT_TIMEOUT_MS = 15_000L
        private const val FINGERPRINT_BUILD_TOTAL_TIMEOUT_MS = 60_000L
        private const val FINGERPRINT_PROFILE_RESOLVE_TIMEOUT_MS = 15_000L
        private const val READABLE_TAIL_CONTINUITY_WINDOW = 80
        private const val READABLE_TAIL_GAP_PENALTY_ORDINALS = 20
        private const val MIN_READABLE_CATALOG_CHAPTERS = 5
        private const val PREFERRED_CATALOG_CHAPTERS = 500
        private const val MAX_PREFERRED_TAIL_TRIM_CHAPTERS = 40
        private const val MIN_PREFERRED_READABLE_PERCENT = 92
        private const val MAX_PROGRESS_VALIDATION_TITLE_GROUPS = 8
        private const val MAX_COMPLETED_VALIDATION_TITLE_GROUPS = 24
        private const val MAX_COMPLETED_SUBTITLE_GROUPS = 4
        private const val MAX_COMPLETED_SUBTITLE_VALIDATION_CANDIDATES = 4
        private const val MAX_EXACT_PROGRESS_VALIDATION_TITLE_GROUPS = 1
        private const val MAX_VALIDATION_PER_TITLE = 5
        private const val MAX_VALIDATION_PRIORITY_PER_TITLE = 12
        private const val MAX_VALIDATION_COVER_FALLBACK_PER_TITLE = 3
        private const val MAX_SEARCH_VALIDATION_CANDIDATES_PER_TITLE = 16
        private const val MAX_COMPLETED_RELATED_VALIDATION_CANDIDATES_PER_TITLE = 8
        private const val MAX_COMPLETED_VALIDATION_BATCH_SIZE = 6
        private const val MAX_PROGRESS_SEARCH_VALIDATION_CANDIDATES_PER_TITLE = 6
        private const val MAX_EXPANDED_PROGRESS_SEARCH_VALIDATION_CANDIDATES_PER_TITLE = 8
        private const val SEARCH_PROGRESS_EXPANDED_VALIDATION_MIN_SOURCES = 12
        private const val SEARCH_CATALOG_PREFIX_COMPARE_CHAPTERS = 12
        private const val MIN_SEARCH_CATALOG_PREFIX_MATCH_CHAPTERS = 6
        private const val MIN_SEARCH_CATALOG_PREFIX_SIMILAR_MATCH_CHAPTERS = 3
        private const val MIN_SEARCH_CATALOG_PREFIX_SIMILAR_MATCH_PERCENT = 50
        private const val MIN_SEARCH_CATALOG_PREFIX_DISTINCTIVE_TITLES = 2
        private const val MIN_SEARCH_CATALOG_PREFIX_DISTINCTIVE_SUFFIX_CHARS = 2
        private const val MIN_CONTAINED_SEARCH_KEY_CHARS = 2
        private const val MIN_REVERSE_CONTAINED_SEARCH_KEY_CHARS = 3
        private const val MIN_REVERSE_CONTAINED_SEARCH_KEY_PERCENT = 70
        private const val MIN_REVERSE_PREFIX_SEARCH_KEY_CHARS = 4
        private const val SEARCH_VALIDATION_MAX_TOC_PAGES = 2
        private const val MIN_CATALOG_ALIAS_TITLE_CHARS = 4
        private const val MIN_CATALOG_ALIAS_COMMON_PREFIX_CHARS = 3
        private const val MIN_CATALOG_ALIAS_COMMON_PREFIX_PERCENT = 75
        private const val SEARCH_CATALOG_ALIAS_VALIDATION_SCORE = 8_900
        private const val MAX_ORDER_PENALTY_FOR_ALIAS_SCORE = 200
        private const val SEARCH_PROGRESS_VALIDATION_MIN_COMPLETED_BEFORE_EARLY_RETURN = 4
        private const val SEARCH_PROGRESS_VALIDATION_SOFT_GRACE_MS = 1_500L
        private const val MAX_CONCURRENT_VALIDATIONS = 12
        private const val MAX_SEARCH_DISPLAY_PREVIEW_VALIDATION_CANDIDATES = 6
        private const val SEARCH_DISPLAY_PREVIEW_TOTAL_TIMEOUT_MS = 4_000L
        private const val SEARCH_DISPLAY_PREVIEW_DETAIL_TIMEOUT_MS = 3_000L
        private const val SEARCH_PROGRESS_VALIDATION_BATCH_TIMEOUT_MS = 5_000L
        private const val SEARCH_PROGRESS_EXACT_VALIDATION_BATCH_TIMEOUT_MS = 15_000L
        private const val SEARCH_VALIDATION_BATCH_TIMEOUT_MS = 20_000L
        private const val SEARCH_VALIDATION_TIMEOUT_MS = 25_000L
        private const val SEARCH_TITLE_GROUP_VALIDATION_TIMEOUT_MS = 45_000L
        private const val SEARCH_DETAIL_DISPLAY_PREVIEW_VALIDATION = "detail-display-preview"
        private const val PERSISTED_TIER_EVIDENCE = "persisted-tier"
        private const val SEARCH_TAIL_CONTENT_TIMEOUT_MS = 2_000L
        private const val SEARCH_READABLE_TAIL_BONUS = 180
        private const val UNVALIDATED_RESULT_PENALTY = 300
        private const val DETAIL_FAILURE_PENALTY = 600
        private const val COVER_PRESENT_BONUS = 120
        private const val MISSING_COVER_PENALTY = -80
        private const val SHORT_CATALOG_PENALTY = -1_000
        private const val MISSING_CATALOG_PENALTY = -1_200
        private const val DETAIL_TITLE_MISMATCH_PENALTY = -800
        private const val MIN_CLEAN_CONTENT_CHARS = 200
        private const val MIN_CONTENT_QUALITY_SCORE = 70
        private const val MIN_CONTENT_COHERENCE_SCORE = 70
        private const val MIN_COVER_WIDTH = 80
        private const val MIN_COVER_HEIGHT = 100
        private const val MIN_COVER_RATIO = 0.45f
        private const val MAX_COVER_RATIO = 0.85f
        private const val MAX_SOURCE_SCORE = 10_000
        private const val SOURCE_ENGINE_TIER_FILE_NAME = ".source_engine_content_tier"
        private const val SOURCE_ENGINE_TIER_FILL_MARKER_FILE_NAME = ".source_engine_content_tier_full_fill"
        private const val COVER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/108 Mobile Safari/537.36"
        private val CHAPTER_TITLE_ORDINAL_PATTERN =
            Regex("""第\s*([0-9０-９]+|[零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+)\s*([章节回话卷])""")
        private val NUMERIC_CHAPTER_TITLE_PREFIX =
            Regex("""^\s*(?:chapter|chap\.?|ch\.?)?\s*[0-9０-９]+\s*[.、\-\s]*""", RegexOption.IGNORE_CASE)
        private val PAGE_CATALOG_TITLE_PATTERN =
            Regex("""^\s*(?:第\s*)?[0-9０-９]+\s*页\s*$""")
        private val CATALOG_FRONT_MATTER_DATA_PATTERN =
            Regex("""^资料[0-9０-９一二三四五六七八九十]*$""")
        private val CATALOG_FRONT_MATTER_TITLES = setOf(
            "相关资料",
            "作品相关",
            "作者的话",
            "写在前面",
            "内容简介",
            "简介"
        )
        private val SEARCH_NOISE_PARENTHESIS =
            Regex("""[（(][^（）()]{0,30}(推荐票|月票|求票|求推荐|第一更|第二更|第三更)[^（）()]{0,30}[）)]""")
        private val GENERIC_SEARCH_CATALOG_PREFIX_SUFFIXES = setOf(
            "正文",
            "章节",
            "内容",
            "新书",
            "序章",
            "楔子"
        )
        private val coverHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
        private val rankedSearchComparator = compareByDescending<RankedSearchBook> { it.score }
            .thenBy { it.sourceIndex }
            .thenBy { it.resultIndex }
            .thenBy { it.book.name.length }
            .thenBy { it.book.name }
        private val validatedSearchComparator = compareByDescending<ValidatedSearchCandidate> { it.score }
            .thenByDescending { it.chapterCount }
            .thenBy { if (it.coverQuality.usable) 0 else 1 }
            .thenBy { it.ranked.sourceIndex }
            .thenBy { it.ranked.resultIndex }
            .thenBy { it.book.name.length }
            .thenBy { it.book.name }
        private val progressReadingCandidateComparator =
            compareByDescending<ValidatedSearchCandidate> { it.authorConsensus }
                .thenByDescending { it.chapterCount }
                .thenByDescending { it.score }
                .thenBy { if (it.coverQuality.usable) 0 else 1 }
                .thenBy { it.ranked.sourceIndex }
                .thenBy { it.ranked.resultIndex }
                .thenBy { it.book.name.length }
                .thenBy { it.book.name }
        private const val AUTHOR_CONSENSUS_WEIGHT = 10
        private val readingCandidateComparator = compareByDescending<ValidatedSearchCandidate> { it.authorConsensus }
            .thenByDescending { it.chapterCount }
            .thenByDescending { it.score }
            .thenBy { it.ranked.sourceIndex }
            .thenBy { it.ranked.resultIndex }
        private val metadataCandidateComparator = compareByDescending<ValidatedSearchCandidate> {
            it.score
        }.thenBy {
            it.ranked.sourceIndex
        }.thenBy {
            it.ranked.resultIndex
        }
        private val readingCandidateSignalComparator = compareByDescending<ReadingCandidateSignal> {
            it.candidate.authorConsensus
        }.thenByDescending {
            it.lastReadableOrdinal
        }.thenByDescending {
            it.tailContinuityScore
        }.thenByDescending {
            it.readableChapterCount
        }.thenBy {
            it.tailOrdinalGapCount
        }.thenByDescending {
            it.candidate.chapterCount
        }.thenByDescending {
            it.candidate.score
        }.thenBy {
            it.candidate.ranked.sourceIndex
        }.thenBy {
            it.candidate.ranked.resultIndex
        }
        private val coverCandidateComparator = compareByDescending<ValidatedSearchCandidate> {
            it.score
        }.thenBy { it.ranked.sourceIndex }
            .thenBy { it.ranked.resultIndex }
        private val contentFallbackComparator = compareByDescending<ContentFallback> {
            it.content.report.qualityScore
        }.thenByDescending {
            it.content.report.cleanedLength
        }.thenBy {
            it.order
        }
        private val trustedChapterContentComparator = compareByDescending<TrustedChapterContent> {
            it.content.report.qualityScore
        }.thenByDescending {
            it.content.report.cleanedLength
        }.thenBy {
            it.order
        }
        private val DEFAULT_HOT_WORDS = listOf(
            "斗破苍穹",
            "诡秘之主",
            "凡人修仙传",
            "遮天",
            "完美世界",
            "牧神记",
            "大奉打更人",
            "剑来",
            "雪中悍刀行",
            "庆余年",
            "将夜",
            "择天记",
            "全职高手",
            "盗墓笔记",
            "鬼吹灯",
            "斗罗大陆",
            "神印王座",
            "星辰变",
            "吞噬星空",
            "盘龙",
            "武动乾坤",
            "元尊",
            "大主宰",
            "一念永恒",
            "仙逆",
            "十日终焉",
            "我不是戏神",
            "我在精神病院学斩神",
            "灵境行者",
            "宿命之环",
            "万相之王",
            "夜无疆",
            "光阴之外",
            "谁让他修仙的",
            "天蚕土豆",
            "辰东",
            "猫腻",
            "烽火戏诸侯",
            "唐家三少",
            "我吃西红柿",
            "耳根",
            "忘语",
            "爱潜水的乌贼"
        )
    }
}

internal object SourceEngineV8ValidationDigest {
    fun compute(
        inputs: List<V8ChapterInput>,
        targetIndexes: Set<Int>
    ): String {
        val digest = MessageDigest.getInstance("MD5")
        updateDigest(digest, "targets")
        targetIndexes.sorted().forEach { index -> updateDigest(digest, index.toString()) }
        updateDigest(digest, "inputs")
        inputs.sortedBy { input -> input.index }.forEach { input ->
            updateInputDigest(digest, input)
        }
        return digest.toHex()
    }

    fun computeInputFingerprints(inputs: List<V8ChapterInput>): Map<Int, SourceEngineV8MarkCache.InputFingerprint> {
        return inputs.associate { input ->
            val normalized = normalizedFingerprintText(input.content)
            input.index to SourceEngineV8MarkCache.InputFingerprint(
                inputDigest = computeInputDigest(input),
                normalizedLength = normalized.length,
                tokenHashes = fingerprintTokenHashes(normalized)
            )
        }
    }

    private fun computeInputDigest(input: V8ChapterInput): String {
        val digest = MessageDigest.getInstance("MD5")
        updateInputDigest(digest, input)
        return digest.toHex()
    }

    private fun updateInputDigest(digest: MessageDigest, input: V8ChapterInput) {
        updateDigest(digest, input.index.toString())
        updateDigest(digest, input.title)
        updateDigest(digest, input.content.length.toString())
        updateDigest(digest, input.content)
        updateDigest(digest, "quality")
        val signal = input.contentQualitySignal
        if (signal == null) {
            updateDigest(digest, "null")
        } else {
            updateDigest(digest, signal.qualityScore.toString())
            updateDigest(digest, signal.coherenceScore.toString())
            updateDigest(digest, signal.cleanedLength.toString())
            signal.warnings.sorted().forEach { warning -> updateDigest(digest, warning) }
        }
    }

    private fun updateDigest(digest: MessageDigest, value: String) {
        digest.update(value.toByteArray(Charsets.UTF_8))
        digest.update(0)
    }

    private fun MessageDigest.toHex(): String {
        return digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun normalizedFingerprintText(value: String): String {
        val compact = buildString(value.length) {
            value.lowercase(Locale.ROOT).forEach { char ->
                when {
                    char in '\u4e00'..'\u9fff' -> append(char)
                    char in 'a'..'z' -> append(char)
                    char in '0'..'9' -> append(char)
                }
            }
        }
        if (compact.length <= MAX_FINGERPRINT_CHARS) return compact
        val segment = MAX_FINGERPRINT_CHARS / 3
        val middleStart = (compact.length / 2 - segment / 2).coerceAtLeast(0)
        return compact.take(segment) +
            compact.substring(middleStart, (middleStart + segment).coerceAtMost(compact.length)) +
            compact.takeLast(segment)
    }

    private fun fingerprintTokenHashes(normalized: String): List<String> {
        if (normalized.length < MIN_FINGERPRINT_CHARS) return emptyList()
        val tokens = LinkedHashSet<String>()
        var index = 0
        while (index + FINGERPRINT_SHINGLE_SIZE <= normalized.length) {
            tokens += MD5Utils.strToMd5By32(normalized.substring(index, index + FINGERPRINT_SHINGLE_SIZE))
                .orEmpty()
                .take(12)
            index += FINGERPRINT_SHINGLE_STRIDE
        }
        return tokens.take(MAX_FINGERPRINT_TOKENS)
    }

    private const val MIN_FINGERPRINT_CHARS = 260
    private const val MAX_FINGERPRINT_CHARS = 6_000
    private const val FINGERPRINT_SHINGLE_SIZE = 10
    private const val FINGERPRINT_SHINGLE_STRIDE = 5
    private const val MAX_FINGERPRINT_TOKENS = 512
}

internal object SourceEngineV8InitialTargetPolicy {
    fun selectTailTargets(
        chapters: List<V8ValidationChapter>,
        initialTargetIndexes: Set<Int>,
        allTargetIndexes: Set<Int>,
        targetLimit: Int?
    ): Set<Int> {
        if (chapters.isEmpty()) return emptySet()
        if (targetLimit == null) return initialTargetIndexes
        val candidates = if (targetLimit > initialTargetIndexes.size) {
            allTargetIndexes
        } else {
            initialTargetIndexes.ifEmpty { allTargetIndexes }
        }
        if (candidates.isEmpty()) return emptySet()
        val selectedTail = chapters
            .asReversed()
            .map { chapter -> chapter.index }
            .filter { index -> index in candidates }
            .take(targetLimit)
            .asReversed()
        return LinkedHashSet(selectedTail)
    }
}

internal object SourceEngineV8TailScopePolicy {
    const val REASON_OLD_HIDDEN_TAIL_APPENDED = "old_hidden_tail_appended"
    const val REASON_CATALOG_IDENTITY_CHANGED = "catalog_identity_changed"
    const val REASON_CURRENT_INCONCLUSIVE_ONLY = "current_inconclusive_only"
    private const val OLD_TAIL_HIDDEN_MARK_RADIUS = 16

    data class Recommendation(
        val reason: String,
        val oldCatalogSize: Int? = null,
        val oldLastTitle: String? = null,
        val oldHiddenTailMarks: Int = 0
    )

    fun recommendReadingTail(
        currentIdentity: SourceEngineV8MarkCache.Identity,
        currentCached: SourceEngineV8MarkCache.CachedMarks?,
        cachedMarksForBook: List<SourceEngineV8MarkCache.CachedMarks>,
        currentCatalogTitles: List<String>
    ): Recommendation? {
        val currentTitleKeys = currentCatalogTitles.map { title -> normalizedIdentityPart(title) }.toSet()
        cachedMarksForBook
            .filter { cached -> cached.identity != currentIdentity }
            .sortedByDescending { cached -> cached.createdAtMs }
            .forEach { cached ->
                if (!catalogIdentityChanged(currentIdentity, cached.identity)) {
                    return@forEach
                }
                val tailAppended = catalogLooksTailAppended(currentIdentity, cached.identity, currentTitleKeys)
                val oldHiddenTailMarks = if (tailAppended) oldHiddenTailMarkCount(cached) else 0
                return Recommendation(
                    reason = if (oldHiddenTailMarks > 0) {
                        REASON_OLD_HIDDEN_TAIL_APPENDED
                    } else {
                        REASON_CATALOG_IDENTITY_CHANGED
                    },
                    oldCatalogSize = cached.identity.catalogSize,
                    oldLastTitle = cached.identity.lastTitle,
                    oldHiddenTailMarks = oldHiddenTailMarks
                )
            }
        if (currentCached != null &&
            currentCached.marks.isNotEmpty() &&
            currentCached.marks.all { mark -> mark.state == V8ChapterMarkState.INCONCLUSIVE }
        ) {
            return Recommendation(reason = REASON_CURRENT_INCONCLUSIVE_ONLY)
        }
        return null
    }

    private fun oldHiddenTailMarkCount(cached: SourceEngineV8MarkCache.CachedMarks): Int {
        val oldLastTitleKey = normalizedIdentityPart(cached.identity.lastTitle)
        val maxTargetIndex = cached.targetChapterIndexes.maxOrNull()
            ?: cached.marks.maxOfOrNull { mark -> mark.chapterIndex }
            ?: return 0
        val tailStartIndex = maxTargetIndex - OLD_TAIL_HIDDEN_MARK_RADIUS + 1
        return cached.marks.count { mark ->
            mark.state.isBadForTail &&
                (
                    normalizedIdentityPart(mark.chapterTitle) == oldLastTitleKey ||
                        mark.chapterIndex >= tailStartIndex
                    )
        }
    }

    private fun catalogIdentityChanged(
        current: SourceEngineV8MarkCache.Identity,
        cached: SourceEngineV8MarkCache.Identity
    ): Boolean {
        return current.sourceBookKey == cached.sourceBookKey &&
            normalizedIdentityPart(current.bookName) == normalizedIdentityPart(cached.bookName) &&
            (
                normalizedIdentityPart(current.author).isBlank() ||
                    normalizedIdentityPart(cached.author).isBlank() ||
                    normalizedIdentityPart(current.author) == normalizedIdentityPart(cached.author)
                ) &&
            normalizedIdentityPart(current.firstTitle) == normalizedIdentityPart(cached.firstTitle) &&
            (
                current.catalogSize != cached.catalogSize ||
                    normalizedIdentityPart(current.lastTitle) != normalizedIdentityPart(cached.lastTitle) ||
                    current.tailTitleDigest != cached.tailTitleDigest
                )
    }

    private fun catalogLooksTailAppended(
        current: SourceEngineV8MarkCache.Identity,
        cached: SourceEngineV8MarkCache.Identity,
        currentTitleKeys: Set<String>
    ): Boolean {
        return normalizedIdentityPart(current.bookName) == normalizedIdentityPart(cached.bookName) &&
            (
                normalizedIdentityPart(current.author).isBlank() ||
                    normalizedIdentityPart(cached.author).isBlank() ||
                    normalizedIdentityPart(current.author) == normalizedIdentityPart(cached.author)
                ) &&
            current.catalogSize > cached.catalogSize &&
            normalizedIdentityPart(current.firstTitle) == normalizedIdentityPart(cached.firstTitle) &&
            normalizedIdentityPart(current.lastTitle) != normalizedIdentityPart(cached.lastTitle) &&
            normalizedIdentityPart(cached.lastTitle) in currentTitleKeys
    }

    private fun normalizedIdentityPart(value: String?): String {
        return value
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.replace(Regex("""\s+"""), "")
            .orEmpty()
    }
}

internal object SourceEngineV8ReplayCachePolicy {
    fun findReplay(
        identity: SourceEngineV8MarkCache.Identity,
        targetIndexes: Set<Int>,
        inputFingerprintsByChapterIndex: Map<Int, SourceEngineV8MarkCache.InputFingerprint>,
        candidates: Iterable<SourceEngineV8MarkCache.CachedMarks>
    ): ReplayMatch? {
        if (targetIndexes.isEmpty() || inputFingerprintsByChapterIndex.isEmpty()) return null
        candidates.forEach { candidate ->
            replayMatch(identity, targetIndexes, inputFingerprintsByChapterIndex, candidate)?.let { return it }
        }
        return null
    }

    private fun replayMatch(
        identity: SourceEngineV8MarkCache.Identity,
        targetIndexes: Set<Int>,
        inputFingerprintsByChapterIndex: Map<Int, SourceEngineV8MarkCache.InputFingerprint>,
        candidate: SourceEngineV8MarkCache.CachedMarks
    ): ReplayMatch? {
        if (!catalogReplayCompatible(identity, candidate.identity)) return null
        if (!candidate.targetChapterIndexes.toSet().containsAll(targetIndexes)) return null
        if (candidate.inputFingerprintsByChapterIndex.isEmpty()) return null

        val sameSource = identity.sourceBookKey == candidate.identity.sourceBookKey
        val scores = ArrayList<Double>()
        inputFingerprintsByChapterIndex.forEach { (index, current) ->
            val cached = candidate.inputFingerprintsByChapterIndex[index] ?: return null
            if (sameSource) {
                if (current.inputDigest != cached.inputDigest) return null
                scores += 1.0
            } else {
                val score = similarityScore(current, cached) ?: return null
                if (score < MIN_CROSS_SOURCE_INPUT_SIMILARITY) return null
                scores += score
            }
        }

        if (sameSource) {
            return ReplayMatch(candidate, "same_source_exact", scores.size, 1.0, 1.0)
        }
        if (scores.size < MIN_CROSS_SOURCE_SIMILAR_INPUTS) return null
        val min = scores.minOrNull() ?: return null
        val average = scores.average()
        if (average < MIN_CROSS_SOURCE_AVERAGE_SIMILARITY) return null
        return ReplayMatch(candidate, "cross_source_similar", scores.size, min, average)
    }

    private fun similarityScore(
        left: SourceEngineV8MarkCache.InputFingerprint,
        right: SourceEngineV8MarkCache.InputFingerprint
    ): Double? {
        if (left.inputDigest == right.inputDigest) return 1.0
        if (left.normalizedLength < MIN_COMPARABLE_CHARS || right.normalizedLength < MIN_COMPARABLE_CHARS) return null
        val leftTokens = left.tokenHashes.toSet()
        val rightTokens = right.tokenHashes.toSet()
        if (leftTokens.isEmpty() || rightTokens.isEmpty()) return null
        val intersection = leftTokens.count { token -> token in rightTokens }
        val union = leftTokens.size + rightTokens.size - intersection
        return if (union <= 0) null else intersection.toDouble() / union
    }

    private fun catalogReplayCompatible(
        left: SourceEngineV8MarkCache.Identity,
        right: SourceEngineV8MarkCache.Identity
    ): Boolean {
        return normalizedIdentityPart(left.bookName) == normalizedIdentityPart(right.bookName) &&
            (
                normalizedIdentityPart(left.author).isBlank() ||
                    normalizedIdentityPart(right.author).isBlank() ||
                    normalizedIdentityPart(left.author) == normalizedIdentityPart(right.author)
                ) &&
            left.catalogSize == right.catalogSize &&
            normalizedIdentityPart(left.firstTitle) == normalizedIdentityPart(right.firstTitle) &&
            normalizedIdentityPart(left.lastTitle) == normalizedIdentityPart(right.lastTitle) &&
            left.tailTitleDigest == right.tailTitleDigest
    }

    private fun normalizedIdentityPart(value: String?): String {
        return value
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.replace(Regex("""\s+"""), "")
            .orEmpty()
    }

    data class ReplayMatch(
        val cached: SourceEngineV8MarkCache.CachedMarks,
        val reason: String,
        val comparedInputs: Int,
        val minSimilarity: Double,
        val averageSimilarity: Double
    )

    private const val MIN_COMPARABLE_CHARS = 260
    private const val MIN_CROSS_SOURCE_SIMILAR_INPUTS = 8
    private const val MIN_CROSS_SOURCE_INPUT_SIMILARITY = 0.82
    private const val MIN_CROSS_SOURCE_AVERAGE_SIMILARITY = 0.90

}
