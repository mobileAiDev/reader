package com.ldp.reader.source

import com.ldp.reader.model.bean.BookChapterBean
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.legado.LegadoRuleSet
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceChapter
import com.ldp.reader.widget.page.TxtChapter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceEngineCatalogMarkRegistryTest {
    @After
    fun tearDown() {
        SourceEngineCatalogMarkRegistry.clearForTest()
    }

    @Test
    fun appliesMarksByExactSourceBookAndChapterIndex() {
        val source = source("https://exact.example")
        val book = book(source, "https://exact.example/book/1")
        val chapter = chapter(book, 7)
        val bean = chapterBean(chapter)

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "exact",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(7, V8ChapterMarkState.WRONG))
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(listOf(bean)))
        assertEquals(V8ChapterMarkState.WRONG.name, bean.sourceIntegrityState)
        assertEquals(1, SourceEngineCatalogMarkRegistry.countMatchingBookChapters(listOf(bean)))
    }

    @Test
    fun fallsBackToSameSourceBookIdentityWhenBookUrlDiffers() {
        val source = source("https://identity.example")
        val validatedBook = book(source, "https://identity.example/book/original")
        val displayedBook = book(source, "https://identity.example/book/displayed")
        val bean = chapterBean(chapter(displayedBook, 12))

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, validatedBook.bookUrl),
            "identity",
            source.sourceUrl,
            validatedBook.name,
            validatedBook.author,
            listOf(mark(12, V8ChapterMarkState.BAD_EXTRACTION))
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(listOf(bean)))
        assertEquals(V8ChapterMarkState.BAD_EXTRACTION.name, bean.sourceIntegrityState)
        assertEquals(1, SourceEngineCatalogMarkRegistry.countMatchingBookChapters(listOf(bean)))
    }

    @Test
    fun fallsBackAcrossDifferentSourcesOnlyByChapterTitle() {
        val validatedSource = source("https://validated.example")
        val displayedSource = source("https://displayed.example")
        val validatedBook = book(validatedSource, "https://validated.example/book/1")
        val displayedBook = book(displayedSource, "https://displayed.example/book/1")
        val bean = chapterBean(chapter(displayedBook, 9, "Shared Chapter"))

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(validatedSource.sourceUrl, validatedBook.bookUrl),
            "validated",
            validatedSource.sourceUrl,
            validatedBook.name,
            validatedBook.author,
            listOf(mark(3, "Shared Chapter", V8ChapterMarkState.WRONG))
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(listOf(bean)))
        assertEquals(V8ChapterMarkState.WRONG.name, bean.sourceIntegrityState)
        assertEquals(1, SourceEngineCatalogMarkRegistry.countMatchingBookChapters(listOf(bean)))
    }

    @Test
    fun doesNotApplyCrossSourceMarksByIndexWhenTitleDiffers() {
        val validatedSource = source("https://validated.example")
        val displayedSource = source("https://displayed.example")
        val validatedBook = book(validatedSource, "https://validated.example/book/1")
        val displayedBook = book(displayedSource, "https://displayed.example/book/1")
        val bean = chapterBean(chapter(displayedBook, 3, "Displayed Chapter"))

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(validatedSource.sourceUrl, validatedBook.bookUrl),
            "validated",
            validatedSource.sourceUrl,
            validatedBook.name,
            validatedBook.author,
            listOf(mark(3, "Validated Chapter", V8ChapterMarkState.WRONG))
        )

        assertEquals(0, SourceEngineCatalogMarkRegistry.applyToBookChapters(listOf(bean)))
        assertEquals(null, bean.sourceIntegrityState)
        assertEquals(0, SourceEngineCatalogMarkRegistry.countMatchingBookChapters(listOf(bean)))
    }

    @Test
    fun clearsStaleBookChapterMarkWhenRegistryHasNoMatchingMark() {
        val source = source("https://empty-registry.example")
        val book = book(source, "https://empty-registry.example/book/1")
        val bean = chapterBean(chapter(book, 5)).apply {
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.8
            sourceIntegrityReason = "cached"
        }

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(listOf(bean)))
        assertEquals(null, bean.sourceIntegrityState)
        assertEquals(0.0, bean.sourceIntegrityConfidence, 0.0)
        assertEquals(null, bean.sourceIntegrityReason)
    }

    @Test
    fun clearsStaleTxtChapterMarkWhenRegistryHasNoMatchingMark() {
        val source = source("https://empty-txt-registry.example")
        val book = book(source, "https://empty-txt-registry.example/book/1")
        val txtChapter = txtChapter(chapter(book, 6)).apply {
            sourceIntegrityState = V8ChapterMarkState.BAD_EXTRACTION.name
            sourceIntegrityConfidence = 0.7
            sourceIntegrityReason = "cached"
        }

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyTo(listOf(txtChapter)))
        assertEquals(null, txtChapter.sourceIntegrityState)
        assertEquals(0.0, txtChapter.sourceIntegrityConfidence, 0.0)
        assertEquals(null, txtChapter.sourceIntegrityReason)
    }

    @Test
    fun clearsExistingMarkWhenSameSourceBookV8RunOmitsChapter() {
        val source = source("https://clear-stale.example")
        val book = book(source, "https://clear-stale.example/book/1")
        val bean = chapterBean(chapter(book, 8)).apply {
            sourceIntegrityState = V8ChapterMarkState.NON_STORY.name
            sourceIntegrityConfidence = 0.8
            sourceIntegrityReason = "old"
        }

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "clear",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(9, V8ChapterMarkState.WRONG))
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(listOf(bean)))
        assertEquals(null, bean.sourceIntegrityState)
        assertEquals(0.0, bean.sourceIntegrityConfidence, 0.0)
        assertEquals(null, bean.sourceIntegrityReason)
    }

    @Test
    fun clearsExactSourceIndexMarksWhenCatalogIdentityChanged() {
        val source = source("https://catalog-change.example")
        val book = book(source, "https://catalog-change.example/book/1")
        val chapters = (1..13).map { index -> chapterBean(chapter(book, index)) }
        val target = chapters[7].apply {
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.8
            sourceIntegrityReason = "old"
        }

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "old",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(8, V8ChapterMarkState.WRONG)),
            catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity((1..10).map { index -> "Chapter $index" })
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(chapters))
        assertEquals(null, target.sourceIntegrityState)
        assertEquals(0.0, target.sourceIntegrityConfidence, 0.0)
        assertEquals(null, target.sourceIntegrityReason)
        assertEquals(0, SourceEngineCatalogMarkRegistry.countMatchingBookChapters(chapters))
    }

    @Test
    fun sameSourceOldCatalogTitleMarksSurviveTailAppendAndLightCache() {
        val source = source("https://tail-append-light.example")
        val book = book(source, "https://tail-append-light.example/book/1")
        val sourceBookKey = SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl)
        val oldTitles = (1..10).map { index ->
            if (index == 8) "Shared Wrong Chapter" else "Chapter $index"
        }
        val currentTitles = oldTitles + listOf("Chapter 11", "Chapter 12", "Chapter 13")
        val displayedChapters = currentTitles.mapIndexed { offset, title ->
            chapterBean(chapter(book, offset + 1, title))
        }
        val target = displayedChapters[7]

        SourceEngineCatalogMarkRegistry.record(
            sourceBookKey,
            "old-full",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(8, "Shared Wrong Chapter", V8ChapterMarkState.WRONG)),
            catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(oldTitles),
            coveredChapterIndexes = listOf(8)
        )
        SourceEngineCatalogMarkRegistry.record(
            sourceBookKey,
            "current-light",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(
                mark(12, "Chapter 12", V8ChapterMarkState.INCONCLUSIVE),
                mark(13, "Chapter 13", V8ChapterMarkState.INCONCLUSIVE)
            ),
            catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(currentTitles),
            coveredChapterIndexes = listOf(12, 13)
        )

        val stats = SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(displayedChapters)

        assertEquals(3, stats.matched)
        assertEquals(1, stats.hidden)
        assertEquals(V8ChapterMarkState.WRONG.name, target.sourceIntegrityState)
    }

    @Test
    fun sameSourceOldHiddenTitleMarkOverridesCurrentInconclusiveAfterTailAppend() {
        val source = source("https://tail-append-current-ambiguous.example")
        val book = book(source, "https://tail-append-current-ambiguous.example/book/1")
        val sourceBookKey = SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl)
        val oldTitles = (1..10).map { index ->
            if (index == 8) "Known Bad Tail Chapter" else "Chapter $index"
        }
        val currentTitles = oldTitles + listOf("Chapter 11", "Chapter 12", "Chapter 13")
        val displayedChapters = currentTitles.mapIndexed { offset, title ->
            chapterBean(chapter(book, offset + 1, title))
        }
        val target = displayedChapters[7]

        SourceEngineCatalogMarkRegistry.record(
            sourceBookKey,
            "old-full",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(8, "Known Bad Tail Chapter", V8ChapterMarkState.WRONG)),
            catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(oldTitles),
            coveredChapterIndexes = listOf(8)
        )
        SourceEngineCatalogMarkRegistry.record(
            sourceBookKey,
            "current-tail",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(
                mark(8, "Known Bad Tail Chapter", V8ChapterMarkState.INCONCLUSIVE),
                mark(13, "Chapter 13", V8ChapterMarkState.INCONCLUSIVE)
            ),
            catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(currentTitles),
            coveredChapterIndexes = listOf(8, 13)
        )

        val stats = SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(displayedChapters)

        assertEquals(2, stats.matched)
        assertEquals(1, stats.hidden)
        assertEquals(V8ChapterMarkState.WRONG.name, target.sourceIntegrityState)
    }

    @Test
    fun currentPartialCacheDoesNotClearUncoveredChapter() {
        val source = source("https://partial-cache.example")
        val book = book(source, "https://partial-cache.example/book/1")
        val titles = (1..13).map { index -> "Chapter $index" }
        val chapters = titles.mapIndexed { offset, title ->
            chapterBean(chapter(book, offset + 1, title))
        }
        val bean = chapters[7].apply {
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.9
            sourceIntegrityReason = reason("test")
        }

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "current-light",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(13, V8ChapterMarkState.NORMAL)),
            catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(titles),
            coveredChapterIndexes = listOf(13)
        )

        val stats = SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(chapters)

        assertEquals(1, stats.changed)
        assertEquals(1, stats.matched)
        assertEquals(1, stats.hidden)
        assertEquals(V8ChapterMarkState.WRONG.name, bean.sourceIntegrityState)
    }

    @Test
    fun usesCrossSourceTitleMarkWhenExactSourceCatalogIdentityChanged() {
        val staleSource = source("https://stale-exact.example")
        val freshSource = source("https://fresh-title.example")
        val staleBook = book(staleSource, "https://stale-exact.example/book/1")
        val freshBook = book(freshSource, "https://fresh-title.example/book/1")
        val displayedChapters = (1..13).map { index ->
            val title = if (index == 8) "Shared Chapter" else "Chapter $index"
            chapterBean(chapter(staleBook, index, title))
        }
        val target = displayedChapters[7]

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(staleSource.sourceUrl, staleBook.bookUrl),
            "stale",
            staleSource.sourceUrl,
            staleBook.name,
            staleBook.author,
            listOf(mark(8, "Shared Chapter", V8ChapterMarkState.WRONG)),
            catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity((1..10).map { index -> "Chapter $index" })
        )
        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(freshSource.sourceUrl, freshBook.bookUrl),
            "fresh",
            freshSource.sourceUrl,
            freshBook.name,
            freshBook.author,
            listOf(mark(8, "Shared Chapter", V8ChapterMarkState.NORMAL)),
            catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(
                (1..13).map { index -> if (index == 8) "Shared Chapter" else "Chapter $index" }
            )
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(displayedChapters))
        assertEquals(V8ChapterMarkState.NORMAL.name, target.sourceIntegrityState)
        assertEquals(1, SourceEngineCatalogMarkRegistry.countMatchingBookChapters(displayedChapters))
    }

    @Test
    fun prefersDisplayedContentSourceMarkOverExactCatalogNormal() {
        val catalogSource = source("https://catalog-normal.example")
        val contentSource = source("https://content-wrong.example")
        val catalogBook = book(catalogSource, "https://catalog-normal.example/book/1")
        val contentBook = book(contentSource, "https://content-wrong.example/book/1")
        val displayedChapter = chapter(catalogBook, 8, "Shared Chapter")
        val contentChapter = chapter(contentBook, 8, "Shared Chapter")
        val bean = chapterBean(displayedChapter)

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(catalogSource.sourceUrl, catalogBook.bookUrl),
            "catalog",
            catalogSource.sourceUrl,
            catalogBook.name,
            catalogBook.author,
            listOf(mark(8, "Shared Chapter", V8ChapterMarkState.NORMAL))
        )
        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(contentSource.sourceUrl, contentBook.bookUrl),
            "content",
            contentSource.sourceUrl,
            contentBook.name,
            contentBook.author,
            listOf(mark(8, "Shared Chapter", V8ChapterMarkState.WRONG))
        )
        SourceEngineCatalogMarkRegistry.recordDisplayedContentSource(
            txtChapter(displayedChapter),
            contentChapter,
            "content"
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(listOf(bean)))
        assertEquals(V8ChapterMarkState.WRONG.name, bean.sourceIntegrityState)
    }

    @Test
    fun crossSourceHiddenTitleMarkCanFillNearbyBadTailBoundary() {
        val catalogSource = source("https://catalog-boundary.example")
        val contentSource = source("https://content-boundary.example")
        val catalogBook = book(catalogSource, "https://catalog-boundary.example/book/1")
        val contentBook = book(contentSource, "https://content-boundary.example/book/1")
        val displayedChapters = (1..12).map { index ->
            val title = if (index == 8) "Shared Chapter" else "Chapter $index"
            chapterBean(chapter(catalogBook, index, title))
        }
        val catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(
            (1..12).map { index -> if (index == 8) "Shared Chapter" else "Chapter $index" }
        )
        val target = displayedChapters[7]

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(contentSource.sourceUrl, contentBook.bookUrl),
            "content",
            contentSource.sourceUrl,
            contentBook.name,
            contentBook.author,
            listOf(mark(8, "Shared Chapter", V8ChapterMarkState.WRONG)),
            catalogIdentity = catalogIdentity
        )
        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(catalogSource.sourceUrl, catalogBook.bookUrl),
            "catalog",
            catalogSource.sourceUrl,
            catalogBook.name,
            catalogBook.author,
            listOf(
                mark(8, "Shared Chapter", V8ChapterMarkState.NORMAL),
                mark(10, "Chapter 10", V8ChapterMarkState.WRONG)
            ),
            catalogIdentity = catalogIdentity
        )

        assertEquals(2, SourceEngineCatalogMarkRegistry.applyToBookChapters(displayedChapters))
        assertEquals(V8ChapterMarkState.WRONG.name, target.sourceIntegrityState)
    }

    @Test
    fun crossSourceHiddenTitleMarkDoesNotOverrideCleanExactCatalogWithoutNearbyBadTail() {
        val catalogSource = source("https://catalog-clean.example")
        val contentSource = source("https://content-clean.example")
        val catalogBook = book(catalogSource, "https://catalog-clean.example/book/1")
        val contentBook = book(contentSource, "https://content-clean.example/book/1")
        val displayedChapters = (1..12).map { index ->
            val title = if (index == 8) "Shared Chapter" else "Chapter $index"
            chapterBean(chapter(catalogBook, index, title))
        }
        val catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(
            (1..12).map { index -> if (index == 8) "Shared Chapter" else "Chapter $index" }
        )
        val target = displayedChapters[7]

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(contentSource.sourceUrl, contentBook.bookUrl),
            "content",
            contentSource.sourceUrl,
            contentBook.name,
            contentBook.author,
            listOf(mark(8, "Shared Chapter", V8ChapterMarkState.WRONG)),
            catalogIdentity = catalogIdentity
        )
        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(catalogSource.sourceUrl, catalogBook.bookUrl),
            "catalog",
            catalogSource.sourceUrl,
            catalogBook.name,
            catalogBook.author,
            listOf(mark(8, "Shared Chapter", V8ChapterMarkState.NORMAL)),
            catalogIdentity = catalogIdentity
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(displayedChapters))
        assertEquals(V8ChapterMarkState.NORMAL.name, target.sourceIntegrityState)
    }

    @Test
    fun crossSourceHiddenTitleMarkOverridesAmbiguousExactCatalog() {
        val catalogSource = source("https://catalog-ambiguous.example")
        val contentSource = source("https://content-ambiguous.example")
        val catalogBook = book(catalogSource, "https://catalog-ambiguous.example/book/1")
        val contentBook = book(contentSource, "https://content-ambiguous.example/book/1")
        val displayedChapters = (1..12).map { index ->
            val title = if (index == 8) "Shared Chapter" else "Chapter $index"
            chapterBean(chapter(catalogBook, index, title))
        }
        val catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(
            (1..12).map { index -> if (index == 8) "Shared Chapter" else "Chapter $index" }
        )
        val target = displayedChapters[7]

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(contentSource.sourceUrl, contentBook.bookUrl),
            "content",
            contentSource.sourceUrl,
            contentBook.name,
            contentBook.author,
            listOf(mark(8, "Shared Chapter", V8ChapterMarkState.WRONG)),
            catalogIdentity = catalogIdentity
        )
        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(catalogSource.sourceUrl, catalogBook.bookUrl),
            "catalog",
            catalogSource.sourceUrl,
            catalogBook.name,
            catalogBook.author,
            listOf(mark(8, "Shared Chapter", V8ChapterMarkState.INCONCLUSIVE)),
            catalogIdentity = catalogIdentity
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(displayedChapters))
        assertEquals(V8ChapterMarkState.WRONG.name, target.sourceIntegrityState)
    }

    @Test
    fun replacesExistingBadMarkWhenV8ReturnsNormalForSameChapter() {
        val source = source("https://normal.example")
        val book = book(source, "https://normal.example/book/1")
        val bean = chapterBean(chapter(book, 8)).apply {
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.8
            sourceIntegrityReason = "cached"
        }

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "normal",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(8, V8ChapterMarkState.NORMAL))
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(listOf(bean)))
        assertEquals(V8ChapterMarkState.NORMAL.name, bean.sourceIntegrityState)
        assertEquals(0.9, bean.sourceIntegrityConfidence, 0.0)
        assertEquals(reason("test"), bean.sourceIntegrityReason)
    }

    @Test
    fun v8WrongMarkOverridesReadableContentRuntimeMarkForExactDisplayedChapter() {
        val source = source("https://runtime-readable.example")
        val book = book(source, "https://runtime-readable.example/book/1")
        val txtChapter = txtChapter(chapter(book, 8)).apply {
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.8
            sourceIntegrityReason = "v8"
        }

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "v8",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(8, V8ChapterMarkState.WRONG))
        )

        assertEquals(true, SourceEngineCatalogMarkRegistry.recordReadableContent(txtChapter))
        assertEquals(V8ChapterMarkState.NORMAL.name, txtChapter.sourceIntegrityState)
        assertEquals(1.0, txtChapter.sourceIntegrityConfidence, 0.0)
        assertEquals(reason("runtime readable content v2"), txtChapter.sourceIntegrityReason)

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyTo(listOf(txtChapter)))
        assertEquals(V8ChapterMarkState.WRONG.name, txtChapter.sourceIntegrityState)
        assertEquals(reason("test"), txtChapter.sourceIntegrityReason)
    }

    @Test
    fun readableContentOverrideDoesNotClearNeighborChapterWithSameSourceAndIndex() {
        val source = source("https://runtime-neighbor.example")
        val book = book(source, "https://runtime-neighbor.example/book/1")
        val readChapter = txtChapter(chapter(book, 8, "Chapter 8"))
        val neighbor = txtChapter(chapter(book, 9, "Chapter 9"))

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "v8",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(8, V8ChapterMarkState.WRONG), mark(9, V8ChapterMarkState.WRONG))
        )
        SourceEngineCatalogMarkRegistry.recordReadableContent(readChapter)

        assertEquals(2, SourceEngineCatalogMarkRegistry.applyTo(listOf(readChapter, neighbor)))
        assertEquals(V8ChapterMarkState.WRONG.name, readChapter.sourceIntegrityState)
        assertEquals(V8ChapterMarkState.WRONG.name, neighbor.sourceIntegrityState)
    }

    @Test
    fun persistedReadableContentOverrideIsReplacedByCachedV8WrongAfterRestart() {
        val source = source("https://runtime-persisted.example")
        val book = book(source, "https://runtime-persisted.example/book/1")
        val bean = chapterBean(chapter(book, 8)).apply {
            sourceIntegrityState = V8ChapterMarkState.NORMAL.name
            sourceIntegrityConfidence = 1.0
            sourceIntegrityReason = "runtime readable content v2"
        }

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "v8",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(8, V8ChapterMarkState.WRONG))
        )

        val stats = SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(listOf(bean))

        assertEquals(1, stats.changed)
        assertEquals(1, stats.hidden)
        assertEquals(V8ChapterMarkState.WRONG.name, bean.sourceIntegrityState)
        assertEquals(0.9, bean.sourceIntegrityConfidence, 0.0)
        assertEquals(reason("test"), bean.sourceIntegrityReason)
    }

    @Test
    fun oldRuntimeReadableContentOverrideIsReplacedByV8Wrong() {
        val source = source("https://runtime-readable-v1.example")
        val book = book(source, "https://runtime-readable-v1.example/book/1")
        val bean = chapterBean(chapter(book, 8)).apply {
            sourceIntegrityState = V8ChapterMarkState.NORMAL.name
            sourceIntegrityConfidence = 1.0
            sourceIntegrityReason = "runtime readable content"
        }

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "v8",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(8, V8ChapterMarkState.WRONG))
        )

        val stats = SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(listOf(bean))

        assertEquals(1, stats.changed)
        assertEquals(1, stats.hidden)
        assertEquals(V8ChapterMarkState.WRONG.name, bean.sourceIntegrityState)
        assertEquals(reason("test"), bean.sourceIntegrityReason)
    }

    @Test
    fun oldRuntimeContentMismatchIsReplacedByCachedV8Normal() {
        val source = source("https://runtime-mismatch-persisted.example")
        val book = book(source, "https://runtime-mismatch-persisted.example/book/1")
        val bean = chapterBean(chapter(book, 8)).apply {
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 1.0
            sourceIntegrityReason = "runtime conflicting chapter heading"
        }

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "v8",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(8, V8ChapterMarkState.NORMAL))
        )

        val stats = SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(listOf(bean))

        assertEquals(1, stats.changed)
        assertEquals(0, stats.hidden)
        assertEquals(V8ChapterMarkState.NORMAL.name, bean.sourceIntegrityState)
        assertEquals(reason("test"), bean.sourceIntegrityReason)
    }

    @Test
    fun genericNormalMarkCanStillBeReplacedByV8Wrong() {
        val source = source("https://generic-normal.example")
        val book = book(source, "https://generic-normal.example/book/1")
        val bean = chapterBean(chapter(book, 8)).apply {
            sourceIntegrityState = V8ChapterMarkState.NORMAL.name
            sourceIntegrityConfidence = 0.9
            sourceIntegrityReason = "test"
        }

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "v8",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(8, V8ChapterMarkState.WRONG))
        )

        assertEquals(1, SourceEngineCatalogMarkRegistry.applyToBookChapters(listOf(bean)))
        assertEquals(V8ChapterMarkState.WRONG.name, bean.sourceIntegrityState)
        assertEquals(reason("test"), bean.sourceIntegrityReason)
    }

    @Test
    fun applyStatsReportMatchedAndHiddenMarksEvenWhenValuesAlreadyMatch() {
        val source = source("https://stats.example")
        val book = book(source, "https://stats.example/book/1")
        val bean = chapterBean(chapter(book, 10)).apply {
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.9
            sourceIntegrityReason = reason("test")
        }

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "stats",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(10, V8ChapterMarkState.WRONG))
        )

        val stats = SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(listOf(bean))

        assertEquals(0, stats.changed)
        assertEquals(1, stats.matched)
        assertEquals(1, stats.hidden)
    }

    @Test
    fun nonStoryMarkIsPersistedInStateButNotCountedAsHidden() {
        val source = source("https://non-story-persisted.example")
        val book = book(source, "https://non-story-persisted.example/book/1")
        val txtChapter = txtChapter(chapter(book, 10, "作者感言"))
        val bean = chapterBean(chapter(book, 10, "作者感言"))

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(source.sourceUrl, book.bookUrl),
            "non-story",
            source.sourceUrl,
            book.name,
            book.author,
            listOf(mark(10, "作者感言", V8ChapterMarkState.NON_STORY))
        )

        val txtStats = SourceEngineCatalogMarkRegistry.applyToWithStats(listOf(txtChapter))
        val beanStats = SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(listOf(bean))

        assertEquals(V8ChapterMarkState.NON_STORY.name, txtChapter.sourceIntegrityState)
        assertEquals(V8ChapterMarkState.NON_STORY.name, bean.sourceIntegrityState)
        assertTrue(txtChapter.hasSourceIntegrityAnalysisMark())
        assertTrue(bean.hasSourceIntegrityAnalysisMark())
        assertFalse(txtChapter.hasHiddenSourceIntegrityMark())
        assertFalse(SourceEngineCatalogMarkRegistry.hasHiddenSourceIntegrityMark(txtChapter))
        assertFalse(bean.hasHiddenSourceIntegrityMark())
        assertEquals(0, txtStats.hidden)
        assertEquals(0, beanStats.hidden)
    }

    @Test
    fun nonStoryDoesNotOverrideNormalOrInconclusiveOrPropagateAcrossSources() {
        val catalogSource = source("https://catalog-story.example")
        val noticeSource = source("https://notice-other.example")
        val unanalyzedSource = source("https://unanalyzed-story.example")
        val catalogBook = book(catalogSource, "https://catalog-story.example/book/1")
        val noticeBook = book(noticeSource, "https://notice-other.example/book/1")
        val unanalyzedBook = book(unanalyzedSource, "https://unanalyzed-story.example/book/1")
        val catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity(
            (1..12).map { index -> if (index == 8) "Shared Notice Chapter" else "Chapter $index" }
        )
        val displayedChapters = (1..12).map { index ->
            val title = if (index == 8) "Shared Notice Chapter" else "Chapter $index"
            chapterBean(chapter(catalogBook, index, title))
        }
        val unanalyzedBean = chapterBean(chapter(unanalyzedBook, 8, "Shared Notice Chapter"))

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(noticeSource.sourceUrl, noticeBook.bookUrl),
            "notice",
            noticeSource.sourceUrl,
            noticeBook.name,
            noticeBook.author,
            listOf(mark(8, "Shared Notice Chapter", V8ChapterMarkState.NON_STORY)),
            catalogIdentity = catalogIdentity
        )
        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(catalogSource.sourceUrl, catalogBook.bookUrl),
            "catalog",
            catalogSource.sourceUrl,
            catalogBook.name,
            catalogBook.author,
            listOf(
                mark(8, "Shared Notice Chapter", V8ChapterMarkState.INCONCLUSIVE),
                mark(10, "Chapter 10", V8ChapterMarkState.WRONG)
            ),
            catalogIdentity = catalogIdentity
        )

        val stats = SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(displayedChapters)
        assertEquals(V8ChapterMarkState.INCONCLUSIVE.name, displayedChapters[7].sourceIntegrityState)
        assertEquals(1, stats.hidden)

        SourceEngineCatalogMarkRegistry.applyToBookChapters(listOf(unanalyzedBean))
        assertEquals(null, unanalyzedBean.sourceIntegrityState)
    }

    @Test
    fun updateTargetsOnlyMatchingDisplayedTxtChapters() {
        val displayedSource = source("https://displayed-target.example")
        val displayedBook = book(displayedSource, "https://displayed-target.example/book/1")
        val sameBookOtherSource = book(source("https://same-book-other-source.example"), "https://other.example/book/1")
        val otherBook = SourceBook(
            source = source("https://unrelated.example"),
            name = "Other Book",
            author = "Other Author",
            bookUrl = "https://unrelated.example/book/1",
            coverUrl = "",
            intro = "",
            kind = "",
            lastChapter = ""
        )
        val displayedChapters = listOf(txtChapter(chapter(displayedBook, 1)))

        val exactUpdate = markUpdate(displayedBook, "exact")
        val crossSourceSameBookUpdate = markUpdate(sameBookOtherSource, "same-book")
        val unrelatedUpdate = markUpdate(otherBook, "other")

        assertTrue(SourceEngineCatalogMarkRegistry.updateTargetsChapters(exactUpdate, displayedChapters))
        assertTrue(SourceEngineCatalogMarkRegistry.updateTargetsChapters(crossSourceSameBookUpdate, displayedChapters))
        assertFalse(SourceEngineCatalogMarkRegistry.updateTargetsChapters(unrelatedUpdate, displayedChapters))
    }

    private fun source(url: String): BookSource {
        val emptyRules = LegadoRuleSet("empty", emptyMap())
        return BookSource(
            sourceName = "source",
            sourceUrl = url,
            sourceGroup = null,
            sourceComment = null,
            enabled = true,
            headers = emptyMap(),
            searchUrl = null,
            ruleSearch = emptyRules,
            ruleBookInfo = emptyRules,
            ruleToc = emptyRules,
            ruleContent = emptyRules,
            diagnostics = emptyList()
        )
    }

    private fun book(source: BookSource, url: String): SourceBook {
        return SourceBook(
            source = source,
            name = "Target Book",
            author = "Target Author",
            bookUrl = url,
            coverUrl = "",
            intro = "",
            kind = "",
            lastChapter = ""
        )
    }

    private fun chapter(book: SourceBook, index: Int, title: String = "Chapter $index"): SourceChapter {
        return SourceChapter(
            source = book.source,
            book = book,
            index = index,
            name = title,
            chapterUrl = "${book.bookUrl}/$index.html"
        )
    }

    private fun chapterBean(chapter: SourceChapter): BookChapterBean {
        return BookChapterBean().apply {
            link = SourceEngineBookRoute.chapterId(chapter)
            title = chapter.name
            start = chapter.index.toLong()
        }
    }

    private fun txtChapter(chapter: SourceChapter): TxtChapter {
        return TxtChapter().apply {
            link = SourceEngineBookRoute.chapterId(chapter)
            title = chapter.name
            catalogIndex = chapter.index
        }
    }

    private fun markUpdate(book: SourceBook, label: String): SourceEngineCatalogMarkRegistry.MarkUpdate {
        return SourceEngineCatalogMarkRegistry.MarkUpdate(
            sourceBookKey = SourceEngineCatalogMarkRegistry.sourceBookKey(book.source.sourceUrl, book.bookUrl),
            sourceLabel = label,
            sourceUrl = book.source.sourceUrl,
            bookName = book.name,
            author = book.author,
            marks = emptyMap(),
            catalogIdentity = null
        )
    }

    private fun mark(index: Int, state: V8ChapterMarkState): V8ChapterMarkResult {
        return mark(index, "Chapter $index", state)
    }

    private fun mark(index: Int, title: String, state: V8ChapterMarkState): V8ChapterMarkResult {
        return V8ChapterMarkResult(
            chapterIndex = index,
            chapterTitle = title,
            state = state,
            confidence = 0.9,
            qualityType = null,
            suggestionState = null,
            action = null,
            reasons = listOf("test")
        )
    }

    private fun reason(value: String): String {
        return sourceIntegrityPersistedReason(listOf(value))
    }

    @Test
    fun v9MarksDoNotSufferCrossSourceBoundaryOverrideOrTitleLeakage() {
        val v9Source = source("https://v9-main.example")
        val otherSource = source("https://other-noisy.example")
        val v9Book = book(v9Source, "https://v9-main.example/book/1")
        val otherBook = book(otherSource, "https://other-noisy.example/book/1")
        val displayedChapters = (1..12).map { index ->
            val title = if (index == 8 || index == 9) "Chapter $index" else "Chapter $index"
            chapterBean(chapter(v9Book, index, title))
        }
        val catalogIdentity = SourceEngineCatalogMarkRegistry.catalogIdentity((1..12).map { "Chapter $it" })

        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(otherSource.sourceUrl, otherBook.bookUrl),
            "other",
            otherSource.sourceUrl,
            otherBook.name,
            otherBook.author,
            listOf(
                mark(8, "Chapter 8", V8ChapterMarkState.WRONG),
                mark(9, "Chapter 9", V8ChapterMarkState.WRONG)
            ),
            catalogIdentity = catalogIdentity
        )
        SourceEngineCatalogMarkRegistry.record(
            SourceEngineCatalogMarkRegistry.sourceBookKey(v9Source.sourceUrl, v9Book.bookUrl),
            "v9",
            v9Source.sourceUrl,
            v9Book.name,
            v9Book.author,
            listOf(
                mark(8, "Chapter 8", V8ChapterMarkState.NORMAL).copy(
                    reasons = listOf("v8 status=NORMAL type=NONE offset=null", "v9 branch=MAIN reason=main_confirmed")
                ),
                mark(10, "Chapter 10", V8ChapterMarkState.WRONG).copy(
                    reasons = listOf("v8 status=WRONG_CONFIRMED type=WHOLE_CHAPTER_FOREIGN_TEXT offset=null", "v9 branch=CIRCUIT_BROKEN reason=style_mismatch")
                )
            ),
            catalogIdentity = catalogIdentity,
            coveredChapterIndexes = setOf(8, 10)
        )

        SourceEngineCatalogMarkRegistry.applyToBookChapters(displayedChapters)
        assertEquals(V8ChapterMarkState.NORMAL.name, displayedChapters[7].sourceIntegrityState)
        assertEquals(null, displayedChapters[8].sourceIntegrityState)
        assertEquals(V8ChapterMarkState.WRONG.name, displayedChapters[9].sourceIntegrityState)
    }
}
