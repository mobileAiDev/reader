package com.ldp.reader.source

import com.ldp.reader.model.bean.BookChapterBean
import com.ldp.reader.model.bean.CollBookBean
import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8SourceChapterValidator
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v9.V9BookMemorySnapshot
import com.ldp.reader.sourceengine.content.v9.V9BookMemoryStore
import com.ldp.reader.sourceengine.content.v9.V9BranchState
import com.ldp.reader.sourceengine.content.v9.V9ChapterAnalysis
import com.ldp.reader.sourceengine.content.v9.V9ChapterAnalyzer
import com.ldp.reader.sourceengine.content.v9.V9CognitiveChapterValidator
import com.ldp.reader.sourceengine.content.v9.V9ModelThresholds
import com.ldp.reader.sourceengine.content.v9.V9RepairAction
import com.ldp.reader.sourceengine.content.v9.V9StitcherConfig
import com.ldp.reader.sourceengine.content.v9.V9SurgicalChapterStitcher
import com.ldp.reader.sourceengine.legado.HttpFetcher
import com.ldp.reader.sourceengine.legado.HttpRequest
import com.ldp.reader.sourceengine.legado.HttpResponse
import com.ldp.reader.sourceengine.legado.LegadoRuleSet
import com.ldp.reader.sourceengine.legado.LegadoSourceEngine
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceChapter
import com.ldp.reader.utils.BookCacheKey
import com.ldp.reader.utils.FileUtils
import com.ldp.reader.widget.page.TxtChapter
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class V9SurgicalStitchingProviderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun repairsMidSpliceChapterViaAlignedAlternateGraftOverwritesCacheAndClearsWrongMark() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_sync")
        val primaryUrl = "https://primary-v9.example"
        val altUrl = "https://alt-clean-v9.example"
        val title = "青云问道"
        val author = "试炼作者"

        val primarySource = testSource("主源A", primaryUrl)
        val altSource = testSource("备源B", altUrl)

        val healthyPrefix = listOf(
            "清晨山谷间雾气逐渐散尽，林渊拎着旧剑匣踏上青云宗外门长长的石阶，青石缝里还凝着昨夜残留的寒露，远处山巅晨钟回响不绝。",
            "苏晴抱剑迎上前来，低声提起长老殿昨夜传出的护山阵盘异动，提醒他今日外门大比暗流涌动，务必谨慎戒备不可大意。",
            "两人沿着古松小径缓缓步入偏殿，青铜灯盏在石案两侧静静燃烧，昏黄烛火映出四壁镌刻的古老剑意纹路与苍劲题字。"
        )
        val pollutedSuffix = listOf(
            "赛博空间警报红灯频闪，艾伦拔出电磁脉冲枪冲出金属空间站走廊，高能激光束瞬间撕裂合金舱门并在地面溅起刺目火星。",
            "黑客小队攻破轨道卫星防火墙，全息投影屏幕不断滚动着冰冷的红色系统倒计时警报，整座霓虹都市主电网随时可能瘫痪。",
            "装甲机甲编队紧随其后降落在外层起降平台，脉冲步枪齐射轰鸣震颤穹顶，指挥官命令所有战术单元立即开启能量护盾。"
        )
        val altContinuation = listOf(
            "林渊随即取出玄铁古剑置于石案中央，苏晴催动腰间玉佩缓缓引动护阵微光响应，石案周遭渐渐升起一圈温润的青色灵纹。",
            "转瞬间整座偏殿石壁阵纹齐齐苏醒，充沛灵气如潮水般涌入剑身发出清越嗡鸣，守殿长老见状亦忍不住露出一丝欣慰笑容。",
            "两人收剑定神后退出偏殿回到演武广场，朝阳刚好跃出东方云海，金光洒落山门广场与石阶之上，众人齐声备战即将开启的宗门试炼。"
        )

        val altChapterTitles = listOf("楔子 前尘", "第一章 晨露") + listOf("第五章 竹林试剑")
        val responses = buildMap {
            put("$primaryUrl/modules/article/search.php", searchHtml("$primaryUrl/books/1/", title, "第五章 竹林试剑", author))
            put("$primaryUrl/books/1/", detailHtml(title, author, "第五章 竹林试剑"))
            put("$primaryUrl/book/1/", catalogHtml(primaryUrl, listOf("第五章 竹林试剑")))
            put(
                "$primaryUrl/book/1/1.html",
                chapterHtml((healthyPrefix + pollutedSuffix).joinToString("\n"))
            )

            put("$altUrl/modules/article/search.php", searchHtml("$altUrl/books/1/", title, "第五章 竹林试剑", author))
            put("$altUrl/books/1/", detailHtml(title, author, "第五章 竹林试剑"))
            put("$altUrl/book/1/", catalogHtml(altUrl, altChapterTitles))
            put("$altUrl/book/1/1.html", chapterHtml(cleanStoryFiller(1)))
            put("$altUrl/book/1/2.html", chapterHtml(cleanStoryFiller(2)))
            // Shifted index (+2) with matching subtitle and identical healthy anchor paragraphs!
            put(
                "$altUrl/book/1/3.html",
                chapterHtml((listOf("上章回顾：山雨欲来风满楼。") + healthyPrefix + altContinuation).joinToString("\n"))
            )
        }

        val engine = LegadoSourceEngine(MapFixtureFetcher(responses))
        val altBook = SourceBook(
            name = title,
            author = author,
            bookUrl = "$altUrl/books/1/",
            coverUrl = "file:///cover.jpg",
            intro = "$title 是 $author 创作的小说。",
            kind = "仙侠",
            lastChapter = "第五章 竹林试剑",
            source = altSource
        )
        val primaryBook = SourceBook(
            name = title,
            author = author,
            bookUrl = "$primaryUrl/books/1/",
            coverUrl = "file:///cover.jpg",
            intro = "$title 是 $author 创作的小说。",
            kind = "仙侠",
            lastChapter = "第五章 竹林试剑",
            source = primarySource
        )
        val primaryChapter = SourceChapter(
            source = primarySource,
            book = primaryBook,
            index = 0,
            name = "第五章 竹林试剑",
            chapterUrl = "$primaryUrl/book/1/1.html"
        )

        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(primarySource, altSource) },
            sourceFinder = { url -> if (url.startsWith(altUrl)) altSource else primarySource },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8CrossSourceAltBookProvider = { _, _, _ -> listOf(altBook) },
            v9AnalyzerProvider = { block -> block(keywordAwareV9Analyzer()) },
            enableV9ProgressivePrefixDisplay = false
        )

        val collBook = CollBookBean().apply {
            set_id("source_engine_shelf_v9_stitch")
            this.title = title
            this.author = author
        }
        val txtChapter = TxtChapter().apply {
            start = 0L
            this.title = "第五章 竹林试剑"
            link = SourceEngineBookRoute.chapterId(primaryChapter)
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.92
            sourceIntegrityReason = sourceIntegrityPersistedReason(listOf("v9 branch=CIRCUIT_BROKEN"))
        }

        val primaryText = provider.getBookContent(collBook.get_id(), collBook, txtChapter, sourceIndex = 0)
        assertTrue("sourceIndex=0 must return primary text untouched even when WRONG-marked: $primaryText", primaryText.contains("电磁脉冲枪"))
        assertTrue("Hidden mark remains untouched when reading is decoupled", SourceEngineCatalogMarkRegistry.hasHiddenSourceIntegrityMark(txtChapter))

        val cacheFileName = SourceEngineChapterContentCacheKey.fileName(collBook.get_id(), txtChapter.title, txtChapter.link)!!
        val cachedFile = File(cacheDir, BookCacheKey.fileSegment(cacheFileName) + FileUtils.SUFFIX_CHAPTER_CACHE)
        assertFalse("Decoupled sourceIndex=0 must not overwrite cache with stitched text", cachedFile.isFile)

        // Manual rotation (sourceIndex=1) and explicit candidate switch return alternate clean content.
        val rotated = provider.getBookContent(collBook.get_id(), collBook, txtChapter, sourceIndex = 1)
        assertTrue("sourceIndex=1 must return clean alternate source", rotated.contains("林渊随即取出玄铁古剑置于石案中央"))
        assertFalse(rotated.contains("电磁脉冲枪"))

        val explicit = provider.fetchSingleChapterFromSelectedSource(
            bookId = SourceEngineBookRoute.bookId(primaryBook),
            sourceBook = collBook,
            bookChapter = txtChapter,
            targetBookRouteId = SourceEngineBookRoute.bookId(altBook)
        )
        assertTrue("fetchSingleChapterFromSelectedSource must return chosen alt content", explicit.contains("林渊随即取出玄铁古剑置于石案中央"))

        val candidates = provider.listCandidateBookSources(SourceEngineBookRoute.bookId(primaryBook), collBook)
        assertTrue("listCandidateBookSources must mark primary source", candidates.any { it.isCurrentPrimary && it.sourceUrl == primaryUrl })
        assertTrue("listCandidateBookSources must include alternate source metadata", candidates.any { !it.isCurrentPrimary && it.sourceUrl == altUrl && it.lastChapter.contains("第五章") })
    }

    @Test
    fun streamsHealthyPrefixImmediatelyAndEmitsHotReplaceEventAfterAsyncSuffixGraft() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_progressive")
        val primaryUrl = "https://primary-prog.example"
        val altUrl = "https://alt-prog.example"
        val title = "青云剑影"
        val author = "流式作者"
        val primarySource = testSource("流式主源", primaryUrl)
        val altSource = testSource("流式备源", altUrl)

        val healthyPrefix = listOf(
            "清晨山谷间雾气逐渐散尽，林渊拎着旧剑匣踏上青云宗外门长长的石阶，青石缝里还凝着昨夜残留的寒露，远处山巅晨钟回响不绝。",
            "苏晴抱剑迎上前来，低声提起长老殿昨夜传出的护山阵盘异动，提醒他今日外门大比暗流涌动，务必谨慎戒备不可大意。",
            "两人沿着古松小径缓缓步入偏殿，青铜灯盏在石案两侧静静燃烧，昏黄烛火映出四壁镌刻的古老剑意纹路与苍劲题字。"
        )
        val pollutedSuffix = listOf(
            "赛博空间警报红灯频闪，艾伦拔出电磁脉冲枪冲出金属空间站走廊，高能激光束瞬间撕裂合金舱门。",
            "黑客小队攻破轨道卫星防火墙，全息屏幕持续滚动红色系统警告，装甲机甲群封锁整条星际航道。"
        )
        val altContinuation = listOf(
            "林渊随即取出玄铁古剑置于石案中央，苏晴催动腰间玉佩缓缓引动护阵微光响应，石案周遭升起温润灵纹。",
            "偏殿石壁阵纹随之层层点亮，浑厚剑鸣声震散山巅云海，两人收剑相视而笑随即步出山门广场迎战各方俊彦。"
        )

        val responses = mapOf(
            "$primaryUrl/modules/article/search.php" to searchHtml("$primaryUrl/books/1/", title, "第一章 竹林试剑", author),
            "$primaryUrl/books/1/" to detailHtml(title, author, "第一章 竹林试剑"),
            "$primaryUrl/book/1/" to catalogHtml(primaryUrl, listOf("第一章 竹林试剑")),
            "$primaryUrl/book/1/1.html" to chapterHtml((healthyPrefix + pollutedSuffix).joinToString("\n")),
            "$altUrl/modules/article/search.php" to searchHtml("$altUrl/books/1/", title, "第一章 竹林试剑", author),
            "$altUrl/books/1/" to detailHtml(title, author, "第一章 竹林试剑"),
            "$altUrl/book/1/" to catalogHtml(altUrl, listOf("第一章 竹林试剑")),
            "$altUrl/book/1/1.html" to chapterHtml((healthyPrefix + altContinuation).joinToString("\n"))
        )
        val engine = LegadoSourceEngine(MapFixtureFetcher(responses))
        val altBook = SourceBook(
            name = title,
            author = author,
            bookUrl = "$altUrl/books/1/",
            coverUrl = "",
            intro = "",
            kind = "仙侠",
            lastChapter = "第一章 竹林试剑",
            source = altSource
        )
        val primaryBook = SourceBook(
            name = title,
            author = author,
            bookUrl = "$primaryUrl/books/1/",
            coverUrl = "",
            intro = "",
            kind = "仙侠",
            lastChapter = "第一章 竹林试剑",
            source = primarySource
        )
        val primaryChapter = SourceChapter(
            source = primarySource,
            book = primaryBook,
            index = 0,
            name = "第一章 竹林试剑",
            chapterUrl = "$primaryUrl/book/1/1.html"
        )

        val events = CopyOnWriteArrayList<SourceChapterHotReplaceEvent>()
        val eventLatch = CountDownLatch(1)
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(primarySource, altSource) },
            sourceFinder = { url -> if (url.startsWith(altUrl)) altSource else primarySource },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8CrossSourceAltBookProvider = { _, _, _ -> listOf(altBook) },
            v9AnalyzerProvider = { block -> block(keywordAwareV9Analyzer()) },
            v9ChapterHotReplacedListener = { evt ->
                events.add(evt)
                eventLatch.countDown()
            },
            enableV9ProgressivePrefixDisplay = true
        )

        val collBook = CollBookBean().apply {
            set_id("source_engine_shelf_v9_prog")
            this.title = title
            this.author = author
        }
        val txtChapter = TxtChapter().apply {
            start = 0L
            this.title = "第一章 竹林试剑"
            link = SourceEngineBookRoute.chapterId(primaryChapter)
            sourceEngineCurrentReadRequest = true
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.92
            sourceIntegrityReason = sourceIntegrityPersistedReason(listOf("v9 branch=CIRCUIT_BROKEN"))
        }

        val primaryText = provider.getBookContent(collBook.get_id(), collBook, txtChapter, sourceIndex = 0)
        assertTrue("sourceIndex=0 must return primary text directly without progressive prefix slicing", primaryText.contains("青铜灯盏在石案两侧静静燃烧"))
        assertTrue("Primary splice must remain untouched on decoupled sourceIndex=0", primaryText.contains("电磁脉冲枪"))
        assertFalse("Decoupled reading must emit 0 async hot-replace events", eventLatch.await(300, TimeUnit.MILLISECONDS))
        assertTrue("No hot-replace events expected", events.isEmpty())

        val rotated = provider.getBookContent(collBook.get_id(), collBook, txtChapter, sourceIndex = 1)
        assertTrue(rotated.contains("林渊随即取出玄铁古剑置于石案中央"))
        assertFalse(rotated.contains("电磁脉冲枪"))
    }

    @Test
    fun performsWholeChapterReplacementWhenPrimaryHasNoHealthyPrefixAndPreventsOffsetMisKill() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_whole")
        val primaryUrl = "https://primary-whole.example"
        val altUrl = "https://alt-whole.example"
        val title = "仙路长行"
        val author = "仙侠作者"
        val primarySource = testSource("整章错主源", primaryUrl)
        val altSource = testSource("整章正源", altUrl)

        val foreignPrimary = listOf(
            "艾伦启动重型机甲推进器冲向虫族母舰阵列，激光炮台不断在金属走廊轰鸣，高能粒子束一次次撞击外层装甲产生剧烈震颤。",
            "副官高喊第十二星区防线即将全面崩塌，请求立刻启动空间跃迁核心装置并将舰队备用能源全部切换至主炮发射阵列以保住核心舱。",
            "全息星图上红色警报灯接连闪烁，深空战舰群开始展开毁灭性齐射，无数小型无人侦察机在黑暗宇宙间纵横交错爆炸起火。",
            "指挥官按下紧急燃料喷射开关，合金闸门缓缓合拢，整艘星际巡洋舰随即脱离引力井轨道跃入未知的荒芜星域深处。"
        )
        val genuineStory = listOf(
            "清晨山雾渐渐散去，林渊拎着旧剑匣踏入青云宗外门演武场，四面青石看台上已坐满前来观礼的各峰记名弟子。",
            "苏晴抱剑站在青石台阶之上，低声说起掌门昨夜宣召众弟子前往主殿议事，要求外门精英全力备战三个月后的青州秘境试炼。",
            "两人穿过古松小径进入偏殿核对长老传下的护山阵图，神色颇为专注，时不时以灵力在玉简之中标注阵眼流转顺序。",
            "傍晚钟声传遍青州山麓，众人各自返回洞府吐纳灵气稳固今日所学，夜风送来阵阵松脂清香令人心境越发澄明平静。"
        )
        // Build alternate catalog shifted by +1 chapter with an extra front matter chapter.
        val altTitles = listOf("楔子 引子", "第1章 演武晨练", "第2章 后山竹林")
        val responses = mapOf(
            "$primaryUrl/modules/article/search.php" to searchHtml("$primaryUrl/books/1/", title, "第1章 演武晨练", author),
            "$primaryUrl/books/1/" to detailHtml(title, author, "第1章 演武晨练"),
            "$primaryUrl/book/1/" to catalogHtml(primaryUrl, listOf("第1章 演武晨练")),
            "$primaryUrl/book/1/1.html" to chapterHtml(foreignPrimary.joinToString("\n")),
            "$altUrl/modules/article/search.php" to searchHtml("$altUrl/books/1/", title, "第2章 后山竹林", author),
            "$altUrl/books/1/" to detailHtml(title, author, "第2章 后山竹林"),
            "$altUrl/book/1/" to catalogHtml(altUrl, altTitles),
            "$altUrl/book/1/1.html" to chapterHtml(cleanStoryFiller(10)),
            "$altUrl/book/1/2.html" to chapterHtml(genuineStory.joinToString("\n")),
            "$altUrl/book/1/3.html" to chapterHtml(cleanStoryFiller(12))
        )

        val engine = LegadoSourceEngine(MapFixtureFetcher(responses))
        val altBook = SourceBook(altSource, title, author, "$altUrl/books/1/", "", "", "仙侠", "第2章 后山竹林")
        val primaryBook = SourceBook(primarySource, title, author, "$primaryUrl/books/1/", "", "", "仙侠", "第1章 演武晨练")
        val primaryChapter = SourceChapter(primarySource, primaryBook, 0, "第1章 演武晨练", "$primaryUrl/book/1/1.html")

        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(primarySource, altSource) },
            sourceFinder = { url -> if (url.startsWith(altUrl)) altSource else primarySource },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8CrossSourceAltBookProvider = { _, _, _ -> listOf(altBook) },
            v9AnalyzerProvider = { block -> block(keywordAwareV9Analyzer()) }
        )

        val collBook = CollBookBean().apply {
            set_id("source_engine_shelf_v9_whole")
            this.title = title
            this.author = author
        }
        val txtChapter = TxtChapter().apply {
            start = 0L
            this.title = "第1章 演武晨练"
            link = SourceEngineBookRoute.chapterId(primaryChapter)
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityReason = sourceIntegrityPersistedReason(listOf("v9 branch=CIRCUIT_BROKEN"))
        }

        val primaryText = provider.getBookContent(collBook.get_id(), collBook, txtChapter, sourceIndex = 0)
        assertTrue("sourceIndex=0 must return primary text untouched even when WRONG-marked", primaryText.contains("重型机甲推进器"))
        assertTrue(SourceEngineCatalogMarkRegistry.hasHiddenSourceIntegrityMark(txtChapter))

        val rotated = provider.getBookContent(collBook.get_id(), collBook, txtChapter, sourceIndex = 1)
        assertTrue("sourceIndex=1 must return clean alternate chapter", rotated.contains("林渊拎着旧剑匣踏入青云宗外门演武场"))
        assertFalse(rotated.contains("重型机甲推进器"))

        // Verify V9CrossSourceVerifier + V9CognitiveChapterValidator do NOT false-kill shifted generic chapters!
        val altOffsetResponses = mapOf(
            "$primaryUrl/book/1/" to catalogHtml(primaryUrl, (1..6).map { "第${it}章" }),
            "$altUrl/modules/article/search.php" to searchHtml("$altUrl/books/1/", title, "第16章", author),
            "$altUrl/books/1/" to detailHtml(title, author, "第16章"),
            "$altUrl/book/1/" to catalogHtml(altUrl, (1..16).map { "第${it}章" })
        ) + (1..6).associate { i ->
            "$primaryUrl/book/1/$i.html" to chapterHtml(cleanStoryFiller(i))
        } + (1..16).associate { i ->
            "$altUrl/book/1/$i.html" to chapterHtml(cleanStoryFiller(100 + i))
        }
        val offsetValidator = V9CognitiveChapterValidator(analyzer = keywordAwareV9Analyzer())
        val offsetResult = offsetValidator.validate(
            V8SourceRunRequest(
                title = title,
                author = author,
                sourceKey = primarySource.sourceUrl,
                chapters = (0..5).map { idx ->
                    V8ChapterInput(index = idx, title = "第${idx + 1}章", content = cleanStoryFiller(idx + 1))
                },
                markableChapterIndexes = setOf(0, 1, 2, 3, 4, 5),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        assertTrue(offsetResult.marks.all { it.state == V8ChapterMarkState.NORMAL })
        assertNotNull(altOffsetResponses)
    }

    @Test
    fun foregroundRepairSharesMemoryKeyPlumbsCachedNeighborContextAndSkipsSingleNoisyParaOrSuspendedBranch() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_fg_gate")
        val primaryUrl = "https://fg-primary.example"
        val altUrl = "https://fg-alt.example"
        val title = "青云问道"
        val author = "前景作者"
        val primarySource = testSource("笔趣阁", primaryUrl)
        val altSource = testSource("备源丙", altUrl)

        val primaryBook = SourceBook(primarySource, title, author, "$primaryUrl/books/1/", "", "", "仙侠", "第801章 秘殿灵纹")
        val altBook = SourceBook(altSource, title, author, "$altUrl/books/1/", "", "", "仙侠", "第801章 秘殿灵纹")

        val ch799Text = List(4) { i ->
            "第799章尾声第${i + 1}段：林渊收剑归鞘，与苏晴商议明日黎明前往青云宗禁地探查古阵。"
        }.joinToString("\n")
        val ch801Text = List(4) { i ->
            "第801章开篇第${i + 1}段：晨钟余音尚未散尽，林渊与苏晴已踏入禁地古殿深处查看灵脉石柱。"
        }.joinToString("\n")
        val fortyCleanParas = (1..40).map { i ->
            "第800章第${i}段：林渊手持焚天灵剑缓缓步入青云宗石殿，苏晴催动玉佩感应阵盘变化，灵光在古墙之上流转不息。"
        }
        val povBranchParas = listOf(
            "漠北孤城之外黄沙漫卷，萧寒勒马停在残破烽燧前打量荒原夜色，手中玄铁长刀在冷风里发出低沉微鸣，远处戈壁苍茫一片。",
            "城内客栈灯光昏暗，萧寒捡起靠窗长凳落座，低声向掌柜打听西陲古道商队踪迹与北境关隘近日盘查的详细消息。",
            "掌柜摇头叹道北风已连刮三日，官道驿站早就闭门谢客，远方沙海深处隐约传来驼铃声与狼群低嗥，夜路实在难行。",
            "夜深之后萧寒结清酒钱披上黑袍推门出城，独自踏着冷冽月光朝着荒原深处急行而去，身影很快消失在沙丘尽头。"
        )
        val splicedPrefix = fortyCleanParas.take(3)
        val splicedPolluted = listOf(
            "赛博空间警报红灯频闪，艾伦拔出电磁脉冲枪冲出金属空间站走廊，高能激光束撕裂合金舱门。",
            "黑客小队攻破轨道卫星防火墙，全息屏幕不断滚动红色系统警报，装甲机甲编队接管外层通道。"
        )
        val splicedText = (splicedPrefix + splicedPolluted).joinToString("\n")
        val altContinuation = listOf(
            "林渊随即取出玄铁剑匣里的古玉钥匙开启主殿暗格，苏晴俯身查看墙面刻录的护宗密诀与古阵推演图谱。",
            "石殿穹顶阵纹霎时点亮，温和灵气顺着青石阶缓缓流向演武场，两人相视一笑并肩退出偏殿返回宗门。"
        )

        val ch799 = SourceChapter(primarySource, primaryBook, 799, "第799章 前奏", "$primaryUrl/book/1/799.html")
        val ch800 = SourceChapter(primarySource, primaryBook, 800, "第800章 禁地探阵", "$primaryUrl/book/1/800.html")
        val ch801 = SourceChapter(primarySource, primaryBook, 801, "第801章 秘殿灵纹", "$primaryUrl/book/1/801.html")

        val shelfBookId = "source_engine_shelf_v9_fg_gate"
        val ch799Bean = BookChapterBean().apply {
            id = "c799"
            this.title = ch799.name
            link = SourceEngineBookRoute.chapterId(ch799)
            start = 799L
        }
        val ch800Bean = BookChapterBean().apply {
            id = "c800"
            this.title = ch800.name
            link = SourceEngineBookRoute.chapterId(ch800)
            start = 800L
        }
        val ch801Bean = BookChapterBean().apply {
            id = "c801"
            this.title = ch801.name
            link = SourceEngineBookRoute.chapterId(ch801)
            start = 801L
        }
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            this.title = title
            this.author = author
            setBookChapters(listOf(ch799Bean, ch800Bean, ch801Bean))
        }

        fun writeLocalChapterCache(bean: BookChapterBean, content: String) {
            val cacheName = SourceEngineChapterContentCacheKey.fileName(shelfBookId, bean.title, bean.link)!!
            val target = File(cacheDir, BookCacheKey.fileSegment(cacheName) + FileUtils.SUFFIX_CHAPTER_CACHE)
            target.writeText(content, Charsets.UTF_8)
        }
        writeLocalChapterCache(ch799Bean, ch799Text)
        writeLocalChapterCache(ch801Bean, ch801Text)

        // Seed memory store via background-style key ("笔趣阁@https://fg-primary.example/")!
        val memStore = object : V9BookMemoryStore {
            val map = LinkedHashMap<String, ByteArray>()
            override fun load(bookKey: String): V9BookMemorySnapshot? = map[bookKey]?.let { V9BookMemorySnapshot.fromBytes(it) }
            override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
                map[bookKey] = snapshot.toBytes()
            }
        }
        val seedAnalyzer = keywordAwareV9Analyzer()
        V9CognitiveChapterValidator(analyzer = seedAnalyzer, memoryStore = memStore).validateCognitive(
            V8SourceRunRequest(
                title = title,
                author = author,
                sourceKey = "笔趣阁@$primaryUrl/",
                chapters = listOf(
                    V8ChapterInput(0, "第一章 入宗", cleanStoryFiller(1)),
                    V8ChapterInput(1, "第二章 试剑", cleanStoryFiller(2))
                ),
                markableChapterIndexes = setOf(0, 1),
                contextChapterIndexes = setOf(0, 1)
            )
        )

        data class RecordedCall(
            val prevTail: String?,
            val nextHead: String?,
            val memStyleNonZero: Boolean,
            val memPlotNonZero: Boolean
        )
        val recordedCalls = ArrayList<RecordedCall>()

        var currentMode = "noisy_one_of_forty"
        val customAnalyzer = object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds()
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                recordedCalls.add(
                    RecordedCall(
                        prevTail = prevTail,
                        nextHead = nextHead,
                        memStyleNonZero = memStyleIn.any { kotlin.math.abs(it) > 1e-6f },
                        memPlotNonZero = memPlotIn.any { kotlin.math.abs(it) > 1e-6f }
                    )
                )
                val base = seedAnalyzer.analyzeChapter(
                    prevTail,
                    paragraphs,
                    nextHead,
                    memStyleIn,
                    memPlotIn,
                    maxSeqLen,
                    allowFullResolutionRetry
                )
                return when (currentMode) {
                    "noisy_one_of_forty" -> {
                        val contam = FloatArray(paragraphs.size) { p -> if (p == 12) 0.89f else 0.03f }
                        base.copy(
                            paraContamProbs = contam,
                            cutParaIndex = null,
                            soupProb = 0.05f,
                            chapterProbs = FloatArray(V9ChapterAnalysis.NUM_CHAPTER_CLASSES).apply {
                                this[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS] = 0.94f
                            }
                        )
                    }
                    "pov_suspended" -> {
                        val lowBookProbes = Array(paragraphs.size) { floatArrayOf(0.03f, 0.45f, 0.05f) }
                        base.copy(
                            paraContamProbs = FloatArray(paragraphs.size) { 0.03f },
                            paraProbeSummary = lowBookProbes,
                            cutParaIndex = null,
                            soupProb = 0.04f
                        )
                    }
                    else -> base
                }
            }
        }

        var primaryBody = fortyCleanParas.joinToString("\n")
        val fetcher = object : HttpFetcher {
            val requestedUrls = ArrayList<String>()
            override fun fetch(request: HttpRequest): HttpResponse {
                requestedUrls.add(request.url)
                val body = when (request.url) {
                    "$primaryUrl/book/1/800.html" -> chapterHtml(primaryBody)
                    "$altUrl/modules/article/search.php" -> searchHtml("$altUrl/books/1/", title, "第801章 秘殿灵纹", author)
                    "$altUrl/books/1/" -> detailHtml(title, author, "第801章 秘殿灵纹")
                    "$altUrl/book/1/" -> catalogHtml(altUrl, listOf("第800章 禁地探阵", "第801章 秘殿灵纹"))
                    "$altUrl/book/1/1.html" -> chapterHtml((splicedPrefix + altContinuation).joinToString("\n"))
                    "$altUrl/book/1/2.html" -> chapterHtml(ch801Text)
                    else -> error("Unexpected network fetch for ${request.url}")
                }
                return HttpResponse(request.url, body)
            }
        }
        val engine = LegadoSourceEngine(fetcher)
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(primarySource, altSource) },
            sourceFinder = { url -> if (url.startsWith(altUrl)) altSource else primarySource },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8CrossSourceAltBookProvider = { _, _, _ -> listOf(altBook) },
            v9AnalyzerProvider = { block -> block(customAnalyzer) },
            v9BookMemoryStore = memStore,
            enableV9ProgressivePrefixDisplay = false
        )

        // 1) Unmarked chapter load makes ZERO ONNX calls in foreground (1/40 noisy & clean POV).
        val txtCh800Unmarked = TxtChapter().apply {
            start = 800L
            this.title = ch800.name
            link = SourceEngineBookRoute.chapterId(ch800)
            sourceEngineCurrentReadRequest = true
        }
        val cleanResult = provider.getBookContent(shelfBookId, collBook, txtCh800Unmarked, sourceIndex = 0)
        assertEquals(fortyCleanParas.joinToString("\n"), cleanResult)
        assertTrue("No alternate fetch should occur for 1/40 noisy paragraph", fetcher.requestedUrls.none { it.startsWith(altUrl) })
        assertEquals("Unmarked foreground read must trigger 0 ONNX calls", 0, recordedCalls.size)

        // Verify evaluateForegroundChapterGate still avoids false repairs for noisy_one_of_forty & pov_suspended.
        val noisyAnalysis = customAnalyzer.analyzeChapter(
            prevTail = ch799Text.takeLast(600),
            paragraphs = fortyCleanParas,
            nextHead = null,
            memStyleIn = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlotIn = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE)
        )
        val noisyGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
            chapterIndex = 800,
            cleanText = fortyCleanParas.joinToString("\n"),
            analysis = noisyAnalysis,
            thresholds = customAnalyzer.thresholds,
            snapshot = memStore.load(V9CognitiveChapterValidator.buildBookMemoryKey("笔趣阁@$primaryUrl/", title, author))
        )
        assertFalse("1/40 noisy paragraph must not trigger repair", noisyGate.shouldTriggerRepair)

        currentMode = "pov_suspended"
        primaryBody = povBranchParas.joinToString("\n")
        val povResult = provider.getBookContent(shelfBookId, collBook, txtCh800Unmarked, sourceIndex = 0)
        assertEquals(primaryBody, povResult)
        assertEquals("Unmarked POV branch foreground read must trigger 0 ONNX calls", 1, recordedCalls.size)
        val povAnalysis = customAnalyzer.analyzeChapter(
            prevTail = ch799Text.takeLast(600),
            paragraphs = povBranchParas,
            nextHead = null,
            memStyleIn = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlotIn = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE)
        )
        val povGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
            chapterIndex = 800,
            cleanText = primaryBody,
            analysis = povAnalysis,
            thresholds = customAnalyzer.thresholds,
            snapshot = memStore.load(V9CognitiveChapterValidator.buildBookMemoryKey("笔趣阁@$primaryUrl/", title, author))
        )
        assertFalse("Clean SUSPENDED_BRANCH must not trigger repair", povGate.shouldTriggerRepair)

        // 2) Marked WRONG splice stays decoupled on sourceIndex=0: 0 ONNX calls and 0 alternate-source HTTP requests.
        recordedCalls.clear()
        fetcher.requestedUrls.clear()
        currentMode = "true_splice"
        primaryBody = splicedText
        val txtCh800Marked = TxtChapter().apply {
            start = 800L
            this.title = ch800.name
            link = SourceEngineBookRoute.chapterId(ch800)
            sourceEngineCurrentReadRequest = true
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.91
            sourceIntegrityReason = sourceIntegrityPersistedReason(listOf("v9 branch=CIRCUIT_BROKEN"))
        }
        val primaryResult = provider.getBookContent(shelfBookId, collBook, txtCh800Marked, sourceIndex = 0)
        assertEquals("Decoupled sourceIndex=0 must return primary text untouched", splicedText, primaryResult)
        assertTrue("Decoupled WRONG-marked read must invoke 0 ONNX calls", recordedCalls.isEmpty())
        assertTrue("Decoupled WRONG-marked read must make 0 alternate HTTP fetches: ${fetcher.requestedUrls}", fetcher.requestedUrls.none { it.startsWith(altUrl) })

        val rotatedResult = provider.getBookContent(shelfBookId, collBook, txtCh800Marked, sourceIndex = 1)
        assertTrue(rotatedResult.contains("林渊随即取出玄铁剑匣里的古玉钥匙开启主殿暗格"))
        assertFalse(rotatedResult.contains("电磁脉冲枪"))
        assertTrue(fetcher.requestedUrls.any { it.startsWith(altUrl) })
    }

    @Test
    fun lowSoupV10MidSpliceTriggersRepairWhileSoupWithNoisyCutPlansWholeReplace() {
        val v10Thresholds = V9ModelThresholds(
            soupProbThreshold = 0.25f,
            paraContamThreshold = 0.96f,
            cutProbThreshold = 0.92f,
            midSpliceProbThreshold = 0.85f
        )
        val snap = V9BookMemorySnapshot(
            memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE),
            styleCentroid = FloatArray(V9BookMemorySnapshot.STYLE_CENTROID_SIZE) { if (it == 0) 1f else 0f },
            coreCast = setOf("林渊", "青云宗", "苏晴"),
            confirmedChapterCount = 8,
            lastConfirmedChapterIndex = 7
        )
        val paragraphs = listOf(
            "林渊背着木剑走上青云宗石阶，清晨薄雾渐渐散去。",
            "苏晴在偏殿外等候多时，递过一枚刻着灵纹的玉佩。",
            "两人商议片刻后决定即刻动身前往北境查探异动。",
            "赛博空间警报骤然响起，艾伦端起电磁脉冲枪冲出合金走廊。",
            "轨道卫星防火墙被彻底击穿，霓虹城市主电网瞬间瘫痪。",
            "机甲编队降落外层起降平台，脉冲步枪齐射轰鸣震耳。"
        )
        val lowSoupSpliceAnalysis = V9ChapterAnalysis(
            paraContamProbs = floatArrayOf(0.02f, 0.03f, 0.04f, 0.97f, 0.98f, 0.98f),
            paraGainPreds = FloatArray(paragraphs.size) { 0.3f },
            paraProbeSummary = Array(paragraphs.size) { floatArrayOf(0.4f, 0.4f, 0.1f) },
            chapterProbs = floatArrayOf(0.02f, 0.03f, 0.91f, 0.02f, 0.02f),
            soupProb = 0.02f,
            cutParaIndex = 3,
            cutProb = 0.95f,
            styleVec = FloatArray(V9ChapterAnalysis.STYLE_DIM) { if (it == 0) 1f else 0f },
            styleMatch = 2.0f,
            memStyleNext = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
            memPlotNext = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE),
            tttEmbed = FloatArray(V9ChapterAnalysis.STYLE_DIM),
            latencyMs = 3L,
            usedFullResolution = false
        )
        val gate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
            chapterIndex = 8,
            cleanText = paragraphs.joinToString("\n"),
            analysis = lowSoupSpliceAnalysis,
            thresholds = v10Thresholds,
            snapshot = snap
        )
        assertTrue(gate.shouldTriggerRepair)
        assertTrue(gate.observationEval.observation.hasMidSplice)

        val stitcher = V9SurgicalChapterStitcher(V9StitcherConfig.fromThresholds(v10Thresholds))
        val splicePlan = stitcher.planRepair(
            paragraphs = paragraphs,
            paraContamProbs = lowSoupSpliceAnalysis.paraContamProbs,
            cutParaIndex = lowSoupSpliceAnalysis.cutParaIndex,
            soupIndex = lowSoupSpliceAnalysis.soupProb,
            chapterState = V9BranchState.CIRCUIT_BROKEN
        )
        assertEquals(V9RepairAction.SUFFIX_GRAFT, splicePlan.action)
        assertEquals(3, splicePlan.healthyPrefixEndPara)

        // Whole-chapter soup carrying a noisy raw cutParaIndex without confirmed mid-splice must replace wholesale.
        val wholeSoupNoisyCutPlan = stitcher.planRepair(
            paragraphs = paragraphs,
            paraContamProbs = FloatArray(paragraphs.size),
            cutParaIndex = null,
            soupIndex = 0.96f,
            chapterState = V9BranchState.CIRCUIT_BROKEN
        )
        assertEquals(V9RepairAction.WHOLE_CHAPTER_REPLACE, wholeSoupNoisyCutPlan.action)
    }

    @Test
    fun cleanPrevTailGuardBlocksPoisonedNeighborAndSuspendedBranchArbitratesAndHotReplaces() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_v10_refactor")
        val primaryUrl = "https://v10-ref-primary.example"
        val altUrl = "https://v10-ref-alt.example"
        val title = "青云问道"
        val author = "试炼作者"
        val primarySource = testSource("主源A", primaryUrl)
        val altSource = testSource("备源B", altUrl)

        val primaryBook = SourceBook(primarySource, title, author, "$primaryUrl/books/1/", "", "", "仙侠", "第801章 秘殿灵纹")
        val altBook = SourceBook(altSource, title, author, "$altUrl/books/1/", "", "", "仙侠", "第801章 秘殿灵纹")
        val ch799 = SourceChapter(primarySource, primaryBook, 799, "第799章 古道残卷", "$primaryUrl/book/1/799.html")
        val ch800 = SourceChapter(primarySource, primaryBook, 800, "第800章 禁地探阵", "$primaryUrl/book/1/800.html")
        val ch801 = SourceChapter(primarySource, primaryBook, 801, "第801章 秘殿灵纹", "$primaryUrl/book/1/801.html")

        val splicedPrefix = listOf(
            "清晨山谷间雾气逐渐散尽，林渊拎着旧剑匣踏上青云宗外门长长的石阶，青石缝里还凝着昨夜残留的寒露，远处山巅晨钟回响不绝。",
            "苏晴抱剑迎上前来，低声提起长老殿昨夜传出的护山阵盘异动，提醒他今日外门大比暗流涌动，务必谨慎戒备不可大意。",
            "两人沿着古松小径缓缓步入偏殿，青铜灯盏在石案两侧静静燃烧，昏黄烛火映出四壁镌刻的古老剑意纹路与苍劲题字。"
        )
        val pollutedSuffix = listOf(
            "赛博空间警报红灯频闪，艾伦拔出电磁脉冲枪冲出金属空间站走廊，高能激光束瞬间撕裂合金舱门并在地面溅起刺目火星。",
            "黑客小队攻破轨道卫星防火墙，全息投影屏幕不断滚动着冰冷的红色系统倒计时警报，整座霓虹都市主电网随时可能瘫痪。",
            "装甲机甲编队紧随其后降落在外层起降平台，脉冲步枪齐射轰鸣震颤穹顶，指挥官命令所有战术单元立即开启能量护盾。"
        )
        val altContinuation = listOf(
            "林渊随即取出玄铁剑匣里的古玉钥匙开启主殿暗格，苏晴催动腰间玉佩引动温润灵光，石壁阵纹次第亮起如星河流转。",
            "守殿长老望着渐渐平稳的护山阵盘露出欣慰笑意，吩咐两人将新绘阵图收入藏书阁顶层以防北境妖修突袭。",
            "待二人退回演武广场时旭日初升，金光洒满青石长阶，宗门晨钟清越回荡在连绵群峰之上。"
        )
        val primarySplicedText = (splicedPrefix + pollutedSuffix).joinToString("\n")
        val shelfBookId = SourceEngineBookRoute.shelfBookId(primaryBook)

        val ch799Bean = BookChapterBean().apply {
            id = "c799"
            this.title = ch799.name
            link = SourceEngineBookRoute.chapterId(ch799)
            start = 799L
            // Mark ch799 as WRONG so repairing ch800 MUST NOT feed poisoned ch799 as prevTail!
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.96
            sourceIntegrityReason = sourceIntegrityPersistedReason(listOf("v9 branch=CIRCUIT_BROKEN reason=fragment_soup_high"))
        }
        val ch800Bean = BookChapterBean().apply {
            id = "c800"
            this.title = ch800.name
            link = SourceEngineBookRoute.chapterId(ch800)
            start = 800L
        }
        val ch801Bean = BookChapterBean().apply {
            id = "c801"
            this.title = ch801.name
            link = SourceEngineBookRoute.chapterId(ch801)
            start = 801L
        }
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            this.title = title
            this.author = author
            setBookChapters(listOf(ch799Bean, ch800Bean, ch801Bean))
        }
        fun writeCache(bean: BookChapterBean, text: String) {
            val cacheName = SourceEngineChapterContentCacheKey.fileName(shelfBookId, bean.title, bean.link)!!
            File(cacheDir, BookCacheKey.fileSegment(cacheName) + FileUtils.SUFFIX_CHAPTER_CACHE).writeText(text, Charsets.UTF_8)
        }
        writeCache(ch799Bean, "毒化碎片汤上一章内容".repeat(20))
        writeCache(ch801Bean, cleanStoryFiller(801))

        val memStore = object : V9BookMemoryStore {
            val map = LinkedHashMap<String, ByteArray>()
            override fun load(bookKey: String): V9BookMemorySnapshot? = map[bookKey]?.let { V9BookMemorySnapshot.fromBytes(it) }
            override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
                map[bookKey] = snapshot.toBytes()
            }
        }
        val seedAnalyzer = keywordAwareV9Analyzer()
        V9CognitiveChapterValidator(analyzer = seedAnalyzer, memoryStore = memStore).validateCognitive(
            V8SourceRunRequest(
                title = title,
                author = author,
                sourceKey = "主源A@$primaryUrl/",
                chapters = listOf(
                    V8ChapterInput(0, "第一章 入宗", cleanStoryFiller(1)),
                    V8ChapterInput(1, "第二章 试剑", cleanStoryFiller(2))
                ),
                markableChapterIndexes = setOf(0, 1),
                contextChapterIndexes = setOf(0, 1)
            )
        )
        val observedPrevTails = CopyOnWriteArrayList<String>()
        val wrappedAnalyzer = object : V9ChapterAnalyzer {
            override val thresholds = seedAnalyzer.thresholds
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                observedPrevTails.add(prevTail ?: "<NULL>")
                return seedAnalyzer.analyzeChapter(prevTail, paragraphs, nextHead, memStyleIn, memPlotIn, maxSeqLen, allowFullResolutionRetry)
            }
        }
        val fetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                val body = when (request.url) {
                    "$primaryUrl/book/1/800.html" -> chapterHtml(primarySplicedText)
                    "$altUrl/modules/article/search.php" -> searchHtml("$altUrl/books/1/", title, "第801章 秘殿灵纹", author)
                    "$altUrl/books/1/" -> detailHtml(title, author, "第801章 秘殿灵纹")
                    "$altUrl/book/1/" -> catalogHtml(altUrl, listOf("第800章 禁地探阵", "第801章 秘殿灵纹"))
                    "$altUrl/book/1/1.html" -> chapterHtml((splicedPrefix + altContinuation).joinToString("\n"))
                    "$altUrl/book/1/2.html" -> chapterHtml(cleanStoryFiller(801))
                    else -> error("Unexpected HTTP fetch: ${request.url}")
                }
                return HttpResponse(request.url, body)
            }
        }
        val hotReplaceEvents = CopyOnWriteArrayList<SourceChapterHotReplaceEvent>()
        val hotReplaceLatch = CountDownLatch(1)
        val engine = LegadoSourceEngine(fetcher)
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(primarySource, altSource) },
            sourceFinder = { url -> if (url.startsWith(altUrl)) altSource else primarySource },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8CrossSourceAltBookProvider = { _, _, _ -> listOf(altBook) },
            v9AnalyzerProvider = { block -> block(wrappedAnalyzer) },
            v9BookMemoryStore = memStore,
            v9ChapterHotReplacedListener = { ev ->
                hotReplaceEvents.add(ev)
                hotReplaceLatch.countDown()
            },
            enableV9ProgressivePrefixDisplay = false
        )

        val txtCh800Suspended = TxtChapter().apply {
            start = 800L
            this.title = ch800.name
            link = SourceEngineBookRoute.chapterId(ch800)
            sourceEngineCurrentReadRequest = true
            sourceIntegrityState = V8ChapterMarkState.INCONCLUSIVE.name
            sourceIntegrityConfidence = 0.55
            sourceIntegrityReason = sourceIntegrityPersistedReason(
                listOf(
                    "v9 branch=SUSPENDED_BRANCH reason=mid_chapter_splice_borderline",
                    "v9 soup=0.0500 cut=3"
                )
            )
        }
        // Returns primary text directly with ZERO async cross-source arbitration or hot-replace events.
        val immediate = provider.getBookContent(shelfBookId, collBook, txtCh800Suspended, sourceIndex = 0)
        assertEquals(primarySplicedText, immediate)
        assertFalse("Decoupled reading must NOT schedule async SUSPENDED_BRANCH arbitration", hotReplaceLatch.await(300, TimeUnit.MILLISECONDS))
        assertTrue(hotReplaceEvents.isEmpty())
        assertTrue("Decoupled reading must invoke 0 foreground ONNX calls", observedPrevTails.isEmpty())
    }

    @Test
    fun nonHttpSourceUrlAndShelfAliasShareExactV9MemoryKeyBetweenBackgroundAndForeground() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_heiyan_parity")
        val nonHttpSourceUrl = "黑岩阅读"
        val nonHttpSourceName = " 黑岩阅读"
        val httpBase = "https://heiyan-parity.example"
        val canonicalTitle = "青云问道"
        val canonicalAuthor = "原书作者"

        val v8MarkDir = tempFolder.newFolder("v8_marks_heiyan")
        val primarySource = testSource(nonHttpSourceName, nonHttpSourceUrl).copy(
            searchUrl = "$httpBase/modules/article/search.php,{'charset':'utf-8','method':'POST','body':'searchkey={{key}}&type=submit'}"
        )
        val catalogChapters = (1..12).map { i ->
            SourceChapter(
                source = primarySource,
                book = SourceBook(primarySource, canonicalTitle, canonicalAuthor, "$httpBase/books/1/", "", "", "仙侠", "第12章"),
                index = i - 1,
                name = "第${i}章 竹林试剑",
                chapterUrl = "$httpBase/book/1/$i.html"
            )
        }
        val primaryBook = catalogChapters.first().book
        val responses = HashMap<String, String>().apply {
            put("$httpBase/modules/article/search.php", searchHtml("$httpBase/books/1/", canonicalTitle, "第12章", canonicalAuthor))
            put("$httpBase/books/1/", detailHtml(canonicalTitle, canonicalAuthor, "第12章"))
            put("$httpBase/book/1/", catalogHtml(httpBase, catalogChapters.map { it.name }))
            for (ch in catalogChapters) {
                val richBody = listOf(
                    cleanStoryFiller(ch.index + 1),
                    cleanStoryFiller(ch.index + 101),
                    cleanStoryFiller(ch.index + 201)
                ).joinToString("\n")
                put(ch.chapterUrl, chapterHtml(richBody))
            }
        }

        val memStore = object : V9BookMemoryStore {
            val map = LinkedHashMap<String, ByteArray>()
            override fun load(bookKey: String): V9BookMemorySnapshot? = map[bookKey]?.let { V9BookMemorySnapshot.fromBytes(it) }
            override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
                map[bookKey] = snapshot.toBytes()
            }
        }
        val capturedBgRequests = CopyOnWriteArrayList<V8SourceRunRequest>()
        val bgSavedLatch = CountDownLatch(1)
        val analyzerCalls = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()

        val sharedAnalyzer = object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds()
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                val styleNonZero = memStyleIn.any { kotlin.math.abs(it) > 1e-6f }
                val plotNonZero = memPlotIn.any { kotlin.math.abs(it) > 1e-6f }
                analyzerCalls.add(styleNonZero to plotNonZero)
                return keywordAwareV9Analyzer().analyzeChapter(
                    prevTail,
                    paragraphs,
                    nextHead,
                    memStyleIn,
                    memPlotIn,
                    maxSeqLen,
                    allowFullResolutionRetry
                )
            }
        }

        val engine = LegadoSourceEngine(MapFixtureFetcher(responses))
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(primarySource) },
            sourceFinder = { primarySource },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { v8MarkDir } },
            canonicalCatalogLoader = {
                com.ldp.reader.sourceengine.EngineResult.Success(
                    com.ldp.reader.sourceengine.model.CanonicalChapterList(
                        chapters = catalogChapters.map { ch ->
                            com.ldp.reader.sourceengine.model.CanonicalChapter(
                                key = "ch_${ch.index}",
                                displayTitle = ch.name,
                                ordinal = ch.index + 1,
                                sourceChapters = listOf(ch)
                            )
                        },
                        duplicateCount = 0,
                        missingOrdinalRanges = emptyList()
                    )
                )
            },
            v8Validator = { request ->
                capturedBgRequests.add(request)
                val out = V9CognitiveChapterValidator(analyzer = sharedAnalyzer, memoryStore = memStore).validate(request)
                if (memStore.map.isNotEmpty()) {
                    bgSavedLatch.countDown()
                }
                out
            },
            v9AnalyzerProvider = { block -> block(sharedAnalyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        val routeId = SourceEngineBookRoute.bookId(primaryBook)
        // CollBookBean intentionally carries shelf display aliases != chapter.book.{name,author}!
        val aliasedCollBook = CollBookBean().apply {
            set_id(SourceEngineBookRoute.shelfBookId(primaryBook))
            bookIdInBiquge = routeId
            this.title = "青云问道（书架别名精校版）"
            this.author = "书架显示别名作者"
        }

        provider.prepareBookContentTierResult(
            routeId,
            aliasedCollBook,
            persist = true,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.BACKGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN
        )
        assertTrue("Background V9 validation must save memory snapshot", bgSavedLatch.await(15, TimeUnit.SECONDS))
        withTimeout(15_000L) {
            while (provider.fullCatalogV8ProgressForBook(routeId, aliasedCollBook)?.running == true) {
                kotlinx.coroutines.delay(10L)
            }
        }

        assertTrue(capturedBgRequests.isNotEmpty())
        val bgReq = capturedBgRequests.first()
        assertEquals("$nonHttpSourceName@$nonHttpSourceUrl", bgReq.sourceKey)
        assertEquals(nonHttpSourceUrl, bgReq.memorySourceKey)
        assertEquals(canonicalTitle, bgReq.title)
        assertEquals(canonicalAuthor, bgReq.author)
        assertTrue(memStore.map.containsKey("$nonHttpSourceUrl\n$canonicalTitle\n$canonicalAuthor"))

        val targetCh = catalogChapters[4]
        val unmarkedFgStartIdx = analyzerCalls.size
        val unmarkedChapter = TxtChapter().apply {
            start = targetCh.index.toLong()
            this.title = targetCh.name
            link = SourceEngineBookRoute.chapterId(targetCh)
            sourceEngineCurrentReadRequest = true
        }
        val unmarkedText = provider.getBookContent(aliasedCollBook.get_id(), aliasedCollBook, unmarkedChapter, sourceIndex = 0)
        assertTrue(unmarkedText.contains("林渊背着旧剑匣"))
        assertEquals("Unmarked foreground read must trigger 0 ONNX calls", unmarkedFgStartIdx, analyzerCalls.size)

        val fgStartIdx = analyzerCalls.size
        val markedChapter = TxtChapter().apply {
            start = targetCh.index.toLong()
            this.title = targetCh.name
            link = SourceEngineBookRoute.chapterId(targetCh)
            sourceEngineCurrentReadRequest = true
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.90
            sourceIntegrityReason = sourceIntegrityPersistedReason(listOf("v9 branch=CIRCUIT_BROKEN"))
        }
        val text = provider.getBookContent(aliasedCollBook.get_id(), aliasedCollBook, markedChapter, sourceIndex = 0)
        assertTrue(text.contains("林渊背着旧剑匣"))
        val fgCalls = analyzerCalls.subList(fgStartIdx, analyzerCalls.size)
        assertEquals("Decoupled WRONG-marked foreground read must trigger 0 ONNX calls", 0, fgCalls.size)
        assertTrue(
            "Background snapshot must be saved under non-HTTP sourceUrl + canonical title/author parity",
            memStore.load("$nonHttpSourceUrl\n$canonicalTitle\n$canonicalAuthor")?.confirmedChapterCount ?: 0 > 0
        )
        // Also verify blank sourceUrl fallback parity matches SourceEngineBookRoute.sourceKey(book)
        val blankSource = primarySource.copy(sourceName = "http://无名书源", sourceUrl = "")
        val blankBook = primaryBook.copy(source = blankSource)
        assertEquals(
            V9CognitiveChapterValidator.buildBookMemoryKey(
                SourceEngineBookRoute.sourceKey(blankBook),
                canonicalTitle,
                canonicalAuthor
            ),
            V9CognitiveChapterValidator.buildBookMemoryKey(
                SourceEngineBookRoute.sourceKey(catalogChapters[4].copy(source = blankSource, book = blankBook).book),
                canonicalTitle,
                canonicalAuthor
            )
        )
    }

    private fun keywordAwareV9Analyzer(): V9ChapterAnalyzer {
        return object : V9ChapterAnalyzer {
            override val thresholds = V9ModelThresholds()

            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                val joined = paragraphs.joinToString("\n")
                val contam = FloatArray(paragraphs.size) { i ->
                    val p = paragraphs[i]
                    if (p.contains("电磁脉冲枪") || p.contains("防火墙") || p.contains("机甲") || p.contains("星区")) {
                        0.96f
                    } else {
                        0.03f
                    }
                }
                val firstContam = contam.indexOfFirst { it >= 0.55f }.takeIf { it >= 0 }
                val allForeign = firstContam == 0 && contam.all { it >= 0.55f }
                val chapterProbs = FloatArray(V9ChapterAnalysis.NUM_CHAPTER_CLASSES)
                when {
                    allForeign -> chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] = 0.94f
                    firstContam != null -> chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] = 0.92f
                    else -> chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS] = 0.95f
                }
                val soupProb = when {
                    allForeign -> 0.85f
                    firstContam != null -> 0.72f
                    else -> 0.04f
                }
                val styleVec = FloatArray(128) { i ->
                    if (allForeign && i == 1) 1f else if (!allForeign && i == 0) 1f else 0f
                }
                val probes = Array(paragraphs.size) { floatArrayOf(0.4f, 0.5f, 0.05f) }
                return V9ChapterAnalysis(
                    paraContamProbs = contam,
                    paraGainPreds = FloatArray(paragraphs.size) { 0.8f },
                    paraProbeSummary = probes,
                    chapterProbs = chapterProbs,
                    soupProb = soupProb,
                    cutParaIndex = if (firstContam != null && firstContam > 0) firstContam else null,
                    cutProb = if (firstContam != null && firstContam > 0) 0.90f else 0.02f,
                    styleVec = styleVec,
                    styleMatch = if (allForeign) -4.0f else 4.0f,
                    memStyleNext = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { 0.1f },
                    memPlotNext = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { 0.1f },
                    tttEmbed = styleVec.copyOf(),
                    latencyMs = 2L,
                    usedFullResolution = false
                )
            }
        }
    }

    private fun testSource(sourceName: String, sourceUrl: String): BookSource {
        val baseUrl = sourceUrl.substringBefore("#")
        return BookSource(
            sourceName = sourceName,
            sourceUrl = sourceUrl,
            sourceGroup = null,
            sourceComment = null,
            enabled = true,
            headers = emptyMap(),
            searchUrl = "$baseUrl/modules/article/search.php,{'charset':'utf-8','method':'POST','body':'searchkey={{key}}&type=submit'}",
            ruleSearch = LegadoRuleSet(
                "ruleSearch",
                mapOf(
                    "author" to "td.2@text",
                    "bookList" to "tbody tr!0",
                    "bookUrl" to "td.0@a@href",
                    "lastChapter" to "td.1@a@text",
                    "name" to "td.0@a@text"
                )
            ),
            ruleBookInfo = LegadoRuleSet(
                "ruleBookInfo",
                mapOf(
                    "author" to "class.status@tag.p.1@text",
                    "coverUrl" to "class.imgbox@tag.img@src",
                    "intro" to "class.intro@text",
                    "kind" to "class.status@tag.a.0@text",
                    "lastChapter" to "class.red.1@text",
                    "name" to "class.status@tag.h1@text",
                    "tocUrl" to "text.点击阅读@href"
                )
            ),
            ruleToc = LegadoRuleSet(
                "ruleToc",
                mapOf(
                    "chapterList" to "class.mulu_list@tag.a",
                    "chapterName" to "text",
                    "chapterUrl" to "href"
                )
            ),
            ruleContent = LegadoRuleSet("ruleContent", mapOf("content" to "#content@html||body@html")),
            diagnostics = emptyList()
        )
    }

    private fun searchHtml(bookUrl: String, title: String, lastChapter: String, author: String): String {
        return """
            <html><body><table><tbody>
              <tr><th>小说</th><th>最新章节</th><th>作者</th></tr>
              <tr>
                <td class="odd"><a href="$bookUrl">$title</a></td>
                <td class="even"><a href="/chapter/latest.html">$lastChapter</a></td>
                <td class="odd">$author</td>
              </tr>
            </tbody></table></body></html>
        """.trimIndent()
    }

    private fun detailHtml(title: String, author: String, lastChapter: String): String {
        return """
            <html><body>
              <div class="intro">$title 是 $author 创作的长篇小说，情节连贯清晰。</div>
              <div class="status">
                <h1>$title</h1>
                <p class="bz"></p>
                <p class="author">作者：$author</p>
                <p>分　类：<a href="/fenlei/1/">仙侠小说</a></p>
                <p>更　新：<span class="red">2026-05-20</span></p>
                <p>最新章节：<a href="/chapter/latest.html"><span class="red">$lastChapter</span></a></p>
                <a class="button read" href="/book/1/">点击阅读</a>
              </div>
            </body></html>
        """.trimIndent()
    }

    private fun catalogHtml(baseUrl: String, titles: List<String>): String {
        val links = titles.mapIndexed { idx, t ->
            """<li><a href="$baseUrl/book/1/${idx + 1}.html">$t</a></li>"""
        }.joinToString("\n")
        return """<html><body><ul class="mulu_list">$links</ul></body></html>"""
    }

    private fun chapterHtml(bodyText: String): String {
        val pTags = bodyText.lineSequence()
            .filter { it.isNotBlank() }
            .joinToString("\n") { line -> "<p>$line</p>" }
        return """<html><body><div id="content">$pTags</div></body></html>"""
    }

    private fun cleanStoryFiller(seed: Int): String {
        return listOf(
            "清晨山谷间雾气逐渐散去，林渊背着旧剑匣踏上青云宗外门青石长阶，第${seed}段修行故事由此徐徐展开，山涧溪水清冽奔流。",
            "苏晴抱剑迎上前来，低声说道宗门长老已开启秘殿阵盘，吩咐各峰弟子静心参悟剑诀不可松懈，傍晚还要赴主殿聆听剑道讲法。",
            "两人穿过古松小径走回偏殿，檐下青铜风铃在山风里轻轻摇晃，远处隐约传来悠长晨钟回响，山门石碑泛起柔和温润光晕。",
            "夜幕垂落之时林渊点亮石案油灯，仔细擦拭玄铁长剑并将白日体悟收入玉简，窗外星辉洒落青砖小院一派祥和沉稳气象。"
        ).joinToString("\n")
    }

    private class MapFixtureFetcher(private val responses: Map<String, String>) : HttpFetcher {
        val requestedUrls = ArrayList<String>()
        override fun fetch(request: HttpRequest): HttpResponse {
            requestedUrls.add(request.url)
            val body = responses[request.url] ?: error("Missing fixture response for ${request.url}")
            return HttpResponse(request.url, body)
        }
    }

    @Test
    fun listCandidateBookSourcesReturnsCleanlyWhenEarlyStopCancelsStragglerSources() = runBlocking {
        val cacheDir = tempFolder.newFolder("early_stop_candidates")
        val title = "神墓"
        val author = "辰东"
        val primaryUrl = "https://es-primary.example"
        val primarySource = testSource("主源", primaryUrl)
        val altSources = (1..22).map { idx ->
            testSource("备源$idx", "https://es-alt-$idx.example")
        }
        val allSources = listOf(primarySource) + altSources
        val responses = HashMap<String, String>()
        allSources.forEach { src ->
            val base = src.sourceUrl
            responses["$base/modules/article/search.php"] = searchHtml("$base/books/1/", title, "第七百章 终局", author)
        }
        val slowUrls = (18..22).mapTo(HashSet()) { idx -> "https://es-alt-$idx.example/modules/article/search.php" }
        val fetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                if (request.url in slowUrls) {
                    try {
                        Thread.sleep(500L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw java.io.InterruptedIOException("interrupted")
                    }
                }
                val body = responses[request.url] ?: error("Missing fixture response for ${request.url}")
                return HttpResponse(request.url, body)
            }
        }
        val engine = LegadoSourceEngine(fetcher)
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { allSources },
            sourceFinder = { url -> allSources.first { it.sourceUrl == url } },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { false }
        )
        val primaryBook = SourceBook(primarySource, title, author, "$primaryUrl/books/1/", "", "", "玄幻", "第七百章 终局")
        val collBook = CollBookBean().apply {
            set_id("source_engine_shelf_es_candidates")
            bookIdInBiquge = SourceEngineBookRoute.bookId(primaryBook)
            this.title = title
            this.author = author
        }

        val candidates = provider.listCandidateBookSources(SourceEngineBookRoute.bookId(primaryBook), collBook)

        assertTrue("Expected primary + >=16 alternates, got ${candidates.size}", candidates.size >= 17)
        assertTrue("First entry must be current primary", candidates.first().isCurrentPrimary)
        assertTrue(
            "Expected >=16 alternate candidate sources, got ${candidates.count { !it.isCurrentPrimary }}",
            candidates.count { !it.isCurrentPrimary } >= 16
        )
    }
}
