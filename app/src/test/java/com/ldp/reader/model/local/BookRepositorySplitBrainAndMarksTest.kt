package com.ldp.reader.model.local

import com.ldp.reader.model.bean.BookChapterBean
import com.ldp.reader.model.bean.CollBookBean
import com.ldp.reader.model.objectbox.MyObjectBox
import com.ldp.reader.model.objectbox.ObjectBoxBookStore
import com.ldp.reader.source.SourceEngineBookRoute
import com.ldp.reader.source.SourceEngineCatalogMarkRegistry
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.legado.LegadoRuleSet
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.BookSourceType
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceChapter
import com.ldp.reader.utils.BookIdentity
import io.objectbox.BoxStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BookRepositorySplitBrainAndMarksTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var boxStore: BoxStore? = null

    @After
    fun tearDown() {
        boxStore?.close()
    }

    @Test
    fun collBooksWithReconciledRoutesHealsAndPersistsSplitBrainRoute() {
        val store = newBoxStore("reconcile-split-brain")
        val repository = BookRepository(store, cachedBookDeleter = {}, readingProgressClearer = {})
        val oldSource = source("http://m.92xs.info")
        val activeSource = source("http://www.wensang.net")
        val title = "我在修仙界万古长青"
        val author = "快餐店"
        val shelfId = BookIdentity.sourceEngineShelfId(title, author)
        val oldRoute = SourceEngineBookRoute.bookId(
            SourceBook(oldSource, title, author, "http://m.92xs.info/book/86928.html", "https://img/c.jpg", "intro", "", "第533章")
        )
        val activeBook = SourceBook(activeSource, title, author, "http://www.wensang.net/book/259706/", "", "", "", "")
        val activeChapters = (0 until 3).map { idx -> chapterBean(shelfId, activeSource, activeBook, idx, "第${idx + 1}章") }

        val bookStore = ObjectBoxBookStore(store)
        bookStore.saveCollBook(
            CollBookBean().apply {
                set_id(shelfId)
                this.title = title
                this.author = author
                bookIdInBiquge = oldRoute
                chaptersCount = activeChapters.size
                lastChapter = activeChapters.last().title
            }
        )
        bookStore.replaceBookChapters(shelfId, activeChapters)

        val reconciledBooks = repository.collBooksWithReconciledRoutes()
        val reconciledPayload = SourceEngineBookRoute.decodeBookId(reconciledBooks.single().bookIdInBiquge!!)
        assertEquals("http://www.wensang.net", reconciledPayload.sourceUrl)
        assertEquals("http://www.wensang.net/book/259706/", reconciledPayload.bookUrl)

        val persisted = ObjectBoxBookStore(store).getCollBook(shelfId)!!
        val persistedPayload = SourceEngineBookRoute.decodeBookId(persisted.bookIdInBiquge!!)
        assertEquals("http://www.wensang.net", persistedPayload.sourceUrl)
        assertEquals("http://www.wensang.net/book/259706/", persistedPayload.bookUrl)
    }

    @Test
    fun emptyChapterSaveDoesNotOverwriteStoredRouteOrCatalogMetadata() {
        val store = newBoxStore("keep-stored-route-on-empty")
        val repository = BookRepository(store, cachedBookDeleter = {}, readingProgressClearer = {})
        val oldSource = source("http://m.92xs.info")
        val activeSource = source("http://www.wensang.net")
        val title = "原来我是仙道天骄"
        val author = "测试作者"
        val shelfId = BookIdentity.sourceEngineShelfId(title, author)
        val activeBook = SourceBook(activeSource, title, author, "http://www.wensang.net/book/314522/", "", "", "", "")
        val activeRoute = SourceEngineBookRoute.bookId(activeBook)
        val activeChapters = (0 until 2).map { idx -> chapterBean(shelfId, activeSource, activeBook, idx, "第${idx + 1}章") }

        repository.saveCollBook(
            CollBookBean().apply {
                set_id(shelfId)
                this.title = title
                this.author = author
                bookIdInBiquge = activeRoute
                chaptersCount = activeChapters.size
                lastChapter = activeChapters.last().title
                setBookChapters(activeChapters)
            }
        )
        val savedLatch = CountDownLatch(1)
        repository.saveBookChaptersWithAsync(activeChapters, onSuccess = savedLatch::countDown)
        assertTrue(savedLatch.await(5, TimeUnit.SECONDS))

        val incomingEmpty = CollBookBean().apply {
            set_id(shelfId)
            this.title = title
            this.author = author
            bookIdInBiquge = SourceEngineBookRoute.bookId(
                SourceBook(oldSource, title, author, "http://m.92xs.info/book/142446.html", "", "", "", "第345章")
            )
            chaptersCount = 345
            lastChapter = "第345章"
        }
        repository.saveCollBook(incomingEmpty)

        val stored = repository.getCollBook(shelfId)!!
        assertEquals(activeRoute, stored.bookIdInBiquge)
        assertEquals(2, stored.chaptersCount)
        assertEquals("第2章", stored.lastChapter)
    }

    @Test
    fun updateSourceIntegrityMarksMatchesExactSourceKeyAndTitleWhenCatalogSizeDiffers() {
        val store = newBoxStore("update-marks-exact-source")
        val bookStore = ObjectBoxBookStore(store)
        val activeSource = source("http://www.wensang.net")
        val otherSource = source("http://m.92xs.info")
        val title = "黄昏分界"
        val author = "黑山老鬼"
        val shelfId = BookIdentity.sourceEngineShelfId(title, author)
        val activeBook = SourceBook(activeSource, title, author, "http://www.wensang.net/book/1/", "", "", "", "")
        val chapters = listOf(
            chapterBean(shelfId, activeSource, activeBook, 0, "第1章 开始"),
            chapterBean(shelfId, activeSource, activeBook, 1, "第2章 乱码章")
        )
        bookStore.replaceBookChapters(shelfId, chapters)

        val otherBookKey = SourceEngineBookRoute.sourceBookKey(otherSource.sourceUrl, "http://m.92xs.info/book/1/")
        val activeBookKey = SourceEngineBookRoute.sourceBookKey(activeBook)
        val wrongMark = V8ChapterMarkResult(
            chapterIndex = 1,
            chapterTitle = "第2章 乱码章",
            state = V8ChapterMarkState.WRONG,
            confidence = 0.99,
            qualityType = null,
            suggestionState = null,
            action = null,
            reasons = listOf("v9 soup=0.99")
        )
        val otherUpdated = bookStore.updateSourceIntegrityMarks(
            bookId = shelfId,
            sourceBookKey = otherBookKey,
            marksByIndex = mapOf(1 to wrongMark),
            catalogIdentity = SourceEngineCatalogMarkRegistry.CatalogIdentity(2, "第1章 开始", "第2章 乱码章", "d")
        )
        assertEquals(0, otherUpdated)
        assertNull(bookStore.getBookChapters(shelfId)[1].sourceIntegrityState)

        val mismatchedTitleUpdated = bookStore.updateSourceIntegrityMarks(
            bookId = shelfId,
            sourceBookKey = activeBookKey,
            marksByIndex = mapOf(1 to wrongMark.copy(chapterTitle = "第2章 不同标题")),
            catalogIdentity = SourceEngineCatalogMarkRegistry.CatalogIdentity(5, "第1章 开始", "第5章", "d")
        )
        assertEquals(0, mismatchedTitleUpdated)
        assertNull(bookStore.getBookChapters(shelfId)[1].sourceIntegrityState)

        val updated = bookStore.updateSourceIntegrityMarks(
            bookId = shelfId,
            sourceBookKey = activeBookKey,
            marksByIndex = mapOf(1 to wrongMark),
            catalogIdentity = SourceEngineCatalogMarkRegistry.CatalogIdentity(5, "第1章 开始", "第5章", "d")
        )
        assertEquals(1, updated)
        val persisted = bookStore.getBookChapters(shelfId)
        assertNull(persisted[0].sourceIntegrityState)
        assertEquals("WRONG", persisted[1].sourceIntegrityState)
        assertEquals(0.99, persisted[1].sourceIntegrityConfidence, 0.0001)
    }

    private fun newBoxStore(name: String): BoxStore {
        return MyObjectBox.builder()
            .directory(temporaryFolder.newFolder(name))
            .build()
            .also { boxStore = it }
    }

    private fun chapterBean(
        shelfId: String,
        source: BookSource,
        book: SourceBook,
        index: Int,
        title: String
    ): BookChapterBean {
        return BookChapterBean().apply {
            id = "ch-$index"
            bookId = shelfId
            this.title = title
            link = SourceEngineBookRoute.chapterId(
                SourceChapter(source, book, index, title, "${book.bookUrl}$index.html")
            )
            start = index.toLong()
        }
    }

    private fun source(url: String): BookSource {
        return BookSource(
            sourceName = "测试源",
            sourceUrl = url,
            sourceType = BookSourceType.TEXT,
            sourceGroup = null,
            sourceComment = null,
            enabled = true,
            headers = emptyMap(),
            searchUrl = "$url/search?q={{key}}",
            ruleSearch = LegadoRuleSet(
                "search",
                mapOf("bookList" to "div.item", "name" to "a@text", "bookUrl" to "a@href")
            ),
            ruleBookInfo = LegadoRuleSet("bookInfo", emptyMap()),
            ruleToc = LegadoRuleSet(
                "toc",
                mapOf("chapterList" to "ul.toc li a", "chapterName" to "text", "chapterUrl" to "href")
            ),
            ruleContent = LegadoRuleSet("content", mapOf("content" to "div.content@html")),
            diagnostics = emptyList()
        )
    }
}
