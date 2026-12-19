package com.ldp.reader.widget.page

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.StringReader
import java.nio.charset.StandardCharsets
import kotlin.math.min

class V9HotReplacePaginationTest {

    @Test
    fun keepsUserAnchoredOnPageZeroWhenHealthyPrefixIsExtendedWithGraftedSuffix() {
        val chapter = TxtChapter().apply {
            start = 5L
            link = "ch-5"
            title = "第6章 竹林试剑"
        }
        val prefixLines = listOf(
            "清晨雾气逐渐散去，林渊背着剑匣走出青云宗幽静竹林。",
            "苏晴抱剑迎上前来，低声提醒他留意长老殿外阵盘异动。",
            "两人沿着青石古道缓步进入偏厅，铜灯在风中微微摇晃。",
            "石壁上刻满古朴剑诀，映照出几道深浅不一的陈年痕迹。"
        )
        val graftedSuffixLines = (1..12).map { idx ->
            "后续修补第${idx}段：林渊将焚天灵剑置于石案中央，阵纹依次点亮灵光四溢。"
        }
        val spec = paginationSpec(visibleHeight = 45, bodyBreakCount = 28)

        val prefixPages = ReaderChapterPaginator.paginate(
            chapter = chapter,
            reader = BufferedReader(StringReader(prefixLines.joinToString("\n"))),
            spec = spec
        )
        assertTrue("Prefix should occupy >= 2 pages", prefixPages.size >= 2)

        val updatedText = (prefixLines + graftedSuffixLines).joinToString("\n")
        val result = PageLoader.hotRepageKeepingPrefixAnchor(
            chapter = chapter,
            updatedText = updatedText,
            previousPages = prefixPages,
            currentPagePosition = 0,
            spec = spec
        )

        assertEquals(0, result.anchoredPagePosition)
        assertTrue(result.pages.size > prefixPages.size)
        assertEquals(prefixPages[0].lines, result.pages[0].lines)
    }

    @Test
    fun keepsMidPrefixPageAnchorIntactWithoutJumpingWhenSuffixGrows() {
        val chapter = TxtChapter().apply {
            start = 8L
            link = "ch-8"
            title = "第9章 试炼开启"
        }
        val prefixLines = listOf(
            "第一段山巅钟声悠扬响起，外门弟子齐聚广场等候点卯。",
            "第二段执事长老翻开名册，逐一核对各峰弟子的木牌编号。",
            "第三段林渊站定在队列左侧，目光扫过石阶下涌动的人潮。",
            "第四段苏晴压低嗓音交代待会儿入谷之后切莫单独冒进。",
            "第五段山风吹拂松针沙沙作响，雾气中隐约露出青石门楼。",
            "第六段众人整装待发，只待鼓声三响便一道跨入试炼古道。"
        )
        val graftedSuffixLines = (1..10).map { idx ->
            "正统续篇第${idx}节：试炼峡谷之内寒潭幽深，古剑残碑隐隐共鸣。"
        }
        val spec = paginationSpec(visibleHeight = 45, bodyBreakCount = 26)

        val prefixPages = ReaderChapterPaginator.paginate(
            chapter = chapter,
            reader = BufferedReader(StringReader(prefixLines.joinToString("\n"))),
            spec = spec
        )
        assertTrue("Expected at least 3 pages for prefix, got ${prefixPages.size}", prefixPages.size >= 3)

        val readingPageIndex = 2
        val readingPageFirstLine = prefixPages[readingPageIndex].lines!!.first()
        val updatedText = (prefixLines + graftedSuffixLines).joinToString("\n")

        val result = PageLoader.hotRepageKeepingPrefixAnchor(
            chapter = chapter,
            updatedText = updatedText,
            previousPages = prefixPages,
            currentPagePosition = readingPageIndex,
            spec = spec
        )

        assertEquals(readingPageIndex, result.anchoredPagePosition)
        assertEquals(
            readingPageFirstLine,
            result.pages[result.anchoredPagePosition].lines!!.first()
        )
        assertTrue(result.pages.size > prefixPages.size)
    }

    @Test
    fun pageLoaderNetPageLoaderAndReadActivityWireHotReplaceWithoutBreakingContracts() {
        val pageLoader = readSource("src/main/java/com/ldp/reader/widget/page/PageLoader.kt")
        val netPageLoader = readSource("src/main/java/com/ldp/reader/widget/page/NetPageLoader.kt")
        val readActivity = readSource("src/main/java/com/ldp/reader/ui/activity/ReadActivity.kt")

        val hotReplacePos = pageLoader.indexOf("open fun hotReplaceCurrentChapterContent(")
        val clearAdjPos = pageLoader.indexOf("private fun clearAdjacentPageCaches()")
        val repagePos = pageLoader.indexOf("private fun repageCurrentChapterFromCachedText(")
        assertTrue(repagePos > 0)
        assertTrue(clearAdjPos > repagePos)
        assertTrue("hotReplace must live outside repage..clearAdjacent contract span", hotReplacePos > clearAdjPos)

        assertTrue(netPageLoader.contains("override fun hotReplaceCurrentChapterContent(chapterIndex: Int, updatedText: String): Boolean"))
        assertTrue(readActivity.contains("viewModel.chapterHotReplaceEvents.observe(this)"))
        assertTrue(readActivity.contains("mPageLoader?.hotReplaceCurrentChapterContent("))
    }

    private fun paginationSpec(visibleHeight: Int, bodyBreakCount: Int): ReaderChapterPaginationSpec {
        return ReaderChapterPaginationSpec(
            visibleHeight = visibleHeight,
            titleLineHeight = 10,
            bodyLineHeight = 10,
            titleInterval = 0,
            bodyInterval = 0,
            titleParagraphSpacing = 0,
            bodyParagraphSpacing = 0,
            breakTitle = { text -> min(text.length, 80) },
            breakBody = { text -> min(text.length, bodyBreakCount) },
            formatBodyParagraph = ReaderBodyParagraphFormatter::format
        )
    }

    private fun readSource(relativePath: String): String {
        val candidates = listOf(File(relativePath), File("app/$relativePath"))
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Source file not found from ${File(".").absolutePath}: $relativePath")
        return file.readText(StandardCharsets.UTF_8)
    }
}
