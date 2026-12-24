package com.ldp.reader.source

import android.util.Log
import com.ldp.reader.model.bean.BookChapterBean
import com.ldp.reader.model.bean.BookDetailBeanInOwn
import com.ldp.reader.model.bean.BookSearchResult
import com.ldp.reader.model.bean.CollBookBean
import com.ldp.reader.model.local.BookRepository
import com.ldp.reader.widget.page.TxtChapter
import java.util.concurrent.CopyOnWriteArraySet

data class SourceChapterHotReplaceEvent(
    val bookId: String?,
    val chapterIndex: Int,
    val chapterLink: String?,
    val chapterTitle: String?,
    val updatedText: String,
    val sourceHost: String?
)

data class BookCandidateSourceItem(
    val routeId: String,
    val sourceUrl: String,
    val sourceName: String,
    val bookUrl: String,
    val lastChapter: String,
    val isCurrentPrimary: Boolean
)

object BookContentProviderRouter {
    private const val TAG = "BookContentProvider"

    private val hotReplaceListeners = CopyOnWriteArraySet<(SourceChapterHotReplaceEvent) -> Unit>()
    private val backendProvider = BackendReaderContentProvider()
    private val sourceEngineProvider = SourceEngineReaderContentProvider(
        v9ChapterHotReplacedListener = ::dispatchChapterHotReplaced,
        enableV9ProgressivePrefixDisplay = false,
        v8MaintenanceLifecycleListener = SourceEngineMaintenanceService.lifecycleListener,
        strictSingleSourceLock = { true },
        catalogMarksPersister = { sourceBookKey, bookName, author, marks, catalogIdentity ->
            runCatching {
                BookRepository.getInstance().persistSourceIntegrityMarksAsync(
                    sourceBookKey = sourceBookKey,
                    bookName = bookName,
                    author = author,
                    marks = marks,
                    catalogIdentity = catalogIdentity
                )
            }
        }
    )

    fun addChapterHotReplaceListener(listener: (SourceChapterHotReplaceEvent) -> Unit) {
        hotReplaceListeners.add(listener)
    }

    fun removeChapterHotReplaceListener(listener: (SourceChapterHotReplaceEvent) -> Unit) {
        hotReplaceListeners.remove(listener)
    }

    private fun dispatchChapterHotReplaced(event: SourceChapterHotReplaceEvent) {
        hotReplaceListeners.forEach { listener ->
            listener(event)
        }
    }

    fun startLowPriorityV8Maintenance() {
        if (!SourceEngineSwitch.isEnabled()) return
        if (!ReaderFeatureSwitches.isSmartWrongChapterAnalysisEnabled()) return
        sourceEngineProvider.startLowPriorityV8Maintenance {
            BookRepository.getInstance().collBooksWithReconciledRoutes()
        }
    }

    fun stopLowPriorityV8Maintenance(reason: String) {
        sourceEngineProvider.stopLowPriorityV8Maintenance(reason)
    }

    fun restoreCachedV8MarksForBook(
        bookId: String?,
        collBookBean: CollBookBean,
        reason: String
    ): Int {
        if (!SourceEngineSwitch.isEnabled()) return 0
        if (!ReaderFeatureSwitches.isSmartWrongChapterAnalysisEnabled()) return 0
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return 0
        return sourceEngineProvider.restoreCachedV8MarksForBook(routeBookId, collBookBean, reason)
    }

    suspend fun searchHotWords(): List<String> {
        val provider = if (SourceEngineSwitch.isEnabled()) sourceEngineProvider else backendProvider
        logRoute("hotWords", provider, null)
        return provider.searchHotWords()
    }

    suspend fun searchKeyWords(query: String?): List<String> {
        val provider = if (SourceEngineSwitch.isEnabled()) sourceEngineProvider else backendProvider
        logRoute("keyWords", provider, query)
        return provider.searchKeyWords(query)
    }

    suspend fun searchBooks(query: String?): List<BookSearchResult> {
        val provider = if (SourceEngineSwitch.isEnabled()) sourceEngineProvider else backendProvider
        logRoute("search", provider, query)
        return provider.searchBooks(query)
    }

    suspend fun searchBooksProgressively(
        query: String?,
        onUpdate: suspend (List<BookSearchResult>) -> Unit
    ): List<BookSearchResult> {
        val provider = if (SourceEngineSwitch.isEnabled()) sourceEngineProvider else backendProvider
        logRoute("searchProgressive", provider, query)
        return provider.searchBooksProgressively(query, onUpdate)
    }

    suspend fun refreshSearchCovers(
        query: String?,
        books: List<BookSearchResult>
    ): List<BookSearchResult> {
        val provider = if (SourceEngineSwitch.isEnabled()) sourceEngineProvider else backendProvider
        logRoute("searchCoverRefresh", provider, query)
        return provider.refreshSearchCovers(query, books)
    }

    suspend fun getBookInfo(bookId: String?): BookDetailBeanInOwn {
        val routeBookId = routeBookIdFor(bookId)
        val provider = providerForBook(routeBookId)
        logRoute("detail", provider, routeBookId)
        return provider.getBookInfo(routeBookId).also { detail ->
            if (ReaderFeatureSwitches.isCleanIntroEnabled()) {
                detail.desc = SourceEngineMetadataCleaner.cleanIntro(detail.desc)
            }
        }
    }

    suspend fun getBookFolder(
        bookId: String?,
        collBookBean: CollBookBean,
        triggerV8ForReading: Boolean = false,
        priority: SourceRequestPriority = SourceRequestPriority.FOREGROUND
    ): List<BookChapterBean> {
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        val provider = providerForBook(routeBookId)
        logRoute("catalog", provider, routeBookId)
        if (provider === sourceEngineProvider) {
            return sourceEngineProvider.getBookFolder(
                routeBookId,
                collBookBean,
                triggerV8ForReading = triggerV8ForReading && ReaderFeatureSwitches.isSmartWrongChapterAnalysisEnabled(),
                priority = priority
            )
        }
        return provider.getBookFolder(routeBookId, collBookBean)
    }

    suspend fun getReadingBootstrapChapters(
        bookId: String?,
        collBookBean: CollBookBean,
        limit: Int
    ): List<BookChapterBean> {
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return emptyList()
        logRoute("catalogBootstrap", sourceEngineProvider, routeBookId)
        return sourceEngineProvider.getReadingBootstrapChapters(routeBookId, collBookBean, limit)
    }

    fun getCachedReadingCatalog(
        bookId: String?,
        collBookBean: CollBookBean
    ): List<BookChapterBean> {
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return emptyList()
        logRoute("catalogSessionCache", sourceEngineProvider, routeBookId)
        return sourceEngineProvider.getCachedReadingCatalog(routeBookId, collBookBean)
    }

    suspend fun prepareBookContentTier(
        bookId: String?,
        collBookBean: CollBookBean? = null,
        persist: Boolean = false,
        triggerV8: Boolean = false,
        requestPriority: SourceRequestPriority = SourceRequestPriority.FOREGROUND,
        mode: SourceContentTierMode = SourceContentTierMode.FULL,
        currentChapterIndex: Int = -1
    ): Boolean {
        return prepareBookContentTierResult(
            bookId,
            collBookBean,
            persist,
            triggerV8,
            requestPriority,
            mode,
            currentChapterIndex
        ).isReady
    }

    suspend fun prepareBookContentTierResult(
        bookId: String?,
        collBookBean: CollBookBean? = null,
        persist: Boolean = false,
        triggerV8: Boolean = false,
        requestPriority: SourceRequestPriority = SourceRequestPriority.FOREGROUND,
        mode: SourceContentTierMode = SourceContentTierMode.FULL,
        currentChapterIndex: Int = -1
    ): SourceContentTierPrepareResult {
        val routeBookId = if (collBookBean == null) {
            routeBookIdFor(bookId)
        } else {
            routeBookIdFor(bookId, collBookBean)
        }
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return SourceContentTierPrepareResult.READY
        logRoute("contentTier", sourceEngineProvider, routeBookId)
        return sourceEngineProvider.prepareBookContentTierResult(
            bookId = routeBookId,
            collBookBean = collBookBean,
            persist = persist,
            triggerV8 = triggerV8 && ReaderFeatureSwitches.isSmartWrongChapterAnalysisEnabled(),
            requestPriority = requestPriority,
            mode = mode,
            currentChapterIndex = currentChapterIndex
        )
    }

    fun updateReadingChapterFocus(
        bookId: String?,
        collBookBean: CollBookBean?,
        chapterIndex: Int
    ) {
        if (!SourceEngineSwitch.isEnabled()) return
        if (!ReaderFeatureSwitches.isSmartWrongChapterAnalysisEnabled()) return
        if (collBookBean == null && bookId.isNullOrBlank()) return
        val routeBookId = if (collBookBean == null) {
            routeBookIdFor(bookId)
        } else {
            routeBookIdFor(bookId, collBookBean)
        }
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return
        sourceEngineProvider.updateReadingChapterFocus(routeBookId, collBookBean, chapterIndex)
    }

    fun clearActiveReadingBookFocus(
        bookId: String?,
        collBookBean: CollBookBean?
    ) {
        if (!SourceEngineSwitch.isEnabled()) return
        if (collBookBean == null && bookId.isNullOrBlank()) return
        val routeBookId = if (collBookBean == null) {
            routeBookIdFor(bookId)
        } else {
            routeBookIdFor(bookId, collBookBean)
        }
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return
        sourceEngineProvider.clearActiveReadingBookFocus(routeBookId, collBookBean)
    }

    fun notifyLocalChapterCached(
        bookId: String?,
        collBookBean: CollBookBean?,
        chapterLink: String? = null
    ) {
        if (!SourceEngineSwitch.isEnabled()) return
        if (!ReaderFeatureSwitches.isSmartWrongChapterAnalysisEnabled()) return
        if (collBookBean == null && bookId.isNullOrBlank()) return
        val routeBookId = if (collBookBean == null) {
            routeBookIdFor(bookId)
        } else {
            routeBookIdFor(bookId, collBookBean)
        }
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return
        sourceEngineProvider.notifyLocalChapterCached(routeBookId, collBookBean, chapterLink)
    }

    fun isPersistedContentTierFillPending(
        bookId: String?,
        collBookBean: CollBookBean
    ): Boolean {
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return false
        return sourceEngineProvider.isPersistedTierFillPending(collBookBean)
    }

    fun hasActiveV8ValidationForBook(
        bookId: String?,
        collBookBean: CollBookBean
    ): Boolean {
        if (!SourceEngineSwitch.isEnabled()) return false
        if (!ReaderFeatureSwitches.isSmartWrongChapterAnalysisEnabled()) return false
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return false
        return sourceEngineProvider.hasActiveV8ValidationForBook(routeBookId, collBookBean)
    }

    fun fullCatalogV8ProgressForBook(
        bookId: String?,
        collBookBean: CollBookBean
    ): SourceEngineV8ScanProgress? {
        if (!SourceEngineSwitch.isEnabled()) return null
        if (!ReaderFeatureSwitches.isSmartWrongChapterAnalysisEnabled()) return null
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return null
        return sourceEngineProvider.fullCatalogV8ProgressForBook(routeBookId, collBookBean)
    }

    fun cancelV8ValidationForBook(
        bookId: String?,
        collBookBean: CollBookBean,
        reason: String
    ): Int {
        if (!SourceEngineSwitch.isEnabled()) return 0
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return 0
        return sourceEngineProvider.cancelV8ValidationForBook(routeBookId, collBookBean, reason)
    }

    suspend fun listCandidateBookSources(
        bookId: String?,
        collBookBean: CollBookBean
    ): List<BookCandidateSourceItem> {
        if (!SourceEngineSwitch.isEnabled()) return emptyList()
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return emptyList()
        return sourceEngineProvider.listCandidateBookSources(routeBookId, collBookBean)
    }

    suspend fun fetchSingleChapterFromSelectedSource(
        bookId: String?,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        targetBookRouteId: String
    ): String {
        val routeBookId = routeBookIdFor(bookId, sourceBook)
        require(SourceEngineBookRoute.isBookId(routeBookId) || SourceEngineBookRoute.isChapterId(bookChapter.link)) {
            "Not a source-engine chapter."
        }
        return sourceEngineProvider.fetchSingleChapterFromSelectedSource(
            bookId = routeBookId,
            sourceBook = sourceBook,
            bookChapter = bookChapter,
            targetBookRouteId = targetBookRouteId
        )
    }

    suspend fun remarkCachedChaptersOffline(
        bookId: String?,
        collBookBean: CollBookBean,
        reason: String = "manual-local-remark"
    ): Boolean {
        if (!SourceEngineSwitch.isEnabled()) return false
        if (!ReaderFeatureSwitches.isSmartWrongChapterAnalysisEnabled()) return false
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        if (!SourceEngineBookRoute.isBookId(routeBookId)) return false
        return sourceEngineProvider.remarkCachedChaptersOffline(routeBookId, collBookBean, reason)
    }

    fun enforcePerBookCacheQuota(
        bookId: String?,
        collBookBean: CollBookBean,
        activeChapters: List<BookChapterBean>
    ): Int {
        if (!SourceEngineSwitch.isEnabled()) return 0
        val routeBookId = routeBookIdFor(bookId, collBookBean)
        return sourceEngineProvider.enforcePerBookCacheQuota(routeBookId, collBookBean, activeChapters)
    }

    suspend fun getBookContent(
        bookId: String?,
        sourceBook: CollBookBean,
        bookChapter: TxtChapter,
        sourceIndex: Int
    ): String {
        val provider = if (SourceEngineBookRoute.isChapterId(bookChapter.link)) {
            sourceEngineProvider
        } else {
            backendProvider
        }
        logRoute("content", provider, bookChapter.link)
        val content = provider.getBookContent(bookId, sourceBook, bookChapter, sourceIndex)
        return if (ReaderFeatureSwitches.isCleanContentEnabled()) {
            SourceEngineMetadataCleaner.cleanContent(content)
        } else {
            content
        }
    }

    private fun providerForBook(bookId: String?): ReaderContentProvider {
        return if (SourceEngineBookRoute.isBookId(bookId)) sourceEngineProvider else backendProvider
    }

    private fun routeBookIdFor(bookId: String?, collBookBean: CollBookBean): String? {
        if (SourceEngineBookRoute.isBookId(bookId)) {
            return bookId
        }
        val currentRoute = collBookBean.bookIdInBiquge
        if (SourceEngineBookRoute.isBookId(currentRoute)) {
            val attachedChapters = collBookBean.getBookChapters()
            val reconciled = if (!attachedChapters.isNullOrEmpty()) {
                SourceEngineBookRoute.reconcileRouteIdWithChapterLinks(
                    currentRouteId = currentRoute,
                    chapterLinks = attachedChapters.map { it.link },
                    fallbackName = collBookBean.title.orEmpty(),
                    fallbackAuthor = collBookBean.author.orEmpty(),
                    fallbackCover = collBookBean.cover.orEmpty(),
                    fallbackIntro = collBookBean.shortIntro.orEmpty(),
                    fallbackLastChapter = collBookBean.lastChapter.orEmpty()
                )
            } else {
                val shelfId = collBookBean.get_id()?.takeIf(SourceEngineBookRoute::isShelfBookId)
                    ?: bookId?.takeIf(SourceEngineBookRoute::isShelfBookId)
                if (shelfId != null) {
                    runCatching {
                        BookRepository.getInstance().getReconciledRouteBookId(shelfId, currentRoute)
                    }.getOrNull() ?: currentRoute
                } else {
                    currentRoute
                }
            }
            if (!reconciled.isNullOrBlank() && reconciled != currentRoute) {
                collBookBean.bookIdInBiquge = reconciled
            }
            return reconciled
        }
        return bookId ?: collBookBean.get_id()
    }

    private fun routeBookIdFor(bookId: String?): String? {
        return when {
            SourceEngineBookRoute.isBookId(bookId) -> bookId
            SourceEngineBookRoute.isShelfBookId(bookId) -> {
                BookRepository.getInstance().getCollBook(bookId)?.bookIdInBiquge ?: bookId
            }
            else -> bookId
        }
    }

    private fun logRoute(operation: String, provider: ReaderContentProvider, key: String?) {
        Log.i(TAG, "operation=$operation provider=${provider.providerName} sourceEngineEnabled=${SourceEngineSwitch.isEnabled()} key=$key")
    }
}
