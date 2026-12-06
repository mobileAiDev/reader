package com.ldp.reader.ui.activity

import com.ldp.reader.model.bean.BookSearchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SearchViewModelTest {
    @Test
    fun readingReadinessChangesThePublishedSearchStateKey() {
        val provisional = searchResult(
            routeId = "source://same-route",
            title = "斗破苍穹",
            author = "天蚕土豆",
            readingReady = false
        )
        val readable = searchResult(
            routeId = "source://same-route",
            title = "斗破苍穹",
            author = "天蚕土豆",
            readingReady = true
        )

        assertNotEquals(
            SearchViewModel.searchResultsStateKey(listOf(provisional)),
            SearchViewModel.searchResultsStateKey(listOf(readable))
        )
    }

    @Test
    fun completedBackgroundPreparationUnlocksTheMatchingVisibleResult() {
        val prepared = searchResult(
            routeId = "source://prepared",
            title = "斗破苍穹",
            author = "天蚕土豆",
            readingReady = false
        )
        val other = searchResult(
            routeId = "source://other",
            title = "斗罗大陆",
            author = "唐家三少",
            readingReady = false
        )

        val updated = SearchViewModel.markSearchResultReadingReady(
            books = listOf(prepared, other),
            preparedBook = prepared
        )

        assertEquals(listOf(true, false), updated.map { it.readingReady })
        assertEquals(listOf("source://prepared", "source://other"), updated.map { it.routeId })
    }


    @Test
    fun progressiveSearchResultsAppendLaterDifferentBookInsteadOfReplacingVisibleBook() {
        val target = searchResult(
            routeId = "source://target",
            title = "灵源仙路",
            author = "春雾煮茶"
        )
        val containedTitleBook = searchResult(
            routeId = "source://contained",
            title = "源仙路",
            author = "萧不鸣"
        )

        val merged = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(target),
            next = listOf(containedTitleBook)
        )

        assertEquals(
            listOf("灵源仙路" to "春雾煮茶", "源仙路" to "萧不鸣"),
            merged.map { it.title to it.author }
        )
    }

    @Test
    fun progressiveSearchResultsUpgradeSameVisibleBookInPlace() {
        val withoutCover = searchResult(
            routeId = "source://target-a",
            title = "灵源仙路",
            author = "春雾煮茶",
            cover = "",
            sourceCount = 3
        )
        val withCover = searchResult(
            routeId = "source://target-b",
            title = "灵源仙路",
            author = "春雾煮茶",
            cover = "file:///cover.jpg",
            sourceCount = 1
        )

        val merged = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(withoutCover),
            next = listOf(withCover)
        )

        assertEquals(listOf("source://target-b"), merged.map { it.routeId })
        assertEquals(listOf("file:///cover.jpg"), merged.map { it.cover })
        assertEquals(listOf(3), merged.map { it.sourceCount })
    }

    @Test
    fun progressiveSearchResultsDoNotDowngradeSameVisibleBookMetadata() {
        val richResult = searchResult(
            routeId = "source://target-rich",
            title = "凡人修仙传",
            author = "忘语",
            cover = "https://img.example/fanren.jpg",
            desc = "一个普通山村小子，偶然下进入到当地江湖小门派。"
        )
        val sparseResult = searchResult(
            routeId = "source://target-sparse",
            title = "凡人修仙传",
            author = "忘语",
            cover = "",
            desc = ""
        )

        val merged = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(richResult),
            next = listOf(sparseResult)
        )

        assertEquals(listOf("source://target-rich"), merged.map { it.routeId })
        assertEquals(listOf("https://img.example/fanren.jpg"), merged.map { it.cover })
        assertEquals(
            listOf("一个普通山村小子，偶然下进入到当地江湖小门派。"),
            merged.map { it.desc }
        )
        assertEquals(
            listOf(listOf("https://img.example/fanren.jpg")),
            merged.map { it.coverCandidates }
        )
    }

    @Test
    fun readableRouteReplacesRicherProvisionalRouteWithoutDowngradingMetadata() {
        val provisional = searchResult(
            routeId = "source://provisional-rich",
            title = "斗破苍穹",
            author = "天蚕土豆",
            cover = "https://img.example/doupo.jpg",
            desc = "这里是完整简介",
            readingReady = false
        )
        val readable = searchResult(
            routeId = "source://catalog-backed",
            title = "斗破苍穹",
            author = "天蚕土豆",
            cover = "",
            desc = "",
            readingReady = true
        )

        val merged = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(provisional),
            next = listOf(readable)
        )

        assertEquals("source://catalog-backed", merged.single().routeId)
        assertEquals("https://img.example/doupo.jpg", merged.single().cover)
        assertEquals("这里是完整简介", merged.single().desc)
        assertEquals(true, merged.single().readingReady)
    }

    @Test
    fun laterProvisionalUpdateCannotReplaceAnAlreadyReadableRoute() {
        val readable = searchResult(
            routeId = "source://catalog-backed",
            title = "斗破苍穹",
            author = "天蚕土豆",
            readingReady = true
        )
        val latePreview = searchResult(
            routeId = "source://late-preview",
            title = "斗破苍穹",
            author = "天蚕土豆",
            cover = "https://img.example/doupo.jpg",
            readingReady = false
        )

        val merged = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(readable),
            next = listOf(latePreview)
        )

        assertEquals("source://catalog-backed", merged.single().routeId)
        assertEquals(true, merged.single().readingReady)
        assertEquals("https://img.example/doupo.jpg", merged.single().cover)
    }

    @Test
    fun progressiveSearchResultsKeepExistingCoverCandidateWhenRouteUpdates() {
        val earlyResult = searchResult(
            routeId = "source://target-early",
            title = "凡人修仙传",
            author = "忘语",
            cover = "https://www.3yt.la/DownFiles/Book/BookCover/55015.gif",
            desc = "早期简介"
        )
        val laterResult = searchResult(
            routeId = "source://target-later",
            title = "凡人修仙传",
            author = "忘语",
            cover = "https://www.cxzz958.com/files/article/image/0/306/306s.jpg",
            desc = "后续简介"
        )

        val merged = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(earlyResult),
            next = listOf(laterResult)
        )

        assertEquals("source://target-later", merged.first().routeId)
        assertEquals("https://www.3yt.la/DownFiles/Book/BookCover/55015.gif", merged.first().cover)
        assertEquals("后续简介", merged.first().desc)
        assertEquals(
            listOf(
                "https://www.3yt.la/DownFiles/Book/BookCover/55015.gif",
                "https://www.cxzz958.com/files/article/image/0/306/306s.jpg"
            ),
            merged.first().coverCandidates
        )
    }

    @Test
    fun progressiveSearchResultsKeepXianluAndXiantuAsDifferentBooks() {
        val xianlu = searchResult(
            routeId = "source://xianlu",
            title = "灵源仙路",
            author = "春雾煮茶"
        )
        val xiantu = searchResult(
            routeId = "source://xiantu",
            title = "灵源仙途",
            author = "春雾煮茶"
        )

        val merged = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(xianlu),
            next = listOf(xiantu)
        )

        assertEquals(
            listOf("灵源仙路" to "春雾煮茶", "灵源仙途" to "春雾煮茶"),
            merged.map { it.title to it.author }
        )
    }

    @Test
    fun visibleSearchResultsKeepEarlierDifferentBookWhenFinalResultIsNarrower() {
        val target = searchResult(
            routeId = "source://target-final",
            title = "灵源仙路",
            author = "春雾煮茶"
        )
        val containedTitleBook = searchResult(
            routeId = "source://contained",
            title = "源仙路",
            author = "萧不鸣"
        )
        val finalTarget = searchResult(
            routeId = "source://target-final-updated",
            title = "灵源仙路",
            author = "春雾煮茶",
            cover = "file:///final-cover.jpg"
        )

        val merged = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(target, containedTitleBook),
            next = listOf(finalTarget)
        )

        assertEquals(
            listOf("灵源仙路" to "春雾煮茶", "源仙路" to "萧不鸣"),
            merged.map { it.title to it.author }
        )
        assertEquals("source://target-final-updated", merged.first().routeId)
    }

    @Test
    fun visibleSearchResultsPromoteTheReadableExactTitleFirst() {
        // V2: visible rows no longer re-sort by source count; the readable exact-title book is the one
        // allowed exception (this was the original "仙都 shows 仙都传说 first" regression).
        val contained = searchResult(
            routeId = "source://xiandu-contained",
            title = "仙都传说",
            author = "仙都黄龙",
            sourceCount = 1
        )
        val exact = searchResult(
            routeId = "source://xiandu-exact",
            title = "仙都",
            author = "陈猿",
            sourceCount = 8
        )

        val merged = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(contained),
            next = listOf(contained, exact),
            query = "仙都"
        )

        assertEquals(
            listOf("仙都" to "陈猿", "仙都传说" to "仙都黄龙"),
            merged.map { it.title to it.author }
        )
        assertEquals(listOf(8, 1), merged.map { it.sourceCount })
    }

    @Test
    fun visibleRowsKeepTheirPositionWhenALaterBookHasMoreSources() {
        val first = searchResult(routeId = "source://a", title = "青山", author = "会说话的肘子", sourceCount = 2)
        val second = searchResult(routeId = "source://b", title = "青山不改", author = "某作者", sourceCount = 1)
        val popularNewcomer = searchResult(routeId = "source://c", title = "青山绿水", author = "另一作者", sourceCount = 9)
        val firstMoreSources = searchResult(routeId = "source://a2", title = "青山", author = "会说话的肘子", sourceCount = 1)

        val merged = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(first, second),
            next = listOf(popularNewcomer, second, firstMoreSources),
            query = "青山绿"
        )

        assertEquals(
            listOf("青山", "青山不改", "青山绿水"),
            merged.map { it.title }
        )
        assertEquals(2, merged.first().sourceCount)
    }

    @Test
    fun exactReadableTitleIsPromotedOnlyOnce() {
        val other = searchResult(routeId = "source://other", title = "诡秘之主同人", author = "甲", sourceCount = 3)
        val exactPending = searchResult(
            routeId = "source://exact-pending",
            title = "诡秘之主",
            author = "爱潜水的乌贼",
            readingReady = false
        )
        val exactReady = searchResult(routeId = "source://exact-ready", title = "诡秘之主", author = "爱潜水的乌贼")

        val pendingMerge = SearchViewModel.mergeVisibleSearchResults(
            previous = listOf(other),
            next = listOf(other, exactPending),
            query = "诡秘之主"
        )
        assertEquals(listOf("诡秘之主同人", "诡秘之主"), pendingMerge.map { it.title })

        val readyMerge = SearchViewModel.mergeVisibleSearchResults(
            previous = pendingMerge,
            next = listOf(exactReady),
            query = "诡秘之主"
        )
        assertEquals(listOf("诡秘之主", "诡秘之主同人"), readyMerge.map { it.title })

        val laterNewcomer = searchResult(routeId = "source://new", title = "诡秘之主2", author = "乙", sourceCount = 10)
        val stableMerge = SearchViewModel.mergeVisibleSearchResults(
            previous = readyMerge,
            next = listOf(laterNewcomer),
            query = "诡秘之主"
        )
        assertEquals(listOf("诡秘之主", "诡秘之主同人", "诡秘之主2"), stableMerge.map { it.title })
    }

    private fun searchResult(
        routeId: String,
        title: String,
        author: String,
        cover: String = "",
        desc: String = "",
        sourceCount: Int = 0,
        readingReady: Boolean = true
    ): BookSearchResult {
        return BookSearchResult().apply {
            this.routeId = routeId
            this.title = title
            this.author = author
            this.cover = cover
            this.desc = desc
            this.sourceCount = sourceCount
            this.readingReady = readingReady
        }
    }
}
