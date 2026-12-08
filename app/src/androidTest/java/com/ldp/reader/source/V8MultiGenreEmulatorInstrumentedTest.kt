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
import com.ldp.reader.sourceengine.EngineResult
import com.ldp.reader.sourceengine.content.v8.V8BigramProfile
import com.ldp.reader.sourceengine.content.v8.V8BookCastProfile
import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityGate
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceCandidate
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerdict
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerifier
import com.ldp.reader.sourceengine.content.v8.V8NarrationStyle
import com.ldp.reader.sourceengine.content.v8.V8SalientNgramProfile
import com.ldp.reader.sourceengine.content.v8.V8SourceChapterValidator
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v8.V8ValidationPlanner
import com.ldp.reader.sourceengine.legado.HttpFetcher
import com.ldp.reader.sourceengine.legado.HttpRequest
import com.ldp.reader.sourceengine.legado.HttpResponse
import com.ldp.reader.sourceengine.legado.LegadoRuleSet
import com.ldp.reader.sourceengine.legado.LegadoSourceEngine
import com.ldp.reader.sourceengine.legado.LegadoSourceImporter
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.BookSourceType
import com.ldp.reader.sourceengine.model.SourceBook
import com.ldp.reader.sourceengine.model.SourceBookDetail
import com.ldp.reader.sourceengine.model.SourceChapter
import java.io.File
import java.net.Proxy
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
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

    @Test
    fun verifiesHoldout100CorpusOnArm64WhenPresent() = runBlocking {
        val corpusFile = findCorpusFile(
            "/data/local/tmp/v8_corpus_holdout_100.json",
            "/data/local/tmp/corpus_holdout_100.json",
            "/sdcard/v8_corpus_holdout_100.json"
        )
        assumeTrue("missing Holdout-100 corpus on device (/data/local/tmp/v8_corpus_holdout_100.json)", corpusFile != null)
        val books = loadBooks(corpusFile!!)
        assertTrue("expected >= 50 books in Holdout-100 corpus, got ${books.size}", books.size >= 50)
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
        runSuite(
            allBooks = books,
            onxBooks = picked.toList(),
            suiteLabel = "ARM64_HOLDOUT100",
            minPrecision = 0.85,
            minF1 = 0.80,
            maxFpr = 0.05,
            maxNoteFp = 0
        )
    }

    @Test
    fun verifiesWideSpan40AndCrossSourceOnArm64WhenPresent() = runBlocking {
        val corpusFile = findCorpusFile(
            "/data/local/tmp/v8_corpus_widespan_40.json",
            "/data/local/tmp/corpus_widespan_40.json",
            "/sdcard/v8_corpus_widespan_40.json"
        )
        assumeTrue("missing WideSpan-40 corpus on device (/data/local/tmp/v8_corpus_widespan_40.json)", corpusFile != null)
        val startedAt = System.currentTimeMillis()
        val books = loadWideSpanBooks(corpusFile!!)
        assertTrue("expected >= 4 wide-span books, got ${books.size}", books.size >= 4)

        val qualityGate = V8ChapterQualityGate()
        var totalFront = 0
        var excludedFront = 0
        var totalAnchors = 0
        var cleanAnchorTotal = 0
        val cleanAnchorsByBook = LinkedHashMap<WideSpanBook, List<CorpusChapter>>()

        for (b in books) {
            for (ch in b.rawFront) {
                totalFront += 1
                if (!qualityGate.inspect(V8ChapterInput(ch.index, ch.title, ch.text)).usableForStory) {
                    excludedFront += 1
                }
            }
            totalAnchors += b.anchors.size
            val cleanAnchors = b.anchors.filter { ch ->
                qualityGate.inspect(V8ChapterInput(ch.index, ch.title, ch.text)).usableForStory
            }
            cleanAnchorTotal += cleanAnchors.size
            cleanAnchorsByBook[b] = if (cleanAnchors.size >= 2) cleanAnchors else b.anchors
        }
        report(
            "ARM64_WIDESPAN START books=${books.size} tough=${books.count { it.isToughClassic }} " +
                "altBooks=${books.count { !it.altSourceName.isNullOrBlank() && it.altChapters.isNotEmpty() }} " +
                "frontExcluded=$excludedFront/$totalFront cleanAnchors=$cleanAnchorTotal/$totalAnchors"
        )
        assertTrue("expected non-story front filtering when rawFront present", totalFront == 0 || excludedFront >= 1)

        val rng = Random(42)
        val crossGenrePool = books.associateWith { b -> books.filter { o -> o.title != b.title && o.genre != b.genre } }
        var seqTp = 0
        var seqFp = 0
        var seqFn = 0
        var seqTn = 0
        var pairedClean = 0
        var cleanConfGen = 0
        var cleanConfWrong = 0
        var pairedWrong = 0
        var wrongConfWrong = 0
        var wrongConfGen = 0
        var pairedSplice = 0
        var spliceConfWrong = 0
        var spliceConfGen = 0
        var hybridTp = 0
        var hybridFp = 0
        var hybridFn = 0
        var hybridTn = 0
        var fpRescued = 0
        var fnRescued = 0
        var nonStorySkipped = 0

        val seqStartedAt = System.currentTimeMillis()
        SourceEngineV8BgeModelProvider.useValidator { validator ->
            books.forEachIndexed { bIdx, b ->
                val anchors = cleanAnchorsByBook.getValue(b).take(12)
                val anchorInputs = anchors.map { V8ChapterInput(it.index, it.title, it.text) }
                val tailSlice = b.tail.takeLast(minOf(8, b.tail.size))
                val tailIndexSet = tailSlice.map { it.index }.toSet()

                // Normalize contiguous local indexes if tail overlaps anchor indexes
                val anchorIdxMax = anchors.maxOfOrNull { it.index } ?: 0
                val tailMin = tailSlice.minOfOrNull { it.index } ?: (anchorIdxMax + 1)
                val offsetShift = if (tailMin <= anchorIdxMax) (anchorIdxMax + 100) else 0
                val cleanTailInputs = tailSlice.mapIndexed { idx, t ->
                    val mappedIdx = if (offsetShift > 0) offsetShift + idx else t.index
                    V8ChapterInput(mappedIdx, t.title, t.text)
                }
                val cleanMarkable = cleanTailInputs.map { it.index }.toSet()
                val contextIdx = anchorInputs.map { it.index }.toSet()

                val cleanRes = validator.validate(
                    V8SourceRunRequest(
                        title = b.title,
                        author = b.author,
                        sourceKey = "arm64-ws-clean-$bIdx",
                        chapters = anchorInputs + cleanTailInputs,
                        markableChapterIndexes = cleanMarkable,
                        contextChapterIndexes = contextIdx
                    )
                )
                val cleanByIdx = cleanRes.marks.associateBy { it.chapterIndex }
                cleanTailInputs.forEach { ch ->
                    when (cleanByIdx[ch.index]?.state) {
                        V8ChapterMarkState.WRONG -> {
                            seqFp++
                            report("ARM64_WS_CLEAN_FP book=${b.title} ch=${ch.title} reasons=${cleanByIdx[ch.index]?.reasons}")
                        }
                        V8ChapterMarkState.NON_STORY -> nonStorySkipped++
                        else -> seqTn++
                    }
                }

                // Corrupted tail (last min(4, size/2) chapters: donor + 1 mid-chapter splice)
                val donorPool = crossGenrePool.getValue(b).ifEmpty { books.filter { it.title != b.title } }
                val badCount = minOf(4, maxOf(2, tailSlice.size / 2))
                val badStart = (tailSlice.size - badCount).coerceAtLeast(0)
                val spliceTargetOffset = badStart + (badCount / 2)
                val badTextByOrigIdx = HashMap<Int, Pair<String, Int?>>()
                val badTailInputs = tailSlice.mapIndexed { idx, t ->
                    val mappedIdx = if (offsetShift > 0) offsetShift + idx else t.index
                    if (idx >= badStart && donorPool.isNotEmpty()) {
                        val donorBook = donorPool[(bIdx + idx) % donorPool.size]
                        val donorCh = (donorBook.tail + donorBook.anchors)
                            .filter { it.text.length >= 600 }
                            .ifEmpty { donorBook.tail }
                            .let { list -> list[rng.nextInt(list.size)] }
                        if (idx == spliceTargetOffset && t.text.length >= 700) {
                            val cut = (t.text.length * 0.50).toInt().coerceIn(220, t.text.length - 120)
                            val spliced = "${t.text.take(cut)}\n${donorCh.text.take(1_100)}"
                            badTextByOrigIdx[t.index] = spliced to cut
                            V8ChapterInput(mappedIdx, t.title, spliced)
                        } else {
                            badTextByOrigIdx[t.index] = donorCh.text to null
                            V8ChapterInput(mappedIdx, t.title, donorCh.text)
                        }
                    } else {
                        V8ChapterInput(mappedIdx, t.title, t.text)
                    }
                }
                val badRes = validator.validate(
                    V8SourceRunRequest(
                        title = b.title,
                        author = b.author,
                        sourceKey = "arm64-ws-bad-$bIdx",
                        chapters = anchorInputs + badTailInputs,
                        markableChapterIndexes = cleanMarkable,
                        contextChapterIndexes = contextIdx
                    )
                )
                val badByIdx = badRes.marks.associateBy { it.chapterIndex }
                badTailInputs.forEachIndexed { idx, ch ->
                    val expWrong = idx >= badStart
                    val state = badByIdx[ch.index]?.state
                    if (!expWrong && state == V8ChapterMarkState.NON_STORY) {
                        nonStorySkipped++
                    } else {
                        val predWrong = state == V8ChapterMarkState.WRONG
                        if (expWrong && predWrong) seqTp++
                        else if (!expWrong && predWrong) seqFp++
                        else if (expWrong && !predWrong) seqFn++
                        else seqTn++
                    }
                }

                // Cross-source consensus verification for paired chapters
                if (!b.altSourceName.isNullOrBlank() && b.altChapters.isNotEmpty() && !b.sourceUrl.isBlank()) {
                    val altByIndex = b.altChapters.associateBy { it.index }
                    val cleanBodies = anchors.map {
                        it.text.trim().take(2_500)
                    }.filter { it.length >= 200 }
                    val bookCast = V8BookCastProfile.build(
                        referenceTexts = anchors.map { it.text },
                        bookTitle = b.title,
                        referenceTitles = anchors.map { it.title }
                    ).takeIf { it.reliable }
                    val bookSalient = if (cleanBodies.size >= 2) {
                        V8SalientNgramProfile.build(cleanBodies).takeIf { it.reliable }
                    } else {
                        null
                    }
                    val primaryHost = V8CrossSourceVerifier.normalizeHost(b.sourceUrl)
                    val altHost = V8CrossSourceVerifier.normalizeHost(b.altSourceUrl.orEmpty())
                    if (primaryHost.isNotBlank() && altHost.isNotBlank() && primaryHost != altHost) {
                        tailSlice.forEachIndexed { idx, t ->
                            if (t.index !in tailIndexSet) return@forEachIndexed
                            val alt = altByIndex[t.index] ?: return@forEachIndexed
                            val mappedIdx = if (offsetShift > 0) offsetShift + idx else t.index

                            // Clean cross-source verification
                            val cleanSingleMark = cleanByIdx[mappedIdx]
                            val cleanSingleWrong = cleanSingleMark?.state == V8ChapterMarkState.WRONG
                            val csClean = V8CrossSourceVerifier.verify(
                                primaryHost = primaryHost,
                                primaryTitle = t.title,
                                primaryContent = t.text,
                                alternateCandidates = listOf(V8CrossSourceCandidate(altHost, alt.title, alt.text)),
                                bookCastProfile = bookCast,
                                bookSalientProfile = bookSalient,
                                suspectSpliceOffset = null
                            )
                            pairedClean++
                            if (csClean.verdict == V8CrossSourceVerdict.CONFIRMED_GENUINE) {
                                cleanConfGen++
                                if (cleanSingleWrong) fpRescued++
                            } else if (csClean.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG) {
                                cleanConfWrong++
                            }
                            val hybridCleanWrong = when (csClean.verdict) {
                                V8CrossSourceVerdict.CONFIRMED_GENUINE -> false
                                V8CrossSourceVerdict.CONFIRMED_WRONG -> true
                                V8CrossSourceVerdict.UNDECIDED -> cleanSingleWrong
                            }
                            if (hybridCleanWrong) hybridFp++ else hybridTn++

                            // Whole-wrong & 50%-splice cross-source verification across all paired tail chapters (deterministic, never touching rng)
                            if (donorPool.isNotEmpty()) {
                                val csDonorBook = donorPool[(bIdx + idx) % donorPool.size]
                                val csDonorCandidates = (csDonorBook.tail + csDonorBook.anchors)
                                    .filter { it.text.length >= 600 }
                                    .ifEmpty { csDonorBook.tail }
                                val csDonorCh = csDonorCandidates[(bIdx * 13 + idx * 7) % csDonorCandidates.size]

                                fun resolveSingleSourceWrong(tag: String, candidateText: String): Boolean {
                                    if (badTextByOrigIdx[t.index]?.first == candidateText) {
                                        return badByIdx[mappedIdx]?.state == V8ChapterMarkState.WRONG
                                    }
                                    val singleRes = validator.validate(
                                        V8SourceRunRequest(
                                            title = b.title,
                                            author = b.author,
                                            sourceKey = "arm64-ws-cs-$tag-$bIdx-$idx",
                                            chapters = anchorInputs + listOf(V8ChapterInput(mappedIdx, t.title, candidateText)),
                                            markableChapterIndexes = setOf(mappedIdx),
                                            contextChapterIndexes = contextIdx
                                        )
                                    )
                                    return singleRes.marks.firstOrNull { it.chapterIndex == mappedIdx }?.state ==
                                        V8ChapterMarkState.WRONG
                                }

                                val csBadWhole = V8CrossSourceVerifier.verify(
                                    primaryHost = primaryHost,
                                    primaryTitle = t.title,
                                    primaryContent = csDonorCh.text,
                                    alternateCandidates = listOf(V8CrossSourceCandidate(altHost, alt.title, alt.text)),
                                    bookCastProfile = bookCast,
                                    bookSalientProfile = bookSalient,
                                    suspectSpliceOffset = null
                                )
                                pairedWrong++
                                if (csBadWhole.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG) {
                                    wrongConfWrong++
                                    if (badTextByOrigIdx[t.index]?.first == csDonorCh.text &&
                                        badByIdx[mappedIdx]?.state != V8ChapterMarkState.WRONG
                                    ) {
                                        fnRescued++
                                    }
                                } else if (csBadWhole.verdict == V8CrossSourceVerdict.CONFIRMED_GENUINE) {
                                    wrongConfGen++
                                }
                                val hybridWholeWrong = when (csBadWhole.verdict) {
                                    V8CrossSourceVerdict.CONFIRMED_GENUINE -> false
                                    V8CrossSourceVerdict.CONFIRMED_WRONG -> true
                                    V8CrossSourceVerdict.UNDECIDED -> resolveSingleSourceWrong("whole", csDonorCh.text)
                                }
                                if (hybridWholeWrong) hybridTp++ else hybridFn++

                                if (t.text.length >= 700) {
                                    val cut = (t.text.length * 0.50).toInt().coerceIn(220, t.text.length - 120)
                                    val spliced = "${t.text.take(cut)}\n${csDonorCh.text.take(1_100)}"
                                    val csBadSplice = V8CrossSourceVerifier.verify(
                                        primaryHost = primaryHost,
                                        primaryTitle = t.title,
                                        primaryContent = spliced,
                                        alternateCandidates = listOf(V8CrossSourceCandidate(altHost, alt.title, alt.text)),
                                        bookCastProfile = bookCast,
                                        bookSalientProfile = bookSalient,
                                        suspectSpliceOffset = cut
                                    )
                                    pairedSplice++
                                    if (csBadSplice.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG) {
                                        spliceConfWrong++
                                        if (badTextByOrigIdx[t.index]?.first == spliced &&
                                            badByIdx[mappedIdx]?.state != V8ChapterMarkState.WRONG
                                        ) {
                                            fnRescued++
                                        }
                                    } else if (csBadSplice.verdict == V8CrossSourceVerdict.CONFIRMED_GENUINE) {
                                        spliceConfGen++
                                    }
                                    val hybridSpliceWrong = when (csBadSplice.verdict) {
                                        V8CrossSourceVerdict.CONFIRMED_GENUINE -> false
                                        V8CrossSourceVerdict.CONFIRMED_WRONG -> true
                                        V8CrossSourceVerdict.UNDECIDED -> resolveSingleSourceWrong("splice", spliced)
                                    }
                                    if (hybridSpliceWrong) hybridTp++ else hybridFn++
                                }
                            }
                        }
                    }
                }
            }
        }
        val seqElapsedMs = System.currentTimeMillis() - seqStartedAt
        val seqPrec = if (seqTp + seqFp > 0) seqTp.toDouble() / (seqTp + seqFp) else 1.0
        val seqRec = if (seqTp + seqFn > 0) seqTp.toDouble() / (seqTp + seqFn) else 1.0
        val seqF1 = if (seqPrec + seqRec > 0) 2.0 * seqPrec * seqRec / (seqPrec + seqRec) else 0.0
        val seqFpr = if (seqFp + seqTn > 0) seqFp.toDouble() / (seqFp + seqTn) else 0.0
        report(
            String.format(
                Locale.ROOT,
                "ARM64_WIDESPAN_SEQ elapsedMs=%d books=%d TP=%d FP=%d FN=%d TN=%d nonStorySkipped=%d P=%.4f R=%.4f F1=%.4f FPR=%.4f",
                seqElapsedMs, books.size, seqTp, seqFp, seqFn, seqTn, nonStorySkipped, seqPrec, seqRec, seqF1, seqFpr
            )
        )

        val hp = if (hybridTp + hybridFp > 0) hybridTp.toDouble() / (hybridTp + hybridFp) else 1.0
        val hr = if (hybridTp + hybridFn > 0) hybridTp.toDouble() / (hybridTp + hybridFn) else 1.0
        val hf1 = if (hp + hr > 0) 2.0 * hp * hr / (hp + hr) else 0.0
        val hfpr = if (hybridFp + hybridTn > 0) hybridFp.toDouble() / (hybridFp + hybridTn) else 0.0
        report(
            String.format(
                Locale.ROOT,
                "ARM64_WIDESPAN_CS pairedClean=%d(gen=%d,wrong=%d) pairedWrong=%d(wrong=%d,gen=%d) pairedSplice=%d(wrong=%d,gen=%d) fpRescued=%d fnRescued=%d HYBRID P=%.4f R=%.4f F1=%.4f FPR=%.4f",
                pairedClean, cleanConfGen, cleanConfWrong,
                pairedWrong, wrongConfWrong, wrongConfGen,
                pairedSplice, spliceConfWrong, spliceConfGen,
                fpRescued, fnRescued, hp, hr, hf1, hfpr
            )
        )
        assertTrue("ARM64 WideSpan sequence precision too low: $seqPrec", seqPrec >= 0.72)
        assertTrue("ARM64 WideSpan sequence F1 too low: $seqF1", seqF1 >= 0.78)
        assertTrue("ARM64 WideSpan sequence FPR too high: $seqFpr", seqFpr <= 0.10)
        if (pairedClean + pairedWrong + pairedSplice > 0) {
            assertTrue("ARM64 WideSpan pairedWrong coverage too small: $pairedWrong", pairedWrong >= 50)
            assertTrue("ARM64 WideSpan hybrid precision too low: $hp", hp >= 0.90)
            assertTrue("ARM64 WideSpan hybrid F1 too low: $hf1", hf1 >= 0.88)
            assertTrue("ARM64 WideSpan hybrid FPR too high: $hfpr", hfpr <= 0.10)
            assertTrue("ARM64 WideSpan wrong chapter falsely CONFIRMED_GENUINE=$wrongConfGen", wrongConfGen <= 1)
        }

        // End-to-end provider CATALOG_FULL_SCAN on a tough-classic book's wide-span anchors + tail
        val toughBook = books.firstOrNull { it.isToughClassic && cleanAnchorsByBook.getValue(it).size >= 4 } ?: books.first()
        val donorBook = books.firstOrNull { it.title != toughBook.title && it.genre != toughBook.genre } ?: books.last()
        val toughCleanPool = cleanAnchorsByBook.getValue(toughBook) + toughBook.tail
        val toughDonorPool = cleanAnchorsByBook.getValue(donorBook) + donorBook.tail
        for ((scenarioName, totalChapters, badTailLen) in listOf(
            Triple("ARM64_WIDESPAN:TOUGH_CLEAN_1000", 1_000, 0),
            Triple("ARM64_WIDESPAN:TOUGH_TAIL_200", 1_000, 200)
        )) {
            verifyProviderScenarioWithPools(
                scenarioName = scenarioName,
                bookTitle = toughBook.title,
                bookAuthor = toughBook.author,
                cleanPool = toughCleanPool,
                donorPool = toughDonorPool,
                totalChapters = totalChapters,
                badTailLen = badTailLen,
                timeoutMs = 360_000L
            )
        }

        val pssMb = currentPssMb()
        val totalMs = System.currentTimeMillis() - startedAt
        report("ARM64_WIDESPAN DONE elapsedMs=$totalMs pssMb=${String.format(Locale.ROOT, "%.1f", pssMb)}")
    }

    private suspend fun runSuite(
        allBooks: List<CorpusBook>,
        maxSequenceBooks: Int = allBooks.size,
        onxBooks: List<CorpusBook> = allBooks.take(maxSequenceBooks),
        suiteLabel: String,
        minPrecision: Double = 0.93,
        minF1: Double = 0.90,
        maxFpr: Double = 0.03,
        maxNoteFp: Int = 0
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
        assertTrue("ARM64 ONNX sequence precision too low: $prec", prec >= minPrecision)
        assertTrue("ARM64 ONNX sequence F1 too low: $f1", f1 >= minF1)
        assertTrue("ARM64 ONNX sequence FPR too high: $fpr", fpr <= maxFpr)
        assertTrue("ARM64 ONNX author-note FPs > $maxNoteFp: $noteFp", noteFp <= maxNoteFp)

        // 2C. Isolated glitch non-extrapolation across 1 representative 3rdP/standard book per genre
        val isoStartedAt = System.currentTimeMillis()
        val isoBooks = allBooks
            .groupBy { it.genre }
            .toSortedMap()
            .values
            .mapNotNull { candidates -> pickRepresentative3rdPBook(candidates) }
        var isoBoundaryNullCount = 0
        var isoCleanTailCount = 0
        var isoBaselineFpCount = 0
        val isoBaselineFps = ArrayList<String>()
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
                val baseByIdx = if (wrongAfterGlitch.isNotEmpty()) {
                    val baseChapters = block.mapIndexed { i, ch ->
                        V8ChapterInput(i, ch.title, ch.text)
                    }
                    validator.validate(
                        V8SourceRunRequest(
                            title = book.title,
                            author = book.author,
                            sourceKey = "arm64-iso-base-${book.title}-$gIdx",
                            chapters = baseChapters,
                            markableChapterIndexes = (5 until 15).toSet(),
                            contextChapterIndexes = (0 until 5).toSet()
                        )
                    ).marks.associateBy { it.chapterIndex }
                } else {
                    emptyMap()
                }
                val glitchCausedWrong = wrongAfterGlitch.filter { idx ->
                    baseByIdx[idx]?.state != V8ChapterMarkState.WRONG
                }
                val preExistingWrong = wrongAfterGlitch.filter { idx ->
                    baseByIdx[idx]?.state == V8ChapterMarkState.WRONG
                }
                if (preExistingWrong.isNotEmpty()) {
                    isoBaselineFpCount += preExistingWrong.size
                    isoBaselineFps.add("${book.genre}:${book.title}$preExistingWrong")
                    report("ARM64_ISO_BASELINE_FP genre=${book.genre} title=${book.title} preExisting=$preExistingWrong")
                }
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
                if (boundary != null || glitchCausedWrong.isNotEmpty()) {
                    val detail = glitchCausedWrong.joinToString("; ") { idx ->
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
                "%s ARM64_ISO_GLITCH_SUMMARY genres=%d boundaryNull=%d/%d clean9to14=%d/%d preExistingFp=%d regressions=%d elapsedMs=%d",
                suiteLabel, isoBooks.size, isoBoundaryNullCount, isoBooks.size, isoCleanTailCount, isoBooks.size, isoBaselineFpCount, isoRegressions.size, isoElapsedMs
            )
        )
        assertTrue("Isolated glitch extrapolated into bad tail or caused 9..14 WRONG: $isoRegressions", isoRegressions.isEmpty())
        assertTrue("Too many pre-existing clean 9..14 baseline FPs: $isoBaselineFpCount ($isoBaselineFps)", isoBaselineFpCount <= 2)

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
        verifyProviderScenarioWithPools(
            scenarioName = scenarioName,
            bookTitle = cleanBook.title,
            bookAuthor = cleanBook.author,
            cleanPool = contiguousWindow(cleanBook),
            donorPool = contiguousWindow(donorBook),
            totalChapters = totalChapters,
            badTailLen = badTailLen
        )
    }

    private suspend fun verifyProviderScenarioWithPools(
        scenarioName: String,
        bookTitle: String,
        bookAuthor: String,
        cleanPool: List<CorpusChapter>,
        donorPool: List<CorpusChapter>,
        totalChapters: Int,
        badTailLen: Int,
        timeoutMs: Long = 180_000L
    ) {
        SourceEngineCatalogMarkRegistry.clearForTest()
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val cacheRoot = File(appContext.cacheDir, "v8-qa-${UUID.randomUUID()}")
        val baseUrl = "https://qa-${scenarioName.lowercase(Locale.ROOT).replace(':', '-')}.example"
        val source = testBookSource(scenarioName, baseUrl)
        val boundary = if (badTailLen == 0) null else totalChapters - badTailLen
        val titles = (0 until totalChapters).map { idx -> "第${idx + 1}章 正文" }
        val fetchedChapterUrls = Collections.synchronizedSet(HashSet<String>())
        val responses = HashMap<String, String>()
        responses["$baseUrl/books/1/"] = """
            <html><body>
              <div class="status">
                <h1>$bookTitle</h1>
                <p class="author">作者：$bookAuthor</p>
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
            name = bookTitle,
            author = bookAuthor,
            bookUrl = "$baseUrl/books/1/",
            coverUrl = "",
            intro = "",
            kind = "",
            lastChapter = titles.last()
        )
        val routeId = SourceEngineBookRoute.bookId(sourceBook)
        val collBook = CollBookBean().apply {
            set_id("source_engine_shelf_qa_${scenarioName.hashCode()}")
            title = bookTitle
            author = bookAuthor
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
            val terminal = withTimeout(timeoutMs) {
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

    private fun deepTailUniqueSuffix(seed: Int, @Suppress("UNUSED_PARAMETER") tag: String): String {
        val hex = "甲乙丙丁戊己庚辛壬癸子丑寅卯辰巳午未申酉戌亥"
        val marker = buildString {
            var v = seed + 31L
            repeat(8) {
                append(hex[Math.floorMod(v, hex.length.toLong()).toInt()])
                v = (v * 7L + 13L) % 100_003L
            }
        }
        return "（${seed + 1}·${marker}）"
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

    private fun findCorpusFile(vararg paths: String): File? {
        return paths.asSequence().map(::File).firstOrNull { it.isFile }
    }

    private fun loadBooks(file: File): List<CorpusBook> {
        return file.bufferedReader(Charsets.UTF_8).use { reader ->
            gson.fromJson(reader, CorpusData::class.java).books.filter { it.chapters.size >= 14 }
        }
    }

    private fun loadWideSpanBooks(file: File): List<WideSpanBook> {
        return file.bufferedReader(Charsets.UTF_8).use { reader ->
            gson.fromJson(reader, WideSpanCorpusData::class.java).books.filter { it.anchors.size >= 4 && it.tail.isNotEmpty() }
        }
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
    private data class AltCorpusChapter(
        val index: Int = 0,
        val altIndex: Int = 0,
        val title: String = "",
        val text: String = ""
    )
    private data class WideSpanBook(
        val title: String = "",
        val author: String = "",
        val genre: String = "",
        val isToughClassic: Boolean = false,
        val source: String = "",
        val sourceUrl: String = "",
        val totalToc: Int = 0,
        val storyTocSize: Int = 0,
        val rawFront: List<CorpusChapter> = emptyList(),
        val anchors: List<CorpusChapter> = emptyList(),
        val tail: List<CorpusChapter> = emptyList(),
        val altSourceName: String? = null,
        val altSourceUrl: String? = null,
        val altChapters: List<AltCorpusChapter> = emptyList()
    )
    private data class WideSpanCorpusData(val books: List<WideSpanBook> = emptyList())

    private data class LiveBookCandidate(
        val bookName: String = "",
        val author: String = "",
        val genre: String = "",
        val origin: String = ""
    )

    private data class LiveBookAuditRow(
        val bookName: String = "",
        val genre: String = "",
        val author: String = "",
        val sourceName: String = "",
        val sourceHost: String = "",
        val status: String = "",
        val reason: String = "",
        val catalogSize: Int = 0,
        val probedCount: Int = 0,
        val normal: Int = 0,
        val wrong: Int = 0,
        val inconclusive: Int = 0,
        val nonStory: Int = 0,
        val badExtraction: Int = 0,
        val probedWrongCount: Int = 0,
        val extrapolatedWrongCount: Int = 0,
        val registryMatched: Int = 0,
        val terminalWrong: Int = 0,
        val crossSourceRescued: Int = 0,
        val duplicateChapterFetches: Int = 0,
        val duplicateUrls: List<String> = emptyList(),
        val sharedProbeCacheHits: Long = 0L,
        val sharedProbeCoalescedHits: Long = 0L,
        val maxRunningPercent: Int = 0,
        val terminalPercent: Int = 0,
        val monotonicProgress: Boolean = true,
        val refMedianLen: Int = 0,
        val searchMs: Long = 0L,
        val tocMs: Long = 0L,
        val durationMs: Long = 0L,
        val pssMb: Double = 0.0
    )

    private data class LiveBookSnippetRow(
        val bookName: String = "",
        val sourceName: String = "",
        val sourceHost: String = "",
        val catalogSize: Int = 0,
        val chapterIndex: Int = 0,
        val chapterTitle: String = "",
        val state: String = "",
        val sampleKind: String = "",
        val rawLen: Int = 0,
        val refMedianLen: Int = 0,
        val lineCount: Int = 0,
        val reasons: String = "",
        val head250: String = "",
        val tail500: String = ""
    )

    private class LiveCountingHttpFetcher(
        private val delegate: HttpFetcher
    ) : HttpFetcher {
        val trackingEnabled = AtomicBoolean(false)
        @Volatile
        var trackedUrls: Set<String> = emptySet()
        val fetchCounts = ConcurrentHashMap<String, AtomicInteger>()
        val cachedResponses = ConcurrentHashMap<String, HttpResponse>()

        fun beginBook(chapterUrls: Set<String>) {
            fetchCounts.clear()
            cachedResponses.clear()
            trackedUrls = chapterUrls
            trackingEnabled.set(true)
        }

        fun endBook() {
            trackingEnabled.set(false)
            trackedUrls = emptySet()
        }

        fun clearBookCache() {
            fetchCounts.clear()
            cachedResponses.clear()
        }

        override fun fetch(request: HttpRequest): HttpResponse {
            val response = delegate.fetch(request)
            if (trackingEnabled.get()) {
                cachedResponses[request.url] = response
                cachedResponses[response.finalUrl] = response
                if (request.url in trackedUrls) {
                    fetchCounts.computeIfAbsent(request.url) { AtomicInteger(0) }.incrementAndGet()
                }
            }
            return response
        }
    }

    @Test
    fun verifies100RealLiveBooksOnArm64WhenRequested() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(
            "Pass -e v8Live100Books true to run live 100-book ARM64 audit",
            args.getString("v8Live100Books") == "true"
        )
        val targetBooks = (args.getString("v8LiveTargetBooks")?.toIntOrNull() ?: 100).coerceAtLeast(1)
        val candidatesFile = File(args.getString("v8LiveCandidatesPath") ?: "/data/local/tmp/books_100_live.json")
        assumeTrue("Missing ${candidatesFile.absolutePath}", candidatesFile.isFile)
        val candidates: List<LiveBookCandidate> = gson
            .fromJson(candidatesFile.readText(Charsets.UTF_8), Array<LiveBookCandidate>::class.java)
            ?.toList()
            ?.filter { it.bookName.isNotBlank() }
            ?: emptyList()
        assertTrue("No candidates in ${candidatesFile.absolutePath}", candidates.isNotEmpty())

        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "v6_live100").apply { mkdirs() }
        val resultsFile = File(outDir, "live_100_results.jsonl")
        val snippetsFile = File(outDir, "live_100_snippets.jsonl")

        val doneOkTitles = HashSet<String>()
        val attemptedSkipTitles = HashSet<String>()
        if (resultsFile.isFile) {
            resultsFile.readLines(Charsets.UTF_8).forEach { line ->
                if (line.isBlank()) return@forEach
                runCatching {
                    val row = gson.fromJson(line, LiveBookAuditRow::class.java)
                    if (row.status == "OK") {
                        doneOkTitles.add(row.bookName)
                    } else if (row.bookName.isNotBlank()) {
                        attemptedSkipTitles.add(row.bookName)
                    }
                }
            }
        }
        var okCount = doneOkTitles.size
        report("LIVE100_START outDir=${outDir.absolutePath} candidates=${candidates.size} resumeOk=$okCount target=$targetBooks")

        val sourcesJson = appContext.assets.open("source-engine/book-sources.json")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        val imported = when (val res = LegadoSourceImporter().importJson(sourcesJson)) {
            is EngineResult.Success -> res.value.sources
            is EngineResult.Failure -> error("Failed importing book-sources.json: ${res.failure}")
        }
        val allSources = imported
            .filter { it.enabled && it.sourceType == BookSourceType.TEXT && SourceEngineCompatibility.isCompatible(it) }
            .filter { !it.searchUrl.isNullOrBlank() }

        val okDispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 48
            maxRequestsPerHost = 16
        }
        val okClient = OkHttpClient.Builder()
            .dispatcher(okDispatcher)
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val rawFetcher = OkHttpSourceEngineFetcher(5_000, 7_000, okClient::newCall)
        val searchEngine = LegadoSourceEngine(rawFetcher)

        val hostOkCount = ConcurrentHashMap<String, Int>()
        val sourceSuccessCount = ConcurrentHashMap<String, Int>()
        val sourceFailStreak = ConcurrentHashMap<String, Int>()

        fun sourceHost(src: BookSource): String {
            return V8CrossSourceVerifier.normalizeHost(src.sourceUrl).ifBlank { src.sourceUrl }
        }

        fun rankedSources(): List<BookSource> {
            return allSources.sortedWith(
                compareBy<BookSource> { (sourceFailStreak[it.sourceUrl] ?: 0) >= 3 }
                    .thenBy { sourceFailStreak[it.sourceUrl] ?: 0 }
                    .thenBy { (hostOkCount[sourceHost(it)] ?: 0) >= 12 }
                    .thenBy { (hostOkCount[sourceHost(it)] ?: 0) / 4 }
                    .thenByDescending { sourceSuccessCount[it.sourceUrl] ?: 0 }
            )
        }

        fun selectWave1Sources(ranked: List<BookSource>): List<BookSource> {
            val picked = ArrayList<BookSource>(8)
            val seenHosts = HashSet<String>()
            val proven = ranked.filter { (sourceSuccessCount[it.sourceUrl] ?: 0) > 0 && (sourceFailStreak[it.sourceUrl] ?: 0) < 3 }
            for (src in proven) {
                if (picked.size >= 3) break
                val h = sourceHost(src)
                if (seenHosts.add(h)) picked.add(src)
            }
            for (src in ranked) {
                if (picked.size >= 8) break
                if (src in picked) continue
                val h = sourceHost(src)
                if (seenHosts.add(h)) picked.add(src)
            }
            for (src in ranked) {
                if (picked.size >= 8) break
                if (src !in picked) picked.add(src)
            }
            return picked
        }

        if (resultsFile.isFile) {
            resultsFile.readLines(Charsets.UTF_8).forEach { line ->
                if (line.isBlank()) return@forEach
                runCatching {
                    val row = gson.fromJson(line, LiveBookAuditRow::class.java)
                    if (row.status == "OK" && row.sourceHost.isNotBlank()) {
                        hostOkCount[row.sourceHost] = (hostOkCount[row.sourceHost] ?: 0) + 1
                    }
                }
            }
        }

        fun normalizeTitleKey(raw: String): String {
            return raw.replace(Regex("""[\s《》【】\[\]()（）:：\-_·]"""), "").lowercase(Locale.ROOT)
        }

        fun appendResult(row: LiveBookAuditRow) {
            resultsFile.appendText(gson.toJson(row) + "\n", Charsets.UTF_8)
        }

        fun appendSnippet(row: LiveBookSnippetRow) {
            snippetsFile.appendText(gson.toJson(row) + "\n", Charsets.UTF_8)
        }

        fun extractSnippetContent(
            offlineEngine: LegadoSourceEngine,
            cachedResponses: Map<String, HttpResponse>,
            chapter: SourceChapter,
            allowNetworkIfMissing: Boolean
        ): Pair<String, Int> {
            val cachedRes = if (cachedResponses.containsKey(chapter.chapterUrl)) {
                offlineEngine.getCleanContent(chapter)
            } else if (allowNetworkIfMissing) {
                searchEngine.getCleanContent(chapter)
            } else {
                null
            }
            val cleaned = when (cachedRes) {
                is EngineResult.Success -> cachedRes.value.cleanedContent
                else -> ""
            }
            val lineCount = if (cleaned.isBlank()) 0 else cleaned.lines().count { it.isNotBlank() }
            return cleaned to lineCount
        }

        // Warm ONNX once before scanning books
        SourceEngineV8BgeModelProvider.useValidator { }

        for (candidate in candidates) {
            if (okCount >= targetBooks) break
            if (candidate.bookName in doneOkTitles || candidate.bookName in attemptedSkipTitles) continue

            val title = candidate.bookName.trim()
            val normTitle = normalizeTitleKey(title)
            val searchStartMs = System.currentTimeMillis()
            val ranked = rankedSources()
            val wave1Sources = selectWave1Sources(ranked)

            suspend fun searchBatch(sources: List<BookSource>, perSourceTimeoutMs: Long): List<SourceBook> {
                if (sources.isEmpty()) return emptyList()
                return coroutineScope {
                    val sem = Semaphore(8)
                    sources.map { src ->
                        async(Dispatchers.IO) {
                            sem.withPermit {
                                val res = withTimeoutOrNull(perSourceTimeoutMs) {
                                    searchEngine.search(listOf(src), title, maxSources = 1, maxResultsPerSource = 8)
                                }
                                when (res) {
                                    is EngineResult.Success -> {
                                        val hits = res.value.books
                                        if (hits.isNotEmpty()) {
                                            sourceFailStreak[src.sourceUrl] = 0
                                        } else {
                                            sourceFailStreak[src.sourceUrl] = (sourceFailStreak[src.sourceUrl] ?: 0) + 1
                                        }
                                        hits
                                    }
                                    else -> {
                                        sourceFailStreak[src.sourceUrl] = (sourceFailStreak[src.sourceUrl] ?: 0) + 1
                                        emptyList()
                                    }
                                }
                            }
                        }
                    }.awaitAll().flatten()
                }
            }

            val wave1Hits = searchBatch(wave1Sources, 4_500L)
            val wave1Exact = wave1Hits.filter { normalizeTitleKey(it.name) == normTitle }
            val wave2Hits = if (wave1Exact.isNotEmpty()) {
                emptyList()
            } else {
                val wave1Set = wave1Sources.toHashSet()
                val wave2Sources = ranked.filter { it !in wave1Set }.take(14)
                searchBatch(wave2Sources, 5_500L)
            }
            val matchedHits = wave1Hits + wave2Hits
            val searchMs = System.currentTimeMillis() - searchStartMs

            val exactMatches = matchedHits.filter { normalizeTitleKey(it.name) == normTitle }
            val fuzzyMatches = if (exactMatches.isNotEmpty()) {
                exactMatches
            } else {
                matchedHits.filter { hit ->
                    val hk = normalizeTitleKey(hit.name)
                    hk.length >= 2 && (hk == normTitle || (normTitle.length >= 4 && hk.contains(normTitle)))
                }
            }
            val orderedCandidates = fuzzyMatches
                .sortedWith(
                    compareBy<SourceBook> { (hostOkCount[sourceHost(it.source)] ?: 0) >= 12 }
                        .thenByDescending { normalizeTitleKey(it.name) == normTitle }
                        .thenBy { (hostOkCount[sourceHost(it.source)] ?: 0) / 4 }
                        .thenBy { sourceFailStreak[it.source.sourceUrl] ?: 0 }
                        .thenByDescending { sourceSuccessCount[it.source.sourceUrl] ?: 0 }
                )
                .distinctBy { sourceHost(it.source) }
                .take(4)

            if (orderedCandidates.isEmpty()) {
                appendResult(LiveBookAuditRow(bookName = title, genre = candidate.genre, status = "SKIPPED", reason = "no_search_match", searchMs = searchMs))
                report("LIVE100_SKIP title=$title reason=no_search_match searchMs=$searchMs")
                continue
            }

            var completedForBook = false
            var lastFailureReason = "candidate_failed"

            for (sourceBook in orderedCandidates) {
                val tocStartMs = System.currentTimeMillis()
                val detailAndChapters = withTimeoutOrNull(22_000L) {
                    val dRes = searchEngine.getBookDetail(sourceBook)
                    val detail = (dRes as? EngineResult.Success)?.value ?: return@withTimeoutOrNull null
                    val cRes = searchEngine.getChapterList(detail)
                    val chs = (cRes as? EngineResult.Success)?.value ?: return@withTimeoutOrNull null
                    detail to chs
                }
                val tocMs = System.currentTimeMillis() - tocStartMs
                if (detailAndChapters == null || detailAndChapters.second.size < 20) {
                    lastFailureReason = if (detailAndChapters == null) "detail_or_toc_failed" else "catalog_too_small_${detailAndChapters.second.size}"
                    continue
                }

                val (detail, sourceChapters) = detailAndChapters
                val src = sourceBook.source
                val host = sourceHost(src)
                val cacheRoot = File(appContext.cacheDir, "v8-live100-${UUID.randomUUID()}")
                val marksDir = File(cacheRoot, "marks")
                val markCache = SourceEngineV8MarkCache { marksDir }
                SourceEngineCatalogMarkRegistry.clearForTest()

                val routeId = SourceEngineBookRoute.bookId(sourceBook)
                val collBook = CollBookBean().apply {
                    set_id("source_engine_live100_${title.hashCode()}_${System.currentTimeMillis()}")
                    this.title = title
                    this.author = detail.author.ifBlank { candidate.author }
                }

                val attemptFetcher = LiveCountingHttpFetcher(rawFetcher)
                val attemptEngine = LegadoSourceEngine(attemptFetcher)
                val capturedValidatorMarks = ConcurrentHashMap<Int, V8ChapterMarkResult>()
                val provider = SourceEngineReaderContentProvider(
                    engine = attemptEngine,
                    searchEngine = attemptEngine,
                    detailProbeEngine = attemptEngine,
                    sourceProvider = { listOf(src) },
                    sourceFinder = { src },
                    bookCacheFolderPath = { folder -> File(cacheRoot, folder.orEmpty().ifBlank { "default" }).absolutePath },
                    wrongChapterAnalysisEnabled = { true },
                    v8MarkCacheFactory = { markCache },
                    v8Validator = { req ->
                        SourceEngineV8BgeModelProvider.useValidator { validator -> validator.validate(req) }
                            .also { res ->
                                res.marks.forEach { m -> capturedValidatorMarks[m.chapterIndex] = m }
                            }
                    },
                    v8CrossSourceAltBookProvider = { _, _, primarySrc ->
                        val nonMirrorExisting = exactMatches.filter { hit ->
                            !V8CrossSourceVerifier.areLikelyMirrorSources(
                                primaryHost = primarySrc.sourceUrl,
                                altHost = hit.source.sourceUrl,
                                primarySourceName = primarySrc.sourceName,
                                altSourceName = hit.source.sourceName
                            )
                        }
                        val pool = if (nonMirrorExisting.isNotEmpty()) {
                            nonMirrorExisting
                        } else {
                            val checkedHosts = matchedHits.mapTo(HashSet()) { sourceHost(it.source) }
                            val extraSources = ranked
                                .asSequence()
                                .filter { cand ->
                                    !V8CrossSourceVerifier.areLikelyMirrorSources(
                                        primaryHost = primarySrc.sourceUrl,
                                        altHost = cand.sourceUrl,
                                        primarySourceName = primarySrc.sourceName,
                                        altSourceName = cand.sourceName
                                    )
                                }
                                .filter { cand -> sourceHost(cand) !in checkedHosts }
                                .distinctBy { sourceHost(it) }
                                .take(14)
                                .toList()
                            searchBatch(extraSources, 4_500L).filter { hit ->
                                normalizeTitleKey(hit.name) == normTitle &&
                                    !V8CrossSourceVerifier.areLikelyMirrorSources(
                                        primaryHost = primarySrc.sourceUrl,
                                        altHost = hit.source.sourceUrl,
                                        primarySourceName = primarySrc.sourceName,
                                        altSourceName = hit.source.sourceName
                                    )
                            }
                        }
                        val seenHosts = HashSet<String>()
                        val seenStems = HashSet<String>()
                        val seenBrands = HashSet<String>()
                        pool.sortedWith(
                            compareBy<SourceBook> { sourceFailStreak[it.source.sourceUrl] ?: 0 }
                                .thenByDescending { sourceSuccessCount[it.source.sourceUrl] ?: 0 }
                        ).filter { hit ->
                            val h = sourceHost(hit.source)
                            val st = V8CrossSourceVerifier.hostCoreStem(hit.source.sourceUrl)
                            val br = V8CrossSourceVerifier.sourceBrandStem(hit.source.sourceName)
                            h.isNotBlank() &&
                                seenHosts.add(h) &&
                                (st.length < 4 || seenStems.add(st)) &&
                                (br.length < 2 || seenBrands.add(br))
                        }.take(4)
                    }
                )

                try {
                    val trackedUrlSet = sourceChapters.map { it.chapterUrl }.toHashSet()
                    attemptFetcher.beginBook(trackedUrlSet)
                    val scanStartMs = System.currentTimeMillis()
                    provider.prepareBookContentTierResult(
                        routeId,
                        collBook,
                        persist = false,
                        triggerV8 = true,
                        requestPriority = SourceRequestPriority.BACKGROUND,
                        mode = SourceContentTierMode.CATALOG_FULL_SCAN
                    )

                    var monotonicOk = true
                    var prevPct = 0
                    var maxRunningPct = 0
                    val terminal = withTimeoutOrNull(150_000L) {
                        while (true) {
                            val progress = provider.fullCatalogV8ProgressForBook(routeId, collBook)
                            if (progress != null) {
                                val pct = progress.progressPercent
                                if (pct != null) {
                                    if (pct < prevPct) monotonicOk = false
                                    prevPct = maxOf(prevPct, pct)
                                    if (progress.running) {
                                        if (pct !in 0..99) monotonicOk = false
                                        maxRunningPct = maxOf(maxRunningPct, pct)
                                    }
                                }
                                if (!progress.running) return@withTimeoutOrNull progress
                            }
                            delay(60L)
                        }
                        @Suppress("UNREACHABLE_CODE")
                        null
                    }
                    attemptFetcher.endBook()
                    val scanMs = System.currentTimeMillis() - scanStartMs

                    if (terminal == null || terminal.phase != SourceEngineV8ScanPhase.COMPLETED) {
                        lastFailureReason = if (terminal == null) "scan_timeout" else "scan_${terminal.phase.name}"
                        continue
                    }

                    val probedCount = attemptFetcher.fetchCounts.size
                    val dupUrls = attemptFetcher.fetchCounts.filterValues { it.get() > 1 }.keys.toList()
                    val dupCount = attemptFetcher.fetchCounts.values.sumOf { (it.get() - 1).coerceAtLeast(0) }
                    if (probedCount == 0) {
                        lastFailureReason = "zero_probed"
                        continue
                    }

                    val displayChapters = withTimeoutOrNull(15_000L) {
                        provider.getBookFolder(
                            routeId,
                            collBook,
                            triggerV8ForReading = false,
                            priority = SourceRequestPriority.BACKGROUND
                        )
                    } ?: sourceChapters.map { ch ->
                        BookChapterBean().apply {
                            link = SourceEngineBookRoute.chapterId(ch)
                            this.title = ch.name
                        }
                    }
                    val regStats = SourceEngineCatalogMarkRegistry.applyToBookChaptersWithStats(displayChapters)

                    val cacheMarkMap = LinkedHashMap<Int, V8ChapterMarkResult>()
                    markCache.summaries().forEach { summary ->
                        markCache.load(summary.identity)?.marks?.forEach { mark ->
                            cacheMarkMap[mark.chapterIndex] = mark
                        }
                    }
                    val registryMarksByIndex = LinkedHashMap<Int, Pair<String, String>>()
                    displayChapters.forEach { bean ->
                        val link = bean.link ?: return@forEach
                        val st = bean.sourceIntegrityState ?: return@forEach
                        if (!SourceEngineBookRoute.isChapterId(link)) return@forEach
                        val idx = runCatching { SourceEngineBookRoute.decodeChapterId(link).index }.getOrNull() ?: return@forEach
                        registryMarksByIndex[idx] = st to bean.sourceIntegrityReason.orEmpty()
                    }

                    val finalStateByIndex = LinkedHashMap<Int, String>()
                    val finalReasonsByIndex = LinkedHashMap<Int, String>()
                    if (cacheMarkMap.isNotEmpty()) {
                        cacheMarkMap.forEach { (idx, mark) ->
                            finalStateByIndex[idx] = mark.state.name
                            finalReasonsByIndex[idx] = mark.reasons.joinToString(",")
                        }
                        capturedValidatorMarks.forEach { (idx, mark) ->
                            if (!finalStateByIndex.containsKey(idx) && mark.state == V8ChapterMarkState.INCONCLUSIVE) {
                                finalStateByIndex[idx] = mark.state.name
                                finalReasonsByIndex[idx] = mark.reasons.joinToString(",")
                            }
                        }
                    } else if (registryMarksByIndex.isNotEmpty()) {
                        registryMarksByIndex.forEach { (idx, pair) ->
                            finalStateByIndex[idx] = pair.first
                            finalReasonsByIndex[idx] = pair.second
                        }
                    } else {
                        capturedValidatorMarks.forEach { (idx, mark) ->
                            finalStateByIndex[idx] = mark.state.name
                            finalReasonsByIndex[idx] = mark.reasons.joinToString(",")
                        }
                    }

                    val chapterByIndex = sourceChapters.associateBy { it.index }
                    var normalCnt = 0
                    var wrongCnt = 0
                    var incCnt = 0
                    var nonStoryCnt = 0
                    var badExtCnt = 0
                    var probedWrongCnt = 0
                    var extrapWrongCnt = 0
                    finalStateByIndex.forEach { (idx, st) ->
                        when (st) {
                            V8ChapterMarkState.WRONG.name -> {
                                wrongCnt++
                                val url = chapterByIndex[idx]?.chapterUrl
                                if (url != null && attemptFetcher.cachedResponses.containsKey(url)) {
                                    probedWrongCnt++
                                } else {
                                    extrapWrongCnt++
                                }
                            }
                            V8ChapterMarkState.INCONCLUSIVE.name -> incCnt++
                            V8ChapterMarkState.NON_STORY.name -> nonStoryCnt++
                            V8ChapterMarkState.BAD_EXTRACTION.name -> badExtCnt++
                            V8ChapterMarkState.NORMAL.name -> normalCnt++
                        }
                    }
                    if (badExtCnt > 0 && badExtCnt * 2 >= probedCount && normalCnt == 0) {
                        lastFailureReason = "site_extraction_blocked"
                        continue
                    }

                    val cachedSnapshot = HashMap(attemptFetcher.cachedResponses)
                    val offlineEngine = LegadoSourceEngine(
                        object : HttpFetcher {
                            override fun fetch(request: HttpRequest): HttpResponse {
                                return cachedSnapshot[request.url] ?: error("Missing cached response for ${request.url}")
                            }
                        }
                    )
                    val probedNormalLens = ArrayList<Int>()
                    chapterByIndex.forEach { (idx, ch) ->
                        if (cachedSnapshot.containsKey(ch.chapterUrl) &&
                            finalStateByIndex[idx] == V8ChapterMarkState.NORMAL.name
                        ) {
                            val (cleaned, _) = extractSnippetContent(offlineEngine, cachedSnapshot, ch, allowNetworkIfMissing = false)
                            if (cleaned.length >= 200) probedNormalLens.add(cleaned.length)
                        }
                    }
                    val refMedianLen = if (probedNormalLens.isEmpty()) 0 else {
                        probedNormalLens.sorted()[probedNormalLens.size / 2]
                    }

                    val sampledIndexes = HashSet<Int>()
                    fun recordIdx(idx: Int, kind: String, allowNetwork: Boolean = false) {
                        if (!sampledIndexes.add(idx)) return
                        val ch = chapterByIndex[idx] ?: return
                        val (cleaned, lineCount) = extractSnippetContent(offlineEngine, cachedSnapshot, ch, allowNetwork)
                        appendSnippet(
                            LiveBookSnippetRow(
                                bookName = title,
                                sourceName = src.sourceName,
                                sourceHost = host,
                                catalogSize = sourceChapters.size,
                                chapterIndex = idx,
                                chapterTitle = ch.name,
                                state = finalStateByIndex[idx] ?: "UNPROBED",
                                sampleKind = kind,
                                rawLen = cleaned.length,
                                refMedianLen = refMedianLen,
                                lineCount = lineCount,
                                reasons = finalReasonsByIndex[idx].orEmpty(),
                                head250 = cleaned.take(250),
                                tail500 = cleaned.takeLast(500)
                            )
                        )
                    }

                    val probedWrongIdxs = finalStateByIndex.entries
                        .filter { (idx, st) ->
                            st == V8ChapterMarkState.WRONG.name &&
                                chapterByIndex[idx]?.chapterUrl?.let { cachedSnapshot.containsKey(it) } == true
                        }
                        .map { it.key }
                        .sorted()
                    val chosenWrong = if (probedWrongIdxs.size <= 20) {
                        probedWrongIdxs
                    } else {
                        val step = probedWrongIdxs.size / 20.0
                        (0 until 20).map { k -> probedWrongIdxs[(k * step).toInt().coerceAtMost(probedWrongIdxs.lastIndex)] }.distinct()
                    }
                    chosenWrong.forEach { idx -> recordIdx(idx, "PROBED_WRONG") }

                    val extrapWrongIdxs = finalStateByIndex.entries
                        .filter { (idx, st) ->
                            st == V8ChapterMarkState.WRONG.name &&
                                chapterByIndex[idx]?.chapterUrl?.let { !cachedSnapshot.containsKey(it) } == true
                        }
                        .map { it.key }
                        .sorted()
                    if (extrapWrongIdxs.isNotEmpty()) {
                        recordIdx(extrapWrongIdxs.first(), "EXTRAPOLATED_WRONG", allowNetwork = true)
                        if (extrapWrongIdxs.size > 1) {
                            recordIdx(extrapWrongIdxs.last(), "EXTRAPOLATED_WRONG", allowNetwork = true)
                        }
                    }

                    finalStateByIndex.entries
                        .filter { (idx, st) ->
                            st == V8ChapterMarkState.INCONCLUSIVE.name &&
                                chapterByIndex[idx]?.chapterUrl?.let { cachedSnapshot.containsKey(it) } == true
                        }
                        .map { it.key }
                        .sorted()
                        .take(10)
                        .forEach { idx -> recordIdx(idx, "PROBED_INCONCLUSIVE") }

                    if (refMedianLen >= 2_000) {
                        val cliffLimit = (refMedianLen * 55) / 100
                        chapterByIndex.keys.sorted().forEach { idx ->
                            val ch = chapterByIndex[idx] ?: return@forEach
                            if (finalStateByIndex[idx] == V8ChapterMarkState.NORMAL.name &&
                                cachedSnapshot.containsKey(ch.chapterUrl)
                            ) {
                                val (cleaned, _) = extractSnippetContent(offlineEngine, cachedSnapshot, ch, allowNetworkIfMissing = false)
                                if (cleaned.length in 200..cliffLimit) {
                                    recordIdx(idx, "SHORT_CLIFF_NORMAL")
                                }
                            }
                        }
                    }

                    val sortedKeys = chapterByIndex.keys.sorted()
                    val tailMinIdx = sortedKeys.getOrNull((sortedKeys.size * 70) / 100) ?: 0
                    val cleanTailNormal = sortedKeys.filter { idx ->
                        idx >= tailMinIdx &&
                            idx !in sampledIndexes &&
                            finalStateByIndex[idx] == V8ChapterMarkState.NORMAL.name &&
                            chapterByIndex[idx]?.chapterUrl?.let { cachedSnapshot.containsKey(it) } == true
                    }
                    val fallbackCleanNormal = if (cleanTailNormal.isNotEmpty()) {
                        cleanTailNormal
                    } else {
                        sortedKeys.filter { idx ->
                            idx !in sampledIndexes &&
                                finalStateByIndex[idx] == V8ChapterMarkState.NORMAL.name &&
                                chapterByIndex[idx]?.chapterUrl?.let { cachedSnapshot.containsKey(it) } == true
                        }
                    }
                    if (fallbackCleanNormal.isNotEmpty()) {
                        recordIdx(fallbackCleanNormal[fallbackCleanNormal.size / 2], "CLEAN_TAIL_SAMPLE")
                    }

                    val crossSourceRescuedIdxs = finalStateByIndex.entries
                        .filter { (idx, st) ->
                            st == V8ChapterMarkState.NORMAL.name &&
                                finalReasonsByIndex[idx]?.let { r ->
                                    r.contains("cross_source=CONFIRMED_GENUINE") ||
                                        r.contains("cross_source=CLUSTER_COHERENT_GENUINE")
                                } == true
                        }
                        .map { it.key }
                        .sorted()
                    val crossSourceRescuedCnt = crossSourceRescuedIdxs.size
                    val chosenRescued = if (crossSourceRescuedIdxs.size <= 3) {
                        crossSourceRescuedIdxs
                    } else {
                        listOf(
                            crossSourceRescuedIdxs.first(),
                            crossSourceRescuedIdxs[crossSourceRescuedIdxs.size / 2],
                            crossSourceRescuedIdxs.last()
                        ).distinct()
                    }
                    chosenRescued.forEach { idx -> recordIdx(idx, "CROSS_SOURCE_RESCUED", allowNetwork = true) }

                    val pssMb = currentPssMb()
                    sourceSuccessCount[src.sourceUrl] = (sourceSuccessCount[src.sourceUrl] ?: 0) + 1
                    hostOkCount[host] = (hostOkCount[host] ?: 0) + 1
                    okCount += 1
                    doneOkTitles.add(title)
                    completedForBook = true

                    val row = LiveBookAuditRow(
                        bookName = title,
                        genre = candidate.genre,
                        author = collBook.author.orEmpty(),
                        sourceName = src.sourceName,
                        sourceHost = host,
                        status = "OK",
                        reason = "completed",
                        catalogSize = sourceChapters.size,
                        probedCount = probedCount,
                        normal = normalCnt,
                        wrong = wrongCnt,
                        inconclusive = incCnt,
                        nonStory = nonStoryCnt,
                        badExtraction = badExtCnt,
                        probedWrongCount = probedWrongCnt,
                        extrapolatedWrongCount = extrapWrongCnt,
                        registryMatched = regStats.matched,
                        terminalWrong = terminal.wrong,
                        crossSourceRescued = crossSourceRescuedCnt,
                        duplicateChapterFetches = dupCount,
                        duplicateUrls = dupUrls,
                        sharedProbeCacheHits = provider.sharedProbeCacheHits(),
                        sharedProbeCoalescedHits = provider.sharedProbeCoalescedHits(),
                        maxRunningPercent = maxRunningPct,
                        terminalPercent = terminal.progressPercent ?: -1,
                        monotonicProgress = monotonicOk && terminal.progressPercent == 100,
                        refMedianLen = refMedianLen,
                        searchMs = searchMs,
                        tocMs = tocMs,
                        durationMs = scanMs,
                        pssMb = pssMb
                    )
                    appendResult(row)
                    report(
                        String.format(
                            Locale.ROOT,
                            "LIVE100 [%d/%d] title=%s src=%s host=%s N=%d probed=%d normal=%d wrong=%d(p=%d,e=%d,tw=%d) xsRescue=%d reg=%d dup=%d pct=%d->%d mono=%s scanMs=%d pss=%.1f",
                            okCount, targetBooks, title, src.sourceName, host,
                            sourceChapters.size, probedCount, normalCnt, wrongCnt, probedWrongCnt, extrapWrongCnt, terminal.wrong,
                            crossSourceRescuedCnt, regStats.matched, dupCount, maxRunningPct, terminal.progressPercent ?: -1,
                            (monotonicOk && terminal.progressPercent == 100).toString(), scanMs, pssMb
                        )
                    )
                    break
                } finally {
                    provider.cancelV8ValidationForBook(routeId, collBook, "live100_cleanup")
                    attemptFetcher.endBook()
                    attemptFetcher.clearBookCache()
                    SourceEngineCatalogMarkRegistry.clearForTest()
                    if (!completedForBook) {
                        delay(150L)
                    }
                    cacheRoot.deleteRecursively()
                }
            }

            if (!completedForBook) {
                appendResult(LiveBookAuditRow(bookName = title, genre = candidate.genre, status = "SKIPPED", reason = lastFailureReason, searchMs = searchMs))
                report("LIVE100_SKIP title=$title reason=$lastFailureReason searchMs=$searchMs")
            }
        }

        val finalPss = currentPssMb()
        report("LIVE100_DONE okCount=$okCount target=$targetBooks finalPssMb=${String.format(Locale.ROOT, "%.1f", finalPss)}")
        assertTrue("Expected >= $targetBooks reachable live books, got $okCount", okCount >= targetBooks)
    }
}
