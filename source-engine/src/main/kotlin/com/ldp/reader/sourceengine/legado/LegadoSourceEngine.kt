package com.ldp.reader.sourceengine.legado

import com.ldp.reader.sourceengine.EngineFailure
import com.ldp.reader.sourceengine.EngineResult
import com.ldp.reader.sourceengine.catalog.ChapterListFusion
import com.ldp.reader.sourceengine.content.BookContentFingerprint
import com.ldp.reader.sourceengine.content.ContentCleaner
import com.ldp.reader.sourceengine.legado.dom.DomPageFeaturizer
import com.ldp.reader.sourceengine.legado.dom.DomTranscoderExtractor
import com.ldp.reader.sourceengine.legado.dom.NeuralDomChapterExtraction
import com.ldp.reader.sourceengine.legado.dom.NeuralDomTocExtraction
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.CanonicalChapterList
import com.ldp.reader.sourceengine.model.CleanContent
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceBookDetail
import com.ldp.reader.sourceengine.model.SourceChapter
import com.ldp.reader.sourceengine.model.SourceSearchAttempt
import com.ldp.reader.sourceengine.model.SourceSearchReport
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CancellationException

internal fun interface LegadoSourceEngineWorkProbe {
    fun onChapterNodeVisit(index: Int)
}

data class LearnedSiteDomRules(
    val domain: String,
    val learnedBodySelector: String? = null,
    val learnedTocSelector: String? = null,
    val differentialVerified: Boolean = false,
    val sharedBoilerplateLines: Set<String> = emptySet()
)

internal data class SiteRuleMemoryEntry(
    val domain: String,
    val learnedBodySelector: String? = null,
    val learnedTocSelector: String? = null,
    val differentialVerified: Boolean = false,
    val sharedBoilerplateLines: Set<String> = emptySet(),
    val sampleChapterUrl: String? = null,
    val candidateLineSnapshots: Map<String, List<String>> = emptyMap(),
    val candidateNoiseSnapshots: Map<String, Float> = emptyMap()
) {
    fun toPublic(): LearnedSiteDomRules = LearnedSiteDomRules(
        domain = domain,
        learnedBodySelector = learnedBodySelector,
        learnedTocSelector = learnedTocSelector,
        differentialVerified = differentialVerified,
        sharedBoilerplateLines = sharedBoilerplateLines
    )
}

/**
 * Thread-safe 256-domain LRU memory for learned & two-chapter differentially verified DOM selectors.
 */
internal class AdaptiveSiteRuleMemory(private val maxDomains: Int = 256) {
    private val lru = Collections.synchronizedMap(
        object : LinkedHashMap<String, SiteRuleMemoryEntry>(maxDomains, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SiteRuleMemoryEntry>?): Boolean {
                return size > maxDomains
            }
        }
    )

    fun get(domain: String): SiteRuleMemoryEntry? = if (domain.isBlank()) null else lru[domain]

    fun recordTocSelector(domain: String, tocSelector: String) {
        if (domain.isBlank() || tocSelector.isBlank()) return
        synchronized(lru) {
            val prev = lru[domain] ?: SiteRuleMemoryEntry(domain = domain)
            lru[domain] = prev.copy(learnedTocSelector = tocSelector)
        }
    }

    fun recordFirstChapterSnapshot(
        domain: String,
        chapterUrl: String,
        learnedBodySelector: String?,
        lineSnapshots: Map<String, List<String>>,
        noiseSnapshots: Map<String, Float>
    ) {
        if (domain.isBlank()) return
        synchronized(lru) {
            val prev = lru[domain] ?: SiteRuleMemoryEntry(domain = domain)
            lru[domain] = prev.copy(
                learnedBodySelector = learnedBodySelector ?: prev.learnedBodySelector,
                sampleChapterUrl = prev.sampleChapterUrl ?: chapterUrl,
                candidateLineSnapshots = if (prev.candidateLineSnapshots.isEmpty()) lineSnapshots else prev.candidateLineSnapshots,
                candidateNoiseSnapshots = if (prev.candidateNoiseSnapshots.isEmpty()) noiseSnapshots else prev.candidateNoiseSnapshots
            )
        }
    }

    fun lockDifferentialVerifiedBodySelector(
        domain: String,
        verifiedSelector: String,
        sharedBoilerplateLines: Set<String>
    ) {
        if (domain.isBlank() || verifiedSelector.isBlank()) return
        synchronized(lru) {
            val prev = lru[domain] ?: SiteRuleMemoryEntry(domain = domain)
            lru[domain] = prev.copy(
                learnedBodySelector = verifiedSelector,
                differentialVerified = true,
                sharedBoilerplateLines = sharedBoilerplateLines
            )
        }
    }

    fun updateLearnedBodySelector(domain: String, selector: String) {
        if (domain.isBlank() || selector.isBlank()) return
        synchronized(lru) {
            val prev = lru[domain] ?: SiteRuleMemoryEntry(domain = domain)
            lru[domain] = prev.copy(learnedBodySelector = selector)
        }
    }
}

class LegadoSourceEngine(
    private val fetcher: HttpFetcher = JdkHttpFetcher(),
    private val urlBuilder: LegadoUrlBuilder = LegadoUrlBuilder(),
    private val evaluator: LegadoRuleEvaluator = LegadoRuleEvaluator(urlBuilder),
    private val chapterListFusion: ChapterListFusion = ChapterListFusion(),
    private val contentCleaner: ContentCleaner = ContentCleaner(),
    private val domTranscoder: DomTranscoderExtractor? = null
) {
    private var workProbe: LegadoSourceEngineWorkProbe? = null
    private val adaptiveRuleMemory = AdaptiveSiteRuleMemory(MAX_ADAPTIVE_SITE_MEMORY_DOMAINS)
    private val fastQualityCleaner = ContentCleaner(neuralProofreader = null)

    internal constructor(
        fetcher: HttpFetcher,
        workProbe: LegadoSourceEngineWorkProbe
    ) : this(fetcher = fetcher) {
        this.workProbe = workProbe
    }

    fun getLearnedSiteRules(domainOrUrl: String): LearnedSiteDomRules? {
        val key = extractDomainKey(domainOrUrl).ifBlank { domainOrUrl.trim().lowercase(Locale.ROOT).removePrefix("www.") }
        return adaptiveRuleMemory.get(key)?.toPublic()
    }

    fun search(
        sources: List<BookSource>,
        keyword: String,
        maxSources: Int = 12,
        page: Int = 1,
        maxResultsPerSource: Int = Int.MAX_VALUE
    ): EngineResult<SourceSearchReport> {
        if (keyword.isBlank()) {
            return EngineResult.Failure(EngineFailure.ContractViolation("keyword is required."))
        }
        val books = ArrayList<SourceBook>()
        val attempts = ArrayList<SourceSearchAttempt>()
        sources.asSequence()
            .filter { it.enabled }
            .filter { !it.searchUrl.isNullOrBlank() }
            .filter { it.ruleSearch.rules.containsKey("bookList") || domTranscoder != null }
            .take(maxSources)
            .forEach { source ->
                runCatching {
                    val request = urlBuilder.buildRequest(source, source.searchUrl.orEmpty(), keyword, page)
                    val response = fetcher.fetch(request)
                    val context = evaluator.parseBody(response.body, response.finalUrl)
                    val ruleBookList = source.ruleSearch.rules["bookList"]
                    val nodes = if (!ruleBookList.isNullOrBlank()) evaluator.list(ruleBookList, context) else emptyList()
                    var sourceBooks = nodes.asSequence()
                        .mapNotNull { node -> parseSearchBook(source, node) }
                        .take(maxResultsPerSource.coerceAtLeast(0))
                        .toList()

                    // 1. 302 Direct-Jump to Book Detail/TOC Page recovery
                    if (sourceBooks.isEmpty() && context.document != null) {
                        val redirected = normalizePaginationUrl(response.finalUrl) != normalizePaginationUrl(request.url)
                        val directBook = extractDirectLandedBookIfMatched(
                            source = source,
                            context = context,
                            doc = context.document,
                            finalUrl = response.finalUrl,
                            keyword = keyword,
                            redirected = redirected
                        )
                        if (directBook != null && maxResultsPerSource > 0) {
                            sourceBooks = listOf(directBook)
                        }
                    }

                    // 2. Zero-Rule Neural Search List fallback when `ruleSearch` is broken or empty
                    val transcoder = domTranscoder
                    if (sourceBooks.isEmpty() && transcoder != null && context.document != null && maxResultsPerSource > 0) {
                        val neuralSearch = runCatching {
                            transcoder.extractSearchBooksFromHtml(response.body, response.finalUrl)
                        }.getOrNull()
                        if (neuralSearch != null && neuralSearch.books.isNotEmpty()) {
                            sourceBooks = neuralSearch.books.asSequence()
                                .map { item ->
                                    SourceBook(
                                        source = source,
                                        name = item.name,
                                        author = item.author,
                                        bookUrl = evaluator.resolveUrl(response.finalUrl, item.bookUrl),
                                        coverUrl = "",
                                        intro = "",
                                        kind = "",
                                        lastChapter = item.lastChapter
                                    )
                                }
                                .take(maxResultsPerSource)
                                .toList()
                        }
                    }

                    books.addAll(sourceBooks)
                    attempts.add(SourceSearchAttempt(source.sourceName, true, sourceBooks.size, request.url))
                }.onFailure { error ->
                    attempts.add(
                        SourceSearchAttempt(
                            source.sourceName,
                            false,
                            0,
                            error.message ?: error.javaClass.simpleName
                        )
                    )
                }
            }
        return EngineResult.Success(SourceSearchReport(books, attempts))
    }

    fun getBookDetail(book: SourceBook): EngineResult<SourceBookDetail> {
        return runCatching {
            val response = fetcher.fetch(HttpRequest(book.bookUrl, headers = book.source.headers))
            val context = evaluator.parseBody(response.body, response.finalUrl)
            context.variables.putIfAbsent("url", book.bookUrl)
            context.variables.putIfAbsent("bookUrl", book.bookUrl)
            val rootNode = rootNode(context)
            val initRule = book.source.ruleBookInfo.rules["init"].orEmpty()
            val detailNode = if (initRule.trimStart().startsWith("@put:")) {
                evaluator.string(initRule, rootNode)
                rootNode
            } else {
                initRule.takeIf { it.isNotBlank() }
                    ?.let { evaluator.list(it, context).firstOrNull() }
                    ?: rootNode
            }
            detailNode.variables.putIfAbsent("url", book.bookUrl)
            detailNode.variables.putIfAbsent("bookUrl", book.bookUrl)

            val doc = context.document
            val rawOgReadUrl = doc?.let { readOgMeta(it, "og:novel:read_url") }.orEmpty()
            val safeOgReadUrl = sanitizeSameSiteTocMetaUrl(response.finalUrl, rawOgReadUrl)
            val rawRuleTocUrl = evaluator.string(book.source.ruleBookInfo.rules["tocUrl"], detailNode)
            val quickChCount = doc?.select("a[href]")?.take(120)?.count {
                DomPageFeaturizer.CHAPTER_TITLE_RE.containsMatchIn(it.text().trim())
            } ?: 0

            var resolvedTocUrl = if (rawRuleTocUrl.isNotBlank()) {
                evaluator.resolveUrl(response.finalUrl, rawRuleTocUrl)
            } else if (quickChCount >= 20) {
                response.finalUrl
            } else {
                safeOgReadUrl.ifBlank { response.finalUrl.ifBlank { book.bookUrl } }
            }

            // Detail -> Full TOC Two-Hop discovery with Top-K candidate backup (`VAR_DOM_ALT_TOC_URLS`)
            val transcoder = domTranscoder
            if (rawRuleTocUrl.isBlank() && quickChCount < 20 && doc != null) {
                val backupCandidates = LinkedHashSet<String>()
                if (transcoder != null) {
                    val domProbe = runCatching {
                        transcoder.extractTocChaptersFromHtml(response.body, response.finalUrl)
                    }.getOrNull()
                    if (domProbe != null) {
                        backupCandidates.addAll(extractResolvedHopCandidates(domProbe, response.finalUrl))
                    }
                }
                if (safeOgReadUrl.isNotBlank()) {
                    backupCandidates.add(safeOgReadUrl)
                }
                if (isHttpUrl(response.finalUrl)) {
                    backupCandidates.add(response.finalUrl)
                }
                if (backupCandidates.isNotEmpty()) {
                    resolvedTocUrl = backupCandidates.first()
                    val alts = backupCandidates.drop(1).take(2)
                    if (alts.isNotEmpty()) {
                        detailNode.variables[VAR_DOM_ALT_TOC_URLS] = alts.joinToString("\n")
                    }
                }
            }

            val name = evaluator.string(book.source.ruleBookInfo.rules["name"], detailNode)
                .ifBlank { doc?.let { readOgMeta(it, "og:novel:book_name") }.orEmpty() }
                .ifBlank { book.name }
            val author = evaluator.string(book.source.ruleBookInfo.rules["author"], detailNode)
                .ifBlank { doc?.let { readOgMeta(it, "og:novel:author") }.orEmpty() }
                .ifBlank { book.author }
            val coverUrl = evaluator.string(book.source.ruleBookInfo.rules["coverUrl"], detailNode)
                .ifBlank { doc?.let { readOgMeta(it, "og:novel:image").ifBlank { readOgMeta(it, "og:image") } }.orEmpty() }
                .let { evaluator.resolveUrl(response.finalUrl, it) }
            val intro = evaluator.string(book.source.ruleBookInfo.rules["intro"], detailNode)
                .ifBlank { doc?.let { readOgMeta(it, "og:description") }.orEmpty() }
                .ifBlank { book.intro }
            val kind = evaluator.string(book.source.ruleBookInfo.rules["kind"], detailNode)
                .ifBlank { doc?.let { readOgMeta(it, "og:novel:category") }.orEmpty() }
                .ifBlank { book.kind }
            val lastChapter = evaluator.string(book.source.ruleBookInfo.rules["lastChapter"], detailNode)
                .ifBlank { doc?.let { readOgMeta(it, "og:novel:latest_chapter_name") }.orEmpty() }
                .ifBlank { book.lastChapter }
            applyBookInfoPutRules(book.source, detailNode)
            SourceBookDetail(
                book = book,
                name = name,
                author = author,
                coverUrl = coverUrl,
                intro = intro,
                kind = kind,
                lastChapter = lastChapter,
                tocUrl = resolvedTocUrl,
                runtimeVariables = detailNode.variables.toMap()
            )
        }.fold(
            onSuccess = { EngineResult.Success(it) },
            onFailure = { EngineResult.Failure(EngineFailure.NetworkError(it.message ?: "getBookDetail failed.")) }
        )
    }

    fun getChapterList(detail: SourceBookDetail): EngineResult<List<SourceChapter>> =
        getChapterList(detail, DEFAULT_MAX_TOC_PAGES)

    fun getChapterList(
        detail: SourceBookDetail,
        maxTocPages: Int
    ): EngineResult<List<SourceChapter>> {
        val pageLimit = maxTocPages.coerceAtLeast(1)
        return runCatching {
            val chapters = ArrayList<SourceChapter>()
            val seenChapterUrls = HashSet<String>()
            val visited = LinkedHashSet<String>()
            val queued = LinkedHashSet<String>()
            val pendingUrls = ArrayDeque<String>()
            val initialUrl = detail.tocUrl.trim()
            if (initialUrl.isNotBlank()) {
                pendingUrls.addLast(initialUrl)
                queued.add(initialUrl)
            }

            // Preload secondary `viewAllTocCandidates` if `getBookDetail` already hopped to Probe #1
            val fallbackHopQueue = ArrayDeque<String>()
            detail.runtimeVariables[VAR_DOM_ALT_TOC_URLS]
                .orEmpty()
                .lineSequence()
                .map { it.trim() }
                .filter { isHttpUrl(it) && it != initialUrl }
                .forEach { fallbackHopQueue.addLast(it) }
            var detailHopProbesUsed = if (fallbackHopQueue.isNotEmpty()) 1 else 0

            val nextRule = detail.book.source.ruleToc.rules["nextTocUrl"]
            var visitedNodeCount = 0
            var pageIndex = 0
            var consecutiveZeroNewPages = 0

            while (pendingUrls.isNotEmpty() && visited.size < pageLimit) {
                val currentUrl = pendingUrls.removeFirst()
                queued.remove(currentUrl)
                if (!visited.add(currentUrl)) continue
                val response = try {
                    val request = urlBuilder.buildConfiguredRequest(detail.book.source, currentUrl)
                    fetcher.fetch(request)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    if (pageIndex == 0 && fallbackHopQueue.isEmpty()) throw error
                    if (fallbackHopQueue.isNotEmpty() && detailHopProbesUsed < MAX_TWO_HOP_PROBES) {
                        val altHop = fallbackHopQueue.removeFirst()
                        if (altHop !in visited && altHop !in queued) {
                            detailHopProbesUsed += 1
                            pendingUrls.addFirst(altHop)
                            queued.add(altHop)
                            continue
                        }
                    }
                    break
                }
                val resolvedPageUrl = response.finalUrl.trim()
                if (resolvedPageUrl.isNotBlank()) {
                    visited.add(resolvedPageUrl)
                }
                val context = evaluator.parseBody(response.body, response.finalUrl)
                context.variables.putAll(detail.runtimeVariables)
                context.variables.putIfAbsent("url", detail.book.bookUrl)
                context.variables.putIfAbsent("bookUrl", detail.book.bookUrl)
                context.variables.putIfAbsent("tocUrl", detail.tocUrl)
                val chapterListRule = detail.book.source.ruleToc.rules["chapterList"]
                val chapterNameRule = detail.book.source.ruleToc.rules["chapterName"]
                val chapterUrlRule = detail.book.source.ruleToc.rules["chapterUrl"]
                val chapterCountBeforePage = chapters.size

                data class RawTocEntry(val name: String, val resolvedUrl: String, val vars: Map<String, String>)
                val rawPageEntries = ArrayList<RawTocEntry>()
                evaluator.list(chapterListRule, context).forEach { node ->
                    workProbe?.onChapterNodeVisit(visitedNodeCount++)
                    if (Thread.currentThread().isInterrupted) {
                        throw CancellationException("chapter list parsing cancelled")
                    }
                    val name = evaluator.string(chapterNameRule, node)
                    val url = evaluator.string(chapterUrlRule, node)
                    if (name.isNotBlank() && url.isNotBlank()) {
                        val resolvedChapterUrl = evaluator.resolveUrl(response.finalUrl, url)
                        if (resolvedChapterUrl.isNotBlank()) {
                            rawPageEntries.add(RawTocEntry(name, resolvedChapterUrl, node.variables.toMap()))
                        }
                    }
                }
                val startOffset = findDuplicatedTopDecoyPrefixEnd(rawPageEntries.map { it.resolvedUrl })
                for (idx in startOffset until rawPageEntries.size) {
                    val entry = rawPageEntries[idx]
                    if (seenChapterUrls.add(entry.resolvedUrl)) {
                        chapters.add(
                            SourceChapter(
                                source = detail.book.source,
                                book = detail.book,
                                index = chapters.size,
                                name = entry.name,
                                chapterUrl = entry.resolvedUrl,
                                runtimeVariables = entry.vars
                            )
                        )
                    }
                }

                val transcoderForToc = domTranscoder
                var domTocExtraction: NeuralDomTocExtraction? = null
                fun ensureDomToc(): NeuralDomTocExtraction? {
                    if (transcoderForToc == null || context.document == null) return null
                    if (domTocExtraction == null) {
                        domTocExtraction = runCatching {
                            transcoderForToc.extractTocChaptersFromHtml(response.body, response.finalUrl)
                        }.getOrNull()
                    }
                    return domTocExtraction
                }

                if (chapters.size == chapterCountBeforePage && transcoderForToc != null && context.document != null) {
                    val domToc = ensureDomToc()
                    domToc?.chapters?.forEach { link ->
                        val resolvedChapterUrl = evaluator.resolveUrl(response.finalUrl, link.url)
                        if (link.title.isNotBlank() && resolvedChapterUrl.isNotBlank() && seenChapterUrls.add(resolvedChapterUrl)) {
                            chapters.add(
                                SourceChapter(
                                    source = detail.book.source,
                                    book = detail.book,
                                    index = chapters.size,
                                    name = link.title,
                                    chapterUrl = resolvedChapterUrl,
                                    runtimeVariables = context.variables.toMap()
                                )
                            )
                        }
                    }
                    if (domToc != null && domToc.verified && domToc.chapters.size >= 12 && domToc.mainContainerSelector.isNotBlank()) {
                        adaptiveRuleMemory.recordTocSelector(extractDomainKey(response.finalUrl), domToc.mainContainerSelector)
                    }
                }

                // Two-Hop Detail -> Full TOC Self-Adaptive Probing (Allows up to 2 Probes over `viewAllTocCandidates`!):
                //  - Probe #1: When landing on a `< 18`-chapter detail preview page, enqueue Top-1 `viewAllTocCandidates[0]`
                //    and stash Top-2 `viewAllTocCandidates[1]` in `fallbackHopQueue`.
                //  - Probe #2: If Probe #1 landed on a non-TOC page (e.g. mis-clicked "开始阅读" -> Chapter 1 prose with `< 10` chapters),
                //    automatically discard Probe #1's bogus links and probe `viewAllTocCandidates[1]`!
                if (transcoderForToc != null && context.document != null) {
                    if (pageIndex == 0 && detailHopProbesUsed == 0 && chapters.size < 18) {
                        val domToc = ensureDomToc()
                        val hopCands = if (domToc != null) {
                            extractResolvedHopCandidates(domToc, response.finalUrl)
                                .filter { it !in visited && it !in queued }
                        } else {
                            emptyList()
                        }
                        if (hopCands.isNotEmpty()) {
                            detailHopProbesUsed = 1
                            val firstHop = hopCands.first()
                            hopCands.drop(1).take(MAX_TWO_HOP_PROBES - 1).forEach { fallbackHopQueue.addLast(it) }
                            chapters.clear()
                            seenChapterUrls.clear()
                            pendingUrls.addFirst(firstHop)
                            queued.add(firstHop)
                            continue
                        }
                    } else if (detailHopProbesUsed in 1 until MAX_TWO_HOP_PROBES && chapters.size < 10 && fallbackHopQueue.isNotEmpty()) {
                        var nextProbeUrl: String? = null
                        while (fallbackHopQueue.isNotEmpty()) {
                            val cand = fallbackHopQueue.removeFirst()
                            if (cand !in visited && cand !in queued) {
                                nextProbeUrl = cand
                                break
                            }
                        }
                        if (nextProbeUrl != null) {
                            detailHopProbesUsed += 1
                            chapters.clear()
                            seenChapterUrls.clear()
                            pendingUrls.addFirst(nextProbeUrl)
                            queued.add(nextProbeUrl)
                            continue
                        }
                    }
                }

                val addedOnThisPage = chapters.size - chapterCountBeforePage
                consecutiveZeroNewPages = if (addedOnThisPage == 0) consecutiveZeroNewPages + 1 else 0
                pageIndex += 1
                if (consecutiveZeroNewPages >= 2) break

                var enqueuedNext = 0
                if (visited.size < pageLimit && !isScriptPaginationRule(nextRule) && !nextRule.isNullOrBlank()) {
                    evaluator.string(nextRule, rootNode(context))
                        .lineSequence()
                        .map { it.trim() }
                        .filter { raw ->
                            raw.isNotBlank() &&
                                raw != "#" &&
                                !raw.startsWith("javascript:", ignoreCase = true)
                        }
                        .map { raw -> evaluator.resolveUrl(response.finalUrl, raw).trim() }
                        .filter { resolved ->
                            isHttpUrl(resolved) &&
                                resolved !in visited &&
                                resolved !in queued
                        }
                        .forEach { nextUrl ->
                            pendingUrls.addLast(nextUrl)
                            queued.add(nextUrl)
                            enqueuedNext += 1
                        }
                }

                // Zero-rule Multi-Page TOC Pagination fallback (`<select><option>` + `TOC_NEXT_PAGE`)
                if (enqueuedNext == 0 && visited.size < pageLimit && nextRule.isNullOrBlank() &&
                    transcoderForToc != null && context.document != null && pendingUrls.isEmpty()
                ) {
                    val domToc = ensureDomToc()
                    if (domToc != null) {
                        val candidates = ArrayList<String>(domToc.selectPaginationUrls.size + 1)
                        candidates.addAll(domToc.selectPaginationUrls)
                        domToc.nextTocPageUrl?.let { candidates.add(it) }
                        candidates.asSequence()
                            .map { evaluator.resolveUrl(response.finalUrl, it).trim() }
                            .filter { resolved ->
                                isHttpUrl(resolved) &&
                                    resolved !in visited &&
                                    resolved !in queued
                            }
                            .forEach { nextUrl ->
                                pendingUrls.addLast(nextUrl)
                                queued.add(nextUrl)
                            }
                    }
                }
            }
            for (i in 0 until chapters.lastIndex) {
                chapters[i] = chapters[i].copy(index = i, nextChapterUrl = chapters[i + 1].chapterUrl)
            }
            if (chapters.isNotEmpty()) {
                chapters[chapters.lastIndex] = chapters[chapters.lastIndex].copy(index = chapters.lastIndex, nextChapterUrl = "")
            }
            chapters
        }.fold(
            onSuccess = { EngineResult.Success(it) },
            onFailure = { error ->
                if (error is CancellationException) throw error
                EngineResult.Failure(EngineFailure.NetworkError(error.message ?: "getChapterList failed."))
            }
        )
    }

    fun getCanonicalChapterList(detail: SourceBookDetail): EngineResult<CanonicalChapterList> =
        getCanonicalChapterList(detail, DEFAULT_MAX_TOC_PAGES)

    fun getCanonicalChapterList(
        detail: SourceBookDetail,
        maxTocPages: Int
    ): EngineResult<CanonicalChapterList> {
        return when (val chapters = getChapterList(detail, maxTocPages)) {
            is EngineResult.Success -> EngineResult.Success(chapterListFusion.fuse(listOf(chapters.value)))
            is EngineResult.Failure -> chapters
        }
    }

    private fun isScriptPaginationRule(rule: String?): Boolean {
        if (rule.isNullOrBlank()) return false
        return rule.contains("@js:", ignoreCase = true) ||
            rule.contains("<js>", ignoreCase = true)
    }

    fun getContent(
        chapter: SourceChapter,
        expectedChapterTitle: String = chapter.name
    ): EngineResult<String> {
        return when (val content = getCleanContent(chapter, expectedChapterTitle = expectedChapterTitle)) {
            is EngineResult.Success -> EngineResult.Success(content.value.cleanedContent)
            is EngineResult.Failure -> content
        }
    }

    fun getRawContent(chapter: SourceChapter): EngineResult<String> {
        return runCatching {
            applyReplaceRegex(loadRawContent(chapter), chapter.source.ruleContent.rules["replaceRegex"])
        }.fold(
            onSuccess = { EngineResult.Success(it) },
            onFailure = { EngineResult.Failure(EngineFailure.NetworkError(it.message ?: "getRawContent failed.")) }
        )
    }

    fun getCleanContent(
        chapter: SourceChapter,
        referenceContents: List<String> = emptyList(),
        bookFingerprint: BookContentFingerprint? = null,
        expectedChapterTitle: String = chapter.name
    ): EngineResult<CleanContent> {
        return runCatching {
            val sourceCleanedPages = loadRawContentPages(chapter).map { rawPage ->
                applyReplaceRegex(rawPage, chapter.source.ruleContent.rules["replaceRegex"])
            }
            contentCleaner.cleanPages(
                rawPages = sourceCleanedPages,
                chapterTitle = expectedChapterTitle,
                bookName = chapter.book.name,
                author = chapter.book.author,
                referenceContents = referenceContents,
                bookFingerprint = bookFingerprint
            )
        }.fold(
            onSuccess = { EngineResult.Success(it) },
            onFailure = { EngineResult.Failure(EngineFailure.NetworkError(it.message ?: "getContent failed.")) }
        )
    }

    private fun loadRawContent(chapter: SourceChapter): String {
        return loadRawContentPages(chapter).joinToString("\n")
    }

    private fun loadRawContentPages(chapter: SourceChapter): List<String> {
        val pages = ArrayList<String>()
        var nextUrl = chapter.chapterUrl
        val normalizedChapterUrl = normalizePaginationUrl(chapter.chapterUrl)
        val normalizedNextChapterUrl = normalizePaginationUrl(chapter.nextChapterUrl)
        val normalizedBookUrl = normalizePaginationUrl(chapter.book.bookUrl)
        val chapterParentDir = parentDirectoryUrl(chapter.chapterUrl)
        val visited = LinkedHashSet<String>()
        var isFirstSubpageOfChapter = true

        while (nextUrl.isNotBlank() && visited.size < MAX_CONTENT_PAGES && visited.add(normalizePaginationUrl(nextUrl))) {
            val response = fetcher.fetch(HttpRequest(nextUrl, headers = chapter.source.headers))
            val normalizedFinalUrl = normalizePaginationUrl(response.finalUrl)
            if (normalizedFinalUrl.isNotBlank()) {
                visited.add(normalizedFinalUrl)
            }
            val context = evaluator.parseBody(response.body, response.finalUrl)
            context.variables.putAll(chapter.runtimeVariables)
            context.variables.putIfAbsent("url", chapter.book.bookUrl)
            context.variables.putIfAbsent("bookUrl", chapter.book.bookUrl)
            context.variables.putIfAbsent("chapterUrl", chapter.chapterUrl)
            val rootNode = rootNode(context)
            val rulePageContent = evaluator.string(chapter.source.ruleContent.rules["content"], rootNode)
            val transcoderForPage = domTranscoder
            var domExtraction: NeuralDomChapterExtraction? = null
            fun ensureDomExtraction(): NeuralDomChapterExtraction? {
                if (transcoderForPage == null || context.document == null) return null
                if (domExtraction == null) {
                    domExtraction = runCatching {
                        transcoderForPage.extractChapterFromHtml(response.body, response.finalUrl)
                    }.getOrNull()
                }
                return domExtraction
            }
            val ruleCjk = DomPageFeaturizer.countCjk(rulePageContent)
            val pageContent = if (domTranscoder != null && context.document != null &&
                (rulePageContent.isBlank() || (ruleCjk < 60 && DomPageFeaturizer.countCjk(response.body) >= 150))
            ) {
                val extracted = ensureDomExtraction()
                if (extracted != null) {
                    val adaptiveText = selectAdaptiveNeuralBodyText(
                        chapter = chapter,
                        rawHtml = response.body,
                        finalUrl = response.finalUrl,
                        normalizedChapterUrl = normalizedChapterUrl,
                        isFirstSubpage = isFirstSubpageOfChapter,
                        extracted = extracted
                    )
                    if (DomPageFeaturizer.countCjk(adaptiveText) > ruleCjk && adaptiveText.isNotBlank()) {
                        adaptiveText
                    } else {
                        rulePageContent
                    }
                } else {
                    rulePageContent
                }
            } else {
                rulePageContent
            }
            isFirstSubpageOfChapter = false
            if (pageContent.isNotBlank()) {
                pages.add(pageContent)
            }
            val nextRule = chapter.source.ruleContent.rules["nextContentUrl"]
            val ruleCandidateUrl = evaluator.string(nextRule, rootNode)
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotBlank() }
                ?.takeIf { it.isNotBlank() }
                ?.let { evaluator.resolveUrl(response.finalUrl, it) }
                .orEmpty()
            val candidateUrl = if (ruleCandidateUrl.isNotBlank()) {
                ruleCandidateUrl
            } else if (domTranscoder != null && context.document != null &&
                (response.body.contains("下") ||
                    DomPageFeaturizer.SUBPAGE_HREF_RE.containsMatchIn(response.body) ||
                    DomPageFeaturizer.NEXT_ATTR_ID_RE.containsMatchIn(response.body))
            ) {
                ensureDomExtraction()?.sameChapterNextPageUrl
                    ?.let { evaluator.resolveUrl(response.finalUrl, it) }
                    .orEmpty()
            } else {
                ""
            }
            nextUrl = if (
                shouldStopContentPagination(
                    chapterUrl = chapter.chapterUrl,
                    normalizedChapterUrl = normalizedChapterUrl,
                    normalizedNextChapterUrl = normalizedNextChapterUrl,
                    normalizedBookUrl = normalizedBookUrl,
                    chapterParentDir = chapterParentDir,
                    candidateUrl = candidateUrl
                )
            ) {
                ""
            } else {
                candidateUrl
            }
        }
        return pages
    }

    /**
     * Closed-Loop Self-Adaptive Chapter Selector & Two-Chapter Differential Invariant Verifier:
     *  1. Performs cross-chapter differential verification (`< 25%` line/CJK overlap) across 2 distinct
     *     chapters of the same domain to strip outer wrappers (`#skrollr-body` / `div.main`) and lock
     *     the pure inner prose selector (`#page-content` / `#chaptercontent`).
     *  2. If primary extraction scores `< 70` in `ContentCleaner` (or carries garbled/anti-theft warnings),
     *     automatically retries secondary `#2, #3` selectors in `extracted.topCandidates` and picks the
     *     highest-scoring candidate while refreshing `AdaptiveSiteRuleMemory`.
     */
    private fun selectAdaptiveNeuralBodyText(
        chapter: SourceChapter,
        rawHtml: String,
        finalUrl: String,
        normalizedChapterUrl: String,
        isFirstSubpage: Boolean,
        extracted: NeuralDomChapterExtraction
    ): String {
        val domainKey = extractDomainKey(finalUrl.ifBlank { chapter.chapterUrl })
        val prevMem = adaptiveRuleMemory.get(domainKey)
        var cleanDocCache: Document? = null
        fun ensureCleanDoc(): Document {
            if (cleanDocCache == null) {
                cleanDocCache = DomPageFeaturizer.buildCleanDocument(rawHtml, finalUrl)
            }
            return cleanDocCache!!
        }

        // 1. Gather candidate selectors (primary + topCandidates #2/#3 + cached domain selector)
        val candidateSelectors = LinkedHashSet<String>(6)
        if (extracted.selector.isNotBlank()) candidateSelectors.add(extracted.selector)
        extracted.topCandidates.forEach { if (it.selector.isNotBlank()) candidateSelectors.add(it.selector) }
        prevMem?.learnedBodySelector?.takeIf { it.isNotBlank() }?.let { candidateSelectors.add(it) }

        // 2. Two-Chapter Differential Verification on first subpage of distinct chapters in the same domain
        if (isFirstSubpage && domainKey.isNotEmpty() && candidateSelectors.isNotEmpty()) {
            val needSnapshots = prevMem == null ||
                prevMem.sampleChapterUrl == null ||
                (!prevMem.differentialVerified && prevMem.sampleChapterUrl != normalizedChapterUrl)
            if (needSnapshots) {
                val doc = ensureCleanDoc()
                val curLines = LinkedHashMap<String, List<String>>()
                val curNoise = LinkedHashMap<String, Float>()
                val curElements = LinkedHashMap<String, Element>()
                for (sel in candidateSelectors) {
                    val el = safeSelectFirst(doc, sel) ?: continue
                    val m = DomPageFeaturizer.evaluateContainerNarrativeMetrics(el)
                    if (m.totalCjk >= 80) {
                        curLines[sel] = m.paragraphs
                        curNoise[sel] = m.wrapperNoiseRatio
                        curElements[sel] = el
                    }
                }
                if (prevMem != null &&
                    !prevMem.differentialVerified &&
                    prevMem.sampleChapterUrl != null &&
                    prevMem.sampleChapterUrl != normalizedChapterUrl &&
                    prevMem.candidateLineSnapshots.isNotEmpty()
                ) {
                    verifyAndLockDifferentialSelector(
                        domainKey = domainKey,
                        prevLinesMap = prevMem.candidateLineSnapshots,
                        prevNoiseMap = prevMem.candidateNoiseSnapshots,
                        curLinesMap = curLines,
                        curNoiseMap = curNoise,
                        curElements = curElements
                    )
                } else if (curLines.isNotEmpty()) {
                    adaptiveRuleMemory.recordFirstChapterSnapshot(
                        domain = domainKey,
                        chapterUrl = normalizedChapterUrl,
                        learnedBodySelector = null,
                        lineSnapshots = curLines,
                        noiseSnapshots = curNoise
                    )
                }
            }
        }

        val activeMem = adaptiveRuleMemory.get(domainKey)
        var chosenSel = extracted.selector
        var chosenText = extracted.text

        // 3. Apply differentially locked inner selector (and subtract any cross-chapter invariant boilerplate lines!)
        if (activeMem != null && activeMem.differentialVerified && !activeMem.learnedBodySelector.isNullOrBlank()) {
            val lockedSel = activeMem.learnedBodySelector
            val rawParas = if (lockedSel == extracted.selector && extracted.paragraphs.isNotEmpty()) {
                extracted.paragraphs
            } else {
                safeSelectFirst(ensureCleanDoc(), lockedSel)
                    ?.let { DomPageFeaturizer.extractCleanParagraphsFromContainer(it) }
                    .orEmpty()
            }
            if (rawParas.isNotEmpty()) {
                val filtered = if (activeMem.sharedBoilerplateLines.isNotEmpty()) {
                    val kept = rawParas.filter { it !in activeMem.sharedBoilerplateLines }
                    if (DomPageFeaturizer.countCjk(kept.joinToString("\n")) >= 80) kept else rawParas
                } else {
                    rawParas
                }
                val joined = filtered.joinToString("\n")
                if (DomPageFeaturizer.countCjk(joined) >= 80) {
                    chosenSel = lockedSel
                    chosenText = joined
                }
            }
        }

        // 4. Score primary choice with fast deterministic ContentCleaner; if `< 70` (or severe warnings), retry `#2, #3`!
        var bestClean = fastQualityCleaner.clean(
            rawContent = chosenText,
            chapterTitle = chapter.name,
            bookName = chapter.book.name,
            author = chapter.book.author
        )
        var bestScore = bestClean.report.qualityScore
        val hasSevereWarning = bestClean.report.warnings.any { it in SEVERE_CONTENT_WARNINGS }

        if ((bestScore < 70 || hasSevereWarning || !extracted.verified) && candidateSelectors.size > 1) {
            val doc = ensureCleanDoc()
            var chosenEl = safeSelectFirst(doc, chosenSel)
            var chosenMetrics = chosenEl?.let { DomPageFeaturizer.evaluateContainerNarrativeMetrics(it) }
            for (altSel in candidateSelectors) {
                if (altSel == chosenSel) continue
                val altEl = safeSelectFirst(doc, altSel) ?: continue
                val altMetrics = DomPageFeaturizer.evaluateContainerNarrativeMetrics(altEl)
                if (altMetrics.totalCjk < 80) continue

                // Never climb UPWARD from a clean inner prose container to an outer wrapper ancestor
                // unless the outer ancestor genuinely adds >25% new pure narrative CJK (not just `<h1>`/nav bloat)!
                val curEl = chosenEl
                val curM = chosenMetrics
                if (curEl != null && curM != null && !hasSevereWarning && isStrictDescendantEl(curEl, altEl)) {
                    if (altMetrics.narrativeCjk <= (curM.narrativeCjk * 1.25f).toInt() + 15) {
                        continue
                    }
                }

                val altText = altMetrics.paragraphs.joinToString("\n")
                val altClean = fastQualityCleaner.clean(
                    rawContent = altText,
                    chapterTitle = chapter.name,
                    bookName = chapter.book.name,
                    author = chapter.book.author
                )
                val altHasSevere = altClean.report.warnings.any { it in SEVERE_CONTENT_WARNINGS }
                if (!altHasSevere &&
                    altClean.report.qualityScore > bestScore &&
                    DomPageFeaturizer.countCjk(altClean.cleanedContent) >= 80
                ) {
                    bestScore = altClean.report.qualityScore
                    bestClean = altClean
                    chosenSel = altSel
                    chosenText = altText
                    chosenEl = altEl
                    chosenMetrics = altMetrics
                }
            }
        }

        // 5. Cache high-quality selector (`qualityScore >= 82` and zero warnings) in `AdaptiveSiteRuleMemory`
        if (domainKey.isNotEmpty() &&
            chosenSel.isNotBlank() &&
            bestScore >= 82 &&
            bestClean.report.warnings.isEmpty() &&
            (activeMem == null || !activeMem.differentialVerified)
        ) {
            adaptiveRuleMemory.updateLearnedBodySelector(domainKey, chosenSel)
        }

        return chosenText
    }

    private fun verifyAndLockDifferentialSelector(
        domainKey: String,
        prevLinesMap: Map<String, List<String>>,
        prevNoiseMap: Map<String, Float>,
        curLinesMap: Map<String, List<String>>,
        curNoiseMap: Map<String, Float>,
        curElements: Map<String, Element>
    ) {
        data class DiffEval(
            val selector: String,
            val el2: Element,
            val uniqueCjk2: Int,
            val charOverlap: Float,
            val edgeOverlap: Float,
            val noiseAvg: Float,
            val sharedLines: Set<String>
        )

        val evals = ArrayList<DiffEval>()
        for ((sel, p2) in curLinesMap) {
            val p1 = prevLinesMap[sel] ?: continue
            val el2 = curElements[sel] ?: continue
            val totCjk1 = p1.sumOf { DomPageFeaturizer.countCjk(it) }
            val totCjk2 = p2.sumOf { DomPageFeaturizer.countCjk(it) }
            if (totCjk1 < 80 || totCjk2 < 80) continue

            val set1 = p1.filter { it.length >= 5 }.toHashSet()
            val sharedLines = p2.filter { it.length >= 5 && it in set1 }.toHashSet()
            val sharedCjk1 = p1.filter { it in sharedLines }.sumOf { DomPageFeaturizer.countCjk(it) }
            val sharedCjk2 = p2.filter { it in sharedLines }.sumOf { DomPageFeaturizer.countCjk(it) }
            val uniqueCjk1 = (totCjk1 - sharedCjk1).coerceAtLeast(0)
            val uniqueCjk2 = (totCjk2 - sharedCjk2).coerceAtLeast(0)
            if (uniqueCjk1 < 70 || uniqueCjk2 < 70) continue

            val charOverlap = sharedCjk2.toFloat() / maxOf(1, totCjk2).toFloat()
            val edge1 = (p1.take(3) + p1.takeLast(3)).filter { it.length >= 4 }.toHashSet()
            val edge2 = (p2.take(3) + p2.takeLast(3)).filter { it.length >= 4 }
            val edgeOverlap = if (edge2.isNotEmpty()) edge2.count { it in edge1 }.toFloat() / edge2.size.toFloat() else 0f
            val noiseAvg = 0.5f * ((prevNoiseMap[sel] ?: 0f) + (curNoiseMap[sel] ?: 0f))

            evals.add(
                DiffEval(
                    selector = sel,
                    el2 = el2,
                    uniqueCjk2 = uniqueCjk2,
                    charOverlap = charOverlap,
                    edgeOverlap = edgeOverlap,
                    noiseAvg = noiseAvg,
                    sharedLines = sharedLines
                )
            )
        }

        if (evals.isEmpty()) return
        val maxUnique2 = maxOf(1, evals.maxOf { it.uniqueCjk2 })
        var bestEval: DiffEval? = null
        var bestSc = -1e9f

        evals.forEachIndexed { rankIdx, e ->
            var wrapsCleaner = false
            for (other in evals) {
                if (other === e) continue
                if (isStrictDescendantEl(other.el2, e.el2) && other.uniqueCjk2 >= (e.uniqueCjk2 * 0.75f).toInt()) {
                    if (other.charOverlap + 0.01f < e.charOverlap ||
                        other.edgeOverlap + 0.05f < e.edgeOverlap ||
                        other.noiseAvg + 0.015f < e.noiseAvg
                    ) {
                        wrapsCleaner = true
                        break
                    }
                }
            }
            val over25Pen = if (e.charOverlap >= 0.25f) 5.0f else 0f
            val wrapPen = if (wrapsCleaner) 3.0f else 0f
            val ret = e.uniqueCjk2.toFloat() / maxUnique2.toFloat()
            val sc = 2.8f * ret -
                5.5f * e.charOverlap -
                2.2f * e.edgeOverlap -
                3.5f * e.noiseAvg -
                0.12f * rankIdx.toFloat() -
                over25Pen -
                wrapPen
            if (sc > bestSc) {
                bestSc = sc
                bestEval = e
            }
        }

        val winner = bestEval ?: return
        if (winner.charOverlap < 0.25f) {
            adaptiveRuleMemory.lockDifferentialVerifiedBodySelector(
                domain = domainKey,
                verifiedSelector = winner.selector,
                sharedBoilerplateLines = winner.sharedLines
            )
        }
    }

    private fun extractResolvedHopCandidates(domToc: NeuralDomTocExtraction, baseUrl: String): List<String> {
        val out = ArrayList<String>(4)
        val seen = HashSet<String>()
        val normalizedBase = normalizePaginationUrl(baseUrl)
        for (cand in domToc.viewAllTocCandidates) {
            val resolved = evaluator.resolveUrl(baseUrl, cand.selector).trim()
            if (isHttpUrl(resolved) && normalizePaginationUrl(resolved) != normalizedBase && seen.add(resolved)) {
                out.add(resolved)
            }
        }
        domToc.viewAllTocUrl?.let { raw ->
            val resolved = evaluator.resolveUrl(baseUrl, raw).trim()
            if (isHttpUrl(resolved) && normalizePaginationUrl(resolved) != normalizedBase && seen.add(resolved)) {
                out.add(resolved)
            }
        }
        return out
    }

    private fun safeSelectFirst(doc: Document, selector: String): Element? {
        if (selector.isBlank()) return null
        return runCatching { doc.selectFirst(selector) }.getOrNull()
    }

    private fun isStrictDescendantEl(child: Element, ancestor: Element): Boolean {
        var cur = child.parent()
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent()
        }
        return false
    }

    private fun extractDomainKey(url: String): String {
        if (url.isBlank()) return ""
        val host = runCatching { URI.create(url.trim()).host }.getOrNull()
            ?: url.substringAfter("://", "").substringBefore('/').substringBefore(':')
        return host.trim().lowercase(Locale.ROOT).removePrefix("www.")
    }

    private fun isHttpUrl(url: String): Boolean {
        return url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
    }

    private fun findDuplicatedTopDecoyPrefixEnd(urls: List<String>): Int {
        if (urls.size < 24) return 0
        for (k in minOf(24, urls.size / 3) downTo 1) {
            val tailSet = HashSet<String>(urls.size - k)
            for (idx in k until urls.size) {
                tailSet.add(urls[idx])
            }
            if ((0 until k).all { idx -> urls[idx] in tailSet }) {
                return k
            }
        }
        return 0
    }

    private fun sanitizeSameSiteTocMetaUrl(finalUrl: String, rawMetaUrl: String): String {
        val trimmed = rawMetaUrl.trim()
        if (trimmed.isEmpty()) return ""
        val resolved = evaluator.resolveUrl(finalUrl, trimmed).trim()
        if (!isHttpUrl(resolved) || resolved.indexOf("://", 8) >= 0) return ""
        val baseDomain = extractDomainKey(finalUrl)
        val candDomain = extractDomainKey(resolved)
        if (baseDomain.isNotEmpty() && candDomain.isNotEmpty() &&
            baseDomain != candDomain &&
            !candDomain.endsWith(".$baseDomain") &&
            !baseDomain.endsWith(".$candDomain")
        ) {
            return ""
        }
        if (DomPageFeaturizer.CHAPTER_LEAF_HREF_RE.containsMatchIn(resolved) &&
            !DomPageFeaturizer.VIEW_ALL_TOC_HREF_RE.containsMatchIn(resolved)
        ) {
            return ""
        }
        return resolved
    }

    private fun readOgMeta(doc: Document, property: String): String {
        return doc.selectFirst("meta[property=$property], meta[name=$property]")
            ?.attr("content")
            ?.trim()
            .orEmpty()
    }

    private fun extractDirectLandedBookIfMatched(
        source: BookSource,
        context: LegadoRuleEvaluator.BodyContext,
        doc: Document,
        finalUrl: String,
        keyword: String,
        redirected: Boolean
    ): SourceBook? {
        val ogName = readOgMeta(doc, "og:novel:book_name")
        if (!redirected && ogName.isBlank()) return null
        val root = rootNode(context)
        val ruleName = evaluator.string(source.ruleBookInfo.rules["name"], root)
        val title = ogName.ifBlank { ruleName }.ifBlank {
            doc.selectFirst("h1")?.text()?.trim().orEmpty()
        }
        if (title.isBlank() || title.length > 48) return null
        val kwTrim = keyword.trim()
        if (ogName.isBlank() && !title.contains(kwTrim, ignoreCase = true) && !kwTrim.contains(title, ignoreCase = true)) {
            val chLinksOnPage = doc.select("a[href]").take(60).count {
                DomPageFeaturizer.CHAPTER_TITLE_RE.containsMatchIn(it.text().trim())
            }
            if (chLinksOnPage < 5) return null
        }
        val author = readOgMeta(doc, "og:novel:author")
            .ifBlank { evaluator.string(source.ruleBookInfo.rules["author"], root) }
        val cover = readOgMeta(doc, "og:novel:image")
            .ifBlank { readOgMeta(doc, "og:image") }
            .ifBlank { evaluator.string(source.ruleBookInfo.rules["coverUrl"], root) }
            .let { evaluator.resolveUrl(finalUrl, it) }
        val intro = readOgMeta(doc, "og:description")
            .ifBlank { evaluator.string(source.ruleBookInfo.rules["intro"], root) }
        val kind = readOgMeta(doc, "og:novel:category")
            .ifBlank { evaluator.string(source.ruleBookInfo.rules["kind"], root) }
        val lastChapter = readOgMeta(doc, "og:novel:latest_chapter_name")
            .ifBlank { evaluator.string(source.ruleBookInfo.rules["lastChapter"], root) }
        val landedBookUrl = sanitizeSameSiteTocMetaUrl(
            finalUrl,
            readOgMeta(doc, "og:novel:book_url").ifBlank { readOgMeta(doc, "og:url") }
        ).ifBlank { finalUrl }
        return SourceBook(
            source = source,
            name = title,
            author = author,
            bookUrl = landedBookUrl,
            coverUrl = cover,
            intro = intro,
            kind = kind,
            lastChapter = lastChapter
        )
    }

    private fun normalizePaginationUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val withoutFragment = trimmed.substringBefore('#').trim()
        return if (withoutFragment.length > 1) withoutFragment.trimEnd('/') else withoutFragment
    }

    private fun parentDirectoryUrl(rawUrl: String): String {
        val withoutQueryOrFrag = rawUrl.trim().substringBefore('#').substringBefore('?')
        val schemeEnd = withoutQueryOrFrag.indexOf("://")
        val minSlashPos = if (schemeEnd >= 0) withoutQueryOrFrag.indexOf('/', schemeEnd + 3) else -1
        val lastSlash = withoutQueryOrFrag.lastIndexOf('/')
        if (lastSlash <= 0 || lastSlash <= minSlashPos) return ""
        return normalizePaginationUrl(withoutQueryOrFrag.substring(0, lastSlash + 1))
    }

    private fun isDifferentNumericChapterSibling(chapterUrl: String, candidateUrl: String): Boolean {
        val leftUri = runCatching { URI.create(chapterUrl.trim()) }.getOrNull() ?: return false
        val rightUri = runCatching { URI.create(candidateUrl.trim()) }.getOrNull() ?: return false
        val leftHost = leftUri.host?.lowercase()?.removePrefix("www.") ?: return false
        val rightHost = rightUri.host?.lowercase()?.removePrefix("www.") ?: return false
        if (leftHost != rightHost) return false
        val leftPath = leftUri.path.orEmpty()
        val rightPath = rightUri.path.orEmpty()
        val leftSlash = leftPath.lastIndexOf('/')
        val rightSlash = rightPath.lastIndexOf('/')
        if (leftSlash < 0 || rightSlash < 0) return false
        if (leftPath.substring(0, leftSlash) != rightPath.substring(0, rightSlash)) return false
        val leftFile = leftPath.substring(leftSlash + 1)
        val rightFile = rightPath.substring(rightSlash + 1)
        val leftId = LEADING_LONG_CHAPTER_ID.find(leftFile)?.groupValues?.getOrNull(1) ?: return false
        val rightId = LEADING_LONG_CHAPTER_ID.find(rightFile)?.groupValues?.getOrNull(1) ?: return false
        return leftId != rightId
    }

    private fun shouldStopContentPagination(
        chapterUrl: String,
        normalizedChapterUrl: String,
        normalizedNextChapterUrl: String,
        normalizedBookUrl: String,
        chapterParentDir: String,
        candidateUrl: String
    ): Boolean {
        val normalizedCandidate = normalizePaginationUrl(candidateUrl)
        if (normalizedCandidate.isEmpty()) return true
        if (normalizedCandidate == normalizedChapterUrl) return true
        if (normalizedNextChapterUrl.isNotEmpty() && normalizedCandidate == normalizedNextChapterUrl) return true
        if (normalizedBookUrl.isNotEmpty() && normalizedCandidate == normalizedBookUrl) return true
        if (chapterParentDir.isNotEmpty() && normalizedCandidate == chapterParentDir) return true
        return isDifferentNumericChapterSibling(chapterUrl, candidateUrl)
    }

    private fun parseSearchBook(
        source: BookSource,
        node: LegadoRuleEvaluator.RuleNode
    ): SourceBook? {
        val name = evaluator.string(source.ruleSearch.rules["name"], node)
        val bookUrl = evaluator.string(source.ruleSearch.rules["bookUrl"], node)
        if (name.isBlank() || bookUrl.isBlank()) return null
        return SourceBook(
            source = source,
            name = name,
            author = evaluator.string(source.ruleSearch.rules["author"], node),
            bookUrl = evaluator.resolveUrl(node.baseUrl, bookUrl),
            coverUrl = evaluator.string(source.ruleSearch.rules["coverUrl"], node)
                .let { evaluator.resolveUrl(node.baseUrl, it) },
            intro = evaluator.string(source.ruleSearch.rules["intro"], node),
            kind = evaluator.string(source.ruleSearch.rules["kind"], node),
            lastChapter = evaluator.string(source.ruleSearch.rules["lastChapter"], node)
        )
    }

    private fun applyBookInfoPutRules(
        source: BookSource,
        detailNode: LegadoRuleEvaluator.RuleNode
    ) {
        source.ruleBookInfo.rules.values
            .asSequence()
            .map { it.trimStart() }
            .filter { it.startsWith("@put:") }
            .forEach { evaluator.string(it, detailNode) }
    }

    private fun rootNode(context: LegadoRuleEvaluator.BodyContext): LegadoRuleEvaluator.RuleNode {
        return LegadoRuleEvaluator.RuleNode(
            json = context.json,
            element = context.document,
            baseUrl = context.baseUrl,
            variables = context.variables
        )
    }

    private fun applyReplaceRegex(content: String, replaceRegex: String?): String {
        val rule = replaceRegex ?: return content.trim()
        val parts = rule.split("##")
        if (parts.size < 2) return content.trim()
        var value = content
        var index = 1
        while (index < parts.size) {
            val pattern = parts[index]
            val replacement = parts.getOrNull(index + 1) ?: ""
            if (pattern.isNotBlank()) {
                value = runCatching { Regex(pattern).replace(value, replacement) }.getOrElse { value }
            }
            index += 2
        }
        return value.trim()
    }

    companion object {
        private const val MAX_CONTENT_PAGES = 20
        private const val MAX_TWO_HOP_PROBES = 2
        private const val MAX_ADAPTIVE_SITE_MEMORY_DOMAINS = 256
        internal const val VAR_DOM_ALT_TOC_URLS = "__dom_alt_toc_urls"
        const val DEFAULT_MAX_TOC_PAGES = 120
        private val LEADING_LONG_CHAPTER_ID = Regex("""^(\d{4,})(?:[._\-/]|$)""")
        private val SEVERE_CONTENT_WARNINGS = setOf(
            "content-unusable",
            "shuffled-dom-antitheft",
            "cleanup-ratio-unusable",
            "custom-font-pua-garbled",
            "charset-mojibake-garbled",
            "anti-piracy-placeholder",
            "content-may-belong-to-other-book"
        )
    }
}
