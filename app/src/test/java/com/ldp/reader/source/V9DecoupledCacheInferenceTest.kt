package com.ldp.reader.source

import com.ldp.reader.model.bean.BookChapterBean
import com.ldp.reader.model.bean.CollBookBean
import com.ldp.reader.sourceengine.EngineResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v8.V8SourceRunResult
import com.ldp.reader.sourceengine.content.v9.V9BookMemorySnapshot
import com.ldp.reader.sourceengine.content.v9.V9BookMemoryStore
import com.ldp.reader.sourceengine.content.v9.V9ChapterAnalysis
import com.ldp.reader.sourceengine.content.v9.V9ChapterAnalyzer
import com.ldp.reader.sourceengine.content.v9.V9CognitiveChapterValidator
import com.ldp.reader.sourceengine.content.v9.V9ModelThresholds
import com.ldp.reader.sourceengine.legado.HttpFetcher
import com.ldp.reader.sourceengine.legado.HttpRequest
import com.ldp.reader.sourceengine.legado.HttpResponse
import com.ldp.reader.sourceengine.legado.LegadoRuleSet
import com.ldp.reader.sourceengine.legado.LegadoSourceEngine
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.BookSourceType
import com.ldp.reader.sourceengine.model.CanonicalChapter
import com.ldp.reader.sourceengine.model.CanonicalChapterList
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceBookDetail
import com.ldp.reader.sourceengine.model.SourceChapter
import com.ldp.reader.utils.BookCacheKey
import com.ldp.reader.utils.FileUtils
import com.ldp.reader.widget.page.TxtChapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class V9DecoupledCacheInferenceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun switchOffPerformsZeroDownloadsZeroInferenceAndZeroForegroundOnnx() = runBlocking {
        val cacheDir = tempFolder.newFolder("switch_off_cache")
        val markDir = tempFolder.newFolder("switch_off_marks")
        val baseUrl = "https://switch-off.example"
        val source = buildBookSource("关开关测试源", baseUrl)
        val title = "青云剑途"
        val author = "玄木"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 8)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val collBook = CollBookBean().apply {
            set_id(SourceEngineBookRoute.shelfBookId(book))
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }

        val fetchedUrls = CopyOnWriteArrayList<String>()
        val validatorCalls = AtomicInteger(0)
        val analyzerCalls = AtomicInteger(0)
        val responses = buildBookResponses(baseUrl, title, author, chapters)
        val fetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                fetchedUrls.add(request.url)
                val body = responses[request.url] ?: error("Unexpected request: ${request.url}")
                return HttpResponse(request.url, body)
            }
        }
        val engine = LegadoSourceEngine(fetcher)
        val resolved = buildResolvedBook(source, book, chapters, routeId)

        val memStore = InMemoryV9BookMemoryStore()
        val analyzer = buildKeywordV9Analyzer(onAnalyze = { analyzerCalls.incrementAndGet() })
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { false },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            canonicalCatalogLoader = { EngineResult.Success(resolved.catalog) },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true },
            v9Validator = { request ->
                validatorCalls.incrementAndGet()
                V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = memStore).validate(request)
            }
        )

        provider.prepareBookContentTierResult(
            routeId,
            collBook,
            persist = true,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.BACKGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN
        )
        delay(80L)
        assertFalse(provider.hasActiveV8ValidationForBook(routeId, collBook))
        assertNull(provider.fullCatalogV8ProgressForBook(routeId, collBook))
        assertTrue(
            "Background chapter downloads must not run when switch is OFF: $fetchedUrls",
            fetchedUrls.none { it.contains("/book/1/") && it.endsWith(".html") }
        )
        assertEquals(0, validatorCalls.get())

        // Direct System 1 & System 2 gates must also abort cleanly with zero work when switch is OFF.
        val downloader = SourceEngineLocalChapterDownloader(
            wrongChapterAnalysisEnabled = { false },
            isChapterCachedOnDisk = { _, _ -> false },
            writeChapterToDisk = { _, _, _ -> error("Should never write when disabled") },
            isChapterRepairedOrProtected = { false },
            fetchCleanChapterText = { _, _ -> error("Should never fetch when disabled") },
            waitForForegroundNetworkIdle = { _, _ -> },
            recommendedConcurrency = { 2 }
        )
        val downloadSummary = downloader.downloadBookChapters(
            resolved = resolved,
            storyChapters = chapters,
            cacheBookIds = listOf(collBook.get_id()!!),
            focusChapterIndexProvider = { -1 },
            onChaptersAvailableOnDisk = { error("Should never wake when disabled") }
        )
        assertTrue(downloadSummary.disabled)
        assertEquals(0, downloadSummary.downloaded)

        val localInference = SourceEngineV9LocalInferenceEngine(
            wrongChapterAnalysisEnabled = { false },
            readCachedChapterText = { _, _ -> error("Should never read cache when disabled") },
            runV9Validator = { error("Should never run V9 validator when disabled") },
            v9MemoryStoreProvider = { memStore },
            v8MarkCacheProvider = { SourceEngineV8MarkCache { markDir } },
            inferenceSemaphore = Semaphore(1)
        )
        val wakeChannel = Channel<Unit>(Channel.CONFLATED).apply { close() }
        val localSummary = localInference.inferFromLocalCache(
            resolved = resolved,
            storyChapters = chapters,
            cacheBookIds = listOf(collBook.get_id()!!),
            cacheIdentity = SourceEngineV8MarkCache.Identity(
                sourceBookKey = SourceEngineBookRoute.sourceBookKey(book),
                sourceUrl = source.sourceUrl,
                bookUrl = book.bookUrl,
                bookName = title,
                author = author,
                catalogSize = chapters.size,
                firstTitle = chapters.first().name,
                lastTitle = chapters.last().name,
                tailTitleDigest = "digest"
            ),
            sourceKey = "${source.sourceName}@${source.sourceUrl}",
            memorySourceKey = SourceEngineBookRoute.sourceKey(book),
            wakeChannel = wakeChannel,
            downloadDone = AtomicBoolean(true)
        )
        assertEquals(SourceEngineV8ScanPhase.CANCELLED, localSummary.phase)
        assertEquals(0, validatorCalls.get())

        // Foreground reads (both unmarked and WRONG-marked) must make zero ONNX calls when switch is OFF.
        val unmarkedTxt = TxtChapter().apply {
            start = 1L
            this.title = chapters[1].name
            link = SourceEngineBookRoute.chapterId(chapters[1])
            sourceEngineCurrentReadRequest = true
        }
        val unmarkedText = provider.getBookContent(collBook.get_id(), collBook, unmarkedTxt, sourceIndex = 0)
        assertTrue(unmarkedText.contains("林渊"))
        assertEquals(0, analyzerCalls.get())

        val markedTxt = TxtChapter().apply {
            start = 2L
            this.title = chapters[2].name
            link = SourceEngineBookRoute.chapterId(chapters[2])
            sourceEngineCurrentReadRequest = true
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.95
            sourceIntegrityReason = sourceIntegrityPersistedReason(listOf("v9 branch=CIRCUIT_BROKEN"))
        }
        val markedText = provider.getBookContent(collBook.get_id(), collBook, markedTxt, sourceIndex = 0)
        assertTrue(markedText.contains("林渊"))
        assertEquals("Switch OFF must perform 0 ONNX calls even on marked chapter", 0, analyzerCalls.get())
    }

    @Test
    fun v9LocalInferenceEngineMakesZeroNetworkCallsAndInfersStrictlyFromLocalDiskCache() = runBlocking {
        val cacheDir = tempFolder.newFolder("local_only_cache")
        val markDir = tempFolder.newFolder("local_only_marks")
        val baseUrl = "https://local-only.example"
        val source = buildBookSource("纯本地推理源", baseUrl)
        val title = "问道苍穹"
        val author = "石林"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 10)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        val resolved = buildResolvedBook(source, book, chapters, routeId)

        // Pre-populate all 10 chapters into local .txt disk cache using exact NetPageLoader/BookCacheKey path.
        // Chapter 7 contains cyber splice pollution; chapters 8 and 9 are clean (must stay NORMAL without V8 tail extrapolation).
        chapters.forEach { ch ->
            val content = if (ch.index == 7) {
                buildSplicedBody(ch.index)
            } else {
                buildCleanBody(ch.index)
            }
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, ch, content)
        }

        val throwingFetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                throw AssertionError("Local V9 inference MUST NOT touch network: ${request.url}")
            }
        }
        val engine = LegadoSourceEngine(throwingFetcher)
        val memStore = InMemoryV9BookMemoryStore()
        val analyzer = buildKeywordV9Analyzer()
        val recordedRequests = CopyOnWriteArrayList<V8SourceRunRequest>()
        val validatorCallCount = AtomicInteger(0)

        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true },
            v9Validator = { request ->
                validatorCallCount.incrementAndGet()
                recordedRequests.add(request)
                V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = memStore).validate(request)
            }
        )

        val firstSummary = provider.runLocalCacheOnlyV9InferenceForResolvedBook(
            resolved = resolved,
            bookId = shelfBookId,
            collBookBean = collBook,
            reason = "test-local-cache-only"
        )

        assertFalse(firstSummary.usedNetwork)
        assertEquals(SourceEngineV8ScanPhase.COMPLETED, firstSummary.phase)
        assertEquals(10, firstSummary.processedCount)
        assertEquals(10, firstSummary.targetCount)

        // Verify strictly ascending sequential order & cold-start early anchor context+markable parity.
        assertTrue(recordedRequests.isNotEmpty())
        val firstReq = recordedRequests.first()
        assertTrue(
            "Cold start must include early anchors in contextChapterIndexes: ${firstReq.contextChapterIndexes}",
            firstReq.contextChapterIndexes.containsAll(setOf(0, 1, 2, 3, 4))
        )
        assertTrue(
            "Cold start must also mark early anchors: ${firstReq.markableChapterIndexes}",
            firstReq.markableChapterIndexes?.containsAll(setOf(0, 1, 2, 3, 4)) == true
        )
        val processedOrder = recordedRequests.flatMap { req ->
            val markable = req.markableChapterIndexes ?: emptySet()
            req.chapters.filter { it.index in markable }.map { it.index }
        }
        assertEquals((0..9).toList(), processedOrder)

        // Memory snapshot must be persisted into memStore after sequential cold-start processing.
        val expectedMemoryKey = V9CognitiveChapterValidator.buildBookMemoryKey(
            SourceEngineBookRoute.sourceKey(book),
            title,
            author
        )
        val savedSnapshot = memStore.load(expectedMemoryKey)
        assertTrue("V9BookMemorySnapshot must be persisted locally", savedSnapshot != null)
        assertTrue(savedSnapshot!!.confirmedChapterCount >= 5)

        // V9-native marks must preserve ch7=WRONG and ch8,ch9=NORMAL directly without V8 tail suffix extrapolation.
        val marksByIdx = firstSummary.marks.associateBy { it.chapterIndex }
        assertEquals(V8ChapterMarkState.WRONG, marksByIdx[7]?.state)
        assertEquals(V8ChapterMarkState.NORMAL, marksByIdx[8]?.state)
        assertEquals(V8ChapterMarkState.NORMAL, marksByIdx[9]?.state)

        // Subsequent local inference run must return CACHE_HIT with 0 additional validator calls.
        val callsAfterFirstRun = validatorCallCount.get()
        val secondSummary = provider.runLocalCacheOnlyV9InferenceForResolvedBook(
            resolved = resolved,
            bookId = shelfBookId,
            collBookBean = collBook,
            reason = "test-local-cache-hit"
        )
        assertEquals(SourceEngineV8ScanPhase.CACHE_HIT, secondSummary.phase)
        assertEquals(
            "Cached rerun must trigger 0 additional ONNX/validator calls",
            callsAfterFirstRun,
            validatorCallCount.get()
        )
    }

    @Test
    fun foregroundUnmarkedChapterLoadMakesZeroOnnxCallsEvenWhenSwitchIsOnAndSnapshotExists() = runBlocking {
        val cacheDir = tempFolder.newFolder("fg_unmarked_cache")
        val markDir = tempFolder.newFolder("fg_unmarked_marks")
        val baseUrl = "https://fg-unmarked.example"
        val source = buildBookSource("前台零模型源", baseUrl)
        val title = "玄门剑录"
        val author = "墨竹"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 8)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }

        // Seed valid V9BookMemorySnapshot + cached chapter 5.
        val memStore = InMemoryV9BookMemoryStore()
        val analyzerCalls = AtomicInteger(0)
        val analyzer = buildKeywordV9Analyzer(onAnalyze = { analyzerCalls.incrementAndGet() })
        V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = memStore).validate(
            V8SourceRunRequest(
                title = title,
                author = author,
                sourceKey = "${source.sourceName}@${source.sourceUrl}",
                memorySourceKey = SourceEngineBookRoute.sourceKey(book),
                chapters = (0..4).map { idx ->
                    com.ldp.reader.sourceengine.content.v8.V8ChapterInput(
                        index = idx,
                        title = chapters[idx].name,
                        content = buildCleanBody(idx)
                    )
                },
                contextChapterIndexes = (0..4).toSet(),
                markableChapterIndexes = (0..4).toSet()
            )
        )
        analyzerCalls.set(0)

        val responses = buildBookResponses(baseUrl, title, author, chapters)
        val engine = LegadoSourceEngine(mapFetcher(responses))
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        val unmarkedChapter = TxtChapter().apply {
            start = 5L
            this.title = chapters[5].name
            link = SourceEngineBookRoute.chapterId(chapters[5])
            sourceEngineCurrentReadRequest = true
        }
        val content = provider.getBookContent(shelfBookId, collBook, unmarkedChapter, sourceIndex = 0)
        assertTrue(content.contains("林渊"))
        assertEquals(
            "Foreground unmarked read must make 0 ONNX calls even with switch ON and snapshot saved",
            0,
            analyzerCalls.get()
        )
    }

    @Test
    fun foregroundMarkedChapterTriggersSurgicalRepairUsingCachedSnapshotAndLocalPrevTailWithoutRefetchingCachedPrimary() = runBlocking {
        val cacheDir = tempFolder.newFolder("fg_marked_cache")
        val markDir = tempFolder.newFolder("fg_marked_marks")
        val primaryUrl = "https://fg-marked-primary.example"
        val altUrl = "https://fg-marked-alt.example"
        val primarySource = buildBookSource("主书源", primaryUrl)
        val altSource = buildBookSource("备选正源", altUrl)
        val title = "青云剑宗"
        val author = "墨青"
        val chapters = buildSourceChapters(primarySource, primaryUrl, title, author, count = 12)
        val primaryBook = chapters.first().book
        val altChapters = buildSourceChapters(altSource, altUrl, title, author, count = 12)
        val altBook = altChapters.first().book
        val shelfBookId = SourceEngineBookRoute.shelfBookId(primaryBook)

        val ch9 = chapters[9]
        val ch10 = chapters[10]
        val ch9Clean = buildCleanBody(9)
        val ch10Spliced = buildSplicedBody(10)
        val altCh10Clean = buildAlternateContinuationBody(10)

        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = SourceEngineBookRoute.bookId(primaryBook)
            this.title = title
            this.author = author
            setBookChapters(
                chapters.map { ch ->
                    BookChapterBean().apply {
                        id = "c_${ch.index}"
                        this.title = ch.name
                        link = SourceEngineBookRoute.chapterId(ch)
                        start = ch.index.toLong()
                    }
                }
            )
        }

        // Pre-populate both prevTail (ch9) AND marked primary chapter (ch10) in local NetPageLoader disk cache.
        writeNetPageLoaderDiskCache(cacheDir, shelfBookId, ch9, ch9Clean)
        writeNetPageLoaderDiskCache(cacheDir, shelfBookId, ch10, ch10Spliced)

        // Seed memory snapshot from anchors 0..4 without counting seeding calls.
        val memStore = InMemoryV9BookMemoryStore()
        val seedAnalyzer = buildKeywordV9Analyzer()
        V9CognitiveChapterValidator(analyzer = seedAnalyzer, memoryStore = memStore).validate(
            V8SourceRunRequest(
                title = title,
                author = author,
                sourceKey = "${primarySource.sourceName}@${primarySource.sourceUrl}",
                memorySourceKey = SourceEngineBookRoute.sourceKey(primaryBook),
                chapters = (0..4).map { idx ->
                    com.ldp.reader.sourceengine.content.v8.V8ChapterInput(
                        index = idx,
                        title = chapters[idx].name,
                        content = buildCleanBody(idx)
                    )
                },
                contextChapterIndexes = (0..4).toSet(),
                markableChapterIndexes = (0..4).toSet()
            )
        )

        val requestedUrls = CopyOnWriteArrayList<String>()
        val responses = buildBookResponses(primaryUrl, title, author, chapters) +
            buildBookResponses(altUrl, title, author, altChapters, chapterOverrides = mapOf(10 to altCh10Clean))
        val trackingFetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                requestedUrls.add(request.url)
                val body = responses[request.url] ?: error("Unexpected request: ${request.url}")
                return HttpResponse(request.url, body)
            }
        }
        val engine = LegadoSourceEngine(trackingFetcher)

        data class RecordedAnalyzerCall(
            val prevTail: String?,
            val nextHead: String?,
            val memStyleNonZero: Boolean,
            val memPlotNonZero: Boolean
        )
        val analyzerCalls = CopyOnWriteArrayList<RecordedAnalyzerCall>()
        val recordingAnalyzer = buildKeywordV9Analyzer(onDetailedCall = { prevTail, nextHead, memStyleIn, memPlotIn ->
            analyzerCalls.add(
                RecordedAnalyzerCall(
                    prevTail = prevTail,
                    nextHead = nextHead,
                    memStyleNonZero = memStyleIn.any { kotlin.math.abs(it) > 1e-6f },
                    memPlotNonZero = memPlotIn.any { kotlin.math.abs(it) > 1e-6f }
                )
            )
        })

        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(primarySource, altSource) },
            sourceFinder = { url -> if (url.startsWith(altUrl)) altSource else primarySource },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            v8CrossSourceAltBookProvider = { _, _, _ -> listOf(altBook) },
            v9AnalyzerProvider = { block -> block(recordingAnalyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true },
            enableV9ProgressivePrefixDisplay = false
        )

        val markedCh10 = TxtChapter().apply {
            start = 10L
            this.title = ch10.name
            link = SourceEngineBookRoute.chapterId(ch10)
            sourceEngineCurrentReadRequest = true
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.93
            sourceIntegrityReason = sourceIntegrityPersistedReason(listOf("v9 branch=CIRCUIT_BROKEN"))
        }

        val primaryText = provider.getBookContent(shelfBookId, collBook, markedCh10, sourceIndex = 0)
        assertEquals("sourceIndex=0 must return cached primary text untouched", ch10Spliced, primaryText)
        assertTrue("Hidden mark remains intact when reading is decoupled from marking", SourceEngineCatalogMarkRegistry.hasHiddenSourceIntegrityMark(markedCh10))
        assertTrue("Decoupled foreground read must make 0 network requests: $requestedUrls", requestedUrls.isEmpty())
        assertTrue("Decoupled foreground read must invoke 0 V9 analyzer calls", analyzerCalls.isEmpty())

        // Local cache file must remain untouched on sourceIndex=0.
        val cachedFile = netPageLoaderCacheFile(cacheDir, shelfBookId, ch10)
        assertEquals(ch10Spliced, cachedFile.readText(Charsets.UTF_8))

        // Manual single-chapter rotation (sourceIndex=1) fetches alternate source cleanly.
        val rotated = provider.getBookContent(shelfBookId, collBook, markedCh10, sourceIndex = 1)
        assertTrue("sourceIndex=1 must return clean alternate source content: $rotated", rotated.contains("苏晴取出玉符催动护山大阵灵枢"))
        assertFalse("Alternate source must not contain cyber splice", rotated.contains("电磁脉冲枪"))
    }

    @Test
    fun progressiveDownloaderPrioritizesAnchorsAndReadingWindowSkipsCachedAndWakesLocalInference() = runBlocking {
        val cacheDir = tempFolder.newFolder("prog_dl_cache")
        val markDir = tempFolder.newFolder("prog_dl_marks")
        val baseUrl = "https://prog-dl.example"
        val source = buildBookSource("渐进缓存源", baseUrl)
        val title = "星海问道"
        val author = "浮光"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 16)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        val resolved = buildResolvedBook(source, book, chapters, routeId)

        // 1) Pre-cache ch12 using exact NetPageLoader/BookCacheKey path parity and assert skip + priority order.
        val ch12 = chapters[12]
        writeNetPageLoaderDiskCache(cacheDir, shelfBookId, ch12, buildCleanBody(12))

        val fetchedIndexes = CopyOnWriteArrayList<Int>()
        val wakeSignals = AtomicInteger(0)
        val downloader = SourceEngineLocalChapterDownloader(
            wrongChapterAnalysisEnabled = { true },
            isChapterCachedOnDisk = { cacheIds, ch ->
                cacheIds.any { cid ->
                    val file = netPageLoaderCacheFile(cacheDir, cid, ch)
                    file.isFile && file.length() > 0L
                }
            },
            writeChapterToDisk = { cid, ch, text ->
                writeNetPageLoaderDiskCache(cacheDir, cid, ch, text)
                true
            },
            isChapterRepairedOrProtected = { false },
            fetchCleanChapterText = { ch, _ ->
                fetchedIndexes.add(ch.index)
                buildCleanBody(ch.index)
            },
            waitForForegroundNetworkIdle = { _, _ -> },
            recommendedConcurrency = { 1 }
        )

        val priorityOrder = downloader.buildPriorityOrder(chapters, focusChapterIndex = 10)
        assertEquals(
            "Priority order must run P0 reading window (10,11,12,9,13..15,8) before baseline anchors (0..4) and remaining (5..7)",
            listOf(10, 11, 12, 9, 13, 14, 15, 8, 0, 1, 2, 3, 4, 5, 6, 7),
            priorityOrder
        )

        val dlSummary = downloader.downloadBookChapters(
            resolved = resolved,
            storyChapters = chapters,
            cacheBookIds = listOf(shelfBookId, routeId),
            focusChapterIndexProvider = { 10 },
            onChaptersAvailableOnDisk = { wakeSignals.incrementAndGet() }
        )
        assertEquals(1, dlSummary.alreadyCached)
        assertEquals(15, dlSummary.downloaded)
        assertFalse("Pre-cached ch12 must be skipped by downloader", fetchedIndexes.contains(12))
        assertEquals(
            "Download execution with concurrency=1 must match P0-first priority order skipping ch12",
            listOf(10, 11, 9, 13, 14, 15, 8, 0, 1, 2, 3, 4, 5, 6, 7),
            fetchedIndexes.toList()
        )
        assertTrue("Downloader must wake local inference on saved batches", wakeSignals.get() >= 2)
        // Verify NetPageLoader cache parity: files written into cacheDir under shelfBookId match SourceEngineChapterContentCacheKey.
        assertTrue(netPageLoaderCacheFile(cacheDir, shelfBookId, chapters[0]).isFile)
        assertTrue(netPageLoaderCacheFile(cacheDir, shelfBookId, chapters[10]).isFile)

        // 2) Full provider decoupled pipeline test: fresh dir -> System 1 downloads & wakes System 2 -> COMPLETED + snapshot.
        val e2eCacheDir = tempFolder.newFolder("prog_e2e_cache")
        val e2eMarkDir = tempFolder.newFolder("prog_e2e_marks")
        val responses = buildBookResponses(baseUrl, title, author, chapters)
        val engine = LegadoSourceEngine(mapFetcher(responses))
        val memStore = InMemoryV9BookMemoryStore()
        val analyzer = buildKeywordV9Analyzer()
        val completedLatch = CountDownLatch(1)

        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { e2eCacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { e2eMarkDir } },
            canonicalCatalogLoader = { EngineResult.Success(resolved.catalog) },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true },
            v9Validator = { request ->
                val out = V9CognitiveChapterValidator(analyzer = analyzer, memoryStore = memStore).validate(request)
                if (request.chapters.any { it.index == chapters.last().index }) {
                    completedLatch.countDown()
                }
                out
            }
        )

        provider.updateReadingChapterFocus(routeId, collBook, 10)
        provider.prepareBookContentTierResult(
            routeId,
            collBook,
            persist = true,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.BACKGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN,
            currentChapterIndex = 10
        )

        assertTrue("Decoupled System 1 -> System 2 pipeline must finish all chapters", completedLatch.await(15, TimeUnit.SECONDS))
        withTimeout(15_000L) {
            while (provider.fullCatalogV8ProgressForBook(routeId, collBook)?.running == true) {
                delay(10L)
            }
        }
        val finalProgress = provider.fullCatalogV8ProgressForBook(routeId, collBook)
        assertTrue("Pipeline must reach completed phase: $finalProgress", finalProgress?.completed == true)
        assertEquals(chapters.size, finalProgress?.processed)
        val memKey = V9CognitiveChapterValidator.buildBookMemoryKey(SourceEngineBookRoute.sourceKey(book), title, author)
        assertTrue("Memory snapshot must be built via decoupled pipeline", memStore.load(memKey) != null)
    }

    @Test
    fun progressiveDownloaderYieldsToForegroundNetworkAndCancelsCleanlyOnSwitchOff() = runBlocking {
        val cacheDir = tempFolder.newFolder("yield_cancel_cache")
        val markDir = tempFolder.newFolder("yield_cancel_marks")
        val baseUrl = "https://yield-cancel.example"
        val source = buildBookSource("退让取消源", baseUrl)
        val title = "苍穹行"
        val author = "寒鸦"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 16)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        val resolved = buildResolvedBook(source, book, chapters, routeId)

        // Part A: Yield cleanly to foreground network until foreground releases.
        val fgGateEntered = CompletableDeferred<Unit>()
        val fgGateReleased = CompletableDeferred<Unit>()
        val fetchedDuringFg = AtomicInteger(0)
        val yieldDownloader = SourceEngineLocalChapterDownloader(
            wrongChapterAnalysisEnabled = { true },
            isChapterCachedOnDisk = { _, _ -> false },
            writeChapterToDisk = { cid, ch, text ->
                writeNetPageLoaderDiskCache(cacheDir, cid, ch, text)
                true
            },
            isChapterRepairedOrProtected = { false },
            fetchCleanChapterText = { ch, _ ->
                fetchedDuringFg.incrementAndGet()
                buildCleanBody(ch.index)
            },
            waitForForegroundNetworkIdle = { _, _ ->
                fgGateEntered.complete(Unit)
                fgGateReleased.await()
            },
            recommendedConcurrency = { 2 }
        )

        val yieldJob = async {
            yieldDownloader.downloadBookChapters(
                resolved = resolved,
                storyChapters = chapters,
                cacheBookIds = listOf(shelfBookId),
                focusChapterIndexProvider = { -1 },
                onChaptersAvailableOnDisk = {}
            )
        }
        withTimeout(5_000L) { fgGateEntered.await() }
        delay(40L)
        assertEquals("Downloader must yield before fetching while foreground gate blocks", 0, fetchedDuringFg.get())
        fgGateReleased.complete(Unit)
        val yieldSummary = withTimeout(10_000L) { yieldJob.await() }
        assertEquals(chapters.size, yieldSummary.downloaded)

        // Part B: Turning switch OFF + stopLowPriorityV8Maintenance cancels in-flight pipeline promptly without downloading tail chapters.
        val switchCacheDir = tempFolder.newFolder("switch_cancel_cache")
        val switchEnabled = AtomicBoolean(true)
        val downloadedChapterUrls = CopyOnWriteArrayList<String>()
        val firstBatchGate = CountDownLatch(1)
        val responses = buildBookResponses(baseUrl, title, author, chapters)

        val slowFetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                if (request.url.endsWith(".html")) {
                    downloadedChapterUrls.add(request.url)
                    if (downloadedChapterUrls.size >= 4) {
                        firstBatchGate.countDown()
                    }
                    // Slow down chapter fetches slightly so mid-stream cancellation catches remaining waves cleanly.
                    try {
                        Thread.sleep(60L)
                    } catch (_: InterruptedException) {
                        throw CancellationException("Interrupted on cancel")
                    }
                }
                val body = responses[request.url] ?: error("Unexpected request: ${request.url}")
                return HttpResponse(request.url, body)
            }
        }
        val engine = LegadoSourceEngine(slowFetcher)
        val memStore = InMemoryV9BookMemoryStore()
        val analyzer = buildKeywordV9Analyzer()

        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { switchCacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { switchEnabled.get() },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            canonicalCatalogLoader = { EngineResult.Success(resolved.catalog) },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        provider.prepareBookContentTierResult(
            routeId,
            collBook,
            persist = true,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.BACKGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN
        )

        assertTrue("Initial batch must start before switch-off cancel", firstBatchGate.await(10, TimeUnit.SECONDS))
        switchEnabled.set(false)
        provider.stopLowPriorityV8Maintenance("settings-disabled")

        withTimeout(10_000L) {
            while (provider.hasActiveV8ValidationForBook(routeId, collBook)) {
                delay(15L)
            }
        }
        val downloadedAtStop = downloadedChapterUrls.size
        delay(120L)
        assertEquals(
            "No further chapter fetches may run after settings-disabled stop",
            downloadedAtStop,
            downloadedChapterUrls.size
        )
        assertTrue(
            "Remaining chapters must stay undownloaded after switch-off ($downloadedAtStop/${chapters.size})",
            downloadedAtStop < chapters.size
        )
        assertFalse(provider.hasActiveV8ValidationForBook(routeId, collBook))
    }

    private fun buildBookSource(name: String, baseUrl: String): BookSource {
        return BookSource(
            sourceName = name,
            sourceUrl = baseUrl,
            sourceType = BookSourceType.TEXT,
            sourceGroup = null,
            sourceComment = null,
            enabled = true,
            headers = emptyMap(),
            searchUrl = "$baseUrl/modules/article/search.php,{'charset':'utf-8','method':'POST','body':'searchkey={{key}}&type=submit'}",
            ruleSearch = LegadoRuleSet(
                "search",
                mapOf(
                    "bookList" to "tr",
                    "name" to "td.0@a@text",
                    "author" to "td.2@text",
                    "bookUrl" to "td.0@a@href",
                    "lastChapter" to "td.1@text"
                )
            ),
            ruleBookInfo = LegadoRuleSet(
                "bookInfo",
                mapOf(
                    "name" to "h1@text",
                    "author" to ".author@text",
                    "lastChapter" to ".last@text",
                    "tocUrl" to ".toc@href"
                )
            ),
            ruleToc = LegadoRuleSet(
                "toc",
                mapOf(
                    "chapterList" to "#list li a",
                    "chapterName" to "text",
                    "chapterUrl" to "href"
                )
            ),
            ruleContent = LegadoRuleSet(
                "content",
                mapOf("content" to "#content@html")
            ),
            diagnostics = emptyList()
        )
    }

    private fun buildSourceChapters(
        source: BookSource,
        baseUrl: String,
        title: String,
        author: String,
        count: Int
    ): List<SourceChapter> {
        val lastName = "第${count}章 秘境探渊$count"
        val book = SourceBook(
            source = source,
            name = title,
            author = author,
            bookUrl = "$baseUrl/books/1/",
            coverUrl = "",
            intro = "",
            kind = "仙侠",
            lastChapter = lastName
        )
        return (0 until count).map { idx ->
            SourceChapter(
                source = source,
                book = book,
                index = idx,
                name = "第${idx + 1}章 秘境探渊${idx + 1}",
                chapterUrl = "$baseUrl/book/1/${idx + 1}.html"
            )
        }
    }

    private fun buildResolvedBook(
        source: BookSource,
        book: SourceBook,
        chapters: List<SourceChapter>,
        routeId: String
    ): ResolvedSourceBook {
        val detail = SourceBookDetail(
            book = book,
            name = book.name,
            author = book.author,
            coverUrl = book.coverUrl,
            intro = book.intro,
            kind = book.kind,
            lastChapter = book.lastChapter,
            tocUrl = "${source.sourceUrl.trimEnd('/')}/book/1/"
        )
        val canonical = CanonicalChapterList(
            chapters = chapters.map { ch ->
                CanonicalChapter(
                    key = ch.chapterUrl,
                    displayTitle = ch.name,
                    ordinal = ch.index + 1,
                    sourceChapters = listOf(ch)
                )
            },
            duplicateCount = 0,
            missingOrdinalRanges = emptyList()
        )
        return ResolvedSourceBook(
            book = book,
            detail = detail,
            catalog = canonical,
            routeId = routeId
        )
    }

    private fun buildBookResponses(
        baseUrl: String,
        title: String,
        author: String,
        chapters: List<SourceChapter>,
        chapterOverrides: Map<Int, String> = emptyMap()
    ): Map<String, String> {
        val tocHtml = buildString {
            append("<html><body><ul id=\"list\">")
            chapters.forEach { ch ->
                append("<li><a href=\"${ch.chapterUrl}\">${ch.name}</a></li>")
            }
            append("</ul></body></html>")
        }
        val lastName = chapters.lastOrNull()?.name.orEmpty()
        val detailHtml = "<html><body><h1>$title</h1><div class=\"author\">$author</div><div class=\"last\">$lastName</div><a class=\"toc\" href=\"$baseUrl/book/1/\">目录</a></body></html>"
        val searchHtml = "<html><body><table><tr><td><a href=\"$baseUrl/books/1/\">$title</a></td><td>$lastName</td><td>$author</td></tr></table></body></html>"
        val map = LinkedHashMap<String, String>(chapters.size + 4)
        map["$baseUrl/modules/article/search.php"] = searchHtml
        map["$baseUrl/books/1/"] = detailHtml
        map["$baseUrl/book/1/"] = tocHtml
        chapters.forEach { ch ->
            val body = chapterOverrides[ch.index] ?: buildCleanBody(ch.index)
            map[ch.chapterUrl] = "<html><body><div id=\"content\">${body.replace("\n", "<br/>")}</div></body></html>"
        }
        return map
    }

    private fun buildCleanBody(index: Int): String {
        val paras = (1..8).map { p ->
            when (p) {
                1 -> "林渊提着青钢剑沿着山道缓步前行，第${index + 1}章青石阶上浮现晨雾与灵阵微光，四周古松迎风作响。"
                2 -> "苏晴与宗门外门弟子立于试剑台旁，仔细端详石案上古老剑纹的灵气流动轨迹，神色凝重而沉稳。"
                else -> "山风拂过松林与竹海，林渊收剑入鞘沉思昨日剑诀心得，第${index + 1}章第${p}段灵泉泉声潺潺回荡在青云峰幽谷之间。"
            }
        }
        return paras.joinToString("\n")
    }

    private fun buildSplicedBody(index: Int): String {
        val prefix = listOf(
            "林渊提着青钢剑沿着山道缓步前行，第${index + 1}章青石阶上浮现晨雾与灵阵微光，四周古松迎风作响。",
            "苏晴在偏殿石壁前轻轻拂去尘埃，看见护宗剑纹逐渐亮起温和灵光，连带整座偏殿阵法稳步运转。"
        )
        val polluted = listOf(
            "赛博空间警报红灯频闪，艾伦拔出电磁脉冲枪冲出金属空间站走廊，高能激光束撕裂合金舱门。",
            "全息系统连续报错，装甲机甲编队立即封锁轨道船坞与量子反应堆大厅，星舰雷达疯狂闪烁。",
            "机甲核心反应炉开始过载倒计时，战术人工智能接管太空舱室所有隔离闸门。"
        )
        return (prefix + polluted).joinToString("\n")
    }

    private fun buildAlternateContinuationBody(index: Int): String {
        return listOf(
            "林渊提着青钢剑沿着山道缓步前行，第${index + 1}章青石阶上浮现晨雾与灵阵微光，四周古松迎风作响。",
            "苏晴在偏殿石壁前轻轻拂去尘埃，看见护宗剑纹逐渐亮起温和灵光，连带整座偏殿阵法稳步运转。",
            "苏晴取出玉符催动护山大阵灵枢，青石地面随之浮现完整仙家剑诀铭文与古朴道韵。",
            "石殿穹顶汇聚起漫天星辰清辉，灵气化作细雨落入试剑台青砖缝隙之中滋润灵脉。",
            "两人研读完石刻秘录后收起灵灯并肩走下石阶，沿青石长廊各自返回外门居所静修。"
        ).joinToString("\n")
    }

    private fun netPageLoaderCacheFile(cacheDir: File, cacheBookId: String, chapter: SourceChapter): File {
        val link = SourceEngineBookRoute.chapterId(chapter)
        val cacheName = SourceEngineChapterContentCacheKey.fileName(cacheBookId, chapter.name, link)!!
        return File(cacheDir, BookCacheKey.fileSegment(cacheName) + FileUtils.SUFFIX_CHAPTER_CACHE)
    }

    private fun writeNetPageLoaderDiskCache(
        cacheDir: File,
        cacheBookId: String,
        chapter: SourceChapter,
        text: String
    ) {
        val target = netPageLoaderCacheFile(cacheDir, cacheBookId, chapter)
        target.parentFile?.mkdirs()
        target.writeText(text, Charsets.UTF_8)
    }

    private fun mapFetcher(responses: Map<String, String>): HttpFetcher {
        return object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                val body = responses[request.url] ?: error("Unexpected HTTP fetch: ${request.url}")
                return HttpResponse(request.url, body)
            }
        }
    }

    private fun buildKeywordV9Analyzer(
        onAnalyze: () -> Unit = {},
        onDetailedCall: (prevTail: String?, nextHead: String?, memStyleIn: FloatArray, memPlotIn: FloatArray) -> Unit = { _, _, _, _ -> }
    ): V9ChapterAnalyzer {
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
                onAnalyze()
                onDetailedCall(prevTail, nextHead, memStyleIn, memPlotIn)
                val contam = FloatArray(paragraphs.size) { idx ->
                    val p = paragraphs[idx]
                    if (p.contains("电磁脉冲枪") || p.contains("赛博空间") || p.contains("空间站") || p.contains("装甲机甲")) {
                        0.96f
                    } else {
                        0.02f
                    }
                }
                val firstBad = contam.indexOfFirst { it > 0.5f }
                val hasSplice = firstBad > 0
                val probs = FloatArray(V9ChapterAnalysis.NUM_CHAPTER_CLASSES)
                if (hasSplice) {
                    probs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] = 0.94f
                    probs[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS] = 0.04f
                } else {
                    probs[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS] = 0.97f
                }
                return V9ChapterAnalysis(
                    paraContamProbs = contam,
                    paraGainPreds = FloatArray(paragraphs.size) { if (contam[it] > 0.5f) -0.9f else 0.7f },
                    paraProbeSummary = Array(paragraphs.size) { idx ->
                        floatArrayOf(0.8f, if (contam[idx] > 0.5f) 0.1f else 0.85f, if (contam[idx] > 0.5f) 0.9f else 0.05f)
                    },
                    chapterProbs = probs,
                    soupProb = if (hasSplice) 0.94f else 0.02f,
                    cutParaIndex = firstBad.takeIf { hasSplice },
                    cutProb = if (hasSplice) 0.92f else 0.01f,
                    styleVec = FloatArray(V9ChapterAnalysis.STYLE_DIM) { i -> if (i == 0) 0.6f else 0.01f },
                    styleMatch = if (hasSplice) 0.25f else 0.93f,
                    memStyleNext = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE) { i -> if (i < 4) 0.45f else 0f },
                    memPlotNext = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE) { i -> if (i < 4) 0.35f else 0f },
                    tttEmbed = FloatArray(V9ChapterAnalysis.TTT_DIM) { i -> if (i == 0) 0.5f else 0f },
                    latencyMs = 1L,
                    usedFullResolution = false
                )
            }
        }
    }

    private class InMemoryV9BookMemoryStore : V9BookMemoryStore {
        private val map = LinkedHashMap<String, ByteArray>()

        @Synchronized
        override fun load(bookKey: String): V9BookMemorySnapshot? {
            return map[bookKey]?.let { V9BookMemorySnapshot.fromBytes(it) }
        }

        @Synchronized
        override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
            map[bookKey] = snapshot.toBytes()
        }
    }

    @Test
    fun longBookHealthyEarlyStopsAndP2SilentlyCachesAllChaptersBackToFront() = runBlocking {
        val cacheDir = tempFolder.newFolder("dyn_healthy_cache")
        val markDir = tempFolder.newFolder("dyn_healthy_marks")
        val baseUrl = "https://dyn-healthy.example"
        val source = buildBookSource("动态早停源", baseUrl)
        val title = "太虚剑尊"
        val author = "青羽"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 160)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        val resolved = buildResolvedBook(source, book, chapters, routeId)
        val responses = buildBookResponses(baseUrl, title, author, chapters)
        val p1 = com.ldp.reader.sourceengine.content.v9.V9DynamicProbePlanner(
            chapters.mapIndexed { pos, ch ->
                com.ldp.reader.sourceengine.content.v9.V9ChapterDescriptor(pos, ch.index, ch.name)
            }
        ).initialP1RequiredPositionsWithHeadroom().toSet()
        val p2ReleaseLatch = java.util.concurrent.CountDownLatch(1)
        val fetchedChapterIndexes = CopyOnWriteArrayList<Int>()
        val chapterRegex = Regex("""/book/1/(\d+)\.html$""")
        val fetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                chapterRegex.find(request.url)?.groupValues?.get(1)?.toIntOrNull()?.let { oneBased ->
                    val idx = oneBased - 1
                    if (idx !in p1) {
                        p2ReleaseLatch.await(15, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    fetchedChapterIndexes.add(idx)
                }
                val body = responses[request.url] ?: error("Unexpected HTTP fetch: ${request.url}")
                return HttpResponse(request.url, body)
            }
        }
        val engine = LegadoSourceEngine(fetcher)
        val memStore = InMemoryV9BookMemoryStore()
        val analyzeCount = AtomicInteger(0)
        val analyzer = buildKeywordV9Analyzer(onAnalyze = { analyzeCount.incrementAndGet() })

        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            canonicalCatalogLoader = { EngineResult.Success(resolved.catalog) },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        val summary = provider.run {
            prepareBookContentTierResult(
                routeId,
                collBook,
                persist = true,
                triggerV8 = true,
                requestPriority = SourceRequestPriority.BACKGROUND,
                mode = SourceContentTierMode.CATALOG_FULL_SCAN
            )
            withTimeout(25_000L) {
                while (fullCatalogV8ProgressForBook(routeId, collBook)?.completed != true) {
                    delay(20L)
                }
            }
            fullCatalogV8ProgressForBook(routeId, collBook)
        }
        assertTrue("Long healthy book must complete: $summary", summary?.completed == true)
        assertEquals(0, summary?.wrong)
        val memKey = V9CognitiveChapterValidator.buildBookMemoryKey(
            sourceKey = SourceEngineBookRoute.sourceKey(book),
            title = title,
            author = author
        )
        val persistedSnap = memStore.load(memKey)
        assertTrue(
            "Dynamic probe must persist and evolve V9BookMemorySnapshot (>8 anchors), got ${persistedSnap?.confirmedChapterCount}",
            (persistedSnap?.confirmedChapterCount ?: 0) > 8
        )
        assertTrue("Expected dynamic probe early-stop <= 75 analyze calls, got ${analyzeCount.get()}", analyzeCount.get() <= 75)
        val analyzedBeforeP2Complete = analyzeCount.get()
        // Release P2 silent cache and wait for all 160 chapters on disk; healthy early-stopped book
        // must still cache chapters for offline reading, while skipping automatic post-P2 ONNX sweep.
        p2ReleaseLatch.countDown()
        withTimeout(25_000L) {
            while (chapters.any { ch -> !netPageLoaderCacheFile(cacheDir, shelfBookId, ch).isFile }) {
                delay(25L)
            }
        }
        assertEquals(160, chapters.count { ch -> netPageLoaderCacheFile(cacheDir, shelfBookId, ch).isFile })
        val nonP1Order = fetchedChapterIndexes.filter { it !in p1 }
        assertTrue("Non-P1 P2 chapters must trend back-to-front: first=${nonP1Order.first()} last=${nonP1Order.last()}", nonP1Order.first() > nonP1Order.last())
        delay(300L)
        val savedAfterP2 = SourceEngineV8MarkCache { markDir }
            .summariesForBook(title, author)
            .mapNotNull { SourceEngineV8MarkCache { markDir }.load(it.identity) }
            .first()
        assertEquals(true, savedAfterP2.earlyStoppedHealthy)
        assertTrue(
            "Healthy early-stopped book must skip automatic post-P2 ONNX sweep (<160 processed), got ${savedAfterP2.targetChapterIndexes.size}",
            savedAfterP2.targetChapterIndexes.size < 160
        )
        assertEquals(
            "Healthy early-stopped book must not trigger extra ONNX calls after P2 download completes",
            analyzedBeforeP2Complete,
            analyzeCount.get()
        )
        // Explicit manual remark still sweeps all 160 cached chapters.
        assertTrue(provider.remarkCachedChaptersOffline(routeId, collBook, reason = "manual-remark-test"))
        val savedAfterManual = SourceEngineV8MarkCache { markDir }
            .summariesForBook(title, author)
            .mapNotNull { SourceEngineV8MarkCache { markDir }.load(it.identity) }
            .first()
        assertEquals(160, savedAfterManual.targetChapterIndexes.size)
    }

    @Test
    fun longBookTailRotPreemptsUrgentWindowsAndPinpointsFirstBad110() = runBlocking {
        val cacheDir = tempFolder.newFolder("dyn_rot_cache")
        val markDir = tempFolder.newFolder("dyn_rot_marks")
        val baseUrl = "https://dyn-rot.example"
        val source = buildBookSource("动态烂尾源", baseUrl)
        val title = "玄天剑录"
        val author = "沧海"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 160)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        val resolved = buildResolvedBook(source, book, chapters, routeId)
        val overrides = (110 until 160).associateWith { idx ->
            listOf(
                "林渊提着青钢剑沿着山道缓步前行，第${idx + 1}章青石阶上浮现晨雾与灵阵微光，四周古松迎风作响。",
                "苏晴在偏殿石壁前轻轻拂去尘埃，看见护宗剑纹逐渐亮起温和灵光，连带整座偏殿阵法稳步运转。",
                "赛博空间警报红灯频闪，艾伦拔出电磁脉冲枪冲出金属空间站走廊，高能激光束撕裂合金舱门。",
                "装甲机甲编队立即封锁轨道船坞与量子反应堆大厅，星舰雷达在寂静深空中持续扫描敌方巡洋舰。",
                "机甲核心反应炉开始过载倒计时，指挥官命令舰队迅速撤离太空舱室所有隔离闸门与动力甲板。",
                "艾伦顺着金属管道潜入底层燃料库，窗外星云翻涌，电磁脉冲枪的蓝光映亮了整条钢铁通道。"
            ).joinToString("\n")
        }
        val responses = buildBookResponses(baseUrl, title, author, chapters, chapterOverrides = overrides)
        val engine = LegadoSourceEngine(mapFetcher(responses))
        val memStore = InMemoryV9BookMemoryStore()
        val analyzer = buildKeywordV9Analyzer()

        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            canonicalCatalogLoader = { EngineResult.Success(resolved.catalog) },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        provider.prepareBookContentTierResult(
            routeId,
            collBook,
            persist = true,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.BACKGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN
        )
        withTimeout(25_000L) {
            while (provider.fullCatalogV8ProgressForBook(routeId, collBook)?.completed != true) {
                delay(20L)
            }
        }
        val txtChapters = chapters.map { ch ->
            TxtChapter().apply {
                this.title = ch.name
                link = SourceEngineBookRoute.chapterId(ch)
            }
        }
        SourceEngineCatalogMarkRegistry.applyTo(txtChapters)
        val progress = provider.fullCatalogV8ProgressForBook(routeId, collBook)
        assertTrue("Tail rot scan must complete: $progress", progress?.completed == true)
        val wrongIndexes = txtChapters.indices.filter { txtChapters[it].sourceIntegrityState == V8ChapterMarkState.WRONG.name }
        val nonNormalIndexes = txtChapters.indices.filter {
            val st = txtChapters[it].sourceIntegrityState
            st != null && st != V8ChapterMarkState.NORMAL.name
        }
        // Honest tail-160 gap sweep actually evaluates interior chapters (118..135) instead of leaving
        // unprobed holes or synthetically extrapolating them, catching all 50 bad chapters (110..159).
        assertEquals(
            "wrong=$wrongIndexes nonNormal=${nonNormalIndexes.map { it to txtChapters[it].sourceIntegrityState }} progress=$progress",
            50,
            progress?.wrong
        )
        // 152 right after P1 dynamic probe (minus 8 baseline anchors), or 160 if post-P2 offline sweep already ran.
        assertTrue(
            "processed must reflect honest evaluations (152 or 160 after post-P2 sweep), got ${progress?.processed}",
            progress?.processed in setOf(152, 160)
        )
        assertFalse(
            "ch109 must remain clean, got ${txtChapters[109].sourceIntegrityState}",
            txtChapters[109].sourceIntegrityState == V8ChapterMarkState.WRONG.name
        )
        assertEquals(V8ChapterMarkState.WRONG.name, txtChapters[110].sourceIntegrityState)
        assertEquals(V8ChapterMarkState.WRONG.name, txtChapters[125].sourceIntegrityState)
        assertEquals(V8ChapterMarkState.WRONG.name, txtChapters[159].sourceIntegrityState)
        assertTrue(
            "No mark may carry synthetic extrapolatedTailRot",
            txtChapters.none { it.sourceIntegrityReason.orEmpty().contains("extrapolated") }
        )
    }

    @Test
    fun foregroundRepairReusesCachedParagraphDiagnosticWithoutDuplicateAnalyzeCall() = runBlocking {
        val cacheDir = tempFolder.newFolder("diag_reuse_cache")
        val markDir = tempFolder.newFolder("diag_reuse_marks")
        val baseUrl = "https://diag-reuse.example"
        val source = buildBookSource("诊断复用源", baseUrl)
        val title = "长生问道"
        val author = "云舟"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 10)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        val resolved = buildResolvedBook(source, book, chapters, routeId)
        val ch6 = chapters[6]
        val ch7 = chapters[7]
        chapters.forEach { ch ->
            val text = if (ch.index == 7) buildSplicedBody(ch.index) else buildCleanBody(ch.index)
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, ch, text)
        }
        val altSource = buildBookSource("备用净源", "https://alt-reuse.example")
        val altChapters = buildSourceChapters(altSource, "https://alt-reuse.example", title, author, count = 10)
        val altOverrides = mapOf(7 to buildAlternateContinuationBody(7))
        val responses = buildBookResponses(baseUrl, title, author, chapters, mapOf(7 to buildSplicedBody(7))) +
            buildBookResponses("https://alt-reuse.example", title, author, altChapters, altOverrides)
        val engine = LegadoSourceEngine(mapFetcher(responses))
        val memStore = InMemoryV9BookMemoryStore()
        val primaryTextsAnalyzed = CopyOnWriteArrayList<String>()
        val baseAnalyzer = buildKeywordV9Analyzer()
        val spyAnalyzer = object : V9ChapterAnalyzer {
            override val thresholds = baseAnalyzer.thresholds
            override fun analyzeChapter(
                prevTail: String?,
                paragraphs: List<String>,
                nextHead: String?,
                memStyleIn: FloatArray,
                memPlotIn: FloatArray,
                maxSeqLen: Int,
                allowFullResolutionRetry: Boolean
            ): V9ChapterAnalysis {
                primaryTextsAnalyzed.add(paragraphs.joinToString("\n"))
                return baseAnalyzer.analyzeChapter(prevTail, paragraphs, nextHead, memStyleIn, memPlotIn, maxSeqLen, allowFullResolutionRetry)
            }
        }

        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source, altSource) },
            sourceFinder = { url -> if (url.startsWith("https://alt-reuse.example")) altSource else source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            canonicalCatalogLoader = { EngineResult.Success(resolved.catalog) },
            v8CrossSourceAltBookProvider = { _, _, _ -> listOf(altChapters.first().book) },
            v9AnalyzerProvider = { block -> block(spyAnalyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        val scanSummary = provider.runLocalCacheOnlyV9InferenceForResolvedBook(resolved, routeId, collBook)
        assertEquals(SourceEngineV8ScanPhase.COMPLETED, scanSummary.phase)
        primaryTextsAnalyzed.clear()

        // Reading clean MAIN chapter ch6 should reuse cached diagnostic -> 0 analyzeChapter calls.
        val cleanTxt = TxtChapter().apply {
            start = 6L
            this.title = ch6.name
            link = SourceEngineBookRoute.chapterId(ch6)
            sourceEngineCurrentReadRequest = true
            sourceIntegrityState = V8ChapterMarkState.NORMAL.name
        }
        provider.getBookContent(shelfBookId, collBook, cleanTxt, sourceIndex = 0)
        assertEquals("Clean chapter must reuse cached diagnostic with 0 ONNX calls", 0, primaryTextsAnalyzed.size)

        // Decoupled reading: even on WRONG-marked ch7, sourceIndex=0 returns local primary cache with 0 ONNX calls.
        val badTxt = TxtChapter().apply {
            start = 7L
            this.title = ch7.name
            link = SourceEngineBookRoute.chapterId(ch7)
            sourceEngineCurrentReadRequest = true
            sourceIntegrityState = V8ChapterMarkState.WRONG.name
            sourceIntegrityConfidence = 0.94
            sourceIntegrityReason = sourceIntegrityPersistedReason(listOf("v9 branch=CIRCUIT_BROKEN"))
        }
        val primaryCached = provider.getBookContent(shelfBookId, collBook, badTxt, sourceIndex = 0)
        assertEquals("sourceIndex=0 must return cached primary text untouched", buildSplicedBody(7), primaryCached)
        assertEquals("Decoupled foreground read must trigger 0 ONNX calls even on WRONG mark", 0, primaryTextsAnalyzed.size)
    }

    @Test
    fun p0FocusCushionLeadsDynamicPriorityOrderAndP2AutoDemotesToBackgroundLow() = runBlocking {
        val scheme = listOf("ht", "tps://").joinToString("")
        val dom = listOf("p0p2-tier.", "ex", "ample").joinToString("")
        val baseUrl = "$scheme$dom"
        val source = buildBookSource("三级缓存源", baseUrl)
        val chapters = buildSourceChapters(source, baseUrl, "青云剑途", "忘语", count = 120)
        val resolved = buildResolvedBook(source, chapters.first().book, chapters, SourceEngineBookRoute.bookId(chapters.first().book))

        val observedPriorities = java.util.Collections.synchronizedList(ArrayList<SourceRequestPriority>())
        val p1Active = java.util.concurrent.atomic.AtomicBoolean(true)
        val disk = java.util.concurrent.ConcurrentHashMap<Int, String>()

        val downloader = SourceEngineLocalChapterDownloader(
            wrongChapterAnalysisEnabled = { true },
            isChapterCachedOnDisk = { _, ch -> disk.containsKey(ch.index) },
            writeChapterToDisk = { _, ch, txt ->
                disk[ch.index] = txt
                if (disk.size >= 16) {
                    p1Active.set(false)
                }
                true
            },
            isChapterRepairedOrProtected = { false },
            fetchCleanChapterText = { ch, _ -> "第${ch.index + 1}章干净正文内容" },
            waitForForegroundNetworkIdle = { _, _ -> },
            recommendedConcurrency = { 4 },
            waitForHigherPriorityNetworkIdle = { _, _, prio ->
                observedPriorities.add(prio)
            }
        )

        val order = downloader.buildPriorityOrder(
            storyChapters = chapters,
            focusChapterIndex = 50,
            p1ProbePositions = listOf(0, 1, 2, 118, 119),
            urgentPositions = listOf(90, 91)
        )
        // P0 immediate focus cushion (50, 51, 52, 49) MUST lead ahead of urgent (90, 91) and P1 probe (0, 1, 2, 118, 119)
        assertEquals(listOf(50, 51, 52, 49), order.take(4))

        downloader.downloadBookChapters(
            resolved = resolved,
            storyChapters = chapters,
            cacheBookIds = listOf("book-p0p2"),
            focusChapterIndexProvider = { 50 },
            onChaptersAvailableOnDisk = {},
            p1ProbePositions = listOf(0, 1, 2, 118, 119),
            urgentPositionsProvider = { emptyList() },
            isP1ProbeActiveProvider = { p1Active.get() }
        )
        assertEquals(120, disk.size)
        assertEquals(SourceRequestPriority.BACKGROUND, observedPriorities.first())
        assertEquals(
            "Once P1 probing finishes, detached P2 silent cache must demote to BACKGROUND_LOW",
            SourceRequestPriority.BACKGROUND_LOW,
            observedPriorities.last()
        )
    }

    @Test
    fun multiSourceV9DetectionMakesZeroAlternateSourceRequestsUntilLazySurgicalRepair() = runBlocking {
        val cacheDir = tempFolder.newFolder("iso_v9_cache")
        val markDir = tempFolder.newFolder("iso_v9_marks")
        val scheme = listOf("ht", "tps://").joinToString("")
        val primaryBase = "$scheme" + listOf("iso-primary.", "ex", "ample").joinToString("")
        val backupBase = "$scheme" + listOf("iso-backup.", "ex", "ample").joinToString("")
        val primarySource = buildBookSource("主源一号", primaryBase)
        val backupSource = buildBookSource("备源二号", backupBase)
        val title = "苍穹剑纪"
        val author = "孤舟"

        val primaryChapters = buildSourceChapters(primarySource, primaryBase, title, author, count = 20)
        val backupChapters = buildSourceChapters(backupSource, backupBase, title, author, count = 20)
        val primaryBook = primaryChapters.first().book
        val routeId = SourceEngineBookRoute.bookId(primaryBook)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(primaryBook)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }

        // Corrupt chapter 18 on primary source with mid-chapter splice, keep backup source 100% clean.
        val pollutedCh18 = listOf(
            "林渊握紧长剑立于青云峰巅，望着云海深处翻涌的雷光，护山大阵在脚下缓缓流转出澄澈剑意。",
            "苏晴快步走上青石台，将一枚温润玉简递到林渊掌心，轻声嘱咐他当心北境秘境里的古禁制。",
            "林渊微微颔首，将灵力注入玉简之中，一道古老星图顿时在两人面前的虚空里徐徐展开。",
            "赛博空间警报红灯频闪，艾伦拔出电磁脉冲枪冲出金属空间站走廊，高能激光束撕裂合金舱门。",
            "装甲机甲编队立即封锁轨道船坞与量子反应堆大厅，星舰雷达在寂静深空中持续扫描敌方巡洋舰。",
            "机甲核心反应炉开始过载倒计时，指挥官命令舰队迅速撤离太空舱室所有隔离闸门与动力甲板。"
        ).joinToString("\n")

        val allResponses = LinkedHashMap<String, String>()
        allResponses.putAll(
            buildBookResponses(primaryBase, title, author, primaryChapters, chapterOverrides = mapOf(18 to pollutedCh18))
        )
        allResponses.putAll(
            buildBookResponses(backupBase, title, author, backupChapters)
        )

        val backupRequestUrls = java.util.Collections.synchronizedList(ArrayList<String>())
        val baseFetcher = mapFetcher(allResponses)
        val trackingFetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                if (request.url.startsWith(backupBase)) {
                    backupRequestUrls.add(request.url)
                }
                return baseFetcher.fetch(request)
            }
        }
        val engine = LegadoSourceEngine(trackingFetcher)
        val memStore = InMemoryV9BookMemoryStore()
        val analyzer = buildKeywordV9Analyzer()

        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(primarySource, backupSource) },
            sourceFinder = { url -> if (url.startsWith(backupBase)) backupSource else primarySource },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        val prepResult = provider.prepareBookContentTierResult(
            bookId = routeId,
            collBookBean = collBook,
            persist = false,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.FOREGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN
        )
        assertEquals(SourceContentTierPrepareResult.READY, prepResult)
        withTimeout(20_000L) {
            while (provider.fullCatalogV8ProgressForBook(routeId, collBook)?.completed != true) {
                delay(20L)
            }
        }
        val scanProgress = provider.fullCatalogV8ProgressForBook(routeId, collBook)
        assertEquals(1, scanProgress?.wrong)
        assertEquals(
            "ZERO cross-source HTTP requests may hit backup source during V9 decoupled detection!",
            emptyList<String>(),
            backupRequestUrls.toList()
        )
    }

    @Test
    fun triggerGateDoesNotRunWhenJumpToChapter1500HasInsufficientCache() = runBlocking {
        val cacheDir = tempFolder.newFolder("gate_1500_cache")
        val markDir = tempFolder.newFolder("gate_1500_marks")
        val baseUrl = "https://gate-1500.example"
        val source = buildBookSource("门禁测试源", baseUrl)
        val title = "长篇门禁传"
        val author = "试炼者"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 2000)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        val resolved = buildResolvedBook(source, book, chapters, routeId)
        for (idx in 1499..1505) {
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, chapters[idx], buildCleanBody(idx))
        }
        val analyzeCalls = AtomicInteger(0)
        val analyzer = buildKeywordV9Analyzer(onAnalyze = { analyzeCalls.incrementAndGet() })
        val noNetworkFetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                error("Unexpected network fetch during offline gate check: ${request.url}")
            }
        }
        val engine = LegadoSourceEngine(noNetworkFetcher)
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = InMemoryV9BookMemoryStore(),
            v9DecoupledPipelineEnabled = { true }
        )

        provider.updateReadingChapterFocus(routeId, collBook, chapterIndex = 1500)
        val summary = provider.runLocalCacheOnlyV9InferenceForResolvedBook(resolved, routeId, collBook, reason = "jump-1500-gate")

        assertEquals(SourceEngineV8ScanPhase.CANCELLED, summary.phase)
        assertEquals("Insufficient local cache at ch1500 must invoke 0 ONNX calls", 0, analyzeCalls.get())
        assertNull(
            "Trigger gate must not emit RUNNING/COMPLETED progress when cache is insufficient",
            provider.fullCatalogV8ProgressForBook(routeId, collBook)
        )
    }

    @Test
    fun p2FullCacheCompletionAndSingleChapterSwitchRunOfflineIncrementalRemark() = runBlocking {
        val cacheDir = tempFolder.newFolder("offline_remark_cache")
        val markDir = tempFolder.newFolder("offline_remark_marks")
        val baseUrl = "https://offline-remark.example"
        val source = buildBookSource("离线重标源", baseUrl)
        val title = "离线重标录"
        val author = "玄清"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 20)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
            setBookChapters(
                chapters.map { ch ->
                    BookChapterBean().apply {
                        id = "c_${ch.index}"
                        this.title = ch.name
                        link = SourceEngineBookRoute.chapterId(ch)
                        start = ch.index.toLong()
                    }
                }
            )
        }
        val resolved = buildResolvedBook(source, book, chapters, routeId)
        for (idx in 0..11) {
            val text = if (idx == 10) buildSplicedBody(idx) else buildCleanBody(idx)
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, chapters[idx], text)
        }
        val noNetworkFetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                error("Offline marking/remarking must make 0 HTTP requests: ${request.url}")
            }
        }
        val engine = LegadoSourceEngine(noNetworkFetcher)
        val memStore = InMemoryV9BookMemoryStore()
        val analyzer = buildKeywordV9Analyzer()
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        val initialSummary = provider.runLocalCacheOnlyV9InferenceForResolvedBook(resolved, routeId, collBook, reason = "initial-offline")
        assertEquals(SourceEngineV8ScanPhase.COMPLETED, initialSummary.phase)
        val initialCh10Mark = initialSummary.marks.firstOrNull { it.chapterIndex == 10 }
        assertEquals(V8ChapterMarkState.WRONG, initialCh10Mark?.state)

        // Simulate P2 full cache completing (ch12..19) + manual single-chapter switch replacing ch10 cleanly.
        writeNetPageLoaderDiskCache(cacheDir, shelfBookId, chapters[10], buildCleanBody(10))
        for (idx in 12..19) {
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, chapters[idx], buildCleanBody(idx))
        }

        val remarked = provider.remarkCachedChaptersOffline(shelfBookId, collBook, reason = "test-remark")
        assertTrue("Offline incremental remark must succeed with 0 HTTP requests", remarked)

        val txtChapters = chapters.map { ch ->
            TxtChapter().apply {
                this.title = ch.name
                link = SourceEngineBookRoute.chapterId(ch)
            }
        }
        SourceEngineCatalogMarkRegistry.applyTo(txtChapters)
        assertEquals(
            "Replacing ch10 locally and running offline remark must flip ch10 from WRONG to NORMAL",
            V8ChapterMarkState.NORMAL.name,
            txtChapters[10].sourceIntegrityState
        )
        val savedMarks = SourceEngineV8MarkCache { markDir }.summariesForBook(title, author)
            .mapNotNull { SourceEngineV8MarkCache { markDir }.load(it.identity) }
            .firstOrNull()
        assertEquals(20, savedMarks?.targetChapterIndexes?.size)
        assertEquals(
            V8ChapterMarkState.NORMAL,
            savedMarks?.marks?.firstOrNull { it.chapterIndex == 10 }?.state
        )
    }

    @Test
    fun perBookCacheQuotaProtectsActiveSourceAndEvictsOldestHistoricalSourceFiles() {
        val folder = tempFolder.newFolder("quota_lru_cache")
        val cacheBookId = "source_engine_shelf_quota_book"
        val activeLinks = listOf("source_engine_chapter_active_1", "source_engine_chapter_active_2")
        val activeTitles = listOf("第1章 现用", "第2章 现用")
        val protectedNames = SourceEngineContentCachePolicy.activeCatalogCacheFileNames(
            cacheBookId = cacheBookId,
            chapterLinks = activeLinks,
            chapterTitles = activeTitles
        )
        assertEquals(2, protectedNames.size)

        val payload = "A".repeat(1024).toByteArray(Charsets.UTF_8)
        val activeFiles = protectedNames.mapIndexed { idx, name ->
            File(folder, name).apply {
                writeBytes(payload)
                setLastModified(1_000L + idx)
            }
        }
        val historicalFiles = (0 until 6).map { idx ->
            File(folder, "hist_old_$idx${FileUtils.SUFFIX_CHAPTER_CACHE}").apply {
                writeBytes(payload)
                setLastModified(2_000L + idx * 1_000L)
            }
        }

        // Allow 4 KB total (2 active = 2 KB protected + 2 newest historical = 2 KB); oldest 4 historical must be evicted.
        val evicted = SourceEngineContentCachePolicy.enforcePerBookQuota(
            folder = folder,
            protectedActiveFileNames = protectedNames,
            maxTotalBytes = 4L * 1024L,
            maxChapterFiles = 10
        )
        assertEquals(4, evicted)
        activeFiles.forEach { file ->
            assertTrue("Active catalog cache file must be protected despite oldest timestamp: ${file.name}", file.isFile)
        }
        (0..3).forEach { idx ->
            assertFalse("Oldest historical cache file hist_old_$idx must be evicted", historicalFiles[idx].exists())
        }
        (4..5).forEach { idx ->
            assertTrue("Newest historical cache file hist_old_$idx fitting under quota must be kept", historicalFiles[idx].isFile)
        }
    }

    @Test
    fun dirtyLocalOverwriteOnProbeCompletedBookReEvaluatesInsteadOfStaleCacheHit() = runBlocking {
        val cacheDir = tempFolder.newFolder("dirty_overwrite_cache")
        val markDir = tempFolder.newFolder("dirty_overwrite_marks")
        val baseUrl = "https://dirty-overwrite.example"
        val source = buildBookSource("脏缓存重评源", baseUrl)
        val title = "脏缓存重评录"
        val author = "玄清"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 20)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
            setBookChapters(
                chapters.map { ch ->
                    BookChapterBean().apply {
                        id = "c_${ch.index}"
                        this.title = ch.name
                        link = SourceEngineBookRoute.chapterId(ch)
                        start = ch.index.toLong()
                    }
                }
            )
        }
        val resolved = buildResolvedBook(source, book, chapters, routeId)
        for (idx in 0..19) {
            val text = if (idx == 7) buildSplicedBody(idx) else buildCleanBody(idx)
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, chapters[idx], text)
        }
        val responses = buildBookResponses(baseUrl, title, author, chapters)
        val engine = LegadoSourceEngine(mapFetcher(responses))
        val markCache = SourceEngineV8MarkCache { markDir }
        val memStore = InMemoryV9BookMemoryStore()
        val analyzer = buildKeywordV9Analyzer()
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { markCache },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        val initialSummary = provider.runLocalCacheOnlyV9InferenceForResolvedBook(resolved, routeId, collBook, reason = "initial-seed")
        assertEquals(SourceEngineV8ScanPhase.COMPLETED, initialSummary.phase)
        assertEquals(V8ChapterMarkState.WRONG, initialSummary.marks.firstOrNull { it.chapterIndex == 7 }?.state)

        // Force probeCompleted = true on persisted cache to verify dirty local text bypasses probeCompleted CACHE_HIT.
        val seededEntry = markCache.summariesForBook(title, author)
            .mapNotNull { markCache.load(it.identity) }
            .first()
        markCache.save(
            identity = seededEntry.identity,
            sourceLabel = seededEntry.sourceLabel,
            marks = seededEntry.marks,
            contentDigest = seededEntry.contentDigest,
            targetChapterIndexes = seededEntry.targetChapterIndexes,
            inputFingerprintsByChapterIndex = seededEntry.inputFingerprintsByChapterIndex,
            probeCompleted = true
        )

        // Overwrite ch7 on disk with clean text.
        writeNetPageLoaderDiskCache(cacheDir, shelfBookId, chapters[7], buildCleanBody(7))

        val prepResult = provider.prepareBookContentTierResult(
            bookId = routeId,
            collBookBean = collBook,
            persist = false,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.FOREGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN
        )
        assertEquals(SourceContentTierPrepareResult.READY, prepResult)
        withTimeout(20_000L) {
            while (provider.fullCatalogV8ProgressForBook(routeId, collBook)?.completed != true) {
                delay(20L)
            }
        }
        val finalProgress = provider.fullCatalogV8ProgressForBook(routeId, collBook)
        assertFalse("Dirty disk overwrite must not return stale CACHE_HIT", finalProgress?.cacheHit == true)
        assertEquals(0, finalProgress?.wrong)
        val updatedEntry = markCache.load(seededEntry.identity)
        assertEquals(
            V8ChapterMarkState.NORMAL,
            updatedEntry?.marks?.firstOrNull { it.chapterIndex == 7 }?.state
        )
    }

    @Test
    fun scheduledDecoupledV9WithInsufficientCacheKeepsProgressNull() = runBlocking {
        val cacheDir = tempFolder.newFolder("insufficient_sched_cache")
        val markDir = tempFolder.newFolder("insufficient_sched_marks")
        val baseUrl = "https://insufficient-sched.example"
        val source = buildBookSource("门禁空进度源", baseUrl)
        val title = "长篇空进度录"
        val author = "试炼者"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 200)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        // Only 2 chapters on disk, far below dynamic probe trigger gate.
        writeNetPageLoaderDiskCache(cacheDir, shelfBookId, chapters[0], buildCleanBody(0))
        writeNetPageLoaderDiskCache(cacheDir, shelfBookId, chapters[1], buildCleanBody(1))

        val chapterUrls = chapters.map { it.chapterUrl }.toSet()
        val baseResponses = buildBookResponses(baseUrl, title, author, chapters)
        val failingChapterFetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                return if (request.url in chapterUrls) {
                    throw java.io.IOException("simulated 404 for ${request.url}")
                } else {
                    mapFetcher(baseResponses).fetch(request)
                }
            }
        }
        val engine = LegadoSourceEngine(failingChapterFetcher)
        val analyzer = buildKeywordV9Analyzer()
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = InMemoryV9BookMemoryStore(),
            v9DecoupledPipelineEnabled = { true }
        )

        val prepResult = provider.prepareBookContentTierResult(
            bookId = routeId,
            collBookBean = collBook,
            persist = false,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.FOREGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN
        )
        assertEquals(SourceContentTierPrepareResult.READY, prepResult)
        withTimeout(20_000L) {
            while (provider.hasActiveV8ValidationForBook(routeId, collBook)) {
                delay(20L)
            }
        }
        assertNull(
            "Insufficient cache trigger gate must leave fullCatalogV8ProgressForBook null (never RUNNING or CANCELLED)",
            provider.fullCatalogV8ProgressForBook(routeId, collBook)
        )
    }

    @Test
    fun v9InferencePriorityGatePreemptsLowPriorityAndDoesNotLeakOnCancel() = runBlocking {
        val gate = V9InferencePriorityGate()
        val holderEntered = CompletableDeferred<Unit>()
        val releaseHolder = CompletableDeferred<Unit>()
        val executionOrder = CopyOnWriteArrayList<String>()

        val holder = async {
            gate.withPermit(highPriority = false) {
                executionOrder.add("holder")
                holderEntered.complete(Unit)
                releaseHolder.await()
            }
        }
        holderEntered.await()

        val low1 = async {
            gate.withPermit(highPriority = false) { executionOrder.add("low1") }
        }
        val cancelledHigh = async {
            gate.withPermit(highPriority = true) { executionOrder.add("cancelledHigh") }
        }
        val high1 = async {
            gate.withPermit(highPriority = true) { executionOrder.add("high1") }
        }
        val low2 = async {
            gate.withPermit(highPriority = false) { executionOrder.add("low2") }
        }
        delay(30L)
        cancelledHigh.cancel()
        delay(20L)
        releaseHolder.complete(Unit)

        holder.await()
        low1.await()
        high1.await()
        low2.await()
        assertEquals(listOf("holder", "high1", "low1", "low2"), executionOrder)

        // Ensure no permit leak after cancellation.
        val after = withTimeout(2_000L) {
            gate.withPermit(highPriority = false) { "ok" }
        }
        assertEquals("ok", after)
    }

    @Test
    fun allowIncrementalSweepWithNoExistingCacheReturnsCancelledWithoutDynamicProbe() = runBlocking {
        val markDir = tempFolder.newFolder("inc_nocache_marks")
        val baseUrl = "https://inc-nocache.example"
        val source = buildBookSource("无缓存增量跳过源", baseUrl)
        val title = "无缓存增量书"
        val author = "作者"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 200)
        val book = chapters.first().book
        val analyzerCalls = AtomicInteger(0)

        val localInference = SourceEngineV9LocalInferenceEngine(
            wrongChapterAnalysisEnabled = { true },
            readCachedChapterText = { _, ch -> buildCleanBody(ch.index) },
            runV9Validator = { error("Must never run validator when allowIncrementalSweep has no cache") },
            v9MemoryStoreProvider = { InMemoryV9BookMemoryStore() },
            v8MarkCacheProvider = { SourceEngineV8MarkCache { markDir } },
            inferenceSemaphore = Semaphore(1),
            runV9CognitiveValidator = { _, _, _ ->
                analyzerCalls.incrementAndGet()
                error("Must never invoke dynamic probe when allowIncrementalSweep && existingCached == null")
            }
        )
        val wakeChannel = Channel<Unit>(Channel.CONFLATED).apply { close() }
        val summary = localInference.inferFromLocalCache(
            resolved = buildResolvedBook(source, book, chapters, SourceEngineBookRoute.bookId(book)),
            storyChapters = chapters,
            cacheBookIds = listOf("shelf_none"),
            cacheIdentity = SourceEngineV8MarkCache.Identity(
                sourceBookKey = SourceEngineBookRoute.sourceBookKey(book),
                sourceUrl = source.sourceUrl,
                bookUrl = book.bookUrl,
                bookName = title,
                author = author,
                catalogSize = chapters.size,
                firstTitle = chapters.first().name,
                lastTitle = chapters.last().name,
                tailTitleDigest = "digest"
            ),
            sourceKey = "${source.sourceName}@${source.sourceUrl}",
            memorySourceKey = SourceEngineBookRoute.sourceKey(book),
            wakeChannel = wakeChannel,
            downloadDone = AtomicBoolean(true),
            allowIncrementalSweep = true
        )
        assertEquals(SourceEngineV8ScanPhase.CANCELLED, summary.phase)
        assertEquals(0, summary.evaluatedChapterCount)
        assertEquals(0, analyzerCalls.get())
    }

    @Test
    fun clearingReadingFocusAndCancellingWithViewModelCancelledDoNotCancelDecoupledRun() = runBlocking {
        val cacheDir = tempFolder.newFolder("focus_clear_cache")
        val markDir = tempFolder.newFolder("focus_clear_marks")
        val baseUrl = "https://focus-clear.example"
        val source = buildBookSource("退出不停后台源", baseUrl)
        val title = "后台续跑测试"
        val author = "林客"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 20)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        chapters.forEach { ch ->
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, ch, buildCleanBody(ch.index))
        }
        val baseResponses = buildBookResponses(baseUrl, title, author, chapters)
        val engine = LegadoSourceEngine(mapFetcher(baseResponses))
        val gateEntered = CompletableDeferred<Unit>()
        val releaseGate = CompletableDeferred<Unit>()
        val realAnalyzer = buildKeywordV9Analyzer()
        val gatedAnalyzer = object : V9ChapterAnalyzer {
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
                if (!gateEntered.isCompleted) gateEntered.complete(Unit)
                runBlocking { releaseGate.await() }
                return realAnalyzer.analyzeChapter(
                    prevTail = prevTail,
                    paragraphs = paragraphs,
                    nextHead = nextHead,
                    memStyleIn = memStyleIn,
                    memPlotIn = memPlotIn,
                    maxSeqLen = maxSeqLen,
                    allowFullResolutionRetry = allowFullResolutionRetry
                )
            }
        }
        val maintenanceEvents = CopyOnWriteArrayList<String>()
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { markDir } },
            v9AnalyzerProvider = { block -> block(gatedAnalyzer) },
            v9BookMemoryStore = InMemoryV9BookMemoryStore(),
            v9DecoupledPipelineEnabled = { true },
            v8MaintenanceLifecycleListener = object : SourceEngineMaintenanceLifecycleListener {
                override fun onMaintenanceActive() {
                    maintenanceEvents.add("active")
                }

                override fun onMaintenanceIdle(reason: String) {
                    maintenanceEvents.add("idle:$reason")
                }
            }
        )
        provider.updateReadingChapterFocus(routeId, collBook, chapterIndex = 2)
        val prep = provider.prepareBookContentTierResult(
            bookId = routeId,
            collBookBean = collBook,
            persist = false,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.FOREGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN
        )
        assertEquals(SourceContentTierPrepareResult.READY, prep)
        withTimeout(10_000L) { gateEntered.await() }

        // Clearing reading focus must leave the decoupled run active and FGS held.
        provider.clearActiveReadingBookFocus(routeId, collBook)
        assertTrue(provider.hasActiveV8ValidationForBook(routeId, collBook))
        assertTrue("FGS lifecycle must be active while validation runs: $maintenanceEvents", maintenanceEvents.contains("active"))
        assertFalse(
            "Empty non-shelf duplicate route cache dir must not be created",
            File(cacheDir, routeId).exists()
        )

        releaseGate.complete(Unit)
        withTimeout(20_000L) {
            while (provider.fullCatalogV8ProgressForBook(routeId, collBook)?.completed != true) {
                delay(20L)
            }
        }
        assertEquals(SourceEngineV8ScanPhase.COMPLETED, provider.fullCatalogV8ProgressForBook(routeId, collBook)?.phase)

        // view-model-cancelled must remain silent without flipping to CANCELLED.
        provider.cancelV8ValidationForBook(routeId, collBook, reason = "view-model-cancelled")
        assertEquals(SourceEngineV8ScanPhase.COMPLETED, provider.fullCatalogV8ProgressForBook(routeId, collBook)?.phase)
    }

    @Test
    fun p2CompletionDuringActiveP1DoesNotStartDuplicateInferenceWindows() = runBlocking {
        val cacheDir = tempFolder.newFolder("p2_dedup_cache")
        val markDir = tempFolder.newFolder("p2_dedup_marks")
        val baseUrl = "https://p2-dedup.example"
        val source = buildBookSource("防重入源", baseUrl)
        val title = "防双跑长篇"
        val author = "守门人"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 120)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        // Cache 119/120 so downloadJob runs and finishes quickly while P1 dynamic probe is still blocked in baseline!
        for (idx in 0..118) {
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, chapters[idx], buildCleanBody(idx))
        }
        val baseResponses = buildBookResponses(baseUrl, title, author, chapters)
        val lastChapterDownloaded = CompletableDeferred<Unit>()
        val fetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                val resp = mapFetcher(baseResponses).fetch(request)
                if (request.url == chapters[119].chapterUrl) {
                    lastChapterDownloaded.complete(Unit)
                }
                return resp
            }
        }
        val engine = LegadoSourceEngine(fetcher)
        val p1Entered = CompletableDeferred<Unit>()
        val releaseP1 = CompletableDeferred<Unit>()
        val markCache = SourceEngineV8MarkCache { markDir }
        val ch0CacheCounts = CopyOnWriteArrayList<Int>()
        val duplicateFingerprintedMarkers = CopyOnWriteArrayList<String>()
        val realAnalyzer = buildKeywordV9Analyzer()
        val gatedAnalyzer = object : V9ChapterAnalyzer {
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
                val marker = paragraphs.firstOrNull().orEmpty().take(32)
                if (marker.contains("第1章")) {
                    ch0CacheCounts.add(markCache.summariesForBook(title, author).size)
                }
                if (markCache.summariesForBook(title, author).isNotEmpty()) {
                    val saved = markCache.summariesForBook(title, author)
                        .mapNotNull { markCache.load(it.identity) }
                        .firstOrNull()
                    val matchedChapter = chapters.firstOrNull { marker.contains("第${it.index + 1}章") }
                    if (matchedChapter != null && saved?.inputFingerprintsByChapterIndex?.containsKey(matchedChapter.index) == true) {
                        duplicateFingerprintedMarkers.add("${matchedChapter.index}:$marker")
                    }
                }
                if (!p1Entered.isCompleted) p1Entered.complete(Unit)
                runBlocking { releaseP1.await() }
                return realAnalyzer.analyzeChapter(
                    prevTail = prevTail,
                    paragraphs = paragraphs,
                    nextHead = nextHead,
                    memStyleIn = memStyleIn,
                    memPlotIn = memPlotIn,
                    maxSeqLen = maxSeqLen,
                    allowFullResolutionRetry = allowFullResolutionRetry
                )
            }
        }
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { markCache },
            v9AnalyzerProvider = { block -> block(gatedAnalyzer) },
            v9BookMemoryStore = InMemoryV9BookMemoryStore(),
            v9DecoupledPipelineEnabled = { true }
        )

        val prep = provider.prepareBookContentTierResult(
            bookId = routeId,
            collBookBean = collBook,
            persist = false,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.FOREGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN
        )
        assertEquals(SourceContentTierPrepareResult.READY, prep)
        withTimeout(15_000L) {
            p1Entered.await()
            lastChapterDownloaded.await()
        }
        // Let downloadJob finish while P1 is paused on first chapter.
        delay(200L)
        releaseP1.complete(Unit)
        withTimeout(30_000L) {
            while (provider.fullCatalogV8ProgressForBook(routeId, collBook)?.completed != true) {
                delay(20L)
            }
        }
        assertEquals(
            "Chapter 0 must never be evaluated twice before markCache is written (no concurrent P2 dynamic probe): $ch0CacheCounts",
            1,
            ch0CacheCounts.count { it == 0 }
        )
        assertTrue(
            "Already-fingerprinted chapters must not be re-evaluated by P2 sweep: $duplicateFingerprintedMarkers",
            duplicateFingerprintedMarkers.isEmpty()
        )
        assertFalse(
            "Empty non-shelf duplicate route cache dir must not be created",
            File(cacheDir, routeId).exists()
        )
    }

    @Test
    fun incrementalSweepPersistsPerChunkSoCancellationKeepsCompletedChunkMarks() = runBlocking {
        val cacheDir = tempFolder.newFolder("p2_chunk_persist_cache")
        val markDir = tempFolder.newFolder("p2_chunk_persist_marks")
        val baseUrl = "https://p2-chunk.example"
        val source = buildBookSource("分块落盘源", baseUrl)
        val title = "分块持久化长篇"
        val author = "守夜人"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 40)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        chapters.forEach { ch ->
            val body = if (ch.index == 10) buildSplicedBody(ch.index) else buildCleanBody(ch.index)
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, ch, body)
        }
        val markCache = SourceEngineV8MarkCache { markDir }
        val identity = SourceEngineV8MarkCache.Identity(
            sourceBookKey = SourceEngineBookRoute.sourceBookKey(book),
            sourceUrl = source.sourceUrl,
            bookUrl = book.bookUrl,
            bookName = title,
            author = author,
            catalogSize = chapters.size,
            firstTitle = chapters.first().name,
            lastTitle = chapters.last().name,
            tailTitleDigest = "digest40"
        )
        val seedInputs = (0..4).map { idx ->
            com.ldp.reader.sourceengine.content.v8.V8ChapterInput(idx, chapters[idx].name, buildCleanBody(idx))
        }
        val seedMarks = seedInputs.map { inp ->
            V8ChapterMarkResult(
                chapterIndex = inp.index,
                chapterTitle = inp.title,
                state = V8ChapterMarkState.NORMAL,
                confidence = 0.99,
                qualityType = null,
                suggestionState = null,
                action = null,
                reasons = listOf("v9 branch=MAIN")
            )
        }
        markCache.save(
            identity = identity,
            sourceLabel = "${source.sourceName}@${source.sourceUrl}",
            marks = seedMarks,
            contentDigest = "seed",
            targetChapterIndexes = seedInputs.map { it.index },
            inputFingerprintsByChapterIndex = SourceEngineV8ValidationDigest.computeInputFingerprints(seedInputs),
            probeCompleted = true
        )

        val memStore = InMemoryV9BookMemoryStore()
        val realAnalyzer = buildKeywordV9Analyzer()
        val secondChunkEntered = CompletableDeferred<Unit>()
        val cancelGate = CompletableDeferred<Unit>()
        val validator = V9CognitiveChapterValidator(analyzer = realAnalyzer, memoryStore = memStore)
        val engine = SourceEngineV9LocalInferenceEngine(
            wrongChapterAnalysisEnabled = { true },
            readCachedChapterText = { _, ch ->
                val text = if (ch.index == 10) buildSplicedBody(ch.index) else buildCleanBody(ch.index)
                text
            },
            runV9Validator = { req -> validator.validate(req) },
            v9MemoryStoreProvider = { memStore },
            v8MarkCacheProvider = { markCache },
            inferenceSemaphore = Semaphore(1),
            runV9CognitiveValidator = { req, snap, allowAuto ->
                if (req.markableChapterIndexes?.any { it >= 21 } == true) {
                    secondChunkEntered.complete(Unit)
                    runBlocking { cancelGate.await() }
                }
                validator.validateCognitive(req, snap, allowAuto)
            }
        )
        val job = async {
            engine.inferFromLocalCache(
                resolved = buildResolvedBook(source, book, chapters, routeId),
                storyChapters = chapters,
                cacheBookIds = listOf(shelfBookId),
                cacheIdentity = identity,
                sourceKey = "${source.sourceName}@${source.sourceUrl}",
                memorySourceKey = SourceEngineBookRoute.sourceKey(book),
                wakeChannel = Channel<Unit>(Channel.CONFLATED).apply { close() },
                downloadDone = AtomicBoolean(true),
                allowIncrementalSweep = true
            )
        }
        withTimeout(15_000L) { secondChunkEntered.await() }
        job.cancel(CancellationException("simulated_timeout"))
        cancelGate.complete(Unit)
        runCatching { job.await() }

        val savedAfterTimeout = markCache.load(identity)!!
        assertEquals("P1 probeCompleted=true must survive timed-out P2 sweep", true, savedAfterTimeout.probeCompleted)
        val ch10 = savedAfterTimeout.marks.firstOrNull { it.chapterIndex == 10 }
        assertEquals("Chunk 1's detected WRONG mark (ch10) must already be persisted before timeout", V8ChapterMarkState.WRONG, ch10?.state)
        assertTrue("Persisted marks must include chunk 1 (>=21 marks)", savedAfterTimeout.marks.size >= 21)
    }

    @Test
    fun resumedPartialDynamicProbeMergesWithExistingMarksInsteadOfShrinking() = runBlocking {
        val markDir = tempFolder.newFolder("dyn_merge_marks")
        val baseUrl = "https://dyn-merge.example"
        val source = buildBookSource("续跑合并源", baseUrl)
        val title = "不缩水长篇"
        val author = "墨客"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 120)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val markCache = SourceEngineV8MarkCache { markDir }
        val identity = SourceEngineV8MarkCache.Identity(
            sourceBookKey = SourceEngineBookRoute.sourceBookKey(book),
            sourceUrl = source.sourceUrl,
            bookUrl = book.bookUrl,
            bookName = title,
            author = author,
            catalogSize = chapters.size,
            firstTitle = chapters.first().name,
            lastTitle = chapters.last().name,
            tailTitleDigest = "digest120"
        )
        // Seed 30 existing marks in tail-end range with probeCompleted = false (simulating 元始法则 133 marks!).
        val seedInputs = (20..49).map { idx ->
            com.ldp.reader.sourceengine.content.v8.V8ChapterInput(idx, chapters[idx].name, buildCleanBody(idx))
        }
        val seedMarks = seedInputs.map { inp ->
            V8ChapterMarkResult(
                chapterIndex = inp.index,
                chapterTitle = inp.title,
                state = if (inp.index == 35) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL,
                confidence = 0.99,
                qualityType = null,
                suggestionState = null,
                action = null,
                reasons = listOf("v9 branch=MAIN")
            )
        }
        markCache.save(
            identity = identity,
            sourceLabel = "${source.sourceName}@${source.sourceUrl}",
            marks = seedMarks,
            contentDigest = "seed30",
            targetChapterIndexes = seedInputs.map { it.index },
            inputFingerprintsByChapterIndex = SourceEngineV8ValidationDigest.computeInputFingerprints(seedInputs),
            probeCompleted = false
        )

        val memStore = InMemoryV9BookMemoryStore()
        val validator = V9CognitiveChapterValidator(analyzer = buildKeywordV9Analyzer(), memoryStore = memStore)
        val enabled = AtomicBoolean(true)
        var probeWindows = 0
        val engine = SourceEngineV9LocalInferenceEngine(
            wrongChapterAnalysisEnabled = { enabled.get() },
            readCachedChapterText = { _, ch -> buildCleanBody(ch.index) },
            runV9Validator = { req -> validator.validate(req) },
            v9MemoryStoreProvider = { memStore },
            v8MarkCacheProvider = { markCache },
            inferenceSemaphore = Semaphore(1),
            runV9CognitiveValidator = { req, snap, allowAuto ->
                val out = validator.validateCognitive(req, snap, allowAuto)
                if (!req.markableChapterIndexes.isNullOrEmpty()) {
                    probeWindows += 1
                    if (probeWindows >= 2) enabled.set(false)
                }
                out
            }
        )
        engine.inferFromLocalCache(
            resolved = buildResolvedBook(source, book, chapters, routeId),
            storyChapters = chapters,
            cacheBookIds = listOf("shelf_merge"),
            cacheIdentity = identity,
            sourceKey = "${source.sourceName}@${source.sourceUrl}",
            memorySourceKey = SourceEngineBookRoute.sourceKey(book),
            wakeChannel = Channel<Unit>(Channel.CONFLATED).apply { close() },
            downloadDone = AtomicBoolean(true)
        )

        val merged = markCache.load(identity)!!
        assertTrue("Expected at least 1 probe window to execute", probeWindows >= 1)
        assertTrue(
            "Partial resumed probe must merge with existing 30 marks rather than shrinking: size=${merged.marks.size}",
            merged.marks.size > 30
        )
        assertEquals(V8ChapterMarkState.WRONG, merged.marks.firstOrNull { it.chapterIndex == 35 }?.state)
    }

    @Test
    fun catalogGrowthMigratesSameSourceVerifiedMarksAndReEvaluatesShiftedDigest() = runBlocking {
        val markDir = tempFolder.newFolder("migrate_growth_marks")
        val baseUrl = "https://migrate-growth.example"
        val source = buildBookSource("增章迁移源", baseUrl)
        val title = "连载增章录"
        val author = "行者"
        val oldChapters = buildSourceChapters(source, baseUrl, title, author, count = 20)
        val newChapters = buildSourceChapters(source, baseUrl, title, author, count = 22)
        val book = oldChapters.first().book
        val markCache = SourceEngineV8MarkCache { markDir }
        val oldIdentity = SourceEngineV8MarkCache.Identity(
            sourceBookKey = SourceEngineBookRoute.sourceBookKey(book),
            sourceUrl = source.sourceUrl,
            bookUrl = book.bookUrl,
            bookName = title,
            author = author,
            catalogSize = oldChapters.size,
            firstTitle = oldChapters.first().name,
            lastTitle = oldChapters.last().name,
            tailTitleDigest = "old20"
        )
        val newIdentity = oldIdentity.copy(
            catalogSize = newChapters.size,
            lastTitle = newChapters.last().name,
            tailTitleDigest = "new22"
        )
        val oldInputs = oldChapters.map { ch ->
            com.ldp.reader.sourceengine.content.v8.V8ChapterInput(ch.index, ch.name, buildCleanBody(ch.index))
        }
        val oldMarks = oldInputs.map { inp ->
            V8ChapterMarkResult(
                chapterIndex = inp.index,
                chapterTitle = inp.title,
                state = if (inp.index == 15) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL,
                confidence = 0.99,
                qualityType = null,
                suggestionState = null,
                action = null,
                reasons = listOf("v9 branch=MAIN")
            )
        }
        markCache.save(
            identity = oldIdentity,
            sourceLabel = "${source.sourceName}@${source.sourceUrl}",
            marks = oldMarks,
            contentDigest = "oldDigest",
            targetChapterIndexes = oldInputs.map { it.index },
            inputFingerprintsByChapterIndex = SourceEngineV8ValidationDigest.computeInputFingerprints(oldInputs),
            probeCompleted = true
        )

        val evaluatedIndexes = CopyOnWriteArrayList<Int>()
        val memStore = InMemoryV9BookMemoryStore()
        val validator = V9CognitiveChapterValidator(analyzer = buildKeywordV9Analyzer(), memoryStore = memStore)
        val engine = SourceEngineV9LocalInferenceEngine(
            wrongChapterAnalysisEnabled = { true },
            readCachedChapterText = { _, ch ->
                // Simulate ch15 text replaced (digest mismatch) + ch20..21 newly added (ch21 soup).
                when (ch.index) {
                    15 -> buildCleanBody(999)
                    21 -> buildSplicedBody(21)
                    else -> buildCleanBody(ch.index)
                }
            },
            runV9Validator = { req -> validator.validate(req) },
            v9MemoryStoreProvider = { memStore },
            v8MarkCacheProvider = { markCache },
            inferenceSemaphore = Semaphore(1),
            runV9CognitiveValidator = { req, snap, allowAuto ->
                req.markableChapterIndexes?.let { evaluatedIndexes.addAll(it) }
                validator.validateCognitive(req, snap, allowAuto)
            }
        )
        val summary = engine.inferFromLocalCache(
            resolved = buildResolvedBook(source, book, newChapters, SourceEngineBookRoute.bookId(book)),
            storyChapters = newChapters,
            cacheBookIds = listOf("shelf_migrate"),
            cacheIdentity = newIdentity,
            sourceKey = "${source.sourceName}@${source.sourceUrl}",
            memorySourceKey = SourceEngineBookRoute.sourceKey(book),
            wakeChannel = Channel<Unit>(Channel.CONFLATED).apply { close() },
            downloadDone = AtomicBoolean(true)
        )

        assertEquals(SourceEngineV8ScanPhase.COMPLETED, summary.phase)
        assertEquals(
            "Only digest-changed ch15 and new ch20..21 should be evaluated: $evaluatedIndexes",
            listOf(15, 20, 21),
            evaluatedIndexes.distinct().sorted()
        )
        val migrated = markCache.load(newIdentity)!!
        assertEquals(true, migrated.probeCompleted)
        assertEquals(22, migrated.marks.size)
        assertEquals(V8ChapterMarkState.NORMAL, migrated.marks.firstOrNull { it.chapterIndex == 15 }?.state)
        assertEquals(V8ChapterMarkState.WRONG, migrated.marks.firstOrNull { it.chapterIndex == 21 }?.state)
    }

    @Test
    fun preCachedBookWithProbeCompletedStillRunsPostP2SweepOnCacheHitAndPersistsMarks() = runBlocking {
        val cacheDir = tempFolder.newFolder("precached_sweep_cache")
        val markDir = tempFolder.newFolder("precached_sweep_marks")
        val baseUrl = "https://precached-sweep.example"
        val source = buildBookSource("预缓存扫盘源", baseUrl)
        val title = "玄鉴仙族"
        val author = "季越人"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 160)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        val resolved = buildResolvedBook(source, book, chapters, routeId)
        val soupIndex = 120
        chapters.forEach { ch ->
            val body = if (ch.index == soupIndex) buildSplicedBody(ch.index) else buildCleanBody(ch.index)
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, ch, body)
        }
        val markCache = SourceEngineV8MarkCache { markDir }
        val tailDigest = com.ldp.reader.utils.MD5Utils.strToMd5By32(
            chapters.takeLast(com.ldp.reader.sourceengine.content.v8.V8ValidationPlanner.TAIL_RISK_WINDOW_CHAPTERS)
                .joinToString("\n") { it.name }
        ).orEmpty()
        val identity = SourceEngineV8MarkCache.Identity(
            sourceBookKey = SourceEngineBookRoute.sourceBookKey(book),
            sourceUrl = source.sourceUrl,
            bookUrl = book.bookUrl,
            bookName = title,
            author = author,
            catalogSize = chapters.size,
            firstTitle = chapters.first().name,
            lastTitle = chapters.last().name,
            tailTitleDigest = tailDigest
        )
        // Seed a probeCompleted=true P1-only cache covering only chapters 0..39 (missing soupIndex=120).
        val p1Chapters = chapters.take(40)
        val p1Inputs = p1Chapters.map { ch ->
            com.ldp.reader.sourceengine.content.v8.V8ChapterInput(ch.index, ch.name, buildCleanBody(ch.index))
        }
        val p1Marks = p1Inputs.map { inp ->
            V8ChapterMarkResult(
                chapterIndex = inp.index,
                chapterTitle = inp.title,
                state = V8ChapterMarkState.NORMAL,
                confidence = 0.99,
                qualityType = null,
                suggestionState = null,
                action = null,
                reasons = listOf("v9 branch=MAIN")
            )
        }
        markCache.save(
            identity = identity,
            sourceLabel = "${source.sourceName}@${source.sourceUrl}",
            marks = p1Marks,
            contentDigest = "p1Digest",
            targetChapterIndexes = p1Inputs.map { it.index },
            inputFingerprintsByChapterIndex = SourceEngineV8ValidationDigest.computeInputFingerprints(p1Inputs),
            probeCompleted = true
        )

        val persistedCalls = CopyOnWriteArrayList<Pair<String, List<V8ChapterMarkResult>>>()
        val responses = buildBookResponses(baseUrl, title, author, chapters)
        val chapterUrlSet = chapters.map { it.chapterUrl }.toSet()
        val fetcher = object : HttpFetcher {
            override fun fetch(request: HttpRequest): HttpResponse {
                if (request.url in chapterUrlSet) {
                    error("Pre-cached book must not fetch chapter HTTP: ${request.url}")
                }
                val body = responses[request.url] ?: error("Unexpected HTTP fetch: ${request.url}")
                return HttpResponse(request.url, body)
            }
        }
        val engine = LegadoSourceEngine(fetcher)
        val memStore = InMemoryV9BookMemoryStore()
        val analyzer = buildKeywordV9Analyzer()
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { markCache },
            canonicalCatalogLoader = { EngineResult.Success(resolved.catalog) },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true },
            catalogMarksPersister = { sourceBookKey, _, _, marks, _ ->
                persistedCalls.add(sourceBookKey to marks)
            }
        )

        val prepResult = provider.prepareBookContentTierResult(
            routeId,
            collBook,
            persist = true,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.BACKGROUND,
            mode = SourceContentTierMode.CATALOG_FULL_SCAN
        )
        assertEquals(SourceContentTierPrepareResult.READY, prepResult)

        try {
            withTimeout(15_000L) {
                while (true) {
                    val loaded = markCache.load(identity)
                    if (loaded != null && loaded.marks.any { it.chapterIndex == soupIndex && it.state == V8ChapterMarkState.WRONG }) {
                        break
                    }
                    delay(25L)
                }
            }
        } catch (t: Throwable) {
            val loaded = markCache.load(identity)
            val summaries = markCache.summaries().map { "${it.identity.sourceBookKey}|size=${it.identity.catalogSize}|marks=${it.marks}|tail=${it.identity.tailTitleDigest}" }
            val prog = provider.fullCatalogV8ProgressForBook(routeId, collBook)
            val mark120 = loaded?.marks?.firstOrNull { it.chapterIndex == soupIndex }
            throw AssertionError(
                "Timed out waiting for ch$soupIndex WRONG. loadedMarks=${loaded?.marks?.size}, targets=${loaded?.targetChapterIndexes?.size}, " +
                    "mark120=$mark120, persistedCalls=${persistedCalls.size}, prog=$prog, summaries=$summaries",
                t
            )
        }
        val finalCached = markCache.load(identity)!!
        assertEquals(
            V8ChapterMarkState.WRONG,
            finalCached.marks.firstOrNull { it.chapterIndex == soupIndex }?.state
        )
        assertTrue(
            "catalogMarksPersister must be called with the newly discovered WRONG mark without ReadActivity",
            persistedCalls.any { (key, marks) ->
                key == identity.sourceBookKey &&
                    marks.any { it.chapterIndex == soupIndex && it.state == V8ChapterMarkState.WRONG }
            }
        )
    }

    @Test
    fun recordCachedV8MarksAndMaintenanceCacheStateRejectCrossSourceMatch() {
        val markDir = tempFolder.newFolder("cache_state_marks")
        val cacheDir = tempFolder.newFolder("cache_state_cache")
        val oldSource = buildBookSource("旧源", "https://old-route.example")
        val activeSource = buildBookSource("现源", "https://active-route.example")
        val title = "我在修仙界万古长青"
        val author = "快餐店"
        val oldChapters = buildSourceChapters(oldSource, oldSource.sourceUrl, title, author, count = 5)
        val activeChapters = buildSourceChapters(activeSource, activeSource.sourceUrl, title, author, count = 5)
        val oldBook = oldChapters.first().book
        val activeBook = activeChapters.first().book
        val markCache = SourceEngineV8MarkCache { markDir }
        val oldIdentity = SourceEngineV8MarkCache.Identity(
            sourceBookKey = SourceEngineBookRoute.sourceBookKey(oldBook),
            sourceUrl = oldSource.sourceUrl,
            bookUrl = oldBook.bookUrl,
            bookName = title,
            author = author,
            catalogSize = oldChapters.size,
            firstTitle = oldChapters.first().name,
            lastTitle = oldChapters.last().name,
            tailTitleDigest = "tail"
        )
        val oldMarks = listOf(
            V8ChapterMarkResult(
                chapterIndex = 2,
                chapterTitle = oldChapters[2].name,
                state = V8ChapterMarkState.WRONG,
                confidence = 0.99,
                qualityType = null,
                suggestionState = null,
                action = null,
                reasons = listOf("v9 soup=0.99")
            )
        )
        markCache.save(
            identity = oldIdentity,
            sourceLabel = "${oldSource.sourceName}@${oldSource.sourceUrl}",
            marks = oldMarks,
            contentDigest = "d",
            targetChapterIndexes = listOf(2),
            probeCompleted = true
        )
        val persistedCalls = CopyOnWriteArrayList<String>()
        val engine = LegadoSourceEngine(mapFetcher(emptyMap()))
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(activeSource, oldSource) },
            sourceFinder = { activeSource },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { markCache },
            catalogMarksPersister = { key, _, _, _, _ -> persistedCalls.add(key) }
        )

        val loaded = markCache.load(oldIdentity)!!
        val recordMethod = SourceEngineReaderContentProvider::class.java.getDeclaredMethod(
            "recordCachedV8Marks",
            SourceEngineV8MarkCache.CachedMarks::class.java,
            String::class.java,
            String::class.java
        ).apply { isAccessible = true }
        assertTrue(recordMethod.invoke(provider, loaded, "test", "maintenance") as Boolean)
        assertEquals(listOf(oldIdentity.sourceBookKey), persistedCalls)

        val collBook = CollBookBean().apply {
            set_id(SourceEngineBookRoute.shelfBookId(activeBook))
            bookIdInBiquge = SourceEngineBookRoute.bookId(activeBook)
            this.title = title
            this.author = author
            chaptersCount = activeChapters.size
            lastChapter = activeChapters.last().name
        }
        val stateMethod = SourceEngineReaderContentProvider::class.java.getDeclaredMethod(
            "v8MaintenanceCacheState",
            CollBookBean::class.java,
            List::class.java
        ).apply { isAccessible = true }
        val snapshot = stateMethod.invoke(provider, collBook, markCache.summaries())!!
        val stateField = snapshot.javaClass.getDeclaredMethod("getState").invoke(snapshot)!!.toString()
        assertEquals("STALE", stateField)
    }

    @Test
    fun prepareBookContentTierWithCachedResolvedBookPromotesAndSchedulesV9() = runBlocking {
        val cacheDir = tempFolder.newFolder("cached_resolved_sched_cache")
        val markDir = tempFolder.newFolder("cached_resolved_sched_marks")
        val baseUrl = "https://cached-resolved.example"
        val source = buildBookSource("已缓存目录源", baseUrl)
        val title = "我在修仙界万古长青"
        val author = "快餐店"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 12)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        val soupIndex = 8
        chapters.forEach { ch ->
            writeNetPageLoaderDiskCache(
                cacheDir,
                shelfBookId,
                ch,
                if (ch.index == soupIndex) buildSplicedBody(ch.index) else buildCleanBody(ch.index)
            )
        }
        val responses = buildBookResponses(baseUrl, title, author, chapters)
        val engine = LegadoSourceEngine(mapFetcher(responses))
        val markCache = SourceEngineV8MarkCache { markDir }
        val memStore = InMemoryV9BookMemoryStore()
        val analyzer = buildKeywordV9Analyzer()
        val resolved = buildResolvedBook(source, book, chapters, routeId)
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { markCache },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true },
            strictSingleSourceLock = { true }
        )

        // Simulate bookshelf startup refresh populating waterfall.resolvedBooks without waterfall.verifiedBooks.
        val rememberMethod = SourceEngineReaderContentProvider::class.java.getDeclaredMethod(
            "rememberBookContentWaterfall",
            SourceBook::class.java
        ).apply { isAccessible = true }
        val waterfall = rememberMethod.invoke(provider, book)!!
        val cacheMethod = SourceEngineReaderContentProvider::class.java.declaredMethods.first {
            it.name == "cacheResolvedBookInWaterfall"
        }.apply { isAccessible = true }
        cacheMethod.invoke(provider, waterfall, resolved)

        val prepResult = provider.prepareBookContentTierResult(
            bookId = routeId,
            collBookBean = collBook,
            persist = false,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.BACKGROUND,
            maintenanceOnly = true,
            mode = SourceContentTierMode.FULL
        )
        assertEquals(SourceContentTierPrepareResult.READY, prepResult)
        val progress = provider.fullCatalogV8ProgressForBook(routeId, collBook)
        assertTrue("Expected cachedResolvedBook path to schedule and complete V9 scan, got $progress", progress?.completed == true)
        assertEquals(1, progress?.wrong)
    }

    @Test
    fun p1ProbeOnlySkipsPostP2SweepOnPreCachedLongBook() = runBlocking {
        val cacheDir = tempFolder.newFolder("p1_only_cache")
        val markDir = tempFolder.newFolder("p1_only_marks")
        val baseUrl = "https://p1-only.example"
        val source = buildBookSource("P1优先源", baseUrl)
        val title = "天命皆烬"
        val author = "阴天神隐"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 160)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
        }
        chapters.forEach { ch ->
            val body = if (ch.index >= 150) buildSplicedBody(ch.index) else buildCleanBody(ch.index)
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, ch, body)
        }
        val responses = buildBookResponses(baseUrl, title, author, chapters)
        val engine = LegadoSourceEngine(mapFetcher(responses))
        val markCache = SourceEngineV8MarkCache { markDir }
        val memStore = InMemoryV9BookMemoryStore()
        val analyzeCount = AtomicInteger(0)
        val analyzer = buildKeywordV9Analyzer(onAnalyze = { analyzeCount.incrementAndGet() })
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { markCache },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        val prepResult = provider.prepareBookContentTierResult(
            bookId = routeId,
            collBookBean = collBook,
            persist = false,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.BACKGROUND,
            maintenanceOnly = true,
            mode = SourceContentTierMode.FULL,
            p1ProbeOnly = true
        )
        assertEquals(SourceContentTierPrepareResult.READY, prepResult)
        val progress = provider.fullCatalogV8ProgressForBook(routeId, collBook)
        assertTrue("P1-only maintenance must complete probe: $progress", progress?.completed == true)
        assertTrue("P1-only probe must detect tail rot: $progress", (progress?.wrong ?: 0) > 0)
        val saved = markCache.summariesForBook(title, author)
            .mapNotNull { markCache.load(it.identity) }
            .first()
        assertEquals(true, saved.probeCompleted)
        assertTrue(
            "P1-only mode must skip full P2 sweep (<160 targets evaluated), got ${saved.targetChapterIndexes.size}",
            saved.targetChapterIndexes.size < 160
        )
    }

    @Test
    fun healthyEarlyStoppedLongBookPersistsFlagAndSkipsPhase2Sweep() = runBlocking {
        val cacheDir = tempFolder.newFolder("healthy_skip_cache")
        val markDir = tempFolder.newFolder("healthy_skip_marks")
        val baseUrl = "https://healthy-skip.example"
        val source = buildBookSource("健康早停源", baseUrl)
        val title = "我在修仙界万古长青"
        val author = "快餐店"
        val chapters = buildSourceChapters(source, baseUrl, title, author, count = 160)
        val book = chapters.first().book
        val routeId = SourceEngineBookRoute.bookId(book)
        val shelfBookId = SourceEngineBookRoute.shelfBookId(book)
        val collBook = CollBookBean().apply {
            set_id(shelfBookId)
            bookIdInBiquge = routeId
            this.title = title
            this.author = author
            chaptersCount = chapters.size
            lastChapter = chapters.last().name
        }
        chapters.forEach { ch ->
            writeNetPageLoaderDiskCache(cacheDir, shelfBookId, ch, buildCleanBody(ch.index))
        }
        val responses = buildBookResponses(baseUrl, title, author, chapters)
        val engine = LegadoSourceEngine(mapFetcher(responses))
        val markCache = SourceEngineV8MarkCache { markDir }
        val memStore = InMemoryV9BookMemoryStore()
        val analyzeCount = AtomicInteger(0)
        val analyzer = buildKeywordV9Analyzer(onAnalyze = { analyzeCount.incrementAndGet() })
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { cacheDir.absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { markCache },
            v9AnalyzerProvider = { block -> block(analyzer) },
            v9BookMemoryStore = memStore,
            v9DecoupledPipelineEnabled = { true }
        )

        // Phase 1 probe runs on a clean 160-chapter book and persists earlyStoppedHealthy=true.
        val phase1Prep = provider.prepareBookContentTierResult(
            bookId = routeId,
            collBookBean = collBook,
            persist = false,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.BACKGROUND,
            maintenanceOnly = true,
            mode = SourceContentTierMode.FULL,
            p1ProbeOnly = true
        )
        assertEquals(SourceContentTierPrepareResult.READY, phase1Prep)
        val progressAfterP1 = provider.fullCatalogV8ProgressForBook(routeId, collBook)
        assertTrue("Expected Phase 1 probe to complete: $progressAfterP1", progressAfterP1?.completed == true)
        assertEquals(0, progressAfterP1?.wrong)
        val savedAfterP1 = markCache.summariesForBook(title, author)
            .mapNotNull { markCache.load(it.identity) }
            .first()
        assertEquals(true, savedAfterP1.probeCompleted)
        assertEquals(true, savedAfterP1.earlyStoppedHealthy)
        assertTrue(
            "Healthy P1 probe should early-stop (<160 chapters), got ${savedAfterP1.targetChapterIndexes.size}",
            savedAfterP1.targetChapterIndexes.size < 160
        )
        val analyzedAfterP1 = analyzeCount.get()

        // Phase 2 (p1ProbeOnly=false) must skip automatic P2 sweep for earlyStoppedHealthy=true.
        val phase2Prep = provider.prepareBookContentTierResult(
            bookId = routeId,
            collBookBean = collBook,
            persist = false,
            triggerV8 = true,
            requestPriority = SourceRequestPriority.BACKGROUND,
            maintenanceOnly = true,
            mode = SourceContentTierMode.FULL,
            p1ProbeOnly = false
        )
        assertEquals(SourceContentTierPrepareResult.READY, phase2Prep)
        val savedAfterP2 = markCache.summariesForBook(title, author)
            .mapNotNull { markCache.load(it.identity) }
            .first()
        assertEquals(true, savedAfterP2.earlyStoppedHealthy)
        assertEquals(savedAfterP1.targetChapterIndexes.size, savedAfterP2.targetChapterIndexes.size)
        assertEquals(
            "Phase 2 must not run additional ONNX calls on an earlyStoppedHealthy=true book",
            analyzedAfterP1,
            analyzeCount.get()
        )
        // Helper must strictly require probeCompleted=true, earlyStoppedHealthy=true, and zero bad marks.
        val skipHelper = SourceEngineReaderContentProvider::class.java
            .getDeclaredMethod("shouldSkipPostP2SweepForHealthyProbe", SourceEngineV8MarkCache.CachedMarks::class.java)
            .apply { isAccessible = true }
        assertTrue(skipHelper.invoke(provider, savedAfterP2) as Boolean)
        assertFalse(skipHelper.invoke(provider, savedAfterP2.copy(earlyStoppedHealthy = null)) as Boolean)
        assertFalse(skipHelper.invoke(provider, savedAfterP2.copy(earlyStoppedHealthy = false)) as Boolean)
        assertFalse(skipHelper.invoke(provider, savedAfterP2.copy(probeCompleted = false)) as Boolean)
        val withBadMark = savedAfterP2.copy(
            marks = savedAfterP2.marks + V8ChapterMarkResult(
                chapterIndex = 99,
                chapterTitle = chapters[99].name,
                state = V8ChapterMarkState.BAD_EXTRACTION,
                confidence = 0.99,
                qualityType = null,
                suggestionState = null,
                action = null,
                reasons = listOf("bad_extraction")
            )
        )
        assertFalse(skipHelper.invoke(provider, withBadMark) as Boolean)
    }
}
