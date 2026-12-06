package com.ldp.reader.ui.activity

import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ldp.reader.model.bean.BookSearchResult
import com.ldp.reader.model.bean.CollBookBean
import com.ldp.reader.source.AiBridgeTrace
import com.ldp.reader.source.BookContentProviderRouter
import com.ldp.reader.source.SourceEngineBookRoute
import com.ldp.reader.source.SourceContentTierPrepareResult
import com.ldp.reader.source.SourceRequestPriority
import com.ldp.reader.utils.BookCoverUrl
import com.ldp.reader.utils.LogUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class BookSearchProgressState(
    val query: String,
    val phase: BookSearchProgressPhase,
    val resultCount: Int,
    val elapsedMs: Long,
    val attempt: Int = 0,
    val nextDelayMs: Long = 0L,
    val checkedCount: Int = 0,
    val targetCount: Int = 0
)

data class KeywordSearchState(
    val query: String,
    val suggestions: List<String>
)

data class RetainedBookSearchState(
    val results: List<BookSearchResult>,
    val progress: BookSearchProgressState?
)

/** One-shot result of preparing a clicked, not-yet-readable book. */
internal data class OpenWhenReadyEvent(
    val serial: Int,
    val key: String,
    val routeId: String?,
    val outcome: OpenWhenReadyOutcome,
    val waitMs: Long
)

enum class BookSearchProgressPhase {
    SEARCHING,
    FOUND_SEARCHING,
    PREPARING_READING,
    CHECKING_READING_SOURCE,
    WAITING_READING_SOURCE,
    READY,
    FINISHED,
    EMPTY,
    ERROR
}

class SearchViewModel : ViewModel() {
    private val _hotWords = MutableLiveData<List<String>>()
    private val _keyWords = MutableLiveData<KeywordSearchState>()
    private val _books = MutableLiveData<List<BookSearchResult>>()
    private val _bookSearchProgress = MutableLiveData<BookSearchProgressState>()
    private val _bookSearchErrors = MutableLiveData<Int>()
    private var bookSearchErrorVersion = 0
    private var keywordRequestVersion = 0
    private var bookRequestVersion = 0
    private var activeBookQuery: String? = null
    private var keywordJob: Job? = null
    private var bookJob: Job? = null
    private var coverRefreshJob: Job? = null
    private var contentTierJob: Job? = null
    private var contentTierJobKey: String = ""
    private var latestBookResults: List<BookSearchResult> = emptyList()
    private var bookSearchStartedAtMs = 0L
    private var bookSearchFinal = false
    private var bookTierPreparing = false
    private var bookTierReady = false
    private val _preparingKeys = MutableLiveData<Set<String>>(emptySet())
    private val _openWhenReady = MutableLiveData<OpenWhenReadyEvent>()
    private var openWhenReadyJob: Job? = null
    private var latestOpenWhenReadyKey: String? = null
    private var openWhenReadyEmittedKey: String? = null
    private var openWhenReadySerial = 0
    private var openWhenReadyStartedAtMs = 0L
    private var readinessQueue = SearchReadinessQueue()
    private var readinessRequestVersion = -1
    private var readinessQuery: String? = null
    private val readinessBooks = LinkedHashMap<String, BookSearchResult>()
    private var readinessSignals = Channel<Unit>(Channel.CONFLATED)

    val preparingKeys: LiveData<Set<String>> = _preparingKeys
    internal val openWhenReady: LiveData<OpenWhenReadyEvent> = _openWhenReady
    val hotWords: LiveData<List<String>> = _hotWords
    val keyWords: LiveData<KeywordSearchState> = _keyWords
    val books: LiveData<List<BookSearchResult>> = _books
    val bookSearchProgress: LiveData<BookSearchProgressState> = _bookSearchProgress
    val bookSearchErrors: LiveData<Int> = _bookSearchErrors

    fun retainedBookSearchState(query: String): RetainedBookSearchState? {
        if (activeBookQuery != query.trim()) return null
        return RetainedBookSearchState(
            results = latestBookResults,
            progress = _bookSearchProgress.value
        )
    }

    fun searchHotWord() {
        viewModelScope.launch {
            try {
                val bean = BookContentProviderRouter.searchHotWords()
                _hotWords.value = bean
                Log.d("+bean", bean.toString())
                LogUtils.e(bean)
            } catch (e: Throwable) {
                LogUtils.e(e)
            }
        }
    }

    fun searchKeyWord(query: String?) {
        val trimmedQuery = query?.trim().orEmpty()
        cancelActiveBookSearch("keyword-input")
        val requestVersion = ++keywordRequestVersion
        keywordJob?.cancel()
        keywordJob = viewModelScope.launch {
            try {
                // Debounce per-keystroke suggestion lookups; a newer keystroke cancels this job.
                delay(KEYWORD_DEBOUNCE_MS)
                val bean = BookContentProviderRouter.searchKeyWords(trimmedQuery)
                Log.d("+bean", bean.toString())
                if (requestVersion == keywordRequestVersion && activeBookQuery == null) {
                    _keyWords.value = KeywordSearchState(
                        query = trimmedQuery,
                        suggestions = bean
                    )
                }
                LogUtils.d("+bean", bean)
            } catch (e: Throwable) {
                LogUtils.e(e)
            }
        }
    }

    fun searchBook(query: String?) {
        val trimmedQuery = query?.trim().orEmpty()
        Log.d(TAG, "searchBook: $trimmedQuery")
        keywordJob?.cancel()
        keywordRequestVersion++
        cancelActiveBookSearch("new-search")
        activeBookQuery = trimmedQuery
        val requestVersion = ++bookRequestVersion
        latestBookResults = emptyList()
        bookSearchStartedAtMs = System.currentTimeMillis()
        bookSearchFinal = false
        bookTierPreparing = false
        bookTierReady = false
        publishBookSearchProgress(trimmedQuery, 0, requestVersion, final = false)
        AiBridgeTrace.event(
            "source_search_ui_started",
            trimmedQuery,
            AiBridgeTrace.fields(
                "tag" to "search.ui",
                "stage" to "started",
                "version" to requestVersion,
                "queryLength" to trimmedQuery.length
            )
        )
        AiBridgeTrace.event(
            "source_search_ui_cleared",
            trimmedQuery,
            AiBridgeTrace.fields(
                "tag" to "search.ui",
                "stage" to "cleared",
                "version" to requestVersion,
                "reason" to "new_search"
            )
        )
        bookJob = viewModelScope.launch {
            try {
                val books = BookContentProviderRouter.searchBooksProgressively(trimmedQuery) { update ->
                    publishSearchBooks(trimmedQuery, update, requestVersion)
                }
                publishSearchBooks(trimmedQuery, books, requestVersion, final = true)
            } catch (throwable: CancellationException) {
                throw throwable
            } catch (throwable: Throwable) {
                LogUtils.e(throwable)
                withContext(Dispatchers.Main.immediate) {
                    if (requestVersion == bookRequestVersion && activeBookQuery == trimmedQuery) {
                        _bookSearchErrors.value = ++bookSearchErrorVersion
                    }
                }
            }
        }
    }

    private suspend fun publishSearchBooks(
        query: String,
        books: List<BookSearchResult>,
        requestVersion: Int,
        final: Boolean = false
    ) {
        withContext(Dispatchers.Main.immediate) {
            if (requestVersion != bookRequestVersion || activeBookQuery != query) return@withContext
            if (final) bookSearchFinal = true
            val oldKey = searchResultsIdentityKey(latestBookResults)
            val oldDisplayKey = searchResultsStateKey(latestBookResults)
            val visibleBooks = mergeVisibleSearchResults(latestBookResults, books, query)
            val newKey = searchResultsIdentityKey(visibleBooks)
            val newDisplayKey = searchResultsStateKey(visibleBooks)
            if (newKey.isBlank() && !final) return@withContext
            if (newKey == oldKey && newDisplayKey == oldDisplayKey && !final) return@withContext
            latestBookResults = visibleBooks
            _books.value = visibleBooks
            latestOpenWhenReadyKey?.let { clickedKey ->
                if (visibleBooks.any { book -> searchResultKey(book) == clickedKey && book.readingReady }) {
                    emitOpenWhenReady(clickedKey, OpenWhenReadyOutcome.READY)
                }
            }
            val elapsedMs = (System.currentTimeMillis() - bookSearchStartedAtMs).coerceAtLeast(0)
            AiBridgeTrace.event(
                "source_search_ui_publish",
                query,
                "tag_search.ui_stage_publish_count_${visibleBooks.size}_final_${final}_elapsedMs_${elapsedMs}" +
                    "_ready_${visibleBooks.count { book -> book.readingReady }}" +
                    "_top_${visibleBooks.take(3).joinToString("_") { book ->
                        "${book.title.orEmpty()}/${book.author.orEmpty()}".traceToken()
                    }}" +
                    "_display_${visibleBooks.take(3).joinToString("_") { book ->
                        "${book.title.orEmpty()}" +
                            "/cover_${hasSearchResultCover(book)}" +
                            "/intro_${!book.desc.isNullOrBlank()}" +
                            "/candidates_${book.coverCandidates.orEmpty().size}".traceToken()
                    }}"
            )
            AiBridgeTrace.state(
                "source_search_ui_visible",
                query,
                "count_${visibleBooks.size}_final_${final}_elapsedMs_${elapsedMs}_top_${visibleBooks.take(3).joinToString("_") { book ->
                    "${book.title.orEmpty()}/${book.author.orEmpty()}".traceToken()
                }}"
            )
            if (final && visibleBooks.take(SEARCH_COVER_CHECK_LIMIT).any { book -> !hasSearchResultCover(book) }) {
                refreshSearchCovers(query, visibleBooks, requestVersion)
            }
            startSearchContentTierFill(query, visibleBooks, requestVersion)
            publishBookSearchProgress(query, visibleBooks.size, requestVersion, final)
        }
    }

    /**
     * Post-search reading-source preparation, driven by [SearchReadinessQueue]: only a clicked book runs at
     * [SourceRequestPriority.FOREGROUND], while visible/offscreen background pre-fetch runs at
     * [SourceRequestPriority.BACKGROUND] so foreground validation threads are never starved.
     */
    private fun startSearchContentTierFill(
        query: String,
        books: List<BookSearchResult>,
        requestVersion: Int
    ) {
        val sourceEngineBooks = books
            .filter { book -> SourceEngineBookRoute.isBookId(book.routeId) }
            .take(SEARCH_TIER_BACKGROUND_LIMIT)
        if (sourceEngineBooks.isEmpty()) {
            bookTierPreparing = false
            bookTierReady = false
            AiBridgeTrace.event(
                "source_search_tier_skipped",
                query,
                AiBridgeTrace.fields("reason" to "no_source_engine_books", "books" to books.size, "version" to requestVersion)
            )
            return
        }
        val tierKey = "$requestVersion\n${searchResultsIdentityKey(sourceEngineBooks)}"
        if (contentTierJobKey == tierKey) {
            AiBridgeTrace.event(
                "source_search_tier_skipped",
                query,
                AiBridgeTrace.fields("reason" to "same_result_batch", "books" to sourceEngineBooks.size, "version" to requestVersion)
            )
            return
        }
        contentTierJobKey = tierKey
        if (readinessRequestVersion != requestVersion || readinessQuery != query) {
            resetReadiness(query, requestVersion)
        }
        sourceEngineBooks.forEach { book -> readinessBooks[searchResultKey(book)] = book }
        readinessQueue.submitResults(sourceEngineBooks.map { book -> searchResultKey(book) })
        bookTierPreparing = !readinessQueue.isIdle()
        bookTierReady = false
        AiBridgeTrace.event(
            "source_search_tier_started",
            query,
            AiBridgeTrace.fields("books" to sourceEngineBooks.size, "version" to requestVersion, "queued" to readinessQueue.size())
        )
        ensureReadinessRunner(query, requestVersion)
        readinessSignals.trySend(Unit)
    }

    private fun resetReadiness(query: String, requestVersion: Int) {
        contentTierJob?.cancel()
        contentTierJob = null
        readinessQueue = SearchReadinessQueue()
        readinessRequestVersion = requestVersion
        readinessQuery = query
        readinessBooks.clear()
        readinessSignals = Channel(Channel.CONFLATED)
    }

    /** Visible rows of the result list (from the screen), used to prioritise preparation. */
    fun onVisibleRange(first: Int, last: Int) {
        readinessQueue.onVisibleRange(first, last)
        readinessSignals.trySend(Unit)
    }

    private fun ensureReadinessRunner(query: String, requestVersion: Int) {
        if (contentTierJob?.isActive == true) return
        val queue = readinessQueue
        val signals = readinessSignals
        contentTierJob = viewModelScope.launch {
            if (latestOpenWhenReadyKey == null) delay(CONTENT_TIER_BACKGROUND_START_DELAY_MS)
            val startedAt = System.currentTimeMillis()
            val running = HashMap<String, Job>()
            fun current(): Boolean = requestVersion == bookRequestVersion && activeBookQuery == query && queue === readinessQueue
            try {
                while (current()) {
                    val now = System.currentTimeMillis()
                    val backgroundBudgetLeft = now - startedAt < SEARCH_TIER_BACKGROUND_TIMEOUT_MS
                    val keys = queue.next(now).filter { key ->
                        val allowed = backgroundBudgetLeft || queue.priorityOf(key) == ReadinessPriority.CLICKED
                        // Past the background budget only a clicked book may still run; give the slot back.
                        if (!allowed) queue.onCancelled(key)
                        allowed
                    }
                    keys.forEach { key ->
                        val book = readinessBooks[key] ?: run {
                            queue.onResult(key, SourceContentTierPrepareResult.EXHAUSTED, now)
                            return@forEach
                        }
                        val priority = queue.priorityOf(key)
                        running[key] = launch {
                            val result = try {
                                BookContentProviderRouter.prepareBookContentTierResult(
                                    book.routeId,
                                    book.toCollBookBean(),
                                    persist = true,
                                    requestPriority = if (priority == ReadinessPriority.CLICKED) {
                                        SourceRequestPriority.FOREGROUND
                                    } else {
                                        SourceRequestPriority.BACKGROUND
                                    }
                                )
                            } catch (error: CancellationException) {
                                queue.onCancelled(key)
                                throw error
                            } catch (error: Throwable) {
                                LogUtils.e(error)
                                SourceContentTierPrepareResult.RETRY_LATER
                            }
                            running.remove(key)
                            if (!current()) return@launch
                            queue.onResult(key, result, System.currentTimeMillis())
                            AiBridgeTrace.event(
                                "source_search_tier_book",
                                query,
                                AiBridgeTrace.fields(
                                    "title" to book.title.orEmpty(),
                                    "priority" to (priority?.name?.lowercase() ?: "none"),
                                    "result" to result.name.lowercase(),
                                    "state" to (queue.stateOf(key)?.name?.lowercase() ?: "none")
                                )
                            )
                            if (result == SourceContentTierPrepareResult.READY) {
                                publishPreparedSearchResult(query, book, requestVersion)
                            }
                            onReadinessSettled(key, queue.stateOf(key))
                            signals.trySend(Unit)
                        }
                    }
                    publishReadinessProgress(query, requestVersion, queue)
                    val budgetDone = !backgroundBudgetLeft && !queue.hasClickedWork()
                    if (running.isEmpty() && (queue.isIdle() || budgetDone)) break
                    val nextRetry = queue.nextRetryAtMs()?.let { retryAt -> retryAt - System.currentTimeMillis() }
                    val waitMs = listOfNotNull(SEARCH_PROGRESS_WAIT_UPDATE_MS, nextRetry)
                        .minOrNull()
                        ?.coerceAtLeast(50L) ?: SEARCH_PROGRESS_WAIT_UPDATE_MS
                    withTimeoutOrNull(waitMs) { signals.receive() }
                }
            } finally {
                running.values.forEach { job -> job.cancel() }
            }
            if (!current()) return@launch
            bookTierPreparing = false
            bookTierReady = queue.size() > 0 && queue.readyCount() == queue.size()
            publishBookSearchProgress(query, latestBookResults.size, requestVersion, bookSearchFinal)
            AiBridgeTrace.state(
                if (bookTierReady) "source_search_tier_ready" else "source_search_tier_exhausted",
                query,
                AiBridgeTrace.fields(
                    "books" to queue.size(),
                    "readyBooks" to queue.readyCount(),
                    "terminal" to queue.terminalCount(),
                    "maxAttempts" to queue.maxAttemptsSeen(),
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
            AiBridgeTrace.event(
                "source_search_tier_finished",
                query,
                AiBridgeTrace.fields(
                    "version" to requestVersion,
                    "attempts" to queue.maxAttemptsSeen(),
                    "durationMs" to (System.currentTimeMillis() - startedAt)
                )
            )
        }
    }

    private fun publishReadinessProgress(query: String, requestVersion: Int, queue: SearchReadinessQueue) {
        if (queue.isIdle()) return
        val nextRetryInMs = queue.nextRetryAtMs()?.let { retryAt -> (retryAt - System.currentTimeMillis()).coerceAtLeast(0L) }
        val onlyWaiting = queue.runningCount() == 0 && nextRetryInMs != null
        publishBookSearchProgress(
            query,
            latestBookResults.size,
            requestVersion,
            bookSearchFinal,
            phaseOverride = if (onlyWaiting) {
                BookSearchProgressPhase.WAITING_READING_SOURCE
            } else {
                BookSearchProgressPhase.CHECKING_READING_SOURCE
            },
            attempt = queue.maxAttemptsSeen(),
            nextDelayMs = if (onlyWaiting) nextRetryInMs ?: 0L else 0L,
            checkedCount = queue.terminalCount(),
            targetCount = queue.size()
        )
    }

    private fun onReadinessSettled(key: String, state: ReadinessState?) {
        if (latestOpenWhenReadyKey != key) return
        val outcome = when (state) {
            ReadinessState.READY -> OpenWhenReadyOutcome.READY
            ReadinessState.EXHAUSTED -> OpenWhenReadyOutcome.EXHAUSTED
            else -> return
        }
        emitOpenWhenReady(key, outcome)
    }

    private fun emitOpenWhenReady(key: String, outcome: OpenWhenReadyOutcome) {
        val query = activeBookQuery ?: return
        if (openWhenReadyEmittedKey == key) return
        openWhenReadyEmittedKey = key
        openWhenReadyJob?.cancel()
        openWhenReadyJob = null
        _preparingKeys.value = _preparingKeys.value.orEmpty() - key
        val waitMs = System.currentTimeMillis() - openWhenReadyStartedAtMs
        AiBridgeTrace.event(
            "source_search_ui_open_when_ready",
            query,
            AiBridgeTrace.fields(
                "result" to outcome.name.lowercase(),
                "waitMs" to waitMs,
                "title" to readinessBooks[key]?.title.orEmpty()
            )
        )
        _openWhenReady.value = OpenWhenReadyEvent(
            serial = ++openWhenReadySerial,
            key = key,
            routeId = latestBookResults.firstOrNull { searchResultKey(it) == key }?.routeId ?: readinessBooks[key]?.routeId,
            outcome = outcome,
            waitMs = waitMs
        )
    }

    private fun publishBookSearchProgress(
        query: String,
        resultCount: Int,
        requestVersion: Int,
        final: Boolean,
        phaseOverride: BookSearchProgressPhase? = null,
        attempt: Int = 0,
        nextDelayMs: Long = 0L,
        checkedCount: Int = 0,
        targetCount: Int = 0
    ) {
        if (requestVersion != bookRequestVersion || activeBookQuery != query) return
        val elapsedMs = (System.currentTimeMillis() - bookSearchStartedAtMs).coerceAtLeast(0)
        val phase = SearchFlowPolicy.novelProgressPhase(
            resultCount = resultCount,
            final = final,
            hasReadableResult = latestBookResults.any { book -> book.readingReady },
            tierPreparing = bookTierPreparing,
            tierReady = bookTierReady,
            phaseOverride = phaseOverride
        )
        _bookSearchProgress.postValue(
            BookSearchProgressState(
                query = query,
                phase = phase,
                resultCount = resultCount,
                elapsedMs = elapsedMs,
                attempt = attempt,
                nextDelayMs = nextDelayMs,
                checkedCount = checkedCount,
                targetCount = targetCount
            )
        )
        AiBridgeTrace.state(
            "source_search_ui_progress",
            query,
            AiBridgeTrace.fields(
                "phase" to phase.name.lowercase(),
                "count" to resultCount,
                "elapsedMs" to elapsedMs,
                "attempt" to attempt,
                "nextDelayMs" to nextDelayMs,
                "checkedCount" to checkedCount,
                "targetCount" to targetCount
            )
        )
    }

    private fun publishPreparedSearchResult(
        query: String,
        preparedBook: BookSearchResult,
        requestVersion: Int
    ) {
        if (requestVersion != bookRequestVersion || activeBookQuery != query) return
        val updated = markSearchResultReadingReady(latestBookResults, preparedBook)
        if (searchResultsStateKey(updated) == searchResultsStateKey(latestBookResults)) return
        latestBookResults = updated
        _books.value = updated
        AiBridgeTrace.state(
            "source_search_ui_result_ready",
            query,
            AiBridgeTrace.fields(
                "title" to preparedBook.title.orEmpty(),
                "author" to preparedBook.author.orEmpty(),
                "route" to preparedBook.routeId.orEmpty()
            )
        )
    }

    private fun refreshSearchCovers(
        query: String,
        books: List<BookSearchResult>,
        requestVersion: Int
    ) {
        coverRefreshJob?.cancel()
        coverRefreshJob = viewModelScope.launch {
            try {
                val refreshed = BookContentProviderRouter.refreshSearchCovers(query, books)
                if (
                    requestVersion == bookRequestVersion &&
                    activeBookQuery == query &&
                    searchResultsIdentityKey(latestBookResults) == searchResultsIdentityKey(books)
                ) {
                    val visibleRefreshed = mergeVisibleSearchResults(latestBookResults, refreshed, query)
                    if (searchResultsStateKey(visibleRefreshed) != searchResultsStateKey(latestBookResults)) {
                        latestBookResults = visibleRefreshed
                        _books.value = visibleRefreshed
                    }
                }
            } catch (throwable: Throwable) {
                LogUtils.e(throwable)
            }
        }
    }

    private fun searchResultsIdentityKey(books: List<BookSearchResult>): String {
        return books.joinToString("\n") { book ->
            book.routeId ?: "${book.title.orEmpty()}\t${book.author.orEmpty()}"
        }
    }

    override fun onCleared() {
        cancelActiveBookWork()
        super.onCleared()
    }

    fun cancelActiveBookWork() {
        cancelActiveBookSearch("leave")
        keywordRequestVersion++
        keywordJob?.cancel()
        keywordJob = null
    }

    private fun cancelActiveBookSearch(reason: String) {
        val cancelledQuery = activeBookQuery
        if (cancelledQuery != null) {
            AiBridgeTrace.event(
                "source_search_ui_cancelled",
                cancelledQuery,
                AiBridgeTrace.fields(
                    "tag" to "search.ui",
                    "stage" to "cancelled",
                    "reason" to reason,
                    "nextVersion" to (bookRequestVersion + 1),
                    "bookActive" to (bookJob?.isActive == true),
                    "coverActive" to (coverRefreshJob?.isActive == true),
                    "tierActive" to (contentTierJob?.isActive == true)
                )
            )
        }
        activeBookQuery = null
        bookRequestVersion++
        cancelBookSearchJobs()
    }

    private fun cancelBookSearchJobs() {
        bookJob?.cancel()
        bookJob = null
        coverRefreshJob?.cancel()
        coverRefreshJob = null
        contentTierJob?.cancel()
        contentTierJob = null
        contentTierJobKey = ""
        openWhenReadyJob?.cancel()
        openWhenReadyJob = null
        latestOpenWhenReadyKey = null
        openWhenReadyEmittedKey = null
        if (_preparingKeys.value.orEmpty().isNotEmpty()) _preparingKeys.value = emptySet()
        readinessQueue = SearchReadinessQueue()
        readinessRequestVersion = -1
        readinessQuery = null
        readinessBooks.clear()
        latestBookResults = emptyList()
        bookSearchFinal = false
        bookTierPreparing = false
        bookTierReady = false
    }

    /**
     * The user tapped a result that is still loading: prepare that book now (ahead of the background
     * batch) and report the outcome so the screen can open it automatically or explain why it cannot.
     */
    fun requestOpenWhenReady(book: BookSearchResult) {
        val query = activeBookQuery ?: return
        val routeId = book.routeId
        if (!SourceEngineBookRoute.isBookId(routeId)) return
        val key = searchResultKey(book)
        val requestVersion = bookRequestVersion
        latestOpenWhenReadyKey = key
        openWhenReadyEmittedKey = null
        openWhenReadyStartedAtMs = System.currentTimeMillis()
        _preparingKeys.value = setOf(key)
        AiBridgeTrace.event(
            "source_search_ui_open_when_ready_started",
            query,
            AiBridgeTrace.fields("title" to book.title.orEmpty(), "route" to routeId.orEmpty())
        )
        if (readinessRequestVersion != requestVersion || readinessQuery != query) {
            resetReadiness(query, requestVersion)
        }
        if (key !in readinessBooks) {
            readinessBooks[key] = book
            readinessQueue.submitResults(readinessBooks.keys.toList())
        }
        readinessQueue.onClicked(key)
        bookTierPreparing = true
        ensureReadinessRunner(query, requestVersion)
        readinessSignals.trySend(Unit)
        openWhenReadyJob?.cancel()
        openWhenReadyJob = viewModelScope.launch {
            delay(OPEN_WHEN_READY_TIMEOUT_MS)
            if (requestVersion == bookRequestVersion && activeBookQuery == query && latestOpenWhenReadyKey == key) {
                emitOpenWhenReady(key, OpenWhenReadyOutcome.TIMEOUT)
            }
        }
    }

    internal fun isLatestOpenWhenReady(key: String): Boolean = latestOpenWhenReadyKey == key

    /** Called once the screen handled an event so a replay (e.g. after rotation) cannot act twice. */
    internal fun consumeOpenWhenReady(event: OpenWhenReadyEvent) {
        if (latestOpenWhenReadyKey == event.key) latestOpenWhenReadyKey = null
    }

    private fun BookSearchResult.toCollBookBean(): CollBookBean {
        return CollBookBean().apply {
            set_id(routeId)
            bookIdInBiquge = routeId
            title = this@toCollBookBean.title
            author = this@toCollBookBean.author
            cover = this@toCollBookBean.cover
            shortIntro = this@toCollBookBean.desc
        }
    }

    private fun String.traceToken(): String {
        return replace(Regex("""[\s=:/\\#]+"""), "_").take(80)
    }

    companion object {
        private val TAG = SearchViewModel::class.java.simpleName
        private const val SEARCH_TIER_BACKGROUND_LIMIT = 32
        private const val SEARCH_PROGRESSIVE_VISIBLE_LIMIT = 30
        private const val SEARCH_TIER_BACKGROUND_TIMEOUT_MS = 180_000L
        private const val CONTENT_TIER_BACKGROUND_START_DELAY_MS = 1_500L
        private const val SEARCH_PROGRESS_WAIT_UPDATE_MS = 5_000L
        private const val SEARCH_COVER_CHECK_LIMIT = 8
        private const val KEYWORD_DEBOUNCE_MS = 250L
        private const val OPEN_WHEN_READY_TIMEOUT_MS = 20_000L

        internal fun searchResultsStateKey(books: List<BookSearchResult>): String {
            return books.joinToString("\n") { book ->
                listOf(
                    book.routeId.orEmpty(),
                    book.title.orEmpty(),
                    book.author.orEmpty(),
                    book.cover.orEmpty(),
                    book.coverCandidates.orEmpty().joinToString("|"),
                    book.desc.orEmpty(),
                    book.readingReady.toString()
                ).joinToString("\t")
            }
        }

        internal fun markSearchResultReadingReady(
            books: List<BookSearchResult>,
            preparedBook: BookSearchResult
        ): List<BookSearchResult> {
            val preparedRoute = preparedBook.routeId?.takeIf { it.isNotBlank() }
            val preparedKey = progressiveSearchResultKey(preparedBook)
            return books.map { book ->
                val routeMatches = preparedRoute != null && book.routeId == preparedRoute
                val identityMatches = preparedRoute == null && progressiveSearchResultKey(book) == preparedKey
                if ((!routeMatches && !identityMatches) || book.readingReady) {
                    book
                } else {
                    BookSearchResult().apply {
                        cover = book.cover
                        coverCandidates = book.coverCandidates
                        title = book.title
                        author = book.author
                        desc = book.desc
                        sources = book.sources
                        sourceCount = book.sourceCount
                        routeId = book.routeId
                        readingReady = true
                    }
                }
            }
        }

        /**
         * Visible-list merge for progressive search.
         *
         * Rows the user can already see keep their relative order (only their fields are upgraded), so the
         * list does not jump while results stream in. New books are appended, most corroborated first.
         * The single exception: the first readable book whose title is exactly the query is promoted to
         * the top once, because that is what the user is looking for.
         */
        internal fun mergeVisibleSearchResults(
            previous: List<BookSearchResult>,
            next: List<BookSearchResult>,
            query: String? = null
        ): List<BookSearchResult> {
            if (previous.isEmpty()) {
                return promoteExactReadableResult(rankVisibleSearchResults(next), query, alreadyPromoted = false)
                    .take(SEARCH_PROGRESSIVE_VISIBLE_LIMIT)
            }
            if (next.isEmpty()) return previous.take(SEARCH_PROGRESSIVE_VISIBLE_LIMIT)
            val nextByKey = LinkedHashMap<String, BookSearchResult>()
            next.forEach { book ->
                nextByKey.putIfAbsent(progressiveSearchResultKey(book), book)
            }
            val previousKeys = HashSet<String>()
            val merged = ArrayList<BookSearchResult>(previous.size + next.size)
            previous.forEach { oldBook ->
                val key = progressiveSearchResultKey(oldBook)
                if (!previousKeys.add(key)) return@forEach
                merged.add(nextByKey[key]?.let { incoming -> stableVisibleSearchResult(oldBook, incoming) } ?: oldBook)
            }
            val newBooks = nextByKey.filterKeys { key -> key !in previousKeys }.values.toList()
            merged.addAll(rankVisibleSearchResults(newBooks))
            return promoteExactReadableResult(
                books = merged,
                query = query,
                alreadyPromoted = previous.any { book -> isExactReadableResult(book, query) }
            ).take(SEARCH_PROGRESSIVE_VISIBLE_LIMIT)
        }

        private fun promoteExactReadableResult(
            books: List<BookSearchResult>,
            query: String?,
            alreadyPromoted: Boolean
        ): List<BookSearchResult> {
            if (alreadyPromoted || query.isNullOrBlank()) return books
            val index = books.indexOfFirst { book -> isExactReadableResult(book, query) }
            if (index <= 0) return books
            return listOf(books[index]) + books.filterIndexed { position, _ -> position != index }
        }

        private fun isExactReadableResult(book: BookSearchResult, query: String?): Boolean {
            val queryKey = normalizeProgressiveSearchToken(query)
            if (queryKey.isBlank()) return false
            return book.readingReady && normalizeProgressiveSearchToken(book.title) == queryKey
        }

        private fun rankVisibleSearchResults(books: List<BookSearchResult>): List<BookSearchResult> {
            return books
                .mapIndexed { index, book -> index to book }
                .sortedWith(
                    compareByDescending<Pair<Int, BookSearchResult>> { (_, book) -> book.sourceCount }
                        .thenBy { (index, _) -> index }
                )
                .map { (_, book) -> book }
        }

        private fun stableVisibleSearchResult(
            previous: BookSearchResult,
            incoming: BookSearchResult
        ): BookSearchResult {
            val stableCover = stableSearchCover(previous, incoming)
            val stableCandidates = stableSearchCoverCandidates(stableCover, previous, incoming)
            val stableDesc = incoming.desc?.takeIf { it.isNotBlank() }
                ?: previous.desc
            val incomingDowngradesDisplay = searchResultDisplayDowngraded(previous, incoming)
            val incomingUpgradesReading = !previous.readingReady && incoming.readingReady
            val incomingDowngradesReading = previous.readingReady && !incoming.readingReady
            return BookSearchResult().apply {
                routeId = when {
                    incomingUpgradesReading -> incoming.routeId ?: previous.routeId
                    incomingDowngradesReading -> previous.routeId ?: incoming.routeId
                    incomingDowngradesDisplay -> previous.routeId ?: incoming.routeId
                    else -> incoming.routeId ?: previous.routeId
                }
                title = incoming.title?.takeIf { it.isNotBlank() } ?: previous.title
                author = incoming.author?.takeIf { it.isNotBlank() } ?: previous.author
                cover = stableCover
                coverCandidates = stableCandidates
                desc = stableDesc
                sources = incoming.sources ?: previous.sources
                sourceCount = maxOf(previous.sourceCount, incoming.sourceCount)
                readingReady = previous.readingReady || incoming.readingReady
            }
        }

        private fun searchResultDisplayDowngraded(
            previous: BookSearchResult,
            incoming: BookSearchResult
        ): Boolean {
            val coverDowngraded = searchResultCoverScore(incoming) < searchResultCoverScore(previous)
            val introDowngraded = incoming.desc.isNullOrBlank() && !previous.desc.isNullOrBlank()
            return coverDowngraded || introDowngraded
        }

        private fun stableSearchCover(
            previous: BookSearchResult,
            incoming: BookSearchResult
        ): String {
            val previousCover = BookCoverUrl.clean(previous.cover)
            val incomingCover = BookCoverUrl.clean(incoming.cover)
            return when {
                BookCoverUrl.isLikelyImage(previousCover) -> previousCover
                BookCoverUrl.isLikelyImage(incomingCover) -> incomingCover
                BookCoverUrl.isUsable(previousCover) -> previousCover
                BookCoverUrl.isUsable(incomingCover) -> incomingCover
                else -> ""
            }
        }

        private fun stableSearchCoverCandidates(
            stableCover: String,
            previous: BookSearchResult,
            incoming: BookSearchResult
        ): List<String> {
            return (
                listOf(stableCover, previous.cover, incoming.cover) +
                    previous.coverCandidates.orEmpty() +
                    incoming.coverCandidates.orEmpty()
                )
                .map { cover -> BookCoverUrl.clean(cover) }
                .filter { cover -> BookCoverUrl.isUsable(cover) }
                .distinct()
        }

        private fun searchResultCoverScore(book: BookSearchResult): Int {
            val covers = listOf(book.cover) + book.coverCandidates.orEmpty()
            return when {
                covers.any { cover -> BookCoverUrl.isLikelyImage(cover) } -> 2
                covers.any { cover -> BookCoverUrl.isUsable(cover) } -> 1
                else -> 0
            }
        }

        private fun hasSearchResultCover(book: BookSearchResult): Boolean {
            return searchResultCoverScore(book) > 0
        }

        /** Stable identity of a search row (normalized title + author), shared with the list adapter. */
        internal fun searchResultKey(book: BookSearchResult): String = progressiveSearchResultKey(book)

        private fun progressiveSearchResultKey(book: BookSearchResult): String {
            val title = normalizeProgressiveSearchToken(book.title)
            val author = normalizeProgressiveSearchToken(book.author)
            return if (title.isNotBlank() || author.isNotBlank()) {
                "$title\n$author"
            } else {
                book.routeId.orEmpty()
            }
        }

        private fun normalizeProgressiveSearchToken(value: String?): String {
            return value.orEmpty()
                .lowercase()
                .replace('靈', '灵')
                .replace('書', '书')
                .replace('霧', '雾')
                .replace(Regex("""作者[:：]\s*"""), "")
                .replace(Regex("""[\s\p{Punct}，。！？、；：“”‘’（）【】《》〈〉]+"""), "")
                .trim()
        }
    }
}
