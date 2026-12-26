package com.ldp.reader.sourceengine.legado

import com.ldp.reader.sourceengine.EngineResult
import com.ldp.reader.sourceengine.model.BookSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AoaostarMassRuleCompatibilityTest {
    private val urlBuilder = LegadoUrlBuilder()
    private val evaluator = LegadoRuleEvaluator(urlBuilder)
    private val importer = LegadoSourceImporter()

    @Test
    fun evaluatesAoaostarTopComplexLegadoRuleTemplatesAccurately() {
        // 1. Classic Biquge TOC with 6 top "最新章节" decoy <dd> items + main chapter list
        val biqugeTocHtml = """
            <html>
              <head>
                <title>凡人修仙传最新章节列表</title>
                <meta property="og:novel:book_name" content="凡人修仙传"/>
                <meta property="og:novel:author" content="忘语"/>
              </head>
              <body>
                <div class="bookbox">
                  <h3>废案副标题</h3>
                  <h3>凡人修仙传</h3>
                </div>
                <div class="bookbox">
                  <h3>仙界篇</h3>
                </div>
                <div id="info">
                  <p>作者：忘语</p>
                  <p>字数：747万字</p>
                  <p>总字数：7471200</p>
                </div>
                <dl id="list">
                  <dt>《凡人修仙传》最新章节（提示：已启用缓存技术）</dt>
                  <dd><a href="/12_12345/906.html" title="第906章 最新6">第906章 最新6【求月票】</a></dd>
                  <dd><a href="/12_12345/905.html">第905章 最新5</a></dd>
                  <dd><a href="/12_12345/904.html">第904章 最新4</a></dd>
                  <dd><a href="/12_12345/903.html">第903章 最新3</a></dd>
                  <dd><a href="/12_12345/902.html">第902章 最新2</a></dd>
                  <dd><a href="/12_12345/901.html">第901章 最新1</a></dd>
                  <dt>《凡人修仙传》正文卷</dt>
                  <dd><a href="/12_12345/1.html" title="第一章 山边小村（完整标题）">第一章 山边小村【精校版】</a></dd>
                  <dd><a href="/12_12345/2.html" title="第二章 青牛镇">第二章 青牛镇（求收藏）</a></dd>
                  <dd><a href="/12_12345/3.html" title="第三章 七玄门">第三章 七玄门【二合一】</a></dd>
                </dl>
              </body>
            </html>
        """.trimIndent()
        val tocContext = evaluator.parseBody(biqugeTocHtml, "https://www.biquge.example/12_12345/")
        val tocRoot = LegadoRuleEvaluator.RuleNode(
            json = null,
            element = tocContext.document,
            baseUrl = tocContext.baseUrl
        )

        // Template 1: Colon multi-index exclusion + inline ##regex cleanup
        assertEquals(
            "第一章 山边小村\n第二章 青牛镇（求收藏）\n第三章 七玄门",
            evaluator.string("id.list@tag.dd!0:1:2:3:4:5@tag.a@text##【.*】", tocRoot)
        )
        val skippedDecoyNodes = evaluator.list("id.list@tag.dd!0:1:2:3:4:5", tocContext)
        assertEquals(3, skippedDecoyNodes.size)
        assertEquals(
            "第一章 山边小村",
            evaluator.string("tag.a@text##【.*】", skippedDecoyNodes[0])
        )

        // Template 2: Positive + negative signed index chain
        assertEquals(
            "凡人修仙传",
            evaluator.string("class.bookbox.0@tag.h3.-1@text", tocRoot)
        )

        // Template 3: @css: prefix with Jsoup :gt(6) pseudo-selector + @href (and +@css:)
        assertEquals(
            "/12_12345/1.html\n/12_12345/2.html\n/12_12345/3.html",
            evaluator.string("@css:#list dd:gt(6) a@href", tocRoot)
        )
        assertEquals(3, evaluator.list("+@css:#list dd:gt(6) a", tocContext).size)

        // Template 4: XPath position()>6 + text()
        assertEquals(
            "第一章 山边小村【精校版】\n第二章 青牛镇（求收藏）\n第三章 七玄门【二合一】",
            evaluator.string("""//dl[@id="list"]/dd[position()>6]/a/text()""", tocRoot)
        )

        // Template 5: XPath following-sibling:: axis + negative index //dt[-1] + /@content()
        val siblingChapters = evaluator.list("""//dl[@id="list"]/dt[2]/following-sibling::dd/a""", tocContext)
        assertEquals(3, siblingChapters.size)
        assertEquals("/12_12345/1.html", evaluator.string("./@href", siblingChapters[0]))
        assertEquals(
            "/12_12345/1.html\n/12_12345/2.html\n/12_12345/3.html",
            evaluator.string("""//dt[-1]/following-sibling::dd/a/@href""", tocRoot)
        )
        assertEquals(
            "忘语",
            evaluator.string("""//meta[@property="og:novel:author"]/@content()""", tocRoot)
        )

        // Template 6: Leading ## raw-HTML regex + ### first-match-only extraction + inline @js: suffix
        assertEquals(
            "747万字",
            evaluator.string("##字数：([^<]+)##$1###", tocRoot)
        )
        assertEquals(
            "7471200字",
            evaluator.string("##总字数：([^<]+)<##$1###@js:result+'字'", tocRoot)
        )

        // Template 7: Contextual @title (attribute on <a> vs <title> tag under <head>)
        assertEquals(
            "第一章 山边小村（完整标题）",
            evaluator.string("tag.a@title", skippedDecoyNodes[0])
        )
        assertEquals(
            "凡人修仙传最新章节列表",
            evaluator.string("tag.head@title", tocRoot)
        )

        // 2. Bracket indexing, slicing, reverse slicing, `children`, extended @attr, || + ##, && + ##, %%
        val richCmsHtml = """
            <html><body>
              <div class="search-row">
                <div><img src="/lazy.gif" data-src="/covers/123456.jpg" data-lazy="/covers/lazy.jpg" _src="/covers/under.jpg" alt="凡人封面"/></div>
                <div>
                  <div><h3><a href="/book/123456/">凡人修仙传</a></h3></div>
                  <div><span>作者</span><span>忘语 | 仙侠</span></div>
                </div>
              </div>
              <div class="s1">[仙侠修真]</div>
              <div class="book-data">
                <span>点击：999</span>
                <span>仙侠 747万字</span>
                <span>冗余</span>
              </div>
              <div class="book-last-update">更新于2026-05-18 12:30:00</div>
              <div class="fl_list">
                <div class="header">表头排除</div>
                <div class="item"><a href="/b/1">第一本书</a></div>
                <div class="item"><a href="/b/2">第二本书</a></div>
                <div class="item"><a href="/b/3">第三本书</a></div>
              </div>
              <div id="chapter-body" class="chapter-content">
                前缀说明<p>第一段正文</p><p>第二段正文</p>小说屋最新章节！
              </div>
              <table><tbody><tr>
                <td><li>第1章</li><li>第4章</li></td>
                <td><li>第2章</li><li>第5章</li></td>
                <td><li>第3章</li></td>
              </tr></tbody></table>
              <div class="bilingual">
                <p class="line_en">Hello</p><p class="line_en">World</p>
                <p class="line_cn" title="你好"></p><p class="line_cn" title="世界"></p>
              </div>
            </body></html>
        """.trimIndent()
        val richCtx = evaluator.parseBody(richCmsHtml, "https://cms.example/")
        val richRoot = LegadoRuleEvaluator.RuleNode(null, richCtx.document, richCtx.baseUrl)

        // Template 8: Relative @XPath: without leading // or ./
        val rowNode = evaluator.list("class.search-row", richCtx).single()
        assertEquals("忘语 | 仙侠", evaluator.string("@XPath:div[2]/div[2]/span[2]/text()", rowNode))
        assertEquals("/book/123456/", evaluator.string("@XPath:div[2]/div[1]/h3/a/@href", rowNode))

        // Template 9: ### URL ID capture-and-rewrite (and non-match returning "")
        assertEquals(
            "https://images.shoujixs.net/123/123456/123456s.jpg",
            evaluator.string(
                """class.search-row@tag.a@href##.+\D((\d+)\d{3})\D##https://images.shoujixs.net/$2/$1/$1s.jpg###""",
                richRoot
            )
        )
        assertEquals(
            "",
            evaluator.string(
                """class.fl_list@tag.a.0@href##.+\D((\d+)\d{3})\D##https://images.shoujixs.net/$2/$1/$1s.jpg###""",
                richRoot
            )
        )

        // Template 10: Regex containing || (e.g. `\||仙侠` escaped pipe inside alternation, must not split as fallback ||!) & fallback a||b##regex
        assertEquals("仙侠修真", evaluator.string("""class.s1@text##\[|\]""", richRoot))
        assertEquals(
            "忘语",
            evaluator.string("""@XPath:div[2]/div[2]/span[2]/text()##\||仙侠""", rowNode)
        )
        assertEquals(
            "前缀说明\n<p>第一段正文</p>\n<p>第二段正文</p>",
            evaluator.string("id.htmlContent@html||class.chapter-content@html##小说屋.*最新章节！", richRoot)
        )

        // Template 11: && combined rule with per-item ##\s.* filter (must not wipe 2nd item!)
        assertEquals(
            "仙侠\n2026-05-18",
            evaluator.string(""".book-data span.-2@text&&.book-last-update@text##更新于|\s.*""", richRoot)
        )

        // Template 12: `children`, bracket indices [0], [-1], slices [1:2], reverse [-1:0], exclusion [!0]
        assertEquals(
            listOf("第一本书", "第二本书", "第三本书"),
            evaluator.list("class.fl_list@children!0", richCtx).map { evaluator.string("tag.a@text", it) }
        )
        assertEquals("第一本书", evaluator.string(".fl_list .item[0]@a@text", richRoot))
        assertEquals("第三本书", evaluator.string(".fl_list .item[-1]@a@text", richRoot))
        assertEquals("第二本书\n第三本书", evaluator.string(".fl_list .item[1:2]@a@text", richRoot))
        assertEquals(
            "第三本书\n第二本书\n第一本书",
            evaluator.string(".fl_list .item[-1:0]@a@text", richRoot)
        )
        assertEquals("第二本书\n第三本书", evaluator.string(".fl_list .item[!0]@a@text", richRoot))

        // Template 13: %% interleave in list() and string()
        val interleavedChapters = evaluator.list("tbody@td.0@li%%tbody@td.1@li%%tbody@td.2@li", richCtx)
        assertEquals(
            listOf("第1章", "第2章", "第3章", "第4章", "第5章"),
            interleavedChapters.map { evaluator.string("text", it) }
        )
        assertEquals(
            "Hello\n你好\nWorld\n世界",
            evaluator.string(".line_en@text%%.line_cn@title", richRoot)
        )

        // Template 14: Extended @attr extractors (@ownText, @all, @data-src, @data-lazy, @_src, @alt)
        assertEquals("前缀说明小说屋最新章节！", evaluator.string("id.chapter-body@ownText", richRoot))
        assertTrue(evaluator.string("class.s1@all", richRoot).startsWith("""<div class="s1">"""))
        assertEquals("/covers/123456.jpg", evaluator.string("img@data-src", richRoot))
        assertEquals("/covers/lazy.jpg", evaluator.string("img@data-lazy", richRoot))
        assertEquals("/covers/under.jpg", evaluator.string("img@_src", richRoot))
        assertEquals("凡人封面", evaluator.string("img@alt", richRoot))

        // Template 15: Inline @js: prefix/replace & AllInOne ':regex' list extraction
        assertEquals(
            "https://www.23sk.net/book/123456/",
            evaluator.string("class.search-row@h3@tag.a.0@href@js:'https://www.23sk.net'+result", richRoot)
        )
        val allInOneNodes = evaluator.list(""":href="(/b/\d+)">([^<]+)""", richCtx)
        assertEquals(3, allInOneNodes.size)
        assertEquals("/b/1", evaluator.string("$1", allInOneNodes[0]))
        assertEquals("第一本书", evaluator.string("$2", allInOneNodes[0]))

        // 3. JSONPath chained @$, fallback ||, root $[*], slices [:2] / [1:], {$.xxx}, {{$.xxx##regex}}
        val jsonPayload = """
            {
              "code": 0,
              "bookName": "回退书名",
              "data": {
                "bookId": 8899,
                "hot_num": "热度值9850",
                "pornRateDesc": "评分(9.6)",
                "cover": "https://cdn.example/cover.jpg?x=1",
                "list": [
                  {"title": "凡人修仙传", "chapterId": 101},
                  {"title": "仙逆", "chapterId": 102},
                  {"title": "求魔", "chapterId": 103}
                ]
              }
            }
        """.trimIndent()
        val jsonCtx = evaluator.parseBody(jsonPayload, "https://api.example/")
        val jsonRoot = LegadoRuleEvaluator.RuleNode(jsonCtx.json, null, jsonCtx.baseUrl)

        assertEquals(
            "凡人修仙传\n仙逆\n求魔",
            evaluator.string("$.data.list[*]@$.title||$.bookName", jsonRoot)
        )
        assertEquals(
            "回退书名",
            evaluator.string("$.data.missing[*]@$.title||$.bookName", jsonRoot)
        )
        assertEquals(
            "凡人修仙传\n仙逆",
            evaluator.string("$.data.list[:2]@$.title", jsonRoot)
        )
        assertEquals(
            "仙逆\n求魔",
            evaluator.string("$.data.list[1:]@$.title", jsonRoot)
        )
        val firstItemNode = evaluator.list("$.data.list[*]", jsonCtx).first()
        assertEquals(
            "/api/book/8899/ch/101",
            evaluator.string("/api/book/{$.bookId}/ch/{{$.chapterId}}", LegadoRuleEvaluator.RuleNode(
                json = evaluator.parseBody("""{"bookId":8899,"chapterId":101}""", "https://api.example/").json,
                element = null,
                baseUrl = "https://api.example/"
            ))
        )
        assertEquals(
            "9850 | 9.6",
            evaluator.string("""{{$.data.hot_num##热度值}} | {{$.data.pornRateDesc##\((.*)\)##$1###}}""", jsonRoot)
        )
        assertEquals(
            "https://cdn.example/cover.jpg!cover-400",
            evaluator.string("""$.data.cover@js:result.replace(/\.(jpg|JPG).*/g,".$1!cover-400")""", jsonRoot)
        )

        val rootArrayCtx = evaluator.parseBody(
            """[{"title":"卷一","url":"/v1"},{"title":"卷二","url":"/v2"}]""",
            "https://api.example/"
        )
        assertEquals(2, evaluator.list("$[*]", rootArrayCtx).size)
        assertEquals(
            "/v1",
            evaluator.string("$[0].url", LegadoRuleEvaluator.RuleNode(rootArrayCtx.json, null, rootArrayCtx.baseUrl))
        )

        // 4. LegadoUrlBuilder single-quoted POST, unquoted JSON template, header case override, relative URLs, webView strip
        val baseSource = BookSource(
            sourceName = "UrlTorture",
            sourceUrl = "https://www.torture-novel.org#tag",
            sourceGroup = null,
            sourceComment = null,
            enabled = true,
            headers = mapOf("User-Agent" to "Desktop-UA", "Accept" to "*/*"),
            searchUrl = null,
            ruleSearch = LegadoRuleSet("ruleSearch", emptyMap()),
            ruleBookInfo = LegadoRuleSet("ruleBookInfo", emptyMap()),
            ruleToc = LegadoRuleSet("ruleToc", emptyMap()),
            ruleContent = LegadoRuleSet("ruleContent", emptyMap()),
            diagnostics = emptyList()
        )

        val singleQuotedPost = urlBuilder.buildRequest(
            source = baseSource,
            rawSearchUrl = "{{cookie.removeCookie(source.getKey())}}modules/article/search.php,{'charset':'gbk','method':'POST','body':'searchkey={{ key }}&page={{ page }}','headers':{'user-agent':'Mobile-UA'}}",
            keyword = "我在",
            page = 2
        )
        assertEquals("POST", singleQuotedPost.method)
        assertEquals("gbk", singleQuotedPost.charset)
        assertEquals("https://www.torture-novel.org/modules/article/search.php", singleQuotedPost.url)
        assertEquals("searchkey=%CE%D2%D4%DA&page=2", singleQuotedPost.body)
        assertEquals(1, singleQuotedPost.headers.keys.count { it.equals("user-agent", ignoreCase = true) })
        assertEquals("Mobile-UA", singleQuotedPost.headers["user-agent"])

        val unquotedJsonPost = urlBuilder.buildRequest(
            source = baseSource,
            rawSearchUrl = """/v1/search/do_search,{"method":"POST","body":{"keyword":{{key}},"page_index":{{page}},"page_size":20}}""",
            keyword = "凡人",
            page = 3
        )
        assertEquals("POST", unquotedJsonPost.method)
        assertEquals("""{"keyword":"凡人","page_index":3,"page_size":20}""", unquotedJsonPost.body)

        val explicitEncode = urlBuilder.buildRequest(
            source = baseSource,
            rawSearchUrl = """/s.php?q={{java.encodeURI(key,"gbk")}}""",
            keyword = "我在",
            page = 1
        )
        assertTrue(explicitEncode.url.endsWith("/s.php?q=%CE%D2%D4%DA"))

        // Query-only relative URL preserves current path filename; webView hint is stripped while POST config is kept
        assertEquals(
            "https://www.torture-novel.org/book/123.html?page=2",
            urlBuilder.resolveUrl("https://www.torture-novel.org/book/123.html", "?page=2")
        )
        assertEquals(
            "https://cdn.torture-novel.org/img/1.jpg",
            urlBuilder.resolveUrl("https://www.torture-novel.org/book/123.html", "//cdn.torture-novel.org/img/1.jpg")
        )
        assertEquals(
            "https://www.torture-novel.org/book/123/1.html",
            urlBuilder.resolveUrl("https://www.torture-novel.org/book/123/", """1.html,{'webView': true}""")
        )
        assertEquals(
            "https://www.torture-novel.org/modules/article/search.php",
            urlBuilder.buildRequest(
                source = baseSource,
                rawSearchUrl = """{{u=source.getKey().match(/([^\#]+)\#/)[1];cookie.removeCookie(u);u}}/modules/article/search.php""",
                keyword = "我在",
                page = 1
            ).url
        )
    }

    @Test
    fun executesFullSearchDetailTocAndContentPipelineWithComplexAoaostarRules() {
        val source = BookSource(
            sourceName = "Aoaostar Torture Biquge",
            sourceUrl = "https://www.torture-biquge.org#aoaostar",
            sourceGroup = "优质书源",
            sourceComment = null,
            enabled = true,
            headers = mapOf("User-Agent" to "Desktop-Default"),
            searchUrl = "{{cookie.removeCookie(source.getKey())}}modules/article/search.php,{'charset':'utf-8','method':'POST','body':'searchkey={{ key }}','headers':{'user-agent':'Mobile-Override'}}",
            ruleSearch = LegadoRuleSet(
                "ruleSearch",
                mapOf(
                    "bookList" to "@css:.search-list .row",
                    "name" to "class.bookbox.0@tag.h3.-1@text",
                    "author" to """@XPath:div[1]/span[1]/text()##作者：|\s*\|.*""",
                    "kind" to """class.s1@text##\[|\]""",
                    "bookUrl" to """tag.a.0@href##$##,{'webView': true}""",
                    "coverUrl" to """tag.a.0@href##.+\D((\d+)\d{3})\D##https://img.torture-biquge.org/$2/$1/$1s.jpg###"""
                )
            ),
            ruleBookInfo = LegadoRuleSet(
                "ruleBookInfo",
                mapOf(
                    "name" to """//meta[@property="og:novel:book_name"]/@content()""",
                    "author" to "##作者：([^<]+)##$1###",
                    "kind" to """.book-data span.-2@text&&.book-last-update@text##更新于|\s.*""",
                    "intro" to "id.intro@ownText",
                    "tocUrl" to "@css:a.all-toc@href"
                )
            ),
            ruleToc = LegadoRuleSet(
                "ruleToc",
                mapOf(
                    "chapterList" to "id.list@tag.dd!0:1:2:3:4:5",
                    "chapterName" to "tag.a@text##【.*】",
                    "chapterUrl" to "tag.a@href",
                    "nextTocUrl" to "text.下一页@href"
                )
            ),
            ruleContent = LegadoRuleSet(
                "ruleContent",
                mapOf(
                    "content" to "id.missing@html||class.chapter-content@p@textNodes##小说屋.*最新章节！"
                )
            ),
            diagnostics = emptyList()
        )

        val responses = mapOf(
            "POST https://www.torture-biquge.org/modules/article/search.php body=searchkey=%E5%87%A1%E4%BA%BA" to """
                <html><body>
                  <div class="search-list">
                    <div class="row">
                      <a href="/book/123456/"><img data-src="/lazy.jpg"/></a>
                      <div>
                        <div class="bookbox"><h3>旧标题</h3><h3>凡人修仙传</h3></div>
                        <span>作者：忘语 | 连载</span>
                        <span class="s1">[仙侠修真]</span>
                      </div>
                    </div>
                  </div>
                </body></html>
            """.trimIndent(),
            "GET https://www.torture-biquge.org/book/123456/" to """
                <html>
                  <head><meta property="og:novel:book_name" content="凡人修仙传"/></head>
                  <body>
                    <div><span>作者：忘语</span></div>
                    <div class="book-data"><span>点击</span><span>仙侠 747万字</span><span>冗余</span></div>
                    <div class="book-last-update">更新于2026-05-20 09:00</div>
                    <div id="intro">一个普通山村小子修仙的故事。<span>内嵌广告</span></div>
                    <a class="all-toc" href="catalog.html">查看目录</a>
                  </body>
                </html>
            """.trimIndent(),
            "GET https://www.torture-biquge.org/book/123456/catalog.html" to """
                <html><body>
                  <dl id="list">
                    <dd><a href="906.html">最新6</a></dd>
                    <dd><a href="905.html">最新5</a></dd>
                    <dd><a href="904.html">最新4</a></dd>
                    <dd><a href="903.html">最新3</a></dd>
                    <dd><a href="902.html">最新2</a></dd>
                    <dd><a href="901.html">最新1</a></dd>
                    <dd><a href="1.html">第一章 山边小村【精校】</a></dd>
                    <dd><a href="2.html">第二章 青牛镇【求票】</a></dd>
                  </dl>
                  <a href="?page=2">下一页</a>
                </body></html>
            """.trimIndent(),
            "GET https://www.torture-biquge.org/book/123456/catalog.html?page=2" to """
                <html><body>
                  <dl id="list">
                    <dd><a href="906.html">最新6</a></dd>
                    <dd><a href="905.html">最新5</a></dd>
                    <dd><a href="904.html">最新4</a></dd>
                    <dd><a href="903.html">最新3</a></dd>
                    <dd><a href="902.html">最新2</a></dd>
                    <dd><a href="901.html">最新1</a></dd>
                    <dd><a href="3.html">第三章 七玄门【大章】</a></dd>
                  </dl>
                </body></html>
            """.trimIndent(),
            "GET https://www.torture-biquge.org/book/123456/1.html" to """
                <html><body>
                  <div class="chapter-content">
                    <p>二愣子睁大着双眼，直直望着茅草和烂泥糊成的黑屋顶。小说屋最新章节！</p>
                    <p>在他身边紧挨着的另一人，是二哥韩铸，酣睡得十分香甜。</p>
                  </div>
                </body></html>
            """.trimIndent()
        )

        val engine = LegadoSourceEngine(
            fetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequest): HttpResponse {
                    val key = if (request.method == "POST") {
                        assertEquals("Mobile-Override", request.headers["user-agent"])
                        assertFalse(request.headers.containsKey("User-Agent"))
                        "POST ${request.url} body=${request.body.orEmpty()}"
                    } else {
                        assertEquals("Desktop-Default", request.headers["User-Agent"])
                        "GET ${request.url}"
                    }
                    val body = responses[key] ?: error("Unexpected request: $key")
                    return HttpResponse(request.url, body)
                }
            }
        )

        val searchResult = (engine.search(listOf(source), "凡人", maxSources = 1) as EngineResult.Success).value
        val book = searchResult.books.single()
        assertEquals("凡人修仙传", book.name)
        assertEquals("忘语", book.author)
        assertEquals("仙侠修真", book.kind)
        assertEquals("https://www.torture-biquge.org/book/123456/", book.bookUrl)
        assertEquals("https://img.torture-biquge.org/123/123456/123456s.jpg", book.coverUrl)

        val detail = (engine.getBookDetail(book) as EngineResult.Success).value
        assertEquals("凡人修仙传", detail.name)
        assertEquals("忘语", detail.author)
        assertEquals("仙侠\n2026-05-20", detail.kind)
        assertEquals("一个普通山村小子修仙的故事。", detail.intro)
        assertEquals("https://www.torture-biquge.org/book/123456/catalog.html", detail.tocUrl)

        val chapters = (engine.getChapterList(detail) as EngineResult.Success).value
        assertEquals(
            listOf("第一章 山边小村", "第二章 青牛镇", "第三章 七玄门"),
            chapters.map { it.name }
        )
        assertEquals("https://www.torture-biquge.org/book/123456/1.html", chapters[0].chapterUrl)

        val content = (engine.getContent(chapters[0]) as EngineResult.Success).value
        assertTrue(content.contains("二愣子睁大着双眼"))
        assertFalse(content.contains("小说屋"))
    }

    @Test
    fun replaysRealCorpusSourcesAcrossCmsDomAndJsonFixturesWithZeroUncaughtExceptions() {
        val corpusFiles = ArrayList<File>()
        locateCandidatesJson()?.let { corpusFiles.add(it) }

        val extraDirProp = System.getProperty("legado.extraCorpusDir")
            ?.takeIf { it.isNotBlank() }
            ?: System.getenv("LEGADO_EXTRA_CORPUS_DIR")?.takeIf { it.isNotBlank() }
        if (extraDirProp != null) {
            val dir = File(extraDirProp)
            if (dir.isDirectory) {
                dir.listFiles { f ->
                    f.isFile && f.name.endsWith(".json") && f.name != "aoaostar_clean_text_sources.json"
                }?.sortedBy { it.name }?.let { corpusFiles.addAll(it) }
            }
        }

        if (corpusFiles.isEmpty()) {
            // Skip gracefully only if candidates JSON does not exist in an isolated build environment
            return
        }

        val allSources = ArrayList<BookSource>(16_000)
        for (file in corpusFiles) {
            when (val imported = importer.importJson(file.readText(Charsets.UTF_8))) {
                is EngineResult.Success -> allSources.addAll(imported.value.sources)
                is EngineResult.Failure -> Unit
            }
        }
        assertTrue("Expected >= 6,500 real sources loaded, got ${allSources.size}", allSources.size >= 6_500)

        val htmlSearchDom = evaluator.parseBody(REALISTIC_CMS_SEARCH_AND_DETAIL_HTML, "https://www.cms-fixture.org/search/")
        val htmlTocDom = evaluator.parseBody(REALISTIC_CMS_TOC_AND_CONTENT_HTML, "https://www.cms-fixture.org/book/12345/")
        val jsonObjectDom = evaluator.parseBody(REALISTIC_JSON_OBJECT_PAYLOAD, "https://api.cms-fixture.org/v1/")
        val jsonArrayDom = evaluator.parseBody(REALISTIC_JSON_ARRAY_PAYLOAD, "https://api.cms-fixture.org/v1/")

        val domContexts = listOf(htmlSearchDom, htmlTocDom, jsonObjectDom, jsonArrayDom)
        val rootNodes = domContexts.map { ctx ->
            LegadoRuleEvaluator.RuleNode(
                json = ctx.json,
                element = ctx.document,
                baseUrl = ctx.baseUrl,
                variables = mutableMapOf("url" to ctx.baseUrl, "bookUrl" to ctx.baseUrl, "bid" to "12345")
            )
        }

        var evaluatedSearchUrls = 0
        var evaluatedListRules = 0
        var matchedListRules = 0
        var evaluatedStringRules = 0
        var matchedStringRules = 0
        val uncaughtErrors = ArrayList<String>()

        for (source in allSources) {
            // 1. Torture searchUrl template rendering + URL resolution on page 1 & page 2
            val searchUrl = source.searchUrl
            if (!searchUrl.isNullOrBlank()) {
                evaluatedSearchUrls++
                try {
                    val req1 = urlBuilder.buildRequest(source, searchUrl, "凡人修仙传", 1)
                    val req2 = urlBuilder.buildRequest(source, searchUrl, "凡人修仙传", 2)
                    if (!searchUrl.contains("java.ajax")) {
                        assertFalse(
                            "Simple cookie side-effect leaked into URL: ${req1.url}",
                            req1.url.contains("{{cookie.removeCookie(")
                        )
                        assertFalse(
                            "Simple cookie side-effect leaked into page2 URL: ${req2.url}",
                            req2.url.contains("{{cookie.removeCookie(")
                        )
                    }
                } catch (t: Throwable) {
                    uncaughtErrors.add("searchUrl [${source.sourceName}] `$searchUrl` -> ${t.javaClass.simpleName}: ${t.message}")
                }
            }

            // 2. Torture ruleSearch, ruleBookInfo, ruleToc, ruleContent against HTML & JSON fixtures
            val ruleGroups = listOf(
                "ruleSearch" to source.ruleSearch,
                "ruleBookInfo" to source.ruleBookInfo,
                "ruleToc" to source.ruleToc,
                "ruleContent" to source.ruleContent
            )
            for ((groupName, ruleSet) in ruleGroups) {
                for ((field, rule) in ruleSet.rules) {
                    if (rule.isBlank() || field in NON_EVALUATOR_FIELDS) continue
                    val isListField = (groupName == "ruleSearch" && field == "bookList") ||
                        (groupName == "ruleToc" && field == "chapterList")
                    if (isListField) {
                        evaluatedListRules++
                        var anyMatched = false
                        for (ctx in domContexts) {
                            try {
                                val list = evaluator.list(rule, ctx)
                                if (list.isNotEmpty()) anyMatched = true
                            } catch (t: Throwable) {
                                uncaughtErrors.add(
                                    "list [${source.sourceName}] $groupName.$field `$rule` -> ${t.javaClass.simpleName}: ${t.message}"
                                )
                            }
                        }
                        if (anyMatched) matchedListRules++
                    } else {
                        evaluatedStringRules++
                        var anyMatched = false
                        for (root in rootNodes) {
                            try {
                                val out = evaluator.string(rule, root)
                                if (out.isNotBlank()) {
                                    anyMatched = true
                                    if (field.endsWith("Url")) {
                                        evaluator.resolveUrl(root.baseUrl, out.lineSequence().first().trim())
                                    }
                                }
                            } catch (t: Throwable) {
                                uncaughtErrors.add(
                                    "string [${source.sourceName}] $groupName.$field `$rule` -> ${t.javaClass.simpleName}: ${t.message}"
                                )
                            }
                        }
                        if (anyMatched) matchedStringRules++
                    }
                }
            }
        }

        println(
            "AoaostarMassRuleCompatibilityTest summary: sources=${allSources.size}, " +
                "searchUrls=$evaluatedSearchUrls, " +
                "listRules=$evaluatedListRules (matchedOnGenericFixtures=$matchedListRules), " +
                "stringRules=$evaluatedStringRules (matchedOnGenericFixtures=$matchedStringRules), " +
                "uncaughtErrors=${uncaughtErrors.size}"
        )
        assertTrue(
            "Expected 0 uncaught exceptions across ${allSources.size} real sources, but got ${uncaughtErrors.size}:\n" +
                uncaughtErrors.take(20).joinToString("\n"),
            uncaughtErrors.isEmpty()
        )
        assertTrue("Expected > 20,000 string rules evaluated, got $evaluatedStringRules", evaluatedStringRules > 20_000)
        assertTrue("Expected > 3,000 list rules evaluated, got $evaluatedListRules", evaluatedListRules > 3_000)
    }

    private fun locateCandidatesJson(): File? {
        val candidates = listOf(
            File("tools/source-quality/candidates/source-candidates-deduped.json"),
            File("../tools/source-quality/candidates/source-candidates-deduped.json")
        )
        return candidates.firstOrNull { it.isFile }
    }

    companion object {
        private val NON_EVALUATOR_FIELDS = setOf(
            "replaceRegex",
            "sourceRegex",
            "payAction",
            "webJs",
            "imageStyle",
            "bookUrlPattern"
        )

        private val REALISTIC_CMS_SEARCH_AND_DETAIL_HTML = """
            <html>
              <head>
                <title>凡人修仙传_忘语_笔趣阁</title>
                <meta property="og:novel:book_name" content="凡人修仙传"/>
                <meta property="og:novel:author" content="忘语"/>
                <meta property="og:novel:category" content="仙侠修真"/>
                <meta property="og:novel:status" content="已完结"/>
                <meta property="og:novel:update_time" content="2026-05-01"/>
                <meta property="og:novel:latest_chapter_name" content="第一千章 飞升仙界"/>
                <meta property="og:novel:read_url" content="/book/12345/"/>
                <meta property="og:image" content="/files/article/image/12/12345/12345s.jpg"/>
                <meta property="og:description" content="一个普通山村小子，偶然下进入到当地江湖小门派，成了一名记名弟子。"/>
              </head>
              <body>
                <div class="result-list bookbox">
                  <div class="result-item item c_row">
                    <a href="/book/12345/"><img src="/cover/12345.jpg" data-original="/cover/12345.jpg" data-src="/cover/12345.jpg"/></a>
                    <h3><a href="/book/12345/" title="凡人修仙传">凡人修仙传</a></h3>
                    <h4><a href="/book/12345/">凡人修仙传</a></h4>
                    <p class="author">作者：忘语</p>
                    <p class="kind"><span class="s1">[仙侠]</span></p>
                    <p class="intro">一个普通山村小子，偶然下进入到当地江湖小门派。</p>
                    <p class="update"><a href="/book/12345/1000.html">第一千章 飞升仙界</a></p>
                  </div>
                </div>
                <table class="grid">
                  <tr><th>书名</th><th>最新章节</th><th>作者</th></tr>
                  <tr id="nr">
                    <td class="odd"><a href="/book/12345/">凡人修仙传</a></td>
                    <td class="even"><a href="/book/12345/1000.html">第一千章 飞升仙界</a></td>
                    <td class="odd">忘语</td>
                  </tr>
                </table>
                <ul class="list search-list">
                  <li>
                    <span class="s1">[仙侠]</span>
                    <span class="s2"><a href="/book/12345/">凡人修仙传</a></span>
                    <span class="s3"><a href="/book/12345/1000.html">第一千章 飞升仙界</a></span>
                    <span class="s4">忘语</span>
                  </li>
                </ul>
                <div id="info">
                  <h1>凡人修仙传</h1>
                  <p>作&nbsp;&nbsp;&nbsp;&nbsp;者：忘语</p>
                  <p>类&nbsp;&nbsp;&nbsp;&nbsp;别：仙侠修真</p>
                  <p>字&nbsp;&nbsp;&nbsp;&nbsp;数：747万</p>
                  <p>最后更新：2026-05-01</p>
                  <p>最新章节：<a href="/book/12345/1000.html">第一千章 飞升仙界</a></p>
                </div>
                <div id="intro"><p>一个普通山村小子，偶然下进入到当地江湖小门派，成了一名记名弟子。</p></div>
                <a class="read" href="/book/12345/all.html">查看完整目录</a>
              </body>
            </html>
        """.trimIndent()

        private val REALISTIC_CMS_TOC_AND_CONTENT_HTML = """
            <html><body>
              <div id="list" class="listmain book_list chapter-list">
                <dl>
                  <dt>最新章节</dt>
                  <dd><a href="/book/12345/1000.html">第1000章 飞升</a></dd>
                  <dd><a href="/book/12345/999.html">第999章 渡劫</a></dd>
                  <dd><a href="/book/12345/998.html">第998章 大乘</a></dd>
                  <dd><a href="/book/12345/997.html">第997章 合体</a></dd>
                  <dd><a href="/book/12345/996.html">第996章 炼虚</a></dd>
                  <dd><a href="/book/12345/995.html">第995章 化神</a></dd>
                  <dt>正文</dt>
                  <dd><a href="/book/12345/1.html">第一章 山边小村</a></dd>
                  <dd><a href="/book/12345/2.html">第二章 青牛镇</a></dd>
                  <dd><a href="/book/12345/3.html">第三章 七玄门</a></dd>
                  <dd><a href="/book/12345/4.html">第四章 墨大夫</a></dd>
                  <dd><a href="/book/12345/5.html">第五章 长春功</a></dd>
                  <dd><a href="/book/12345/6.html">第六章 神秘小瓶</a></dd>
                  <dd><a href="/book/12345/7.html">第七章 炼丹</a></dd>
                </dl>
                <ul>
                  <li><a href="/book/12345/1.html">第一章 山边小村</a></li>
                  <li><a href="/book/12345/2.html">第二章 青牛镇</a></li>
                </ul>
              </div>
              <select><option value="/book/12345/index.html">第1页</option><option value="/book/12345/index_2.html">第2页</option></select>
              <div id="content" class="content htmlContent chapter-content showtxt">
                <p>二愣子睁大着双眼，直直望着茅草和烂泥糊成的黑屋顶，身上盖着的旧棉被，已呈深黄色，看不出原来的本来面目。</p>
                <p>在他身边紧挨着的另一人，是二哥韩铸，酣睡的十分香甜，从他身上不时传来轻重不一的阵阵打呼声。</p>
              </div>
              <div class="bottem2 pager"><a href="/book/12345/1_2.html">下一页</a></div>
            </body></html>
        """.trimIndent()

        private val REALISTIC_JSON_OBJECT_PAYLOAD = """
            {
              "code": 200,
              "status": 1,
              "data": {
                "id": "12345",
                "bookId": "12345",
                "book_id": "12345",
                "name": "凡人修仙传",
                "bookName": "凡人修仙传",
                "book_name": "凡人修仙传",
                "title": "第一章 山边小村",
                "author": "忘语",
                "cover": "/cover/12345.jpg",
                "intro": "一个普通山村小子修仙的故事。",
                "content": "二愣子睁大着双眼，直直望着茅草和烂泥糊成的黑屋顶。",
                "list": [
                  {"id": "1", "bookId": "12345", "chapterId": "101", "name": "凡人修仙传", "title": "第一章 山边小村", "author": "忘语", "url": "/book/12345/1.html"},
                  {"id": "2", "bookId": "12345", "chapterId": "102", "name": "仙逆", "title": "第二章 青牛镇", "author": "耳根", "url": "/book/12345/2.html"}
                ],
                "chapters": [
                  {"id": "101", "title": "第一章 山边小村", "name": "第一章 山边小村", "url": "/book/12345/1.html"}
                ]
              }
            }
        """.trimIndent()

        private val REALISTIC_JSON_ARRAY_PAYLOAD = """
            [
              {"id": "1", "bookId": "12345", "name": "凡人修仙传", "bookName": "凡人修仙传", "title": "第一章 山边小村", "author": "忘语", "url": "/book/12345/1.html"},
              {"id": "2", "bookId": "12346", "name": "仙逆", "bookName": "仙逆", "title": "第二章 铁柱", "author": "耳根", "url": "/book/12346/2.html"}
            ]
        """.trimIndent()
    }
}
