package com.ldp.reader.source

import com.google.gson.Gson
import com.ldp.reader.utils.BookIdentity
import com.ldp.reader.utils.Base64Compat
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceChapter

object SourceEngineBookRoute {
    private const val BOOK_PREFIX = "source_engine_book_"
    private const val CHAPTER_PREFIX = "source_engine_chapter_"
    private val gson = Gson()

    fun isBookId(id: String?): Boolean {
        return id?.startsWith(BOOK_PREFIX) == true
    }

    fun isChapterId(id: String?): Boolean {
        return id?.startsWith(CHAPTER_PREFIX) == true
    }

    fun isShelfBookId(id: String?): Boolean {
        return BookIdentity.isSourceEngineShelfId(id)
    }

    fun bookId(book: SourceBook, coverCandidates: List<String> = emptyList()): String {
        return BOOK_PREFIX + encode(
            BookPayload(
                sourceUrl = book.source.sourceUrl,
                bookUrl = book.bookUrl,
                name = book.name,
                author = book.author,
                coverUrl = book.coverUrl,
                intro = book.intro,
                kind = book.kind,
                lastChapter = book.lastChapter,
                coverCandidates = coverCandidates(book.coverUrl, coverCandidates)
            )
        )
    }

    fun sourceBookKey(book: SourceBook): String {
        return stableSourceBookKey(book.source.sourceUrl, book.bookUrl)
    }

    fun sourceBookKey(payload: BookPayload): String {
        return stableSourceBookKey(payload.sourceUrl, payload.bookUrl)
    }

    fun sourceBookKey(sourceUrl: String, bookUrl: String): String {
        return stableSourceBookKey(sourceUrl, bookUrl)
    }

    fun sourceKey(book: SourceBook): String {
        return book.source.sourceUrl.trim().ifBlank { sourceBookKey(book) }
    }

    fun sourceKey(payload: BookPayload): String {
        return payload.sourceUrl.trim().ifBlank { sourceBookKey(payload) }
    }

    fun shelfBookId(book: SourceBook): String {
        return BookIdentity.sourceEngineShelfId(book.name, book.author)
    }

    fun chapterId(chapter: SourceChapter): String {
        return CHAPTER_PREFIX + encode(
            ChapterPayload(
                sourceUrl = chapter.source.sourceUrl,
                bookUrl = chapter.book.bookUrl,
                bookName = chapter.book.name,
                author = chapter.book.author,
                index = chapter.index,
                chapterName = chapter.name,
                chapterUrl = chapter.chapterUrl
            )
        )
    }

    fun decodeBookId(id: String): BookPayload {
        require(isBookId(id)) { "Not a source-engine book id." }
        return decode(id.removePrefix(BOOK_PREFIX), BookPayload::class.java)
    }

    fun decodeChapterId(id: String): ChapterPayload {
        require(isChapterId(id)) { "Not a source-engine chapter id." }
        return decode(id.removePrefix(CHAPTER_PREFIX), ChapterPayload::class.java)
    }

    fun toSourceBook(source: BookSource, payload: BookPayload): SourceBook {
        return SourceBook(
            source = source,
            name = payload.name,
            author = payload.author,
            bookUrl = payload.bookUrl,
            coverUrl = payload.coverUrl,
            intro = payload.intro,
            kind = payload.kind,
            lastChapter = payload.lastChapter
        )
    }

    fun toSourceChapter(source: BookSource, payload: ChapterPayload): SourceChapter {
        val book = SourceBook(
            source = source,
            name = payload.bookName,
            author = payload.author,
            bookUrl = payload.bookUrl,
            coverUrl = "",
            intro = "",
            kind = "",
            lastChapter = ""
        )
        return SourceChapter(
            source = source,
            book = book,
            index = payload.index,
            name = payload.chapterName,
            chapterUrl = payload.chapterUrl
        )
    }

    fun coverCandidates(payload: BookPayload): List<String> {
        return coverCandidates(payload.coverUrl, payload.coverCandidates.orEmpty())
    }

    private fun encode(value: Any): String {
        return Base64Compat.encodeUrlWithoutPadding(gson.toJson(value).toByteArray(Charsets.UTF_8))
    }

    private fun <T> decode(value: String, type: Class<T>): T {
        val json = String(Base64Compat.decodeUrl(value), Charsets.UTF_8)
        return gson.fromJson(json, type)
    }

    private fun coverCandidates(primary: String?, candidates: List<String>): List<String> {
        return (listOf(primary) + candidates)
            .map { value -> value?.trim().orEmpty() }
            .filter { value -> value.isNotBlank() }
            .distinct()
    }

    private fun stableSourceBookKey(sourceUrl: String, bookUrl: String): String {
        return sourceUrl.trim() + "\n" + bookUrl.trim()
    }

    /**
     * Returns a route id aligned to the single source-engine book backing [chapterLinks].
     * When [currentRouteId] already matches that source-book key, it is returned unchanged.
     * When [chapterLinks] spans multiple sources or has no decodable source-engine chapters,
     * [currentRouteId] is returned unchanged so callers never guess across sources.
     */
    fun reconcileRouteIdWithChapterLinks(
        currentRouteId: String?,
        chapterLinks: Iterable<String?>,
        fallbackName: String = "",
        fallbackAuthor: String = "",
        fallbackCover: String = "",
        fallbackIntro: String = "",
        fallbackLastChapter: String = ""
    ): String? {
        var matchedPayload: ChapterPayload? = null
        var matchedKey: String? = null
        for (link in chapterLinks) {
            if (link.isNullOrBlank() || !isChapterId(link)) continue
            val payload = runCatching { decodeChapterId(link) }.getOrNull() ?: continue
            if (payload.sourceUrl.isBlank() || payload.bookUrl.isBlank()) continue
            val key = stableSourceBookKey(payload.sourceUrl, payload.bookUrl)
            if (matchedKey == null) {
                matchedKey = key
                matchedPayload = payload
            } else if (matchedKey != key) {
                return currentRouteId
            }
        }
        val chapterPayload = matchedPayload ?: return currentRouteId
        val chapterKey = matchedKey ?: return currentRouteId
        val existingPayload = currentRouteId
            ?.takeIf(::isBookId)
            ?.let { id -> runCatching { decodeBookId(id) }.getOrNull() }
        if (existingPayload != null && sourceBookKey(existingPayload) == chapterKey) {
            return currentRouteId
        }
        val alignedPayload = BookPayload(
            sourceUrl = chapterPayload.sourceUrl,
            bookUrl = chapterPayload.bookUrl,
            name = chapterPayload.bookName.ifBlank { existingPayload?.name ?: fallbackName },
            author = chapterPayload.author.ifBlank { existingPayload?.author ?: fallbackAuthor },
            coverUrl = existingPayload?.coverUrl?.ifBlank { fallbackCover } ?: fallbackCover,
            intro = existingPayload?.intro?.ifBlank { fallbackIntro } ?: fallbackIntro,
            kind = existingPayload?.kind.orEmpty(),
            lastChapter = fallbackLastChapter.ifBlank { existingPayload?.lastChapter.orEmpty() },
            coverCandidates = coverCandidates(
                existingPayload?.coverUrl?.ifBlank { fallbackCover } ?: fallbackCover,
                existingPayload?.coverCandidates.orEmpty()
            )
        )
        return BOOK_PREFIX + encode(alignedPayload)
    }

    data class BookPayload(
        val sourceUrl: String,
        val bookUrl: String,
        val name: String,
        val author: String,
        val coverUrl: String,
        val intro: String,
        val kind: String,
        val lastChapter: String,
        val coverCandidates: List<String>? = null
    )

    /**
     * Chapter routes carry only chapter identity. Book-level display metadata (cover, intro,
     * kind, lastChapter) is volatile — it changes whenever the source publishes a new chapter —
     * and embedding it here made every catalog refresh rewrite every chapter link.
     */
    data class ChapterPayload(
        val sourceUrl: String,
        val bookUrl: String,
        val bookName: String,
        val author: String,
        val index: Int,
        val chapterName: String,
        val chapterUrl: String
    )
}
