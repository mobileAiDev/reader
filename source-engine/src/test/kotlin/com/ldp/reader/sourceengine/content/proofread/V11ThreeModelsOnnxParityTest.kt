package com.ldp.reader.sourceengine.content.proofread

import com.ldp.reader.sourceengine.EngineResult
import com.ldp.reader.sourceengine.content.ContentCleaner
import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v9.V9BookMemorySnapshot
import com.ldp.reader.sourceengine.content.v9.V9BookMemoryStore
import com.ldp.reader.sourceengine.content.v9.V9CognitiveChapterValidator
import com.ldp.reader.sourceengine.content.v9.V9ModelThresholds
import com.ldp.reader.sourceengine.content.v9.V9NovelGuardModel
import com.ldp.reader.sourceengine.legado.HttpFetcher
import com.ldp.reader.sourceengine.legado.HttpRequest
import com.ldp.reader.sourceengine.legado.HttpResponse
import com.ldp.reader.sourceengine.legado.LegadoRuleSet
import com.ldp.reader.sourceengine.legado.LegadoSourceEngine
import com.ldp.reader.sourceengine.legado.dom.DomPageFeaturizer
import com.ldp.reader.sourceengine.legado.dom.DomTranscoderExtractor
import com.ldp.reader.sourceengine.legado.dom.NeuralDomChapterExtraction
import com.ldp.reader.sourceengine.legado.dom.NeuralDomTocExtraction
import com.ldp.reader.sourceengine.legado.dom.NovelDomTranscoderOnnxModel
import com.ldp.reader.sourceengine.legado.dom.ScoredDomCandidate
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.BookSourceType
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceBookDetail
import com.ldp.reader.sourceengine.model.SourceChapter
import org.jsoup.Jsoup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V11ThreeModelsOnnxParityTest {

    private class InMemoryV9Store : V9BookMemoryStore {
        private val map = HashMap<String, ByteArray>()
        override fun load(bookKey: String): V9BookMemorySnapshot? =
            map[bookKey]?.let { V9BookMemorySnapshot.fromBytes(it) }

        override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
            map[bookKey] = snapshot.toBytes()
        }
    }

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
            File("../..", relativePath)
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate repo file '$relativePath' from ${File(".").absolutePath}")
    }

    @Test
    fun novelProofread6LMatchesPythonOnnxGoldenOutputsBitForBit() {
        val prfDir = resolveRepoFile("app/src/main/assets/novel-proofread-6l-onnx/model_quantized.onnx").parentFile
        NovelProofreadOnnxModel(
            modelFile = File(prfDir, "model_quantized.onnx"),
            vocabFile = File(prfDir, "vocab.txt"),
            confusionTablesFile = File(prfDir, "confusion_tables_compact.json"),
            configFile = File(prfDir, "config.json"),
            intraOpNumThreads = 2
        ).use { model ->
            // Case 1: Clean entities ('克莱恩·莫雷蒂', '嫪毐', '青云宗', '白君奕') -> 0 false edits
            val cleanRaw = "清晨的雾气尚未散去，克莱恩·莫雷蒂与嫪毐站在青云宗的石阶前。\n白君奕微笑道：“今天天气不错，我们出发吧。”"
            val cleanRes = model.proofreadWindow(cleanRaw)
            assertEquals(cleanRaw, cleanRes.text)
            assertFalse(cleanRes.changed)

            // Case 2: Split radical + star censor + mixed-tone disyllabic pinyin + foreign name '?' -> exact restoration
            val dirtyRaw = "他握紧手中的木仓，冷冷看着眼前的杀*人凶手，心中méiyou半点畏惧，霍莉?李也点了点头。"
            val dirtyRes = model.proofreadWindow(dirtyRaw)
            assertEquals(
                "他握紧手中的枪，冷冷看着眼前的杀人凶手，心中没有半点畏惧，霍莉·李也点了点头。",
                dirtyRes.text
            )
            assertTrue(dirtyRes.changed)

            // Case 3: Pirate URL line + Author PS line stripped cleanly
            val adRaw = "林动深吸一口气，体内元力缓缓流转，目光坚定地望向远处的山巅。\n" +
                "记住本站最新网址 www.biquge99.com 笔趣阁无弹窗全文免费阅读！\n" +
                "PS：求月票求推荐票，今晚还有一章加更！"
            val adRes = model.proofreadWindow(adRaw)
            assertEquals("林动深吸一口气，体内元力缓缓流转，目光坚定地望向远处的山巅。", adRes.text)

            // Case 4: End-to-end ContentCleaner integration
            val cleaner = ContentCleaner(neuralProofreader = model)
            val cleaned = cleaner.clean(
                rawContent = "<p>$dirtyRaw</p><p>PS：求月票求推荐票，今晚还有一章加更！</p>",
                chapterTitle = "第十章 对决",
                bookName = "深空彼岸",
                author = "辰东"
            )
            assertEquals(
                "他握紧手中的枪，冷冷看着眼前的杀人凶手，心中没有半点畏惧，霍莉·李也点了点头。",
                cleaned.cleanedContent
            )
            assertTrue(cleaned.report.pollutionMarkers.contains("neural-proofread"))

            // Case 5: Glued pirate tail on the same line after sentence-ending period -> preserve prose prefix 100%!
            val gluedTailRaw = "夜幕降临之后，大帐之内就只剩下了卢植一人。百镀一下“飞卢书屋”最新章节第一时间免费阅读。"
            val gluedRes = model.proofreadWindow(gluedTailRaw)
            assertEquals("夜幕降临之后，大帐之内就只剩下了卢植一人。", gluedRes.text)
        }
    }

    @Test
    fun novelDomTranscoderV1MatchesPythonOnnxAndRecoversBrokenRulesAndPagination() {
        val domModelFile = resolveRepoFile("app/src/main/assets/novel-dom-transcoder-onnx/model_quantized.onnx")
        NovelDomTranscoderOnnxModel(modelFile = domModelFile, intraOpNumThreads = 2).use { domModel ->
            val tocLatest = (25 downTo 20).joinToString("") { k ->
                """<li><a href="/book/88/$k.html">第${k}章 最新风云</a></li>"""
            }
            val tocMain = (1..25).joinToString("") { k ->
                """<dd><a href="/book/88/$k.html">第${k}章 初入江湖</a></dd>"""
            }
            val tocHtml = """
                <!DOCTYPE html><html><body>
                <div class="book-info"><h1>剑道长青</h1></div>
                <div class="latest-chapters"><h2>最新章节</h2><ul class="newlist">$tocLatest</ul></div>
                <div class="all-chapters"><h2>正文卷 全部章节</h2><dl id="list">$tocMain</dl></div>
                </body></html>
            """.trimIndent()

            val chHtmlP1 = """
                <!DOCTYPE html><html><head><title>第十二章 风起青萍</title></head><body>
                <header><nav><a href="/">首页</a><a href="/book/88/">目录</a></nav></header>
                <div class="read-wrap">
                  <h1>第十二章 风起青萍</h1>
                  <div class="top-ad">记住本站域名，手机阅读无弹窗！</div>
                  <div id="chaptercontent">
                    夜色如墨，山风吹拂着古松发出沙沙的声响，远处的灯火在雾气中若隐若现。<br><br>
                    少年握紧腰间的长剑，缓步走上石阶，每一步都踏得极为沉稳，目光如炬地望向大殿深处。<br><br>
                    殿门缓缓开启，一道苍老的声音自殿内传出：“既然来了，便进来一叙吧，不必在门外久候。”<br><br>
                    他微微拱手行礼，迈步跨过门槛，只见青铜古灯之下坐着一位须发皆白的老者，正静静看着棋盘上的残局。<br><br>
                    棋盘之上黑白交错，杀机暗藏，仿佛映照着如今整个江湖的风云变幻与暗流涌动。
                  </div>
                  <div class="page-nav">
                    <a href="/book/88/11.html">上一章</a>
                    <a href="/book/88/">返回目录</a>
                    <a href="/book/88/12_2.html">下一页</a>
                  </div>
                </div></body></html>
            """.trimIndent()

            val chHtmlP2 = """
                <!DOCTYPE html><html><body>
                <div class="read-wrap">
                  <h1>第十二章 风起青萍（2/2）</h1>
                  <div id="chaptercontent">
                    老者拈起一枚黑子轻轻落下，淡淡笑道：“这一局棋我已经摆了整整十年，今日终于等到了破局之人。”<br><br>
                    少年凝视棋盘片刻，伸手拾起一枚白子落在天元之位，朗声道：“棋局虽险，只要心中有剑，便无不可破之局！”<br><br>
                    话音未落，殿外忽然传来一阵清越的钟鸣，整座山峰的云海随之翻涌不息，新的一卷传奇就此拉开帷幕。<br><br>
                    老者抚须长笑，袖袍一挥，案上的古卷缓缓展开，露出了通往北境雪原的秘境舆图与三道古朴剑印。
                  </div>
                  <div class="page-nav">
                    <a href="/book/88/12.html">上一页</a>
                    <a href="/book/88/">目录</a>
                    <a href="/book/88/13.html">下一章</a>
                  </div>
                </div></body></html>
            """.trimIndent()

            val tocExtraction = domModel.extractTocChaptersFromHtml(tocHtml, "https://www.example-novel.cc/book/88/")
            assertEquals("BOOK_TOC_PAGE", tocExtraction.predictedPageType)
            assertEquals("#list", tocExtraction.mainContainerSelector)
            assertTrue("Expected top latest-chapter decoy to be rejected", tocExtraction.decoyRejectedCount >= 1)
            assertEquals(25, tocExtraction.chapters.size)
            assertEquals("第1章 初入江湖", tocExtraction.chapters.first().title)
            assertEquals("https://www.example-novel.cc/book/88/1.html", tocExtraction.chapters.first().url)

            val p1Extraction = domModel.extractChapterFromHtml(chHtmlP1, "https://www.example-novel.cc/book/88/12.html")
            assertEquals("第十二章 风起青萍", p1Extraction.title)
            assertEquals("#chaptercontent", p1Extraction.selector)
            assertEquals("https://www.example-novel.cc/book/88/12_2.html", p1Extraction.sameChapterNextPageUrl)
            assertEquals(5, p1Extraction.paragraphs.size)

            // Regression A: 3-page terminal subpage (`12_3.html` with `<a href="12_2.html">上一页</a>` + `<a href="13.html">下一章</a>`)
            // MUST NOT falsely treat backward `12_2.html` as `sameChapterNextPageUrl`!
            val chHtmlP3Terminal = chHtmlP2
                .replace("（2/2）", "（3/3）")
                .replace("""<a href="/book/88/12.html">上一页</a>""", """<a href="/book/88/12_2.html">上一页</a>""")
            val p3Extraction = domModel.extractChapterFromHtml(chHtmlP3Terminal, "https://www.example-novel.cc/book/88/12_3.html")
            assertEquals(null, p3Extraction.sameChapterNextPageUrl)
            assertEquals("https://www.example-novel.cc/book/88/13.html", p3Extraction.nextChapterUrl)

            // Regression B: Shared single `<dl>` container with `<dt>最新八个章节</dt>` + `<dt>正文</dt>`
            // MUST trim the top reverse decoy BEFORE URL deduplication so chapters 20..25 at the tail are preserved!
            val sharedDlLatest = (25 downTo 20).joinToString("") { k ->
                """<dd><a href="/book/88/$k.html">第${k}章 初入江湖</a></dd>"""
            }
            val sharedDlHtml = """
                <!DOCTYPE html><html><body>
                <div id="list"><dl>
                  <dt>剑道长青:最新的六个章节</dt>
                  $sharedDlLatest
                  <dt>剑道长青:正文</dt>
                  $tocMain
                </dl></div>
                </body></html>
            """.trimIndent()
            val sharedTocExtraction = domModel.extractTocChaptersFromHtml(sharedDlHtml, "https://www.example-novel.cc/book/88/")
            assertTrue("Expected shared-container decoy rejection", sharedTocExtraction.decoyRejectedCount >= 1)
            assertEquals(25, sharedTocExtraction.chapters.size)
            assertEquals("第1章 初入江湖", sharedTocExtraction.chapters.first().title)
            assertEquals("第25章 初入江湖", sharedTocExtraction.chapters.last().title)

            // Verify end-to-end LegadoSourceEngine zero-shot fallback when CSS rules are broken/missing!
            val brokenSource = BookSource(
                sourceName = "BrokenSelectorSite",
                sourceUrl = "https://www.example-novel.cc",
                sourceGroup = null,
                sourceComment = null,
                sourceType = BookSourceType.TEXT,
                enabled = true,
                headers = emptyMap(),
                searchUrl = null,
                ruleSearch = LegadoRuleSet("ruleSearch", emptyMap()),
                ruleBookInfo = LegadoRuleSet("ruleBookInfo", emptyMap()),
                ruleToc = LegadoRuleSet(
                    "ruleToc",
                    mapOf(
                        "chapterList" to "#broken-nonexistent-toc li",
                        "chapterName" to "a@text",
                        "chapterUrl" to "a@href"
                    )
                ),
                ruleContent = LegadoRuleSet(
                    "ruleContent",
                    mapOf(
                        "content" to "#broken-nonexistent-content",
                        "nextContentUrl" to ""
                    )
                ),
                diagnostics = emptyList()
            )
            val fixtures = mapOf(
                "https://www.example-novel.cc/book/88/" to tocHtml,
                "https://www.example-novel.cc/book/88/12.html" to chHtmlP1,
                "https://www.example-novel.cc/book/88/12_2.html" to chHtmlP2
            )
            val mockFetcher = object : HttpFetcher {
                override fun fetch(request: HttpRequest): HttpResponse {
                    val body = fixtures[request.url] ?: error("Unexpected URL: ${request.url}")
                    return HttpResponse(finalUrl = request.url, body = body)
                }
            }
            val engine = LegadoSourceEngine(fetcher = mockFetcher, domTranscoder = domModel)
            val book = SourceBook(
                source = brokenSource,
                name = "剑道长青",
                author = "青萍客",
                bookUrl = "https://www.example-novel.cc/book/88/",
                coverUrl = "",
                intro = "",
                kind = "",
                lastChapter = ""
            )
            val detail = SourceBookDetail(
                book = book,
                name = "剑道长青",
                author = "青萍客",
                coverUrl = "",
                intro = "",
                kind = "",
                lastChapter = "",
                tocUrl = "https://www.example-novel.cc/book/88/"
            )

            val tocRes = engine.getChapterList(detail)
            assertTrue(tocRes is EngineResult.Success)
            val chapters = (tocRes as EngineResult.Success).value
            assertEquals(25, chapters.size)
            assertEquals("第1章 初入江湖", chapters[0].name)

            val ch12 = chapters[11]
            assertEquals("https://www.example-novel.cc/book/88/12.html", ch12.chapterUrl)
            val cleanRes = engine.getCleanContent(ch12)
            assertTrue(cleanRes is EngineResult.Success)
            val stitchedText = (cleanRes as EngineResult.Success).value.cleanedContent
            val stitchedParas = stitchedText.lines().filter { it.isNotBlank() }
            assertEquals(9, stitchedParas.size)
            assertEquals(342, stitchedText.count { it in '\u4e00'..'\u9fff' })
            assertTrue(stitchedText.contains("这一局棋我已经摆了整整十年"))
            assertTrue(stitchedText.contains("露出了通往北境雪原的秘境舆图与三道古朴剑印"))

            // Regression C: Zero-rule search list + 302 Direct-Jump `<meta property="og:novel:*">` + Two-Hop Detail -> Full Multi-Page `<select>` TOC!
            val zeroRuleSource = BookSource(
                sourceName = "ZeroRuleStubSite",
                sourceUrl = "https://www.zero-stub.cc",
                sourceGroup = null,
                sourceComment = null,
                sourceType = BookSourceType.TEXT,
                enabled = true,
                headers = emptyMap(),
                searchUrl = "/search?q={{key}}",
                ruleSearch = LegadoRuleSet("ruleSearch", emptyMap()),
                ruleBookInfo = LegadoRuleSet("ruleBookInfo", emptyMap()),
                ruleToc = LegadoRuleSet("ruleToc", emptyMap()),
                ruleContent = LegadoRuleSet("ruleContent", emptyMap()),
                diagnostics = emptyList()
            )
            val searchListHtml = """
                <!DOCTYPE html><html><head><title>搜索结果 - 剑道长青</title></head><body>
                <form action="/search"><input name="q" value="剑道长青"/><button type="submit">搜索</button></form>
                <ul class="search-list">
                  <li class="book-card">
                    <h3><a href="/info/88.html">剑道长青</a></h3>
                    <p class="author">作者：青萍客</p>
                    <p>最新章节：<a href="/book/88/40.html">第40章 剑斩长鲸</a></p>
                  </li>
                  <li class="book-card">
                    <h3><a href="/info/99.html">青萍剑诀录</a></h3>
                    <p class="author">作者：北境客</p>
                    <p>最新章节：<a href="/book/99/18.html">第18章 寒江孤影</a></p>
                  </li>
                </ul>
                </body></html>
            """.trimIndent()
            val detailOnlyHtml = """
                <!DOCTYPE html><html><head>
                  <meta property="og:novel:book_name" content="剑道长青"/>
                  <meta property="og:novel:author" content="青萍客"/>
                </head><body>
                  <div class="book-detail">
                    <h1>剑道长青</h1>
                    <p>作者：青萍客</p>
                    <p>简介：少年仗剑出青萍，一剑霜寒十四州。</p>
                    <ul class="latest">
                      <li><a href="/book/88/40.html">第40章 剑斩长鲸</a></li>
                      <li><a href="/book/88/39.html">第39章 雪满天山</a></li>
                    </ul>
                    <a class="more-toc" href="/book/88/all_1.html">查看完整目录</a>
                  </div>
                </body></html>
            """.trimIndent()
            val tocPage1Html = """
                <!DOCTYPE html><html><body>
                  <dl id="list">
                    ${(1..20).joinToString("") { k -> """<dd><a href="/book/88/$k.html">第${k}章 风起篇</a></dd>""" }}
                  </dl>
                  <select class="page-select" onchange="location.href=this.value">
                    <option value="/book/88/all_1.html">第1 - 20章</option>
                    <option value="/book/88/all_2.html">第21 - 40章</option>
                  </select>
                </body></html>
            """.trimIndent()
            val tocPage2Html = """
                <!DOCTYPE html><html><body>
                  <dl id="list">
                    ${(21..40).joinToString("") { k -> """<dd><a href="/book/88/$k.html">第${k}章 破局篇</a></dd>""" }}
                  </dl>
                </body></html>
            """.trimIndent()

            val zeroFixtures = mapOf(
                "https://www.zero-stub.cc/search?q=%E5%89%91%E9%81%93%E9%95%BF%E9%9D%92" to ("https://www.zero-stub.cc/search?q=%E5%89%91%E9%81%93%E9%95%BF%E9%9D%92" to searchListHtml),
                "https://www.zero-stub.cc/search?q=%E7%9B%B4%E8%B7%B3%E4%B8%93%E6%B5%8B" to ("https://www.zero-stub.cc/info/88.html" to detailOnlyHtml),
                "https://www.zero-stub.cc/info/88.html" to ("https://www.zero-stub.cc/info/88.html" to detailOnlyHtml),
                "https://www.zero-stub.cc/book/88/all_1.html" to ("https://www.zero-stub.cc/book/88/all_1.html" to tocPage1Html),
                "https://www.zero-stub.cc/book/88/all_2.html" to ("https://www.zero-stub.cc/book/88/all_2.html" to tocPage2Html)
            )
            val zeroEngine = LegadoSourceEngine(
                fetcher = object : HttpFetcher {
                    override fun fetch(request: HttpRequest): HttpResponse {
                        val (finalUrl, body) = zeroFixtures[request.url]
                            ?: error("Unexpected zero-rule URL: ${request.url}")
                        return HttpResponse(finalUrl = finalUrl, body = body)
                    }
                },
                domTranscoder = domModel
            )

            // C1: Zero-rule search card extraction
            val zeroSearchRes = zeroEngine.search(listOf(zeroRuleSource), "剑道长青")
            assertTrue(zeroSearchRes is EngineResult.Success)
            val foundBooks = (zeroSearchRes as EngineResult.Success).value.books
            assertTrue("Expected zero-rule neural search to find 剑道长青", foundBooks.any { it.name == "剑道长青" && it.bookUrl == "https://www.zero-stub.cc/info/88.html" })

            // C2: 302 direct-jump search recovery via `<meta property="og:novel:*">`
            val jumpSearchRes = zeroEngine.search(listOf(zeroRuleSource), "直跳专测")
            assertTrue(jumpSearchRes is EngineResult.Success)
            val jumpBooks = (jumpSearchRes as EngineResult.Success).value.books
            assertEquals(1, jumpBooks.size)
            assertEquals("剑道长青", jumpBooks.first().name)
            assertEquals("青萍客", jumpBooks.first().author)

            // C3: Detail -> Two-Hop `查看完整目录` -> Multi-Page `<select>` 40-chapter TOC assembly!
            val zeroDetailRes = zeroEngine.getBookDetail(jumpBooks.first())
            assertTrue(zeroDetailRes is EngineResult.Success)
            val zeroDetail = (zeroDetailRes as EngineResult.Success).value
            val zeroTocRes = zeroEngine.getChapterList(zeroDetail)
            assertTrue(zeroTocRes is EngineResult.Success)
            val zeroChapters = (zeroTocRes as EngineResult.Success).value
            assertEquals(40, zeroChapters.size)
            assertEquals("第1章 风起篇", zeroChapters.first().name)
            assertEquals("第40章 破局篇", zeroChapters.last().name)

            // Regression D: PUA custom `.woff` font garbled chapter (`\uE800..\uE830`) penalized to <= 15
            val puaGarbled = "<p>" + (0 until 30).joinToString("") { idx -> "他挥剑斩向${('\uE800'.code + idx).toChar()}道寒光，" } + "</p>"
            val puaClean = ContentCleaner().clean(puaGarbled, "第1章 测试", "剑道长青", "青萍客")
            assertTrue("Expected PUA font anti-theft chapter qualityScore <= 15, got ${puaClean.report.qualityScore}", puaClean.report.qualityScore <= 15)
            assertTrue(puaClean.report.warnings.contains("custom-font-pua-garbled"))
        }
    }

    @Test
    fun novelDomTranscoderV3TopKProbabilitiesWrapperDrillDownCrossChapterDiffAndTwoHopRetry() {
        // 1. Verify bit-for-bit Python <-> Kotlin 7th-input `text_hash_ids` (16384-bucket MD5 LE32) parity!
        val hashSnippetDoc = Jsoup.parse(
            """<a id="nxt" href="/book/88/12_2.html?page=2&from=read">下一页</a>""" +
                """<div class="card"><a href="catalog/all_1.shtml">查看完整目录</a></div>"""
        )
        val hashA = DomPageFeaturizer.tokenizeElementTextAndUrl(
            hashSnippetDoc.selectFirst("a#nxt")!!,
            "https://www.example-novel.cc/book/88/12.html"
        )
        val hashDiv = DomPageFeaturizer.tokenizeElementTextAndUrl(
            hashSnippetDoc.selectFirst("div.card")!!,
            "https://www.example-novel.cc/info/88.html"
        )
        assertArrayEquals(longArrayOf(2590L, 0L, 0L, 8655L, 3391L, 15273L, 14184L, 6811L), hashA)
        assertArrayEquals(longArrayOf(5432L, 2980L, 16155L, 12295L, 13899L, 7524L, 12977L, 0L), hashDiv)

        val domModelFile = resolveRepoFile("app/src/main/assets/novel-dom-transcoder-onnx/model_quantized.onnx")
        NovelDomTranscoderOnnxModel(modelFile = domModelFile, intraOpNumThreads = 2).use { domModel ->
            assertTrue("Expected calibrated temperature in (0.1, 5.0]", domModel.temperature in 0.1f..5.0f)

            // 2. Outer wrapper `#skrollr-body` wrapping header nav + `#page-content` + bottom recommended book list
            //    -> Must drill down to `#page-content` and emit monotonic, normalized `topCandidates` probabilities!
            val wrappedCh1Html = """
                <!DOCTYPE html><html><body>
                <div id="skrollr-body" class="main">
                  <div class="menu-bar"><a href="/">首页</a> | <a href="/shuku">书库</a> | <a href="/rank">排行榜</a> | 加入书架 | 投推荐票</div>
                  <h1>第十三章 北境雪原</h1>
                  <div id="page-content">
                    北境的风雪比想象中更加凛冽，漫天鹅毛大雪将连绵千里的冰川覆盖得一片苍茫。<br><br>
                    少年披着玄色大氅独自行走在雪原古道之上，腰间的古剑在寒风中隐隐发出低沉的剑鸣。<br><br>
                    远处的冰崖之下忽然亮起一点篝火，几名身披兽皮的北境猎人正围坐在火堆旁低声交谈着雪山深处的异象。<br><br>
                    “听说冰渊古殿昨夜又有剑光冲霄而起，连山巅的千年寒冰都被劈开了一道数十丈长的裂隙！”
                  </div>
                  <div class="recommend-box">
                    <h3>热门推荐 猜你喜欢</h3>
                    <p><a href="/book/11/">诡秘星河</a> / <a href="/book/22/">万古剑尊</a> / <a href="/book/33/">大奉奇案</a></p>
                    <p>版权所有 Copyright 本站所有小说均由网友上传</p>
                  </div>
                  <div class="page-nav"><a href="/book/88/12.html">上一章</a><a href="/book/88/14.html">下一章</a></div>
                </div></body></html>
            """.trimIndent()

            val wrappedCh2Html = """
                <!DOCTYPE html><html><body>
                <div id="skrollr-body" class="main">
                  <div class="menu-bar"><a href="/">首页</a> | <a href="/shuku">书库</a> | <a href="/rank">排行榜</a> | 加入书架 | 投推荐票</div>
                  <h1>第十四章 冰渊剑印</h1>
                  <div id="page-content">
                    踏入冰渊裂隙的刹那，刺骨的寒意骤然化作一股温润而古老的灵机，顺着经脉缓缓汇入丹田。<br><br>
                    石壁两侧镌刻着数以百计的古老剑痕，每一道剑痕深处都残留着历经千年而不灭的凛冽剑意。<br><br>
                    少年停下脚步，伸指轻轻触碰面前那座残破石碑，碑文上的篆字在剑光映照下逐一点亮。<br><br>
                    “青萍三剑，一剑破云，二剑断江，三剑定乾坤——原来当年祖师留下的传承竟藏在这极北冰渊之中！”
                  </div>
                  <div class="recommend-box">
                    <h3>热门推荐 猜你喜欢</h3>
                    <p><a href="/book/11/">诡秘星河</a> / <a href="/book/22/">万古剑尊</a> / <a href="/book/33/">大奉奇案</a></p>
                    <p>版权所有 Copyright 本站所有小说均由网友上传</p>
                  </div>
                  <div class="page-nav"><a href="/book/88/13.html">上一章</a><a href="/book/88/15.html">下一章</a></div>
                </div></body></html>
            """.trimIndent()

            val ch1Ext = domModel.extractChapterFromHtml(wrappedCh1Html, "https://www.wrapped-novel.org/book/88/13.html")
            assertTrue("Expected verified=true on genuine novel chapter", ch1Ext.verified)
            assertEquals("Expected adaptive drill-down from #skrollr-body to #page-content", "#page-content", ch1Ext.selector)
            assertFalse("Must strip outer wrapper recommendation noise", ch1Ext.text.contains("猜你喜欢"))
            assertFalse("Must strip outer wrapper menu noise", ch1Ext.text.contains("排行榜"))
            assertTrue("Expected topCandidates.size >= 1", ch1Ext.topCandidates.isNotEmpty())
            assertEquals("#page-content", ch1Ext.topCandidates.first().selector)

            val probSum = ch1Ext.topCandidates.sumOf { it.probability.toDouble() }.toFloat()
            assertTrue("Expected topCandidates probability sum in (0.1, 1.001], got $probSum", probSum in 0.1f..1.001f)
            for (k in 0 until ch1Ext.topCandidates.size - 1) {
                assertTrue(
                    "Expected monotonic candidate probabilities, got ${ch1Ext.topCandidates}",
                    ch1Ext.topCandidates[k].probability + 1e-6f >= ch1Ext.topCandidates[k + 1].probability
                )
            }

            // 3. Verify Hijacked Non-Novel Page Refusal (`verified == false`)
            val hijackedPumpHtml = """
                <!DOCTYPE html><html><body>
                <div id="content">
                  河北宏达机械有限公司专业生产砂砾泵、渣浆泵、潜水泵，全国咨询热线：400-888-9999，欢迎来电洽谈采购，支持在线观看-全集高清产品演示视频立即播放！
                </div></body></html>
            """.trimIndent()
            val hijackedExt = domModel.extractChapterFromHtml(hijackedPumpHtml, "https://www.hijacked-pump.com/1.html")
            assertFalse("Hijacked machinery/video page must be marked verified=false", hijackedExt.verified)

            // 4. Verify Two-Chapter Differential Rule Verification in `LegadoSourceEngine` (`AdaptiveSiteRuleMemory`):
            //    Even if an upstream extractor initially ranked `#skrollr-body` ahead of `#page-content`,
            //    reading Ch1 + Ch2 proves `#skrollr-body` has fixed repeating menu/recommendation lines across chapters
            //    while `#page-content` has 0% overlap (< 25%), locking `learnedBodySelector = "#page-content"`!
            val zeroSource = BookSource(
                sourceName = "WrappedAdaptiveSite",
                sourceUrl = "https://www.wrapped-novel.org",
                sourceGroup = null,
                sourceComment = null,
                sourceType = BookSourceType.TEXT,
                enabled = true,
                headers = emptyMap(),
                searchUrl = null,
                ruleSearch = LegadoRuleSet("ruleSearch", emptyMap()),
                ruleBookInfo = LegadoRuleSet("ruleBookInfo", emptyMap()),
                ruleToc = LegadoRuleSet("ruleToc", emptyMap()),
                ruleContent = LegadoRuleSet("ruleContent", emptyMap()),
                diagnostics = emptyList()
            )
            val diffFixtures = mapOf(
                "https://www.wrapped-novel.org/book/88/13.html" to wrappedCh1Html,
                "https://www.wrapped-novel.org/book/88/14.html" to wrappedCh2Html
            )
            val perturbedTranscoder = object : DomTranscoderExtractor {
                override fun extractChapterFromHtml(htmlDoc: String, pageUrl: String): NeuralDomChapterExtraction {
                    val real = domModel.extractChapterFromHtml(htmlDoc, pageUrl)
                    val outerText = DomPageFeaturizer.extractCleanParagraphsFromContainer(
                        DomPageFeaturizer.buildCleanDocument(htmlDoc, pageUrl).selectFirst("#skrollr-body")!!
                    ).joinToString("\n")
                    // Deliberately put outer `#skrollr-body` first and `#page-content` second to test differential lock!
                    return real.copy(
                        selector = "#skrollr-body",
                        text = outerText,
                        paragraphs = outerText.lines(),
                        topCandidates = listOf(
                            ScoredDomCandidate("#skrollr-body", 0.58f, 62),
                            ScoredDomCandidate("#page-content", 0.40f, 95)
                        )
                    )
                }

                override fun extractTocChaptersFromHtml(htmlDoc: String, tocUrl: String): NeuralDomTocExtraction =
                    domModel.extractTocChaptersFromHtml(htmlDoc, tocUrl)
            }
            val diffEngine = LegadoSourceEngine(
                fetcher = object : HttpFetcher {
                    override fun fetch(request: HttpRequest): HttpResponse =
                        HttpResponse(finalUrl = request.url, body = diffFixtures.getValue(request.url))
                },
                domTranscoder = perturbedTranscoder
            )
            val diffBook = SourceBook(zeroSource, "剑道长青", "青萍客", "https://www.wrapped-novel.org/book/88/", "", "", "", "")
            val ch13 = SourceChapter(zeroSource, diffBook, 0, "第十三章 北境雪原", "https://www.wrapped-novel.org/book/88/13.html")
            val ch14 = SourceChapter(zeroSource, diffBook, 1, "第十四章 冰渊剑印", "https://www.wrapped-novel.org/book/88/14.html")

            assertTrue(diffEngine.getCleanContent(ch13) is EngineResult.Success)
            val ch14Clean = diffEngine.getCleanContent(ch14)
            assertTrue(ch14Clean is EngineResult.Success)
            val ch14Txt = (ch14Clean as EngineResult.Success).value.cleanedContent
            assertTrue(ch14Txt.contains("原来当年祖师留下的传承竟藏在这极北冰渊之中"))
            assertFalse("Differential verification must strip outer recommendation box", ch14Txt.contains("诡秘星河"))

            val learned = diffEngine.getLearnedSiteRules("https://www.wrapped-novel.org")
            assertNotNull(learned)
            assertTrue("Expected differentialVerified=true after 2 chapters", learned!!.differentialVerified)
            assertEquals("#page-content", learned.learnedBodySelector)

            // 5. Verify Two-Hop Detail -> Full TOC Top-1 Failure Automatically Probing Top-2 (`viewAllTocCandidates[1]`)!
            val detailTwoHopHtml = """
                <!DOCTYPE html><html><body>
                  <div class="book-detail">
                    <h1>剑道长青</h1>
                    <p>作者：青萍客</p>
                    <ul class="latest">
                      <li><a href="/book/55/25.html">第25章 剑斩长鲸</a></li>
                      <li><a href="/book/55/24.html">第24章 雪满天山</a></li>
                    </ul>
                    <a class="btn-start" href="/book/55/1.html">开始阅读</a>
                    <a class="more-toc" href="/book/55/all.html">查看完整目录</a>
                  </div>
                </body></html>
            """.trimIndent()
            val fullToc25Html = """
                <!DOCTYPE html><html><body>
                  <dl id="list">
                    ${(1..25).joinToString("") { k -> """<dd><a href="/book/55/$k.html">第${k}章 剑道篇</a></dd>""" }}
                  </dl>
                </body></html>
            """.trimIndent()

            // Force Top-1 in `viewAllTocCandidates` to be the wrong `/book/55/1.html` (Chapter 1 prose page, <10 chapters)
            // and Top-2 to be `/book/55/all.html` (25-chapter catalog) so Probe #1 fails and Probe #2 must recover!
            val twoHopRetryTranscoder = object : DomTranscoderExtractor {
                override fun extractChapterFromHtml(htmlDoc: String, pageUrl: String): NeuralDomChapterExtraction =
                    domModel.extractChapterFromHtml(htmlDoc, pageUrl)

                override fun extractTocChaptersFromHtml(htmlDoc: String, tocUrl: String): NeuralDomTocExtraction {
                    val real = domModel.extractTocChaptersFromHtml(htmlDoc, tocUrl)
                    return if (tocUrl.endsWith("/info/55.html")) {
                        real.copy(
                            viewAllTocUrl = "https://www.twohop-retry.cc/book/55/1.html",
                            viewAllTocCandidates = listOf(
                                ScoredDomCandidate("https://www.twohop-retry.cc/book/55/1.html", 0.55f, 70, "开始阅读"),
                                ScoredDomCandidate("https://www.twohop-retry.cc/book/55/all.html", 0.42f, 92, "查看完整目录")
                            )
                        )
                    } else {
                        real
                    }
                }
            }
            val twoHopSource = zeroSource.copy(sourceName = "TwoHopRetrySite", sourceUrl = "https://www.twohop-retry.cc")
            val twoHopFixtures = mapOf(
                "https://www.twohop-retry.cc/info/55.html" to detailTwoHopHtml,
                "https://www.twohop-retry.cc/book/55/1.html" to wrappedCh1Html,
                "https://www.twohop-retry.cc/book/55/all.html" to fullToc25Html
            )
            val probedUrls = ArrayList<String>()
            val twoHopEngine = LegadoSourceEngine(
                fetcher = object : HttpFetcher {
                    override fun fetch(request: HttpRequest): HttpResponse {
                        probedUrls.add(request.url)
                        return HttpResponse(finalUrl = request.url, body = twoHopFixtures.getValue(request.url))
                    }
                },
                domTranscoder = twoHopRetryTranscoder
            )
            val twoHopBook = SourceBook(twoHopSource, "剑道长青", "青萍客", "https://www.twohop-retry.cc/info/55.html", "", "", "", "")
            val detailRes = twoHopEngine.getBookDetail(twoHopBook)
            assertTrue(detailRes is EngineResult.Success)
            val tocRetryRes = twoHopEngine.getChapterList((detailRes as EngineResult.Success).value)
            assertTrue(tocRetryRes is EngineResult.Success)
            val recoveredChapters = (tocRetryRes as EngineResult.Success).value
            assertEquals("Expected Probe #2 to recover all 25 chapters after Probe #1 hit Chapter 1 prose!", 25, recoveredChapters.size)
            assertEquals("第1章 剑道篇", recoveredChapters.first().name)
            assertEquals("第25章 剑道篇", recoveredChapters.last().name)
            assertTrue("Expected Probe #1 (/book/55/1.html) and Probe #2 (/book/55/all.html) to both be visited",
                probedUrls.contains("https://www.twohop-retry.cc/book/55/1.html") &&
                    probedUrls.contains("https://www.twohop-retry.cc/book/55/all.html")
            )
        }
    }

    @Test
    fun novelGuardV11BundledAssetLoadsCalibratedConfigAndFlagsSoupVsCleanProse() {
        val guardDir = resolveRepoFile("app/src/main/assets/novel-guard-v9-onnx/model_quantized.onnx").parentFile
        V9NovelGuardModel(
            modelFile = File(guardDir, "model_quantized.onnx"),
            vocabFile = File(guardDir, "vocab.txt"),
            intraOpNumThreads = 2
        ).use { model ->
            assertEquals(V9ModelThresholds.V11_CALIBRATED.soupProbThreshold, model.thresholds.soupProbThreshold, 1e-4f)
            assertEquals(V9ModelThresholds.V11_CALIBRATED.cutProbThreshold, model.thresholds.cutProbThreshold, 1e-4f)

            val validator = V9CognitiveChapterValidator(analyzer = model, memoryStore = InMemoryV9Store())
            fun buildCultivationChapter(seed: Int): String = (1..16).joinToString("\n") { idx ->
                "青云山脉晨雾缭绕，韩立盘膝坐在洞府石榻之上，默默运转长春功炼化体内的天地灵气，" +
                    "丹田气海中的青色法力随着第${seed}重剑诀流转不息，护山大阵外竹影摇曳（第${idx}节）。"
            }
            val cleanCh0 = buildCultivationChapter(1)
            val cleanCh1 = buildCultivationChapter(2)
            val cleanCh2 = (1..16).joinToString("\n") { idx ->
                "半日之后洞府禁制微动，韩立收起长春功法力起身走出石室，只见掌门师兄正站在青云山脉竹林外等候议事，" +
                    "两人沿着青石阶缓步走向议事大殿，讨论此次灵药园试炼的丹方与阵旗布置（第${idx}节）。"
            }
            val soupCh3 = listOf(
                "季前赛哨声刚响，前锋陈默带球连过两名后卫直逼禁区底线，全场球迷齐声高呼射门，裁判抬手示意角球。",
                "“股东大会上把华尔街那份并购协议压下去，今晚十点前我要看到新财务报表。”顾总冷着脸摔下钢笔。",
                "量子推进器忽然过载报警，副舰长扑向主控台拉下红色紧急断电闸门，整座星舰走廊瞬间陷入赤红警示灯影中。",
                "产房门外张阿姨急得来回踱步，手里紧攥着刚熬好的红糖鸡蛋汤保温桶不敢松开，嘴里不断念叨母子平安。",
                "直播间公屏瞬间被火箭刷满，主播摘下电竞耳机对着麦克风喊道这波团战视野给得太晚，打野根本没法接大。",
                "宫墙红瓦映着残阳，贵妃扶着宫女手臂缓缓踏入御花园，冷笑一声吩咐将那封密信连夜烧成灰烬免留后患。",
                "刑侦队长蹲在雨夜巷口翻开法医勘验报告，指着死者袖口残留的白色粉末沉声说这已经是本市第三起连环案。",
                "菜市场尽头的早点摊冒起腾腾白雾，王大叔利落地往油锅里下了两根油条，笑着招呼排队的上班族别急。",
                "魔法学院禁书库穹顶浮现古老符文，学徒艾莉亚翻动羊皮卷轴时不小心打翻墨水瓶，紫光顿时吞没整张长桌。",
                "病房里的心电监护仪发出急促嘀鸣，主任医师推开门大声喊道准备肾上腺素和除颤仪，立刻通知家属签字。"
            ).joinToString("\n")

            val res = validator.validate(
                V8SourceRunRequest(
                    title = "凡人修仙记",
                    author = "忘语",
                    sourceKey = "test-v11-guard",
                    chapters = listOf(
                        V8ChapterInput(0, "第1章 晨修炼气", cleanCh0),
                        V8ChapterInput(1, "第2章 剑诀流转", cleanCh1),
                        V8ChapterInput(2, "第3章 洞府议事", cleanCh2),
                        V8ChapterInput(3, "第4章 杂糅碎章", soupCh3)
                    ),
                    markableChapterIndexes = setOf(2, 3),
                    contextChapterIndexes = setOf(0, 1)
                )
            )
            val marks = res.marks.associateBy { it.chapterIndex }
            assertEquals("Clean chapter 2 must remain NORMAL", V8ChapterMarkState.NORMAL, marks.getValue(2).state)
            assertEquals(
                "Cross-genre fragment soup chapter 3 must be flagged WRONG",
                V8ChapterMarkState.WRONG,
                marks.getValue(3).state
            )
        }
    }
}
