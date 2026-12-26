package com.ldp.reader.sourceengine.legado

import org.junit.Assert.assertEquals
import org.junit.Test

class LegadoJsonRuleEvaluatorTest {
    private val evaluator = LegadoRuleEvaluator()

    @Test
    fun jsonListSupportsLeadingDotExistsFilter() {
        val context = evaluator.parseBody(
            """
            [
              {"title":"第一集","id":1},
              {"id":2},
              {"title":"第二集","id":3}
            ]
            """.trimIndent(),
            "https://audio.example/catalog"
        )

        val nodes = evaluator.list(".[?(@.title)]", context)

        assertEquals(2, nodes.size)
        assertEquals("第一集", evaluator.string("title", nodes[0]))
        assertEquals("3", evaluator.string("id", nodes[1]))
    }

    @Test
    fun jsonStringSupportsLeadingDotField() {
        val context = evaluator.parseBody("""{"url":"https://cdn.example/1.mp3"}""", "https://audio.example")
        val node = evaluator.list("$", context).single()

        assertEquals("https://cdn.example/1.mp3", evaluator.string(".url", node))
    }

    @Test
    fun jsonListSupportsFallbackPathCandidates() {
        val context = evaluator.parseBody(
            """{"info":{"episodes":{"music":[{"name":"片尾曲"}]}}}""",
            "https://audio.example/catalog"
        )

        val nodes = evaluator.list("$.info.episodes.episode[*]||$.info.episodes.music[*]", context)

        assertEquals(1, nodes.size)
        assertEquals("片尾曲", evaluator.string("$.name", nodes.single()))
    }

    @Test
    fun jsonTemplateSupportsFallbackPathCandidates() {
        val context = evaluator.parseBody(
            """{"info":{"sound":{"id":7788}}}""",
            "https://audio.example/catalog"
        )
        val node = evaluator.list("$", context).single()

        val value = evaluator.string(
            "https://audio.example/sound/{{$.sound_id||$.info.sound.id}}",
            node
        )

        assertEquals("https://audio.example/sound/7788", value)
    }

    @Test
    fun jsonPathSupportsRecursiveObjectWildcard() {
        val context = evaluator.parseBody(
            """
            {"result":{"docs":{"a":{"title":"凡人修仙传"},"b":{"title":"凡人修仙传之仙界篇"}}}}
            """.trimIndent(),
            "https://audio.example/search"
        )

        val nodes = evaluator.list("$..docs.*", context)

        assertEquals(listOf("凡人修仙传", "凡人修仙传之仙界篇"), nodes.map { evaluator.string("$.title", it) })
    }

    @Test
    fun strictJsonPathOnHtmlReturnsEmptyInsteadOfCssParseFailure() {
        val context = evaluator.parseBody(
            """<html><body>server error</body></html>""",
            "https://audio.example/search"
        )

        val nodes = evaluator.list("$.data.content[*]", context)

        assertEquals(0, nodes.size)
    }

    @Test
    fun pureJsTemplateLiteralCanRenderJsonTemplateValues() {
        val context = evaluator.parseBody("""{"id":12345}""", "https://audio.example/catalog")
        val node = evaluator.list("$", context).single()

        val value = evaluator.string(
            """
            @js:
            `../chapter?force=false&id={{$.id}}&offset=0&viewId=`
            """.trimIndent(),
            node
        )

        assertEquals("../chapter?force=false&id=12345&offset=0&viewId=", value)
    }

    @Test
    fun templateUsesBookVariableDefaultValue() {
        val context = evaluator.parseBody("""{"item_id":"abc","source":"酷我","tab":"听书"}""", "https://audio.example/catalog")
        val node = evaluator.list("$", context).single()

        val value = evaluator.string(
            "/content?item_id={{$.item_id}}&tone_id={{String(book.getVariable('custom')) || '4'}}",
            node
        )

        assertEquals("/content?item_id=abc&tone_id=4", value)
    }

    @Test
    fun templateReadsStoredBookVariableValue() {
        val context = evaluator.parseBody("""{"item_id":"abc"}""", "https://audio.example/catalog")
        val node = evaluator.list("$", context).single()
        node.variables["custom"] = "7"

        val value = evaluator.string(
            "/content?item_id={{$.item_id}}&tone_id={{String(book.getVariable('custom')) || '4'}}",
            node
        )

        assertEquals("/content?item_id=abc&tone_id=7", value)
    }

    @Test
    fun htmlExtractorKeepsSelfClosingImageTags() {
        val context = evaluator.parseBody(
            """<div class="epContent"><img src="/1.jpg"><img data-src="/2.webp"></div>""",
            "https://comic.example/chapter/1"
        )
        val node = evaluator.list(".epContent", context).single()

        assertEquals(
            """<img src="/1.jpg">""" + "\n" + """<img data-src="/2.webp">""",
            evaluator.string("img@html", node)
        )
    }

    @Test
    fun textSelectorMatchesInnermostElementWithoutHtmlAncestorPollution() {
        val context = evaluator.parseBody(
            """
            <html><body>
              <div class="wrapper">
                <div class="pager">
                  <a href="/book/1/index.html">查看完整目录</a>
                  <a href="/book/1/p2.html">下一页</a>
                </div>
              </div>
            </body></html>
            """.trimIndent(),
            "https://novel.example/book/1/p1.html"
        )
        val root = LegadoRuleEvaluator.RuleNode(
            json = null,
            element = context.document,
            baseUrl = context.baseUrl
        )

        assertEquals("/book/1/p2.html", evaluator.string("text.下一页.0@href", root))
        assertEquals("/book/1/index.html", evaluator.string("text.查看完整目录.0@href", root))
    }

    @Test
    fun listSupportsLeadingMinusReversePrefix() {
        val context = evaluator.parseBody(
            """
            <div class="list">
              <dl>
                <dd><a href="/3.html">第3章</a></dd>
                <dd><a href="/2.html">第2章</a></dd>
                <dd><a href="/1.html">第1章</a></dd>
              </dl>
            </div>
            """.trimIndent(),
            "https://novel.example/book/1/"
        )

        val cssReversed = evaluator.list("-.list dd a", context)
        assertEquals(listOf("第1章", "第2章", "第3章"), cssReversed.map { evaluator.string("text", it) })

        val tagReversed = evaluator.list("-tag.dd", context)
        assertEquals(listOf("/1.html", "/2.html", "/3.html"), tagReversed.map { evaluator.string("tag.a@href", it) })
    }

    @Test
    fun evaluatesCommonXPathRulesAndSafelyReturnsEmptyOnUnsupportedXPath() {
        val context = evaluator.parseBody(
            """
            <html>
              <head>
                <meta property="og:novel:book_name" content="凡人修仙传"/>
              </head>
              <body>
                <div id="list">
                  <dl>
                    <dd><a href="/ch/1.html">第一章 山边小村</a></dd>
                    <dd><a href="/ch/2.html">第二章 青牛镇</a></dd>
                  </dl>
                </div>
                <div class="nav"><a href="/ch/1_2.html">下一页</a></div>
              </body>
            </html>
            """.trimIndent(),
            "https://novel.example/book/1/"
        )
        val root = LegadoRuleEvaluator.RuleNode(
            json = null,
            element = context.document,
            baseUrl = context.baseUrl
        )

        assertEquals("凡人修仙传", evaluator.string("""//meta[@property="og:novel:book_name"]/@content""", root))
        assertEquals("/ch/1_2.html", evaluator.string("""//a[contains(text(),"下一页")]/@href""", root))

        val chapters = evaluator.list("""//div[@id="list"]//dd/a""", context)
        assertEquals(2, chapters.size)
        assertEquals("第一章 山边小村", evaluator.string("text", chapters[0]))
        assertEquals("/ch/2.html", evaluator.string("./@href", chapters[1]))

        assertEquals(0, evaluator.list("//broken[[[axis::unknown(((", context).size)
        assertEquals("", evaluator.string("//broken[[[axis::unknown(((", root))
    }
}
