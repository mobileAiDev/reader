package com.ldp.reader.sourceengine.legado

import com.ldp.reader.sourceengine.EngineFailure
import com.ldp.reader.sourceengine.EngineResult
import com.ldp.reader.sourceengine.catalog.ChapterListFusion
import com.ldp.reader.sourceengine.content.BookContentFingerprint
import com.ldp.reader.sourceengine.content.ContentCleaner
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.CanonicalChapterList
import com.ldp.reader.sourceengine.model.CleanContent
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceBookDetail
import com.ldp.reader.sourceengine.model.SourceChapter
import com.ldp.reader.sourceengine.model.SourceSearchAttempt
import com.ldp.reader.sourceengine.model.SourceSearchReport
import java.net.URI
import java.util.concurrent.CancellationException

internal fun interface LegadoSourceEngineWorkProbe {
    fun onChapterNodeVisit(index: Int)
}

class LegadoSourceEngine(
    private val fetcher: HttpFetcher = JdkHttpFetcher(),
    private val urlBuilder: LegadoUrlBuilder = LegadoUrlBuilder(),
    private val evaluator: LegadoRuleEvaluator = LegadoRuleEvaluator(urlBuilder),
    private val chapterListFusion: ChapterListFusion = ChapterListFusion(),
    private val contentCleaner: ContentCleaner = ContentCleaner()
) {
    private var workProbe: LegadoSourceEngineWorkProbe? = null

    internal constructor(
        fetcher: HttpFetcher,
        workProbe: LegadoSourceEngineWorkProbe
    ) : this(fetcher = fetcher) {
        this.workProbe = workProbe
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
            .filter { it.ruleSearch.rules.containsKey("bookList") }
            .take(maxSources)
            .forEach { source ->
                runCatching {
                    val request = urlBuilder.buildRequest(source, source.searchUrl.orEmpty(), keyword, page)
                    val response = fetcher.fetch(request)
                    val context = evaluator.parseBody(response.body, response.finalUrl)
                    val nodes = evaluator.list(source.ruleSearch.rules["bookList"], context)
                    val sourceBooks = nodes.asSequence()
                        .mapNotNull { node -> parseSearchBook(source, node) }
                        .take(maxResultsPerSource.coerceAtLeast(0))
                        .toList()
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
            val tocUrl = evaluator.string(book.source.ruleBookInfo.rules["tocUrl"], detailNode)
                .ifBlank { book.bookUrl }
                .let { evaluator.resolveUrl(response.finalUrl, it) }
            val name = evaluator.string(book.source.ruleBookInfo.rules["name"], detailNode).ifBlank { book.name }
            val author = evaluator.string(book.source.ruleBookInfo.rules["author"], detailNode).ifBlank { book.author }
            val coverUrl = evaluator.string(book.source.ruleBookInfo.rules["coverUrl"], detailNode)
                .let { evaluator.resolveUrl(response.finalUrl, it) }
            val intro = evaluator.string(book.source.ruleBookInfo.rules["intro"], detailNode).ifBlank { book.intro }
            val kind = evaluator.string(book.source.ruleBookInfo.rules["kind"], detailNode).ifBlank { book.kind }
            val lastChapter = evaluator.string(book.source.ruleBookInfo.rules["lastChapter"], detailNode)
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
                tocUrl = tocUrl,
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
            val nextRule = detail.book.source.ruleToc.rules["nextTocUrl"]
            var visitedNodeCount = 0
            var pageIndex = 0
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
                    if (pageIndex == 0) throw error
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
                evaluator.list(chapterListRule, context).forEach { node ->
                    workProbe?.onChapterNodeVisit(visitedNodeCount++)
                    if (Thread.currentThread().isInterrupted) {
                        throw CancellationException("chapter list parsing cancelled")
                    }
                    val name = evaluator.string(chapterNameRule, node)
                    val url = evaluator.string(chapterUrlRule, node)
                    if (name.isNotBlank() && url.isNotBlank()) {
                        val resolvedChapterUrl = evaluator.resolveUrl(response.finalUrl, url)
                        if (seenChapterUrls.add(resolvedChapterUrl)) {
                            chapters.add(
                                SourceChapter(
                                    source = detail.book.source,
                                    book = detail.book,
                                    index = chapters.size,
                                    name = name,
                                    chapterUrl = resolvedChapterUrl,
                                    runtimeVariables = node.variables.toMap()
                                )
                            )
                        }
                    }
                }
                pageIndex += 1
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
                            (resolved.startsWith("http://", ignoreCase = true) ||
                                resolved.startsWith("https://", ignoreCase = true)) &&
                                resolved !in visited &&
                                resolved !in queued
                        }
                        .forEach { nextUrl ->
                            pendingUrls.addLast(nextUrl)
                            queued.add(nextUrl)
                        }
                }
            }
            for (i in 0 until chapters.lastIndex) {
                chapters[i] = chapters[i].copy(nextChapterUrl = chapters[i + 1].chapterUrl)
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
            val pageContent = evaluator.string(chapter.source.ruleContent.rules["content"], rootNode)
            if (pageContent.isNotBlank()) {
                pages.add(pageContent)
            }
            val nextRule = chapter.source.ruleContent.rules["nextContentUrl"]
            val candidateUrl = evaluator.string(nextRule, rootNode)
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotBlank() }
                ?.takeIf { it.isNotBlank() }
                ?.let { evaluator.resolveUrl(response.finalUrl, it) }
                .orEmpty()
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
        private const val MAX_CONTENT_PAGES = 10
        const val DEFAULT_MAX_TOC_PAGES = 20
        private val LEADING_LONG_CHAPTER_ID = Regex("""^(\d{4,})(?:[._\-/]|$)""")
    }
}
