package com.ldp.reader.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceEngineMetadataCleanerTest {
    @Test
    fun cleanIntroDecodesEntitiesAndDropsTags() {
        val intro = "&lt;p&gt;第一段&nbsp;&amp;nbsp;第二段&lt;/p&gt;&lgt;<br>尾声"

        assertEquals("第一段 第二段 尾声", SourceEngineMetadataCleaner.cleanIntro(intro))
    }

    @Test
    fun cleanIntroRemovesReaderWrapperAndActionTail() {
        val intro = "手机阅读《剑烛大荒》无弹窗纯文字全文免费阅读 “烛龙不是龙，却是世间最后一根烛。” 下载地址 加入书架 投推荐票 直达底部"

        assertEquals(
            "“烛龙不是龙，却是世间最后一根烛。”",
            SourceEngineMetadataCleaner.cleanIntro(intro)
        )
    }

    @Test
    fun cleanIntroRemovesTrailingAuthorBookPromo() {
        val intro = "“烛龙不是龙，却是世间最后一根烛。” 爱潜水的乌贼所写的《剑烛大荒》"

        assertEquals(
            "“烛龙不是龙，却是世间最后一根烛。”",
            SourceEngineMetadataCleaner.cleanIntro(intro)
        )
    }

    @Test
    fun cleanContentKeepsReadableParagraphs() {
        val content = "第一段&nbsp;<br><p>第二段&amp;nbsp;</p><span>第三段</span>"

        assertEquals(
            listOf("第一段", "第二段", "第三段").joinToString("\n"),
            SourceEngineMetadataCleaner.cleanContent(content)
        )
    }

    @Test
    fun cleanContentRemovesLeadingEntityEqualsArtifacts() {
        val content = "&nbsp;=&nbsp;=&nbsp;=&nbsp;正文第一段<br>&nbsp;=&nbsp;=&nbsp;第二段"

        assertEquals(
            listOf("正文第一段", "第二段").joinToString("\n"),
            SourceEngineMetadataCleaner.cleanContent(content)
        )
    }

    @Test
    fun cleanContentRemovesLeadingReadContentArtifacts() {
        val content = "read_content_up();正文第一段<br>第二段"

        assertEquals(
            listOf("正文第一段", "第二段").joinToString("\n"),
            SourceEngineMetadataCleaner.cleanContent(content)
        )
    }

    @Test
    fun cleanContentRemovesFastestSiteReminderLine() {
        val content = "正文第一段<br>【记住全网最快小説站 101 看书网超贴心】<br>第二段"

        assertEquals(
            listOf("正文第一段", "第二段").joinToString("\n"),
            SourceEngineMetadataCleaner.cleanContent(content)
        )
    }

    @Test
    fun preservesKaomojiAndInequalitiesWhileStrippingStrictHtmlTagsInIntroTextAndContent() {
        val raw = """
            <!DOCTYPE html>
            <!-- 页面注释
            多行内容 -->
            <div class="box" data-meta="x>y">
            <p data-expr="a>b">主角写出 x < 5 且 y > 3 并露出 >_< 和 <3 表情。</p>
            <a href="https://example.test/read?a=1&b=2" title="k>v">点击</a> a<b && c>d
            </div>
        """.trimIndent()

        val cleanedContent = SourceEngineMetadataCleaner.cleanContent(raw)
        val cleanedIntro = SourceEngineMetadataCleaner.cleanIntro(raw)
        val cleanedText = SourceEngineMetadataCleaner.cleanText(raw)

        assertEquals(
            "主角写出 x < 5 且 y > 3 并露出 >_< 和 <3 表情。\n点击 a<b && c>d",
            cleanedContent
        )
        assertEquals("主角写出 x < 5 且 y > 3 并露出 >_< 和 <3 表情。 点击 a<b && c>d", cleanedIntro)
        assertEquals("主角写出 x < 5 且 y > 3 并露出 >_< 和 <3 表情。 点击 a<b && c>d", cleanedText)
    }

    @Test
    fun cleanContentHandlesMalformedUnclosedTagsWithoutBacktrackingHang() {
        val malformed = "<div data-x=\"unclosed " + "attr ".repeat(2_000) + "正文片段"
        val startedNs = System.nanoTime()
        val cleaned = SourceEngineMetadataCleaner.cleanContent(malformed)
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L

        assertEquals(malformed.trim(), cleaned)
        assertTrue("Expected fast linear scan (<500ms), took ${elapsedMs}ms", elapsedMs < 500L)
    }
}
