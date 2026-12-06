package com.ldp.reader.source

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.ldp.reader.model.bean.BookChapterBean
import com.ldp.reader.model.bean.CollBookBean
import com.ldp.reader.sourceengine.content.v8.V8BigramProfile
import com.ldp.reader.sourceengine.content.v8.V8BookCastProfile
import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8NarrationStyle
import com.ldp.reader.sourceengine.content.v8.V8SourceChapterValidator
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v8.V8ValidationPlanner
import com.ldp.reader.sourceengine.legado.HttpFetcher
import com.ldp.reader.sourceengine.legado.HttpRequest
import com.ldp.reader.sourceengine.legado.HttpResponse
import com.ldp.reader.sourceengine.legado.LegadoRuleSet
import com.ldp.reader.sourceengine.legado.LegadoSourceEngine
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceChapter
import java.io.File
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V8MultiGenreEmulatorInstrumentedTest {
    private val gson = Gson()

    @After
    fun tearDown() {
        SourceEngineCatalogMarkRegistry.clearForTest()
    }

    @Test
    fun verifiesMultiGenreCorpusOnArm64Onnx() = runBlocking {
        val corpusFile = File("/data/local/tmp/v8_corpus_multigenre.json")
        assumeTrue("missing ${corpusFile.absolutePath}", corpusFile.isFile)
        val books = loadBooks(corpusFile)
        assertTrue("expected >= 10 multi-genre books, got ${books.size}", books.size >= 10)
        runSuite(books, maxSequenceBooks = books.size, suiteLabel = "ARM64_22BOOK")
    }

    @Test
    fun verifies200BookCorpusOnArm64WhenPresent() = runBlocking {
        val corpusFile = File("/data/local/tmp/v8_corpus_200.json")
        assumeTrue("missing ${corpusFile.absolutePath}", corpusFile.isFile)
        val books = loadBooks(corpusFile)
        assertTrue("expected >= 150 books in 200-book corpus, got ${books.size}", books.size >= 150)
        // Pick 1 book per genre + up to 4 extra across the largest genres (~16-18 books) for ONNX validation,
        // while evaluating Cast+Bigram on all 200 books.
        val byGenre = books
            .filter { contiguousWindow(it).size >= 15 }
            .groupBy { it.genre }
            .toSortedMap()
        val picked = LinkedHashSet<CorpusBook>()
        byGenre.values.forEach { list -> list.firstOrNull()?.let(picked::add) }
        byGenre.entries
            .sortedByDescending { it.value.size }
            .asSequence()
            .mapNotNull { (_, list) -> list.firstOrNull { it !in picked } }
            .take(4)
            .forEach(picked::add)
        runSuite(allBooks = books, onxBooks = picked.toList(), suiteLabel = "ARM64_200BOOK")
    }

    private suspend fun runSuite(
        allBooks: List<CorpusBook>,
        maxSequenceBooks: Int = allBooks.size,
        onxBooks: List<CorpusBook> = allBooks.take(maxSequenceBooks),
        suiteLabel: String
    ) {
        val startedAt = System.currentTimeMillis()
        report("$suiteLabel START books=${allBooks.size} genres=${allBooks.map { it.genre }.toSet().size} onnxSampleBooks=${onxBooks.size}")

        // 1. Cast + Bigram + Half-Cosine signal verification across all provided books on ARM64 CPU.
        val castAucMetrics = evaluateSignals(allBooks)
        report(castAucMetrics.summaryLine(suiteLabel))
        assertTrue("CAST_ROC_AUC too low: ${castAucMetrics.castAuc}", castAucMetrics.castAuc >= 0.94)
        assertTrue("BIGRAM_ROC_AUC too low: ${castAucMetrics.bigramAuc}", castAucMetrics.bigramAuc >= 0.95)
        assertTrue("HALF_COS_SPLICE_AUC too low: ${castAucMetrics.halfAuc}", castAucMetrics.halfAuc >= 0.98)

        // 2. Real ARM64 ONNX Sequence & Edge Verification via SourceEngineV8BgeModelProvider.useValidator
        var tp = 0
        var fp = 0
        var fn = 0
        var tn = 0
        var spliceTotal = 0
        var spliceCaught = 0
        var noteTestCount = 0
        var noteFp = 0
        val seqStartedAt = System.currentTimeMillis()

        SourceEngineV8BgeModelProvider.useValidator { validator ->
            onxBooks.forEachIndexed { idx, book ->
                val block = contiguousWindow(book).take(15)
                if (block.size < 15) return@forEachIndexed
                val sameDonor = onxBooks.firstOrNull { it.title != book.title && it.genre == book.genre }
                val crossDonor = onxBooks.firstOrNull { it.title != book.title && it.genre != book.genre }
                    ?: onxBooks.first { it.title != book.title }
                val donor = if (idx % 2 == 1 && sameDonor != null) sameDonor else crossDonor
                val donorTail = contiguousWindow(donor).take(5)
                if (donorTail.size < 5) return@forEachIndexed

                // A. Clean (5..11, i=7 with trailing Author Note Essay) + Bad Tail (12..14)
                val noteAppend = "\n———————\n作者有话要说：\n关于本作人物设定与历史背景考据，" +
                    "当年礼法与官制沿革甚多，下面补充一段千字文献梳理与考辨说明，供读者参考阅读。".repeat(16)
                val cleanWithNoteAndTailChapters = block.mapIndexed { i, ch ->
                    val content = when {
                        i == 7 -> "${ch.text}\n$noteAppend"
                        i in 12..14 -> when {
                            i == 13 && ch.text.length >= 900 -> {
                                val cut = (ch.text.length * 0.50).toInt().coerceAtLeast(240)
                                "${ch.text.take(cut)}\n第388章 异界风暴突袭\n${donorTail[1].text.take(1_100)}"
                            }
                            else -> donorTail[i - 12].text
                        }
                        else -> ch.text
                    }
                    V8ChapterInput(i, ch.title, content)
                }
                val res = validator.validate(
                    V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "arm64-${book.title}-$idx",
                        chapters = cleanWithNoteAndTailChapters,
                        markableChapterIndexes = (5 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                )
                val byIdx = res.marks.associateBy { it.chapterIndex }
                if (byIdx[7]?.state == V8ChapterMarkState.WRONG) {
                    noteFp++
                    report("ARM64_NOTE_WRONG_FP title=${book.title} mark=${byIdx[7]}")
                }
                noteTestCount++
                for (i in 5 until 15) {
                    val expWrong = i in 12..14
                    val mark = byIdx[i]
                    val predWrong = mark?.state == V8ChapterMarkState.WRONG
                    if (expWrong && predWrong) {
                        tp++
                    } else if (!expWrong && predWrong) {
                        fp++
                        report("ARM64_FP title=${book.title} i=$i state=${mark?.state} reasons=${mark?.reasons}")
                    } else if (expWrong && !predWrong) {
                        fn++
                        report("ARM64_FN title=${book.title} i=$i state=${mark?.state} reasons=${mark?.reasons}")
                    } else {
                        tn++
                    }
                }

                // B. 30% / 50% / 65% mid-splice + 480-char duplicate suffix tail check on subset (one per genre)
                val cutFracs = listOf(0.30, 0.50, 0.65)
                val frac = cutFracs[idx % cutFracs.size]
                val midChapters = block.mapIndexed { i, ch ->
                    val content = when {
                        i == 12 && ch.text.length >= 800 -> {
                            val cut = (ch.text.length * frac).toInt().coerceAtLeast(220)
                            "${ch.text.take(cut)}\n${donorTail[0].text.take(1_200)}"
                        }
                        i == 13 && ch.text.length >= 800 && block[2].text.length >= 700 ->
                            ch.text.take(500) + block[2].text.takeLast(650)
                        i == 14 -> block[1].text // exact full dup
                        else -> ch.text
                    }
                    V8ChapterInput(i, ch.title, content)
                }
                val midRes = validator.validate(
                    V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "arm64-mid-${book.title}-$idx",
                        chapters = midChapters,
                        markableChapterIndexes = (11 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                )
                val midMap = midRes.marks.associateBy { it.chapterIndex }
                spliceTotal += 3
                if (midMap[12]?.state == V8ChapterMarkState.WRONG) spliceCaught++
                if (midMap[13]?.state == V8ChapterMarkState.WRONG) spliceCaught++
                if (midMap[14]?.state == V8ChapterMarkState.WRONG) spliceCaught++
            }
        }

        val seqElapsedMs = System.currentTimeMillis() - seqStartedAt
        val prec = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 1.0
        val rec = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 1.0
        val f1 = if (prec + rec > 0) 2.0 * prec * rec / (prec + rec) else 0.0
        val fpr = if (fp + tn > 0) fp.toDouble() / (fp + tn) else 0.0
        val spliceRecall = spliceCaught.toDouble() / spliceTotal.coerceAtLeast(1)
        report(
            String.format(
                Locale.ROOT,
                "%s ARM64_ONNX_SEQ elapsedMs=%d TP=%d FP=%d FN=%d TN=%d P=%.4f R=%.4f F1=%.4f FPR=%.4f midAndDupRecall=%.4f(%d/%d) noteNormal=%d/%d",
                suiteLabel, seqElapsedMs, tp, fp, fn, tn, prec, rec, f1, fpr, spliceRecall, spliceCaught, spliceTotal, noteTestCount - noteFp, noteTestCount
            )
        )
        assertTrue("ARM64 ONNX sequence precision too low: $prec", prec >= 0.93)
        assertTrue("ARM64 ONNX sequence F1 too low: $f1", f1 >= 0.90)
        assertTrue("ARM64 ONNX sequence FPR too high: $fpr", fpr <= 0.03)
        assertTrue("ARM64 ONNX author-note FPs > 0: $noteFp", noteFp == 0)

        // 2C. Isolated glitch non-extrapolation across 1 representative 3rdP/standard book per genre
        val isoStartedAt = System.currentTimeMillis()
        val isoBooks = allBooks
            .groupBy { it.genre }
            .toSortedMap()
            .values
            .mapNotNull { candidates -> pickRepresentative3rdPBook(candidates) }
        var isoBoundaryNullCount = 0
        var isoCleanTailCount = 0
        val isoRegressions = ArrayList<String>()
        SourceEngineV8BgeModelProvider.useValidator { validator ->
            isoBooks.forEachIndexed { gIdx, book ->
                val block = contiguousWindow(book).take(15)
                val refs = block.take(5)
                val nar = V8NarrationStyle.combine(refs.map { it.text })
                val cast = V8BookCastProfile.build(refs.map { it.text }, book.title, refs.map { it.title })
                val crossDonor = onxBooks.firstOrNull { it.title != book.title && it.genre != book.genre && it.chapters.size > 1 }
                    ?: allBooks.first { it.title != book.title && it.chapters.size > 1 }
                val isoChapters = block.mapIndexed { i, ch ->
                    val content = if (i == 8) crossDonor.chapters[1].text else ch.text
                    V8ChapterInput(i, ch.title, content)
                }
                val isoRes = validator.validate(
                    V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "arm64-iso-${book.title}-$gIdx",
                        chapters = isoChapters,
                        markableChapterIndexes = (5 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                )
                val isoByIdx = isoRes.marks.associateBy { it.chapterIndex }
                val boundary = isoRes.firstBadTailOrdinal
                if (boundary == null) isoBoundaryNullCount++
                val wrongAfterGlitch = (9..14).filter { idx -> isoByIdx[idx]?.state == V8ChapterMarkState.WRONG }
                if (wrongAfterGlitch.isEmpty()) isoCleanTailCount++
                val statesSummary = (5..14).joinToString(",") { idx ->
                    "$idx:${isoByIdx[idx]?.state?.name?.take(3) ?: "NIL"}"
                }
                report(
                    String.format(
                        Locale.ROOT,
                        "  ISO_GLITCH genre=%s title=%s 1stP=%.2f reliable=%s donor=%s boundary=%s m8=%s wrongAfter9to14=%s states=[%s]",
                        book.genre, book.title, nar.firstPersonRatio, cast.reliable, crossDonor.title,
                        boundary?.toString() ?: "null", isoByIdx[8]?.state, wrongAfterGlitch, statesSummary
                    )
                )
                if (boundary != null || wrongAfterGlitch.isNotEmpty()) {
                    val detail = wrongAfterGlitch.joinToString("; ") { idx ->
                        "i=$idx(${isoByIdx[idx]?.state},${isoByIdx[idx]?.reasons})"
                    }
                    isoRegressions.add("${book.genre}:${book.title}(boundary=$boundary,$detail)")
                    report("ARM64_ISO_REGRESSION genre=${book.genre} title=${book.title} boundary=$boundary detail=$detail")
                }
            }
        }
        val isoElapsedMs = System.currentTimeMillis() - isoStartedAt
        report(
            String.format(
                Locale.ROOT,
                "%s ARM64_ISO_GLITCH_SUMMARY genres=%d boundaryNull=%d/%d clean9to14=%d/%d regressions=%d elapsedMs=%d",
                suiteLabel, isoBooks.size, isoBoundaryNullCount, isoBooks.size, isoCleanTailCount, isoBooks.size, isoRegressions.size, isoElapsedMs
            )
        )
        assertTrue("Isolated glitch extrapolated into bad tail or 9..14 WRONG: $isoRegressions", isoRegressions.isEmpty())

        // 3. End-to-End SourceEngineReaderContentProvider CATALOG_FULL_SCAN scenarios on real ARM64 ONNX
        val xianxiaBook = allBooks.firstOrNull { it.genre == "xianxia" } ?: allBooks.first()
        val donorCross = allBooks.firstOrNull { it.genre != xianxiaBook.genre } ?: allBooks.last()
        val deepBooks = listOf(xianxiaBook, donorCross)
        for ((scenarioName, totalChapters, badTailLen) in listOf(
            Triple("CLEAN_1000", 1_000, 0),
            Triple("TAIL_50", 1_000, 50),
            Triple("TAIL_200", 1_000, 200),
            Triple("TAIL_400", 1_000, 400),
            Triple("SHORT_12", 12, 3),
            Triple("TINY_5", 5, 0)
        )) {
            verifyProviderScenario(
                scenarioName = "$suiteLabel:$scenarioName",
                cleanBook = deepBooks[0],
                donorBook = deepBooks[1],
                totalChapters = totalChapters,
                badTailLen = badTailLen
            )
        }

        val pssMb = currentPssMb()
        val totalMs = System.currentTimeMillis() - startedAt
        report("$suiteLabel DONE elapsedMs=$totalMs pssMb=${String.format(Locale.ROOT, "%.1f", pssMb)}")
    }

    private suspend fun verifyProviderScenario(
        scenarioName: String,
        cleanBook: CorpusBook,
        donorBook: CorpusBook,
        totalChapters: Int,
        badTailLen: Int
    ) {
        SourceEngineCatalogMarkRegistry.clearForTest()
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val cacheRoot = File(appContext.cacheDir, "v8-qa-${UUID.randomUUID()}")
        val baseUrl = "https://qa-${scenarioName.lowercase(Locale.ROOT).replace(':', '-')}.example"
        val source = testBookSource(scenarioName, baseUrl)
        val cleanPool = contiguousWindow(cleanBook)
        val donorPool = contiguousWindow(donorBook)
        val boundary = if (badTailLen == 0) null else totalChapters - badTailLen
        val titles = (0 until totalChapters).map { idx -> "第${idx + 1}章 正文" }
        val fetchedChapterUrls = Collections.synchronizedSet(HashSet<String>())
        val responses = HashMap<String, String>()
        responses["$baseUrl/books/1/"] = """
            <html><body>
              <div class="status">
                <h1>${cleanBook.title}</h1>
                <p class="author">作者：${cleanBook.author}</p>
                <a class="button read" href="$baseUrl/book/1/">点击阅读</a>
              </div>
            </body></html>
        """.trimIndent()
        responses["$baseUrl/book/1/"] = titledCatalogHtml(baseUrl, titles)
        for (idx in 0 until totalChapters) {
            val isWrong = boundary != null && idx >= boundary
            val srcCh = if (!isWrong) cleanPool[idx % cleanPool.size] else donorPool[(idx - (boundary ?: 0)) % donorPool.size]
            val marker = deepTailUniqueSuffix(idx, if (!isWrong) "clean" else "bad")
            responses["$baseUrl/book/1/${idx + 1}.html"] = "<html><body><div id=\"content\">${srcCh.text}\n$marker</div></body></html>"
        }

        val engine = LegadoSourceEngine(
            MapFetcher(responses) { url ->
                if (url.endsWith(".html")) fetchedChapterUrls.add(url)
            }
        )
        val sourceBook = SourceBook(
            source = source,
            name = cleanBook.title,
            author = cleanBook.author,
            bookUrl = "$baseUrl/books/1/",
            coverUrl = "",
            intro = "",
            kind = "",
            lastChapter = titles.last()
        )
        val routeId = SourceEngineBookRoute.bookId(sourceBook)
        val collBook = CollBookBean().apply {
            set_id("source_engine_shelf_qa_${scenarioName.hashCode()}")
            title = cleanBook.title
            author = cleanBook.author
        }
        val validatorCalls = AtomicInteger(0)
        val provider = SourceEngineReaderContentProvider(
            engine = engine,
            searchEngine = engine,
            detailProbeEngine = engine,
            sourceProvider = { listOf(source) },
            sourceFinder = { source },
            bookCacheFolderPath = { folder -> File(cacheRoot, folder.orEmpty().ifBlank { "default" }).absolutePath },
            wrongChapterAnalysisEnabled = { true },
            v8MarkCacheFactory = { SourceEngineV8MarkCache { File(cacheRoot, "marks") } },
            v8Validator = { req ->
                validatorCalls.incrementAndGet()
                SourceEngineV8BgeModelProvider.useValidator { validator -> validator.validate(req) }
            }
        )

        try {
            val s0 = System.currentTimeMillis()
            provider.prepareBookContentTierResult(
                routeId,
                collBook,
                persist = false,
                triggerV8 = true,
                requestPriority = SourceRequestPriority.BACKGROUND,
                mode = SourceContentTierMode.CATALOG_FULL_SCAN
            )
            val terminal = withTimeout(180_000L) {
                while (true) {
                    provider.fullCatalogV8ProgressForBook(routeId, collBook)?.let { progress ->
                        if (!progress.running) return@withTimeout progress
                    }
                    delay(20L)
                }
                error("unreachable")
            }
            val elapsedMs = System.currentTimeMillis() - s0
            assertEquals("$scenarioName must complete", SourceEngineV8ScanPhase.COMPLETED, terminal.phase)
            assertEquals("$scenarioName processed count mismatch", totalChapters, terminal.processed)

            val displayChapters = titles.mapIndexed { idx, t ->
                BookChapterBean().apply {
                    link = SourceEngineBookRoute.chapterId(SourceChapter(source, sourceBook, idx, t, "$baseUrl/book/1/${idx + 1}.html"))
                    title = t
                }
            }
            SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(displayChapters)

            var tp = 0
            var fp = 0
            var fn = 0
            for (idx in 0 until totalChapters) {
                val exp = boundary != null && idx >= boundary
                val pred = displayChapters[idx].sourceIntegrityState == V8ChapterMarkState.WRONG.name
                if (exp && pred) tp++
                else if (!exp && pred) fp++
                else if (exp && !pred) fn++
            }
            val f1 = if (tp == 0 && fp == 0 && fn == 0) 1.0 else (2.0 * tp) / (2.0 * tp + fp + fn).coerceAtLeast(1.0)
            val fetchedCount = fetchedChapterUrls.size
            report(
                String.format(
                    Locale.ROOT,
                    "  PROVIDER %s N=%d bad=%d fetchedHtml=%d calls=%d ms=%d wrong=%d tp=%d fp=%d fn=%d F1=%.4f",
                    scenarioName, totalChapters, badTailLen, fetchedCount, validatorCalls.get(), elapsedMs, terminal.wrong, tp, fp, fn, f1
                )
            )
            assertEquals("$scenarioName false positives", 0, fp)
            if (totalChapters == 5) {
                assertEquals("tiny 5-ch book should invoke 0 validations", 0, validatorCalls.get())
            } else if (badTailLen == 0) {
                assertTrue("clean 1000-ch should fetch <= 30 htmls (early stop), got $fetchedCount", fetchedCount <= 30)
            } else {
                assertTrue("$scenarioName F1 too low: $f1", f1 >= 0.92)
                if (totalChapters >= 1000) {
                    assertTrue("$scenarioName fetchedHtml=$fetchedCount exceeded O(logN) budget", fetchedCount <= 100)
                }
            }

            // Cache-hit check (tiny catalogs < MIN_USABLE_CONTEXT_CHAPTERS skip V8 without writing marks, so re-check completes with 0 calls)
            val prevCalls = validatorCalls.get()
            val prevFetched = fetchedChapterUrls.size
            provider.prepareBookContentTierResult(
                routeId,
                collBook,
                persist = false,
                triggerV8 = true,
                requestPriority = SourceRequestPriority.BACKGROUND,
                mode = SourceContentTierMode.CATALOG_FULL_SCAN
            )
            if (totalChapters >= V8ValidationPlanner.MIN_USABLE_CONTEXT_CHAPTERS) {
                delay(80L)
                val cached = provider.fullCatalogV8ProgressForBook(routeId, collBook)
                assertTrue("$scenarioName cacheHit expected true (actual=$cached)", cached?.cacheHit == true)
            } else {
                val rechecked = withTimeout(5_000L) {
                    while (true) {
                        provider.fullCatalogV8ProgressForBook(routeId, collBook)?.let { progress ->
                            if (!progress.running) return@withTimeout progress
                        }
                        delay(20L)
                    }
                    error("unreachable")
                }
                assertEquals("$scenarioName tiny catalog re-check phase", SourceEngineV8ScanPhase.COMPLETED, rechecked.phase)
                assertEquals("$scenarioName tiny catalog re-check processed", totalChapters, rechecked.processed)
                assertEquals("$scenarioName tiny catalog re-check should fetch 0 htmls", prevFetched, fetchedChapterUrls.size)
            }
            assertEquals("$scenarioName cache hit should make 0 validator calls", prevCalls, validatorCalls.get())
        } finally {
            provider.cancelV8ValidationForBook(routeId, collBook, "qa-done")
            cacheRoot.deleteRecursively()
        }
    }

    private fun evaluateSignals(books: List<CorpusBook>): SignalMetrics {
        val rng = Random(42)
        val castByBook = books.associate { book ->
            val refs = contiguousWindow(book).take(5)
            val cast = V8BookCastProfile.build(refs.map { it.text }, book.title, refs.map { it.title })
            val bg = V8BigramProfile.build(refs.map { it.text })
            val nar = V8NarrationStyle.combine(refs.map { it.text })
            book.title to Triple(cast, bg, nar.firstPersonRatio)
        }
        val castPos = ArrayList<Double>()
        val castNeg = ArrayList<Double>()
        val bgPos = ArrayList<Double>()
        val bgNeg = ArrayList<Double>()
        val halfPos = ArrayList<Double>()
        val halfNeg = ArrayList<Double>()
        val negPerBook = if (books.size > 30) 10 else books.size

        for (book in books) {
            val (cast, bg, _) = castByBook.getValue(book.title)
            val block = contiguousWindow(book)
            val rest = block.drop(5)
            for (ch in rest) {
                castPos.add(cast.match(ch.text).ownScore)
                bgPos.add(bg.relativeRatio(ch.text))
                if (ch.text.length >= 1200) {
                    val mid = ch.text.length / 2
                    halfPos.add(localBigramCosine(ch.text.substring(0, mid), ch.text.substring(mid)))
                }
            }
            for (other in books.filter { it.title != book.title }.shuffled(rng).take(negPerBook)) {
                for (och in other.chapters.shuffled(rng).take(4)) {
                    castNeg.add(cast.match(och.text).ownScore)
                    bgNeg.add(bg.relativeRatio(och.text))
                    if (rest.isNotEmpty() && rest.first().text.length >= 800 && och.text.length >= 800) {
                        halfNeg.add(localBigramCosine(rest[rng.nextInt(rest.size)].text.take(900), och.text.take(900)))
                    }
                }
            }
        }
        return SignalMetrics(
            castAuc = rocAuc(castPos, castNeg),
            bigramAuc = rocAuc(bgPos, bgNeg),
            halfAuc = rocAuc(halfPos, halfNeg),
            ownZeroPosPct = 100.0 * castPos.count { it > 0.0 } / castPos.size.coerceAtLeast(1),
            negZeroPct = 100.0 * castNeg.count { it == 0.0 } / castNeg.size.coerceAtLeast(1)
        )
    }

    private fun localBigramCosine(left: String, right: String): Double {
        fun counts(text: String): Map<Int, Int> {
            val map = HashMap<Int, Int>(minOf(text.length, 1024))
            var prev = '\u0000'
            var hasPrev = false
            for (ch in text) {
                if (ch in '\u4e00'..'\u9fff') {
                    if (hasPrev) {
                        val key = (prev.code shl 16) or ch.code
                        map[key] = (map[key] ?: 0) + 1
                    }
                    prev = ch
                    hasPrev = true
                } else {
                    hasPrev = false
                }
            }
            return map
        }
        val a = counts(left)
        val b = counts(right)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var aSq = 0.0
        a.values.forEach { aSq += it.toDouble() * it.toDouble() }
        var bSq = 0.0
        b.values.forEach { bSq += it.toDouble() * it.toDouble() }
        var dot = 0.0
        for ((k, v) in a) dot += v.toDouble() * (b[k] ?: 0).toDouble()
        return if (aSq > 0.0 && bSq > 0.0) (dot / kotlin.math.sqrt(aSq * bSq)).coerceIn(0.0, 1.0) else 0.0
    }

    private fun rocAuc(pos: List<Double>, neg: List<Double>): Double {
        if (pos.isEmpty() || neg.isEmpty()) return 1.0
        var wins = 0.0
        for (p in pos) {
            for (n in neg) {
                wins += when {
                    p > n -> 1.0
                    p == n -> 0.5
                    else -> 0.0
                }
            }
        }
        return wins / (pos.size.toDouble() * neg.size.toDouble())
    }

    private fun deepTailUniqueSuffix(seed: Int, tag: String): String {
        val hex = "甲乙丙丁戊己庚辛壬癸子丑寅卯辰巳午未申酉戌亥"
        val marker = buildString {
            var v = seed + 31L
            repeat(8) {
                append(hex[Math.floorMod(v, hex.length.toLong()).toInt()])
                v = (v * 7L + 13L) % 100_003L
            }
        }
        return "（第${seed + 1}章${tag}卷末记号：${marker}）"
    }

    private fun pickRepresentative3rdPBook(candidates: List<CorpusBook>): CorpusBook? {
        return candidates
            .filter { contiguousWindow(it).size >= 15 }
            .minWithOrNull(
                compareBy<CorpusBook>(
                    { book ->
                        val refs = contiguousWindow(book).take(5)
                        val nar = V8NarrationStyle.combine(refs.map { it.text })
                        if (nar.firstPersonRatio < 0.25) 0 else 1
                    },
                    { book ->
                        val refs = contiguousWindow(book).take(5)
                        val cast = V8BookCastProfile.build(refs.map { it.text }, book.title, refs.map { it.title })
                        when {
                            cast.reliable && cast.referenceHitRatio >= 0.99 -> 0
                            cast.reliable -> 1
                            else -> 2
                        }
                    },
                    { book ->
                        val refs = contiguousWindow(book).take(5)
                        V8NarrationStyle.combine(refs.map { it.text }).firstPersonRatio
                    }
                )
            )
    }

    private fun contiguousWindow(book: CorpusBook): List<CorpusChapter> {
        val run = ArrayList<CorpusChapter>()
        var best = emptyList<CorpusChapter>()
        for (c in book.chapters) {
            if (run.isEmpty() || c.index - run.last().index <= 2) {
                run.add(c)
                if (run.size > best.size) best = run.toList()
            } else {
                run.clear()
                run.add(c)
            }
        }
        return best
    }

    private fun loadBooks(file: File): List<CorpusBook> {
        return gson.fromJson(file.readText(Charsets.UTF_8), CorpusData::class.java).books.filter { it.chapters.size >= 14 }
    }

    private fun currentPssMb(): Double {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        return info.totalPss / 1024.0
    }

    private fun report(line: String) {
        Log.i("V8Arm64QA", line)
        val b = Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$line") }
        InstrumentationRegistry.getInstrumentation().sendStatus(Activity.RESULT_OK, b)
    }

    private fun testBookSource(sourceName: String, baseUrl: String): BookSource {
        return BookSource(
            sourceName = sourceName,
            sourceUrl = baseUrl,
            sourceGroup = null,
            sourceComment = null,
            enabled = true,
            headers = emptyMap(),
            searchUrl = "$baseUrl/modules/article/search.php",
            ruleSearch = LegadoRuleSet("ruleSearch", mapOf("name" to "td.0@a@text", "bookUrl" to "td.0@a@href", "bookList" to "tbody tr!0", "author" to "td.2@text", "lastChapter" to "td.1@a@text")),
            ruleBookInfo = LegadoRuleSet("ruleBookInfo", mapOf("name" to "class.status@tag.h1@text", "author" to "class.status@tag.p.1@text", "tocUrl" to "text.点击阅读@href")),
            ruleToc = LegadoRuleSet("ruleToc", mapOf("chapterList" to "class.mulu_list@tag.a", "chapterName" to "text", "chapterUrl" to "href")),
            ruleContent = LegadoRuleSet("ruleContent", mapOf("content" to "#content@text||body@text")),
            diagnostics = emptyList()
        )
    }

    private fun titledCatalogHtml(baseUrl: String, titles: List<String>): String {
        val chapters = titles.mapIndexed { index, t ->
            """<li><a href="$baseUrl/book/1/${index + 1}.html">$t</a></li>"""
        }.joinToString("\n")
        return """<html><body><ul class="mulu_list">$chapters</ul></body></html>"""
    }

    private class MapFetcher(
        private val responses: Map<String, String>,
        private val onFetch: (String) -> Unit
    ) : HttpFetcher {
        override fun fetch(request: HttpRequest): HttpResponse {
            onFetch(request.url)
            val body = responses[request.url] ?: error("Missing fixture for ${request.url}")
            return HttpResponse(request.url, body)
        }
    }

    private data class SignalMetrics(
        val castAuc: Double,
        val bigramAuc: Double,
        val halfAuc: Double,
        val ownZeroPosPct: Double,
        val negZeroPct: Double
    ) {
        fun summaryLine(label: String): String = String.format(
            Locale.ROOT,
            "%s SIGNALS CAST_ROC_AUC=%.4f ownZeroPos=%.1f%% negZero=%.1f%% BIGRAM_ROC_AUC=%.4f HALF_COS_SPLICE_AUC=%.4f",
            label, castAuc, ownZeroPosPct, negZeroPct, bigramAuc, halfAuc
        )
    }

    private data class CorpusData(val books: List<CorpusBook> = emptyList())
    private data class CorpusBook(
        val title: String = "",
        val author: String = "",
        val genre: String = "",
        val source: String = "",
        val totalToc: Int = 0,
        val chapters: List<CorpusChapter> = emptyList()
    )
    private data class CorpusChapter(
        val index: Int = 0,
        val title: String = "",
        val text: String = ""
    )
}
