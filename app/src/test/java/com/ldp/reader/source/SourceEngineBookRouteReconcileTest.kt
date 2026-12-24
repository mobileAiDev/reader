package com.ldp.reader.source

import com.ldp.reader.sourceengine.legado.LegadoRuleSet
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.BookSourceType
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceChapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SourceEngineBookRouteReconcileTest {

    @Test
    fun reconcilesMismatchedRouteToSingleSourceChapterLinksPreservingMetadata() {
        val oldSource = source("http://m.92xs.info")
        val newSource = source("http://www.wensang.net")
        val oldBook = SourceBook(
            source = oldSource,
            name = "我在修仙界万古长青",
            author = "快餐店",
            bookUrl = "http://m.92xs.info/book/86928.html",
            coverUrl = "https://img.example/cover.jpg",
            intro = "长青修仙简介",
            kind = "仙侠",
            lastChapter = "第533章 旧源末章"
        )
        val oldRoute = SourceEngineBookRoute.bookId(
            oldBook,
            coverCandidates = listOf("https://img.example/alt.jpg")
        )
        val activeBook = SourceBook(
            source = newSource,
            name = "我在修仙界万古长青",
            author = "快餐店",
            bookUrl = "http://www.wensang.net/book/259706/",
            coverUrl = "",
            intro = "",
            kind = "",
            lastChapter = ""
        )
        val chapterLinks = (0 until 3).map { idx ->
            SourceEngineBookRoute.chapterId(
                SourceChapter(
                    source = newSource,
                    book = activeBook,
                    index = idx,
                    name = "第${idx + 1}章",
                    chapterUrl = "http://www.wensang.net/book/259706/$idx.html"
                )
            )
        }

        val reconciled = SourceEngineBookRoute.reconcileRouteIdWithChapterLinks(
            currentRouteId = oldRoute,
            chapterLinks = chapterLinks,
            fallbackLastChapter = "第525章 现源末章"
        )!!

        assertNotEquals(oldRoute, reconciled)
        val payload = SourceEngineBookRoute.decodeBookId(reconciled)
        assertEquals("http://www.wensang.net", payload.sourceUrl)
        assertEquals("http://www.wensang.net/book/259706/", payload.bookUrl)
        assertEquals("https://img.example/cover.jpg", payload.coverUrl)
        assertEquals("长青修仙简介", payload.intro)
        assertEquals("仙侠", payload.kind)
        assertEquals("第525章 现源末章", payload.lastChapter)
        assertEquals(
            listOf("https://img.example/cover.jpg", "https://img.example/alt.jpg"),
            payload.coverCandidates
        )
    }

    @Test
    fun leavesMatchingRouteUnchanged() {
        val src = source("http://www.wensang.net")
        val book = SourceBook(
            source = src,
            name = "测试书",
            author = "作者",
            bookUrl = "http://www.wensang.net/book/1/",
            coverUrl = "https://img.example/a.jpg",
            intro = "简介",
            kind = "仙侠",
            lastChapter = "第1章"
        )
        val route = SourceEngineBookRoute.bookId(book)
        val chapterLinks = listOf(
            SourceEngineBookRoute.chapterId(
                SourceChapter(src, book, 0, "第1章", "http://www.wensang.net/book/1/0.html")
            )
        )

        assertEquals(
            route,
            SourceEngineBookRoute.reconcileRouteIdWithChapterLinks(route, chapterLinks)
        )
    }

    @Test
    fun leavesRouteUnchangedForMultiSourceOrNonSourceEngineLinks() {
        val srcA = source("https://a.example")
        val srcB = source("https://b.example")
        val bookA = SourceBook(srcA, "书名", "作者", "https://a.example/1", "", "", "", "")
        val bookB = SourceBook(srcB, "书名", "作者", "https://b.example/1", "", "", "", "")
        val routeA = SourceEngineBookRoute.bookId(bookA)
        val mixedLinks = listOf(
            SourceEngineBookRoute.chapterId(SourceChapter(srcA, bookA, 0, "第1章", "https://a.example/1/0")),
            SourceEngineBookRoute.chapterId(SourceChapter(srcB, bookB, 1, "第2章", "https://b.example/1/1"))
        )

        assertEquals(
            routeA,
            SourceEngineBookRoute.reconcileRouteIdWithChapterLinks(routeA, mixedLinks)
        )
        assertEquals(
            routeA,
            SourceEngineBookRoute.reconcileRouteIdWithChapterLinks(routeA, listOf("https://plain.example/ch1"))
        )
        assertEquals(
            routeA,
            SourceEngineBookRoute.reconcileRouteIdWithChapterLinks(routeA, emptyList())
        )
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
