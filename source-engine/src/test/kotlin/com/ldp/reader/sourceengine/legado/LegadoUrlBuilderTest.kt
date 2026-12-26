package com.ldp.reader.sourceengine.legado

import com.ldp.reader.sourceengine.model.BookSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegadoUrlBuilderTest {
    private val builder = LegadoUrlBuilder()

    @Test
    fun encodesSearchUrlKeyWithConfiguredCharset() {
        val request = builder.buildRequest(
            source = source(),
            rawSearchUrl = "/search.php?searchkey={{key}},{\"charset\":\"gbk\"}",
            keyword = "我在",
            page = 1
        )

        assertEquals("gbk", request.charset)
        assertTrue(request.url.contains("searchkey=%CE%D2%D4%DA"))
        assertFalse(request.url.contains("%E6%88%91%E5%9C%A8"))
    }

    @Test
    fun encodesPostBodyKeyWithConfiguredCharset() {
        val request = builder.buildRequest(
            source = source(),
            rawSearchUrl = "/e/search/index.php,{\"charset\":\"gb2312\",\"method\":\"POST\",\"body\":\"keyboard={{key}}&show=title\"}",
            keyword = "我在",
            page = 1
        )

        assertEquals("POST", request.method)
        assertEquals("gb2312", request.charset)
        assertEquals("keyboard=%CE%D2%D4%DA&show=title", request.body)
    }

    @Test
    fun rendersTraditionalKeywordTemplateWithConfiguredCharset() {
        val request = builder.buildRequest(
            source = source(),
            rawSearchUrl = "/modules/article/wap_search.php,{\"charset\":\"big5\",\"method\":\"POST\",\"body\":\"type=articlename&searchkey={{java.s2t(key)}}\"}",
            keyword = "我在修仙界万古长青",
            page = 1
        )

        assertEquals("big5", request.charset)
        assertEquals(
            "type=articlename&searchkey=%A7%DA%A6%62%AD%D7%A5%50%AC%C9%B8%55%A5%6A%AA%F8%AB%43",
            request.body
        )
    }

    @Test
    fun supportsConditionalPaginationAndPageArithmeticTemplates() {
        val page1 = builder.buildRequest(
            source = source(),
            rawSearchUrl = "/list<,_{{page}}>.html?offset={{(page-1)*20}}&prev={{page-1}}&next={{page+1}}&q={{key}}",
            keyword = "凡人",
            page = 1
        )
        val page3 = builder.buildRequest(
            source = source(),
            rawSearchUrl = "/list<,_{{page}}>.html?offset={{(page-1)*20}}&prev={{page-1}}&next={{page+1}}&q={{key}}",
            keyword = "凡人",
            page = 3
        )

        assertEquals("https://example.org/list.html?offset=0&prev=0&next=2&q=%E5%87%A1%E4%BA%BA", page1.url)
        assertEquals("https://example.org/list_3.html?offset=40&prev=2&next=4&q=%E5%87%A1%E4%BA%BA", page3.url)
    }

    @Test
    fun serializesJsonObjectBodyAndSetsJsonContentTypeAutomatically() {
        val request = builder.buildRequest(
            source = source(),
            rawSearchUrl = """/api/search,{"method":"POST","body":{"key":"{{key}}","offset":{{(page-1)*20}}}}""",
            keyword = "斗破苍穹",
            page = 2
        )

        assertEquals("POST", request.method)
        assertEquals("""{"key":"斗破苍穹","offset":20}""", request.body)
        assertEquals("application/json; charset=UTF-8", request.headers["Content-Type"])
    }

    @Test
    fun infersGb18030EncodingFromUrlHintAndPrioritizesResponseCharsetOverRequestCharset() {
        val request = builder.buildRequest(
            source = source(),
            rawSearchUrl = "/modules/article/search.php?ie=gbk&searchkey={{key}}",
            keyword = "我在",
            page = 1
        )
        assertTrue(request.url.contains("searchkey=%CE%D2%D4%DA"))

        val utf8HtmlBytes = """<html><head><meta charset="utf-8"></head><body>斗破苍穹</body></html>"""
            .toByteArray(Charsets.UTF_8)
        assertEquals(
            """<html><head><meta charset="utf-8"></head><body>斗破苍穹</body></html>""",
            HttpCharsetSupport.decodeBody(utf8HtmlBytes, contentTypeHeader = "text/html", requestCharset = "gbk")
        )

        val gbkBytes = "<html><body>第一章 陨落的天才</body></html>"
            .toByteArray(java.nio.charset.Charset.forName("GB18030"))
        assertEquals(
            "<html><body>第一章 陨落的天才</body></html>",
            HttpCharsetSupport.decodeBody(gbkBytes, contentTypeHeader = "text/html", requestCharset = null)
        )
    }

    private fun source(): BookSource {
        return BookSource(
            sourceName = "fixture",
            sourceUrl = "https://example.org",
            sourceGroup = null,
            sourceComment = null,
            enabled = true,
            headers = emptyMap(),
            searchUrl = null,
            ruleSearch = LegadoRuleSet("ruleSearch", emptyMap()),
            ruleBookInfo = LegadoRuleSet("ruleBookInfo", emptyMap()),
            ruleToc = LegadoRuleSet("ruleToc", emptyMap()),
            ruleContent = LegadoRuleSet("ruleContent", emptyMap()),
            diagnostics = emptyList()
        )
    }
}
