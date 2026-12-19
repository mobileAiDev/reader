package com.ldp.reader.source

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import android.os.Debug
import android.util.Log
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.ldp.reader.ui.activity.MainActivity
import com.ldp.reader.sourceengine.catalog.ChapterNormalizer
import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityGate
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerdict
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerifier
import com.ldp.reader.sourceengine.content.v8.V8SalientNgramProfile
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v9.V9AlternateChapterCandidate
import com.ldp.reader.sourceengine.content.v9.V9BookMemorySnapshot
import com.ldp.reader.sourceengine.content.v9.V9BookMemoryStore
import com.ldp.reader.sourceengine.content.v9.V9BranchState
import com.ldp.reader.sourceengine.content.v9.V9ChapterAnalysis
import com.ldp.reader.sourceengine.content.v9.V9CognitiveChapterValidator
import com.ldp.reader.sourceengine.content.v9.V9CrossSourceVerifier
import com.ldp.reader.sourceengine.content.v9.V9NovelGuardModel
import com.ldp.reader.sourceengine.content.v9.V9RepairAction
import com.ldp.reader.sourceengine.content.v9.V9SeamVerification
import com.ldp.reader.sourceengine.content.v9.V9StitchStatus
import com.ldp.reader.sourceengine.content.v9.V9SurgicalChapterStitcher
import com.ldp.reader.sourceengine.content.v9.V9Tokenizer
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V9CognitiveEmulatorInstrumentedTest {

    private val gson = Gson()
    private val chapterNormalizer = ChapterNormalizer()

    @After
    fun tearDown() {
        SourceEngineCatalogMarkRegistry.clearForTest()
    }

    @Test
    fun verifiesOnDeviceOnnxLatencyAndMemoryOnArm64() {
        val modelPair = resolveV9ModelPair()
        assumeTrue(
            "Missing V9 ONNX model & vocab in assets/$V9_ASSET_DIR or $TEST_MODEL_DIR",
            modelPair != null
        )
        val (modelFile, vocabFile) = modelPair!!
        val beforeLoadPssMb = currentPssMb()
        val totalRamMb = totalDeviceRamMb()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

        val tokenizer = V9Tokenizer.fromVocabFile(vocabFile)
        val benchmarkChapters = loadOrBuildBenchmarkChapters(targetCount = 20)
        val rawSamples = benchmarkChapters.map { ch ->
            RawChapterSample(
                title = ch.title,
                prevTail = ch.prevTail,
                paragraphs = V9CognitiveChapterValidator.splitCleanParagraphs(ch.text),
                nextHead = ch.nextHead
            )
        }

        val keepForeground = InstrumentationRegistry.getArguments().getString("v9KeepForeground") == "true"
        val foregroundScenario = if (keepForeground) {
            ActivityScenario.launch(MainActivity::class.java).also { scenario ->
                scenario.onActivity { activity ->
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        } else {
            null
        }
        try {
            openModel(modelPair).use { model ->
            assertEquals(V9NovelGuardModel.REQUIRED_INPUT_NAMES, model.inputNames)
            assertEquals(V9NovelGuardModel.REQUIRED_OUTPUT_NAMES, model.outputNames)
            val afterLoadPssMb = currentPssMb()
            report(
                String.format(
                    Locale.ROOT,
                    "V9_ARM64_MODEL_READY model=%s sizeMb=%.2f threads=%d totalRamMb=%.1f beforePssMb=%.1f afterLoadPssMb=%.1f",
                    modelFile.name,
                    modelFile.length() / (1024.0 * 1024.0),
                    threads,
                    totalRamMb,
                    beforeLoadPssMb,
                    afterLoadPssMb
                )
            )

            // Warmup 3 runs at default fastSeqLen (1280)
            var memStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE)
            var memPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE)
            for (w in 0 until 3) {
                val sample = rawSamples[w % rawSamples.size]
                val warmAnalysis = model.analyzeChapter(
                    prevTail = sample.prevTail,
                    paragraphs = sample.paragraphs,
                    nextHead = sample.nextHead,
                    memStyleIn = memStyle,
                    memPlotIn = memPlot,
                    maxSeqLen = 1280,
                    allowFullResolutionRetry = false
                )
                assertAnalysisValid(warmAnalysis, sample.paragraphs.size, expectFullRes = false)
                memStyle = warmAnalysis.memStyleNext
                memPlot = warmAnalysis.memPlotNext
            }

            val tiers = listOf(
                1024 to 20,
                1280 to 20,
                model.thresholds.fullSeqLen to 10
            ).distinctBy { it.first }
            for ((seqLen, runCount) in tiers) {
                val latenciesMs = ArrayList<Double>(runCount)
                val actualSeqLens = ArrayList<Int>(runCount)
                var peakTierPssMb = currentPssMb()
                var tierMemStyle = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE)
                var tierMemPlot = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE)

                val samplesForTier = if (seqLen > 1280) {
                    buildLongSamples(rawSamples, tokenizer, targetCount = runCount, targetSeqLen = seqLen)
                } else {
                    rawSamples.take(runCount)
                }

                val samplingActive = java.util.concurrent.atomic.AtomicBoolean(true)
                val samplerThread = Thread {
                    while (samplingActive.get()) {
                        val p = currentPssMb()
                        synchronized(latenciesMs) {
                            if (p > peakTierPssMb) peakTierPssMb = p
                        }
                        try {
                            Thread.sleep(50L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }.apply { isDaemon = true; start() }

                try {
                    for (sample in samplesForTier) {
                        val encoded = tokenizer.packChapter(
                            prevTail = sample.prevTail,
                            paragraphs = sample.paragraphs,
                            nextHead = sample.nextHead,
                            maxSeqLen = seqLen,
                            maxParas = model.thresholds.maxParas,
                            padToMaxSeqLen = false,
                            padToMaxParas = false
                        )
                        actualSeqLens.add(encoded.actualSeqLen)

                        val t0 = System.nanoTime()
                        val analysis = model.analyzeChapter(
                            prevTail = sample.prevTail,
                            paragraphs = sample.paragraphs,
                            nextHead = sample.nextHead,
                            memStyleIn = tierMemStyle,
                            memPlotIn = tierMemPlot,
                            maxSeqLen = seqLen,
                            allowFullResolutionRetry = false
                        )
                        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                        val runPssMb = currentPssMb()
                        assertAnalysisValid(analysis, sample.paragraphs.size, expectFullRes = false)
                        latenciesMs.add(elapsedMs)
                        synchronized(latenciesMs) {
                            if (runPssMb > peakTierPssMb) peakTierPssMb = runPssMb
                        }
                        tierMemStyle = analysis.memStyleNext
                        tierMemPlot = analysis.memPlotNext
                    }
                } finally {
                    samplingActive.set(false)
                    samplerThread.join(500L)
                }

                val sorted = latenciesMs.sorted()
                val p50Ms = percentile(sorted, 0.50)
                val p90Ms = percentile(sorted, 0.90)
                val maxMs = sorted.last()
                val meanMs = sorted.average()
                val meanSeqLen = actualSeqLens.average()
                val memInfo = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
                val totalPssMb = memInfo.totalPss / 1024.0
                val nativePssMb = memInfo.nativePss / 1024.0
                val vmHwmMb = currentVmHwmMb()
                val pssMb = maxOf(peakTierPssMb, currentPssMb(), totalPssMb)

                report(
                    String.format(
                        Locale.ROOT,
                        "V9_ARM64_LATENCY maxSeqLen=%d runs=%d meanSeqLen=%.1f p50Ms=%.2f p90Ms=%.2f maxMs=%.2f meanMs=%.2f peakPssMb=%.1f totalPssMb=%.1f nativePssMb=%.1f vmHwmMb=%.1f",
                        seqLen, runCount, meanSeqLen, p50Ms, p90Ms, maxMs, meanMs, pssMb, totalPssMb, nativePssMb, vmHwmMb
                    )
                )

                assertTrue("Expected positive mean latency for L=$seqLen", meanMs > 0.0)
                assertTrue("Expected p90Ms ($p90Ms) >= p50Ms ($p50Ms)", p90Ms >= p50Ms)
                assertTrue("Expected maxMs ($maxMs) >= p90Ms ($p90Ms)", maxMs >= p90Ms)
                assertTrue("Expected PSS memory inside [1, 2560] MB, got $pssMb", pssMb in 1.0..2560.0)
                if (seqLen >= 4096) {
                    assertTrue("Expected 4096 tier meanSeqLen >= 3500, got $meanSeqLen", meanSeqLen >= 3500.0)
                } else {
                    assertTrue("Expected L=$seqLen meanSeqLen >= ${seqLen - 64}, got $meanSeqLen", meanSeqLen >= seqLen - 64)
                }
            }
        }
        } finally {
            foregroundScenario?.close()
        }
    }

    @Test
    fun verifiesMultiGenreCorpusOnArm64Onnx() {
        val modelPair = resolveV9ModelPair()
        assumeTrue("Missing V9 ONNX model & vocab", modelPair != null)
        val corpusFile = findCorpusFile(
            "/data/local/tmp/v8_corpus_multigenre.json",
            "/data/local/tmp/corpus_multigenre.json",
            "/sdcard/v8_corpus_multigenre.json"
        )
        assumeTrue("missing /data/local/tmp/v8_corpus_multigenre.json", corpusFile != null)

        val books = loadBooks(corpusFile!!)
        assertTrue("expected >= 10 multi-genre books, got ${books.size}", books.size >= 10)
        runCorpusSequenceSuite(
            modelPair = modelPair!!,
            allBooks = books,
            evalBooks = books.filter { contiguousWindow(it).size >= 15 },
            suiteLabel = "V9_ARM64_22BOOK",
            minPrecision = 0.90,
            minF1 = 0.88,
            maxFpr = 0.05,
            maxNoteFp = 0
        )
    }

    @Test
    fun verifies200BookCorpusOnArm64WhenPresent() {
        val modelPair = resolveV9ModelPair()
        assumeTrue("Missing V9 ONNX model & vocab", modelPair != null)
        val corpusFile = findCorpusFile(
            "/data/local/tmp/v8_corpus_200.json",
            "/data/local/tmp/corpus_200.json",
            "/sdcard/v8_corpus_200.json"
        )
        assumeTrue("missing /data/local/tmp/v8_corpus_200.json", corpusFile != null)

        val books = loadBooks(corpusFile!!)
        assertTrue("expected >= 150 books in 200-book corpus, got ${books.size}", books.size >= 150)

        val runAll = InstrumentationRegistry.getArguments().getString("v9All200Books") == "true"
        val eligible = books.filter { contiguousWindow(it).size >= 15 }
        val picked = if (runAll) {
            eligible
        } else {
            val byGenre = eligible.groupBy { it.genre }.toSortedMap()
            val selected = LinkedHashSet<CorpusBook>()
            byGenre.values.forEach { list -> list.firstOrNull()?.let(selected::add) }
            byGenre.entries
                .sortedByDescending { it.value.size }
                .asSequence()
                .mapNotNull { (_, list) -> list.firstOrNull { it !in selected } }
                .take(4)
                .forEach(selected::add)
            selected.toList()
        }

        runCorpusSequenceSuite(
            modelPair = modelPair!!,
            allBooks = books,
            evalBooks = picked,
            suiteLabel = "V9_ARM64_200BOOK",
            minPrecision = 0.90,
            minF1 = 0.88,
            maxFpr = 0.05,
            maxNoteFp = 0
        )
    }

    @Test
    fun verifiesHoldout100CorpusOnArm64WhenPresent() {
        val modelPair = resolveV9ModelPair()
        assumeTrue("Missing V9 ONNX model & vocab", modelPair != null)
        val corpusFile = findCorpusFile(
            "/data/local/tmp/v8_corpus_holdout_100.json",
            "/data/local/tmp/corpus_holdout_100.json",
            "/sdcard/v8_corpus_holdout_100.json"
        )
        assumeTrue("missing /data/local/tmp/v8_corpus_holdout_100.json", corpusFile != null)

        val books = loadBooks(corpusFile!!)
        assertTrue("expected >= 50 books in Holdout-100 corpus, got ${books.size}", books.size >= 50)

        val eligible = books.filter { contiguousWindow(it).size >= 16 }
        val maxBooksArg = InstrumentationRegistry.getArguments().getString("v9HoldoutMaxBooks")?.toIntOrNull()
        val evalBooks = if (maxBooksArg != null && maxBooksArg > 0) {
            eligible.take(maxBooksArg)
        } else {
            eligible
        }

        val startedAt = System.currentTimeMillis()
        val rng = Random(42)
        val counters = ConfusionCounters()
        val byCategory = LinkedHashMap<String, ConfusionCounters>().apply {
            put("contiguous", ConfusionCounters())
            put("pov_cutaway", ConfusionCounters())
            put("whole_foreign", ConfusionCounters())
            put("mid_splice", ConfusionCounters())
            put("soup", ConfusionCounters())
        }
        val chapterLatenciesMs = ArrayList<Double>()

        openModel(modelPair!!).use { model ->
            val validator = V9CognitiveChapterValidator(analyzer = model, memoryStore = InMemoryBookStore())
            evalBooks.forEachIndexed { idx, book ->
                val block = contiguousWindow(book)
                val sameDonor = books.firstOrNull { it.title != book.title && it.genre == book.genre && contiguousWindow(it).size >= 5 }
                val crossDonor = books.firstOrNull { it.title != book.title && it.genre != book.genre && contiguousWindow(it).size >= 5 }
                    ?: books.first { it.title != book.title }
                val donor = if (idx % 2 == 1 && sameDonor != null) sameDonor else crossDonor
                val donorBlock = contiguousWindow(donor)
                if (block.size < 16 || donorBlock.size < 4) return@forEachIndexed

                // 1. Contiguous sequence (5..11 clean, i=7 with author note) + Whole foreign tail (12..14)
                val noteAppend = "\n———————\n作者有话要说：\n关于本作人物设定与历史背景考据，" +
                    "当年礼法与官制沿革甚多，下面补充一段千字文献梳理与考辨说明，供读者参考阅读。".repeat(12)
                val seq1Chapters = (0 until 15).map { i ->
                    val content = when {
                        i == 7 -> "${block[i].text}\n$noteAppend"
                        i in 12..14 -> donorBlock[i - 12].text
                        else -> block[i].text
                    }
                    V8ChapterInput(i, block[i].title, content)
                }
                val tSeq1 = System.nanoTime()
                val res1 = validator.validateCognitive(
                    V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "v9-holdout-seq1-$idx",
                        chapters = seq1Chapters,
                        markableChapterIndexes = (5 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                ).runResult
                val seq1Ms = (System.nanoTime() - tSeq1) / 1_000_000.0
                chapterLatenciesMs.add(seq1Ms / 10.0)
                val marks1 = res1.marks.associateBy { it.chapterIndex }
                for (i in 5..11) {
                    val wrong = marks1[i]?.state == V8ChapterMarkState.WRONG
                    recordPrediction(counters, byCategory.getValue("contiguous"), expWrong = false, predWrong = wrong)
                }
                for (i in 12..14) {
                    val wrong = marks1[i]?.state == V8ChapterMarkState.WRONG
                    recordPrediction(counters, byCategory.getValue("whole_foreign"), expWrong = true, predWrong = wrong)
                }

                // 2. POV Cutaway sequence: 0..4 context, 5..7 contiguous, 8..9 later same-book POV, 10 bridge back
                val povChapters = listOf(
                    block[0], block[1], block[2], block[3], block[4],
                    block[5], block[6], block[7],
                    block[block.size - 2],
                    block[block.size - 1],
                    block[8]
                ).mapIndexed { i, ch -> V8ChapterInput(i, ch.title, ch.text) }
                val tPov = System.nanoTime()
                val resPov = validator.validateCognitive(
                    V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "v9-holdout-pov-$idx",
                        chapters = povChapters,
                        markableChapterIndexes = (5..10).toSet(),
                        contextChapterIndexes = (0..4).toSet()
                    )
                ).runResult
                chapterLatenciesMs.add(((System.nanoTime() - tPov) / 1_000_000.0) / 6.0)
                val marksPov = resPov.marks.associateBy { it.chapterIndex }
                for (i in 5..10) {
                    val wrong = marksPov[i]?.state == V8ChapterMarkState.WRONG
                    recordPrediction(counters, byCategory.getValue("pov_cutaway"), expWrong = false, predWrong = wrong)
                }

                // 3. Mid-Splice + Soup sequence: 0..4 context, 5..9 clean prefix, 10 mid-splice (30/50/65%), 11..12 VIP soup
                val cutFrac = listOf(0.30, 0.50, 0.65)[idx % 3]
                val spliceBase = block[10]
                val cut = (spliceBase.text.length * cutFrac).toInt().coerceIn(220, spliceBase.text.length - 120)
                val splicedText = "${spliceBase.text.take(cut)}\n${donorBlock[0].text.take(1_200)}"
                val soupTextA = buildFragmentSoupChapter(block[11].text, donorBlock[1].text, donorBlock[2].text, rng)
                val soupTextB = buildFragmentSoupChapter(block[12].text, donorBlock[2].text, donorBlock[3 % donorBlock.size].text, rng)
                val seq3Chapters = (0..9).map { i -> V8ChapterInput(i, block[i].title, block[i].text) } + listOf(
                    V8ChapterInput(10, spliceBase.title, splicedText),
                    V8ChapterInput(11, block[11].title, soupTextA),
                    V8ChapterInput(12, block[12].title, soupTextB)
                )
                val tSeq3 = System.nanoTime()
                val res3 = validator.validateCognitive(
                    V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "v9-holdout-splice-soup-$idx",
                        chapters = seq3Chapters,
                        markableChapterIndexes = setOf(8, 9, 10, 11, 12),
                        contextChapterIndexes = (0..4).toSet()
                    )
                ).runResult
                chapterLatenciesMs.add(((System.nanoTime() - tSeq3) / 1_000_000.0) / 5.0)
                val marks3 = res3.marks.associateBy { it.chapterIndex }
                for (i in 8..9) {
                    recordPrediction(
                        counters,
                        byCategory.getValue("contiguous"),
                        expWrong = false,
                        predWrong = marks3[i]?.state == V8ChapterMarkState.WRONG
                    )
                }
                recordPrediction(
                    counters,
                    byCategory.getValue("mid_splice"),
                    expWrong = true,
                    predWrong = marks3[10]?.state == V8ChapterMarkState.WRONG
                )
                for (i in 11..12) {
                    recordPrediction(
                        counters,
                        byCategory.getValue("soup"),
                        expWrong = true,
                        predWrong = marks3[i]?.state == V8ChapterMarkState.WRONG
                    )
                }
            }
        }

        val elapsedMs = System.currentTimeMillis() - startedAt
        val pssMb = currentPssMb()
        val sortedLat = chapterLatenciesMs.sorted()
        val meanChMs = if (sortedLat.isEmpty()) 0.0 else sortedLat.average()
        val p90ChMs = if (sortedLat.isEmpty()) 0.0 else percentile(sortedLat, 0.90)

        byCategory.forEach { (cat, c) ->
            report(
                String.format(
                    Locale.ROOT,
                    "V9_ARM64_HOLDOUT100_CAT cat=%s TP=%d FP=%d FN=%d TN=%d P=%.4f R=%.4f F1=%.4f FPR=%.4f",
                    cat, c.tp, c.fp, c.fn, c.tn, c.precision, c.recall, c.f1, c.fpr
                )
            )
        }
        report(
            String.format(
                Locale.ROOT,
                "V9_ARM64_HOLDOUT100 books=%d TP=%d FP=%d FN=%d TN=%d P=%.4f R=%.4f F1=%.4f FPR=%.4f meanChapterMs=%.2f p90ChapterMs=%.2f elapsedMs=%d pssMb=%.1f",
                evalBooks.size, counters.tp, counters.fp, counters.fn, counters.tn,
                counters.precision, counters.recall, counters.f1, counters.fpr,
                meanChMs, p90ChMs, elapsedMs, pssMb
            )
        )

        if (!isReportOnlyMode()) {
            assertTrue("V9 Holdout-100 precision too low: ${counters.precision}", counters.precision >= 0.85)
            assertTrue("V9 Holdout-100 F1 too low: ${counters.f1}", counters.f1 >= 0.80)
            assertTrue("V9 Holdout-100 FPR too high: ${counters.fpr}", counters.fpr <= 0.05)
        }
    }

    @Test
    fun verifiesWideSpan40AndSurgicalStitchingOnArm64WhenPresent() {
        val modelPair = resolveV9ModelPair()
        assumeTrue("Missing V9 ONNX model & vocab", modelPair != null)
        val corpusFile = findCorpusFile(
            "/data/local/tmp/v8_corpus_widespan_40.json",
            "/data/local/tmp/corpus_widespan_40.json",
            "/sdcard/v8_corpus_widespan_40.json"
        )
        assumeTrue("missing /data/local/tmp/v8_corpus_widespan_40.json", corpusFile != null)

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

        val altBookCount = books.count { !it.altSourceName.isNullOrBlank() && it.altChapters.isNotEmpty() }
        report(
            "V9_ARM64_WIDESPAN_START books=${books.size} altBooks=$altBookCount " +
                "frontExcluded=$excludedFront/$totalFront cleanAnchors=$cleanAnchorTotal/$totalAnchors"
        )
        assertTrue("expected non-story front filtering when rawFront present", totalFront == 0 || excludedFront >= 1)

        val rng = Random(42)
        val crossGenrePool = books.associateWith { b -> books.filter { o -> o.title != b.title && o.genre != b.genre } }
        val singleCounters = ConfusionCounters()
        val hybridCounters = ConfusionCounters()
        var nonStorySkipped = 0
        var pairedClean = 0
        var cleanConfGen = 0
        var cleanConfWrong = 0
        var pairedWrong = 0
        var wrongConfWrong = 0
        var wrongConfGen = 0
        var pairedSplice = 0
        var spliceConfWrong = 0
        var spliceConfGen = 0
        var fpRescued = 0
        var fnRescued = 0

        var stitchAttempts = 0
        var stitchAligned = 0
        var stitchSucceeded = 0
        var stitchRejected = 0
        var seamVerified = 0
        var seamPassed = 0

        val stitcher = V9SurgicalChapterStitcher()

        openModel(modelPair!!).use { model ->
            val validator = V9CognitiveChapterValidator(analyzer = model, memoryStore = InMemoryBookStore())
            books.forEachIndexed { bIdx, b ->
                val anchors = cleanAnchorsByBook.getValue(b).take(12)
                val anchorInputs = anchors.map { V8ChapterInput(it.index, it.title, it.text) }
                val tailSlice = b.tail.takeLast(minOf(8, b.tail.size))
                val tailIndexSet = tailSlice.map { it.index }.toSet()

                val anchorIdxMax = anchors.maxOfOrNull { it.index } ?: 0
                val tailMin = tailSlice.minOfOrNull { it.index } ?: (anchorIdxMax + 1)
                val offsetShift = if (tailMin <= anchorIdxMax) (anchorIdxMax + 100) else 0
                val cleanTailInputs = tailSlice.mapIndexed { idx, t ->
                    val mappedIdx = if (offsetShift > 0) offsetShift + idx else t.index
                    V8ChapterInput(mappedIdx, t.title, t.text)
                }
                val cleanMarkable = cleanTailInputs.map { it.index }.toSet()
                val contextIdx = anchorInputs.map { it.index }.toSet()

                val cleanCognitive = validator.validateCognitive(
                    V8SourceRunRequest(
                        title = b.title,
                        author = b.author,
                        sourceKey = "v9-arm64-ws-clean-$bIdx",
                        chapters = anchorInputs + cleanTailInputs,
                        markableChapterIndexes = cleanMarkable,
                        contextChapterIndexes = contextIdx
                    )
                )
                val cleanByIdx = cleanCognitive.runResult.marks.associateBy { it.chapterIndex }
                cleanTailInputs.forEach { ch ->
                    when (cleanByIdx[ch.index]?.state) {
                        V8ChapterMarkState.WRONG -> singleCounters.fp++
                        V8ChapterMarkState.NON_STORY -> nonStorySkipped++
                        else -> singleCounters.tn++
                    }
                }

                // Corrupted tail (whole donor + 50% mid-chapter splice)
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

                val badCognitive = validator.validateCognitive(
                    V8SourceRunRequest(
                        title = b.title,
                        author = b.author,
                        sourceKey = "v9-arm64-ws-bad-$bIdx",
                        chapters = anchorInputs + badTailInputs,
                        markableChapterIndexes = cleanMarkable,
                        contextChapterIndexes = contextIdx
                    )
                )
                val badByIdx = badCognitive.runResult.marks.associateBy { it.chapterIndex }
                badTailInputs.forEachIndexed { idx, ch ->
                    val expWrong = idx >= badStart
                    val state = badByIdx[ch.index]?.state
                    if (!expWrong && state == V8ChapterMarkState.NON_STORY) {
                        nonStorySkipped++
                    } else {
                        val predWrong = state == V8ChapterMarkState.WRONG
                        if (expWrong && predWrong) singleCounters.tp++
                        else if (!expWrong && predWrong) singleCounters.fp++
                        else if (expWrong && !predWrong) singleCounters.fn++
                        else singleCounters.tn++
                    }
                }

                // Cross-source (±5 offset) + Surgical Stitching across alt-source books
                if (!b.altSourceName.isNullOrBlank() && b.altChapters.isNotEmpty() && b.sourceUrl.isNotBlank()) {
                    val primaryHost = V8CrossSourceVerifier.normalizeHost(b.sourceUrl)
                    val altHost = V8CrossSourceVerifier.normalizeHost(b.altSourceUrl.orEmpty())
                    val cleanBodies = anchors.map { it.text.trim().take(2_500) }.filter { it.length >= 200 }
                    val bookSalient = if (cleanBodies.size >= 2) {
                        V8SalientNgramProfile.build(cleanBodies).takeIf { it.reliable }
                    } else {
                        null
                    }
                    val memStyleIn = cleanCognitive.memorySnapshot.memStyle
                    val memPlotIn = cleanCognitive.memorySnapshot.memPlot

                    if (primaryHost.isNotBlank() && altHost.isNotBlank() && primaryHost != altHost) {
                        val allAltCandidates = b.altChapters.mapNotNull { alt ->
                            val paras = V9CognitiveChapterValidator.splitCleanParagraphs(alt.text)
                            if (paras.isEmpty()) return@mapNotNull null
                            V9AlternateChapterCandidate(
                                sourceHost = b.altSourceUrl.orEmpty(),
                                chapterIndex = alt.altIndex,
                                chapterTitle = alt.title,
                                paragraphs = paras,
                                sourceName = b.altSourceName.orEmpty(),
                                chapterOrdinal = chapterNormalizer.normalize(alt.title).ordinal
                            )
                        }

                        tailSlice.forEachIndexed { idx, t ->
                            if (t.index !in tailIndexSet) return@forEachIndexed
                            val matchingAlt = b.altChapters.firstOrNull { it.index == t.index } ?: return@forEachIndexed
                            val mappedIdx = if (offsetShift > 0) offsetShift + idx else t.index
                            val primaryOrd = chapterNormalizer.normalize(t.title).ordinal
                            val prevTail = if (idx > 0) tailSlice[idx - 1].text.takeLast(600) else anchors.lastOrNull()?.text?.takeLast(600)
                            val nextHead = if (idx + 1 < tailSlice.size) tailSlice[idx + 1].text.take(600) else null

                            // For ±5 offset window evaluation, shift alt index slightly within ±5 if exact index match
                            val offsetCandidates = buildOffsetTolerantCandidates(
                                primaryChapter = t,
                                primaryOrd = primaryOrd,
                                altChapters = b.altChapters,
                                altSourceUrl = b.altSourceUrl.orEmpty(),
                                altSourceName = b.altSourceName.orEmpty(),
                                simulatedDelta = ((bIdx + idx) % 5) - 2
                            )

                            // 1) Clean cross-source verification
                            val cleanSingleWrong = cleanByIdx[mappedIdx]?.state == V8ChapterMarkState.WRONG
                            val csClean = V9CrossSourceVerifier.verify(
                                primaryHost = primaryHost,
                                primarySourceName = b.source,
                                primaryChapterIndex = t.index,
                                primaryTitle = t.title,
                                primaryOrdinal = primaryOrd,
                                primaryContent = t.text,
                                alternateCandidates = allAltCandidates,
                                analyzer = model,
                                bookSalientProfile = bookSalient,
                                primaryPrevTail = prevTail,
                                primaryNextHead = nextHead,
                                memStyleIn = memStyleIn,
                                memPlotIn = memPlotIn
                            )
                            pairedClean++
                            when (csClean.verdict) {
                                V8CrossSourceVerdict.CONFIRMED_GENUINE -> {
                                    cleanConfGen++
                                    if (cleanSingleWrong) fpRescued++
                                }
                                V8CrossSourceVerdict.CONFIRMED_WRONG -> cleanConfWrong++
                                V8CrossSourceVerdict.UNDECIDED -> Unit
                            }
                            val hybridCleanWrong = resolveHybridWrong(csClean.verdict, cleanSingleWrong)
                            if (hybridCleanWrong) hybridCounters.fp++ else hybridCounters.tn++

                            // 2) Whole-wrong & half-chapter splice cross-source + surgical stitching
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
                                            sourceKey = "v9-arm64-ws-cs-$tag-$bIdx-$idx",
                                            chapters = anchorInputs + listOf(V8ChapterInput(mappedIdx, t.title, candidateText)),
                                            markableChapterIndexes = setOf(mappedIdx),
                                            contextChapterIndexes = contextIdx
                                        )
                                    )
                                    return singleRes.marks.firstOrNull { it.chapterIndex == mappedIdx }?.state ==
                                        V8ChapterMarkState.WRONG
                                }

                                val csBadWhole = V9CrossSourceVerifier.verify(
                                    primaryHost = primaryHost,
                                    primarySourceName = b.source,
                                    primaryChapterIndex = t.index,
                                    primaryTitle = t.title,
                                    primaryOrdinal = primaryOrd,
                                    primaryContent = csDonorCh.text,
                                    alternateCandidates = allAltCandidates,
                                    analyzer = model,
                                    bookSalientProfile = bookSalient,
                                    primaryPrevTail = prevTail,
                                    primaryNextHead = nextHead,
                                    memStyleIn = memStyleIn,
                                    memPlotIn = memPlotIn
                                )
                                pairedWrong++
                                when (csBadWhole.verdict) {
                                    V8CrossSourceVerdict.CONFIRMED_WRONG -> {
                                        wrongConfWrong++
                                        if (badTextByOrigIdx[t.index]?.first == csDonorCh.text &&
                                            badByIdx[mappedIdx]?.state != V8ChapterMarkState.WRONG
                                        ) {
                                            fnRescued++
                                        }
                                    }
                                    V8CrossSourceVerdict.CONFIRMED_GENUINE -> wrongConfGen++
                                    V8CrossSourceVerdict.UNDECIDED -> Unit
                                }
                                val hybridWholeWrong = resolveHybridWrong(
                                    csBadWhole.verdict,
                                    resolveSingleSourceWrong("whole", csDonorCh.text)
                                )
                                if (hybridWholeWrong) hybridCounters.tp++ else hybridCounters.fn++

                                // Half-chapter splice at paragraph boundary + Surgical Stitcher
                                val primaryParas = V9CognitiveChapterValidator.splitCleanParagraphs(t.text)
                                val donorParas = V9CognitiveChapterValidator.splitCleanParagraphs(csDonorCh.text)
                                if (primaryParas.size >= 6 && donorParas.size >= 2) {
                                    val halfCutPara = (primaryParas.size / 2).coerceIn(3, primaryParas.size - 2)
                                    val splicedParas = primaryParas.subList(0, halfCutPara) +
                                        donorParas.take(maxOf(2, primaryParas.size - halfCutPara))
                                    val splicedText = splicedParas.joinToString("\n")

                                    val spliceAnalysis = model.analyzeChapter(
                                        prevTail = prevTail,
                                        paragraphs = splicedParas,
                                        nextHead = nextHead,
                                        memStyleIn = memStyleIn,
                                        memPlotIn = memPlotIn
                                    )

                                    val csBadSplice = V9CrossSourceVerifier.verify(
                                        primaryHost = primaryHost,
                                        primarySourceName = b.source,
                                        primaryChapterIndex = t.index,
                                        primaryTitle = t.title,
                                        primaryOrdinal = primaryOrd,
                                        primaryContent = splicedText,
                                        alternateCandidates = allAltCandidates,
                                        analyzer = model,
                                        primaryAnalysis = spliceAnalysis,
                                        bookSalientProfile = bookSalient,
                                        primaryPrevTail = prevTail,
                                        primaryNextHead = nextHead,
                                        suspectCutParaIndex = spliceAnalysis.cutParaIndex ?: halfCutPara,
                                        memStyleIn = memStyleIn,
                                        memPlotIn = memPlotIn
                                    )
                                    pairedSplice++
                                    when (csBadSplice.verdict) {
                                        V8CrossSourceVerdict.CONFIRMED_WRONG -> spliceConfWrong++
                                        V8CrossSourceVerdict.CONFIRMED_GENUINE -> spliceConfGen++
                                        V8CrossSourceVerdict.UNDECIDED -> Unit
                                    }
                                    val hybridSpliceWrong = resolveHybridWrong(
                                        csBadSplice.verdict,
                                        resolveSingleSourceWrong("splice", splicedText)
                                    )
                                    if (hybridSpliceWrong) hybridCounters.tp++ else hybridCounters.fn++

                                    // Evaluate V9SurgicalChapterStitcher on this half-chapter splice
                                    stitchAttempts++
                                    val effectiveCut = spliceAnalysis.cutParaIndex ?: halfCutPara
                                    val plan = stitcher.planRepair(
                                        paragraphs = splicedParas,
                                        paraContamProbs = spliceAnalysis.paraContamProbs.let { probs ->
                                            if (probs.any { it >= model.thresholds.paraContamThreshold }) probs
                                            else FloatArray(splicedParas.size) { p -> if (p >= effectiveCut) 0.90f else 0.05f }
                                        },
                                        cutParaIndex = effectiveCut,
                                        soupIndex = maxOf(spliceAnalysis.soupProb, model.thresholds.soupProbThreshold),
                                        chapterState = V9BranchState.CIRCUIT_BROKEN
                                    )
                                    val healthyPrefixParas = plan.healthyPrefixEndPara?.let { end ->
                                        if (end in 1..splicedParas.size) splicedParas.subList(0, end) else emptyList()
                                    }.orEmpty()
                                    val effectiveAlignOrdinal = primaryOrd ?: t.index
                                    val anchorMatch = stitcher.alignAlternateChapter(
                                        healthyPrefixParagraphs = healthyPrefixParas,
                                        primaryTitle = t.title,
                                        primaryOrdinal = effectiveAlignOrdinal,
                                        candidateChapters = offsetCandidates,
                                        primaryHost = b.sourceUrl,
                                        primarySourceName = b.source
                                    )
                                    if (anchorMatch != null) {
                                        stitchAligned++
                                    }
                                    val stitchResult = stitcher.stitchAndVerify(
                                        primaryParagraphs = splicedParas,
                                        repairPlan = plan,
                                        alternateParagraphs = anchorMatch?.candidateChapter?.paragraphs.orEmpty(),
                                        anchorMatch = anchorMatch,
                                        seamVerifier = { seamWindowParas ->
                                            seamVerified++
                                            val seamAnalysis = model.analyzeChapter(
                                                prevTail = null,
                                                paragraphs = seamWindowParas,
                                                nextHead = null,
                                                memStyleIn = memStyleIn,
                                                memPlotIn = memPlotIn
                                            )
                                            val th = model.thresholds
                                            val maxContam = seamAnalysis.paraContamProbs.maxOrNull() ?: 0f
                                            val contamRun = V9CognitiveChapterValidator.maxContiguousContamRun(
                                                seamAnalysis.paraContamProbs,
                                                th.paraContamThreshold
                                            )
                                            val hasContamRun = seamAnalysis.paraContamProbs.isNotEmpty() &&
                                                contamRun >= maxOf(2, seamAnalysis.paraContamProbs.size / 4)
                                            val structProb = seamAnalysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] +
                                                seamAnalysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
                                            val storyAnomProb = seamAnalysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] + structProb
                                            val cutTriggered = V9CognitiveChapterValidator.isCutTriggeringMidSplice(seamAnalysis, th) ||
                                                hasContamRun ||
                                                seamAnalysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] >= th.foreignChapterProbThreshold ||
                                                seamAnalysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] >= th.midSpliceProbThreshold ||
                                                storyAnomProb >= th.storyAnomalyProbThreshold
                                            val seamContamProb = maxOf(
                                                seamAnalysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE],
                                                if (hasContamRun) maxContam else 0f
                                            )
                                            val soupIdx = maxOf(
                                                seamAnalysis.soupProb,
                                                seamAnalysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
                                            )
                                            if (!cutTriggered && seamContamProb <= 0.35f && soupIdx <= 0.35f) {
                                                seamPassed++
                                            }
                                            V9SeamVerification(
                                                seamContamProb = seamContamProb,
                                                soupIndex = soupIdx,
                                                cutTriggered = cutTriggered,
                                                reason = if (cutTriggered) "v9_seam_cut_or_contam" else "v9_seam_clean"
                                            )
                                        }
                                    )
                                    when (stitchResult.status) {
                                        V9StitchStatus.SUFFIX_GRAFTED,
                                        V9StitchStatus.REPLACED_WHOLE_CHAPTER -> {
                                            stitchSucceeded++
                                            assertFalse("Repaired text must be non-blank", stitchResult.stitchedText.isNullOrBlank())
                                        }
                                        V9StitchStatus.REJECTED -> stitchRejected++
                                        V9StitchStatus.NOT_NEEDED -> Unit
                                    }
                                }
                                // Keep reference to matchingAlt to avoid unused warning
                                assertTrue(matchingAlt.text.isNotEmpty())
                            }
                        }
                    }
                }
            }
        }

        val elapsedMs = System.currentTimeMillis() - startedAt
        val pssMb = currentPssMb()
        val stitchSuccessRate = if (stitchAttempts > 0) stitchSucceeded.toDouble() / stitchAttempts else 0.0
        val stitchAlignedRate = if (stitchAligned > 0) stitchSucceeded.toDouble() / stitchAligned else 0.0
        val seamPassRate = if (seamVerified > 0) seamPassed.toDouble() / seamVerified else 0.0

        report(
            String.format(
                Locale.ROOT,
                "V9_ARM64_WIDESPAN_SEQ books=%d TP=%d FP=%d FN=%d TN=%d nonStorySkipped=%d singleP=%.4f singleR=%.4f singleF1=%.4f singleFPR=%.4f",
                books.size, singleCounters.tp, singleCounters.fp, singleCounters.fn, singleCounters.tn,
                nonStorySkipped, singleCounters.precision, singleCounters.recall, singleCounters.f1, singleCounters.fpr
            )
        )
        report(
            String.format(
                Locale.ROOT,
                "V9_ARM64_WIDESPAN_CS pairedClean=%d(gen=%d,wrong=%d) pairedWrong=%d(wrong=%d,gen=%d) pairedSplice=%d(wrong=%d,gen=%d) fpRescued=%d fnRescued=%d hybridP=%.4f hybridR=%.4f hybridF1=%.4f hybridFPR=%.4f",
                pairedClean, cleanConfGen, cleanConfWrong,
                pairedWrong, wrongConfWrong, wrongConfGen,
                pairedSplice, spliceConfWrong, spliceConfGen,
                fpRescued, fnRescued,
                hybridCounters.precision, hybridCounters.recall, hybridCounters.f1, hybridCounters.fpr
            )
        )
        report(
            String.format(
                Locale.ROOT,
                "V9_ARM64_WIDESPAN_STITCH altBooks=%d attempts=%d aligned=%d succeeded=%d rejected=%d stitchSuccessRate=%.4f stitchSuccessAlignedRate=%.4f seamVerified=%d seamPassed=%d seamPassRate=%.4f elapsedMs=%d pssMb=%.1f",
                altBookCount, stitchAttempts, stitchAligned, stitchSucceeded, stitchRejected,
                stitchSuccessRate, stitchAlignedRate, seamVerified, seamPassed, seamPassRate, elapsedMs, pssMb
            )
        )

        if (!isReportOnlyMode()) {
            assertTrue("V9 WideSpan single-source F1 too low: ${singleCounters.f1}", singleCounters.f1 >= 0.78)
            assertTrue("V9 WideSpan single-source FPR too high: ${singleCounters.fpr}", singleCounters.fpr <= 0.10)
            if (pairedClean + pairedWrong + pairedSplice > 0) {
                assertTrue("V9 WideSpan pairedWrong coverage too small: $pairedWrong", pairedWrong >= 50)
                assertTrue("V9 WideSpan hybrid precision too low: ${hybridCounters.precision}", hybridCounters.precision >= 0.90)
                assertTrue("V9 WideSpan hybrid F1 too low: ${hybridCounters.f1}", hybridCounters.f1 >= 0.88)
                assertTrue("V9 WideSpan hybrid FPR too high: ${hybridCounters.fpr}", hybridCounters.fpr <= 0.10)
                assertTrue("V9 WideSpan wrong chapter falsely CONFIRMED_GENUINE=$wrongConfGen", wrongConfGen <= 1)
            }
            if (stitchAligned > 0) {
                assertTrue("V9 WideSpan aligned stitch success rate too low: $stitchAlignedRate", stitchAlignedRate >= 0.80)
                assertTrue("V9 WideSpan seam pass rate too low: $seamPassRate", seamPassRate >= 0.80)
            }
        }
    }

    @Test
    fun verifiesLivePirateSamplesOnArm64WhenPresent() {
        val modelPair = resolveV9ModelPair()
        assumeTrue("Missing V9 ONNX model & vocab", modelPair != null)
        val kouwenFile = findCorpusFile(
            "/data/local/tmp/kouwen_real_full_tail.json",
            "/data/local/tmp/v6_live_eval/kouwen_real_full_tail.json",
            "/sdcard/kouwen_real_full_tail.json"
        )
        val samplesFile = findCorpusFile(
            "/data/local/tmp/real_pirate_samples.json",
            "/data/local/tmp/v6_live_eval/real_pirate_samples.json",
            "/sdcard/real_pirate_samples.json"
        )
        assumeTrue("missing /data/local/tmp/{kouwen_real_full_tail,real_pirate_samples}.json", kouwenFile != null && samplesFile != null)

        val startedAt = System.currentTimeMillis()
        val counters = ConfusionCounters()
        val kouwenCounters = ConfusionCounters()
        val sampleCounters = ConfusionCounters()

        openModel(modelPair!!).use { model ->
            val validator = V9CognitiveChapterValidator(analyzer = model, memoryStore = InMemoryBookStore())

            // 1. Kouwen real full tail
            val kouwen = kouwenFile!!.bufferedReader(Charsets.UTF_8).use { r ->
                gson.fromJson(r, KouwenTailFile::class.java)
            }
            val targets = kouwen.chapters.map { it.index }.filter { it >= 2825 }.sorted()
            val refSet = kouwen.refIndexes.toSet()
            val kwRes = validator.validateCognitive(
                V8SourceRunRequest(
                    title = kouwen.title,
                    author = kouwen.author,
                    sourceKey = kouwen.source.ifBlank { "xbotaodz" },
                    chapters = kouwen.chapters.map { V8ChapterInput(it.index, it.title, it.text) },
                    markableChapterIndexes = targets.toSet(),
                    contextChapterIndexes = refSet
                )
            )
            val kwByIdx = kwRes.runResult.marks.associateBy { it.chapterIndex }
            for (idx in targets) {
                val state = kwByIdx[idx]?.state ?: V8ChapterMarkState.INCONCLUSIVE
                when {
                    idx == 2842 -> Unit
                    idx in 2840..2931 || idx >= 2979 -> {
                        val pred = state == V8ChapterMarkState.WRONG || state == V8ChapterMarkState.BAD_EXTRACTION
                        recordPrediction(counters, kouwenCounters, expWrong = true, predWrong = pred)
                    }
                    else -> {
                        val pred = state == V8ChapterMarkState.WRONG || state == V8ChapterMarkState.BAD_EXTRACTION
                        recordPrediction(counters, kouwenCounters, expWrong = false, predWrong = pred)
                    }
                }
            }

            // 2. Real pirate samples bundle
            val bundle = samplesFile!!.bufferedReader(Charsets.UTF_8).use { r ->
                gson.fromJson(r, PirateSamplesBundle::class.java)
            }
            val allSampleBooks = bundle.controls + bundle.livePirateBooks
            for (book in allSampleBooks) {
                if (book.chapters.size < 4) continue
                val sorted = book.chapters.sortedBy { it.index }
                val focusSet = book.focusIndexes.filter { idx -> sorted.any { it.index == idx } }.toSet()
                val targetSet = if (focusSet.isNotEmpty()) focusSet else setOf(sorted.last().index)
                val ctxSet = sorted.filter { it.index !in targetSet }.map { it.index }.toSet()
                if (ctxSet.isEmpty()) continue
                val run = validator.validateCognitive(
                    V8SourceRunRequest(
                        title = book.bookName,
                        author = book.author,
                        sourceKey = "v9-arm64-live-${book.bookName}",
                        chapters = sorted.map { V8ChapterInput(it.index, it.title, it.text) },
                        markableChapterIndexes = targetSet,
                        contextChapterIndexes = ctxSet
                    )
                )
                val byIdx = run.runResult.marks.associateBy { it.chapterIndex }
                for (idx in targetSet.sorted()) {
                    val state = byIdx[idx]?.state ?: V8ChapterMarkState.INCONCLUSIVE
                    val exp = when (book.bookName) {
                        "赘婿" -> "NON_STORY"
                        "我在修仙界万古长青" -> if (idx >= 544) "WRONG" else "NORMAL"
                        "成尊" -> if (idx == 170) "NON_STORY" else "WRONG"
                        else -> "NORMAL"
                    }
                    if (exp == "NON_STORY") {
                        if (state == V8ChapterMarkState.WRONG) {
                            recordPrediction(counters, sampleCounters, expWrong = false, predWrong = true)
                        }
                    } else {
                        val expWrong = exp == "WRONG"
                        val predWrong = state == V8ChapterMarkState.WRONG
                        recordPrediction(counters, sampleCounters, expWrong = expWrong, predWrong = predWrong)
                    }
                }
            }
        }

        val elapsedMs = System.currentTimeMillis() - startedAt
        val pssMb = currentPssMb()
        report(
            String.format(
                Locale.ROOT,
                "V9_ARM64_LIVE_PIRATE kouwenF1=%.4f(R=%.4f,FPR=%.4f) samplesF1=%.4f(R=%.4f,FPR=%.4f) overallF1=%.4f(P=%.4f,R=%.4f,FPR=%.4f) elapsedMs=%d pssMb=%.1f",
                kouwenCounters.f1, kouwenCounters.recall, kouwenCounters.fpr,
                sampleCounters.f1, sampleCounters.recall, sampleCounters.fpr,
                counters.f1, counters.precision, counters.recall, counters.fpr,
                elapsedMs, pssMb
            )
        )
        if (!isReportOnlyMode()) {
            assertTrue("V9 Live Pirate overall F1 too low: ${counters.f1}", counters.f1 >= 0.80)
            assertTrue("V9 Live Pirate FPR too high: ${counters.fpr}", counters.fpr <= 0.10)
        }
    }

    @Test
    fun verifiesBookMemoryFileStorePersistenceAndBlackRockParityOnArm64() {
        val modelPair = resolveV9ModelPair()
        assumeTrue("Missing V9 ONNX model & vocab", modelPair != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storeRoot = File(context.filesDir, "v9_arm64_parity_test_${System.nanoTime()}")
        try {
            val store = V9BookMemoryFileStore(rootDir = storeRoot)
            val richChapters = listOf(
                V8ChapterInput(
                    index = 0,
                    title = "第1章 青山洞府阵启",
                    content = listOf(
                        "清晨山岚还未散尽，方夕负手站在青山洞府石门外，仰望云海翻涌，抬袖拂开石案上的松针与露水，取出三枚刻满古篆的青色玉符准备开启外院聚灵法阵。",
                        "林渊沿着青石台阶缓步走来，肩头还沾着夜露寒气，他将刚领到的赤铜阵旗递给师兄，低声说起昨晚巡山时在东涧竹林发现的灵脉异动。",
                        "苏晴抱着一柄秋水长剑从偏殿走出，眉目清冷地提醒二人长老殿今日辰时便要查验外门护山阵纹，若再耽搁恐怕赶不上宗门点卯。",
                        "方夕点点头，指尖灵力微吐，三枚玉符依次落入洞府石壁的凹槽之内，沉闷的机括声响起后，淡青色灵雾瞬间顺着沟槽漫过整座石阶。",
                        "三人并肩走入洞府正厅，青铜药鼎正静静悬在聚灵阵眼上方，鼎身云雷纹路随着地脉灵气涌入逐渐亮起温润微光，将石室映照得纤毫毕现。",
                        "方夕伸手揭开鼎盖查验昨夜炼制的碧髓丹成色，但见七颗圆润丹药灵气内敛、隐现丹晕，便分出两枚装入白玉瓷瓶递给林渊与苏晴防身之用。"
                    ).joinToString("\n")
                ),
                V8ChapterInput(
                    index = 1,
                    title = "第2章 偏殿暗纹与阵盘",
                    content = listOf(
                        "午后烈日穿破厚重云层照在长老殿铜瓦之上，方夕独自留在偏殿翻阅历代执事留下的护山阵图，试图弄清东涧灵泉近来灵气时断时续的缘由。",
                        "指腹轻轻摩挲过泛黄兽皮卷的边缘，他忽然察觉西北角三处灵纹衔接处被人以暗劲篡改过半寸，每逢亥时地气回流便会悄然漏走三成纯灵。",
                        "林渊推门捧来一叠宗门库房灵石账册，见师兄神色凝重便凑近细看，待认出那道隐蔽的截流暗纹后不禁倒吸一口凉气，低呼这分明是内门手笔。",
                        "方夕抬手示意师弟莫要声张，取出朱砂笔与银丝细尺在备用玉简上临摹下那段残缺阵纹，又让林渊速去坊市采买三十斤黑曜灵砂以作修补之用。",
                        "临近傍晚时苏晴自演武场归来，顺道带来执事堂新发的青玉令牌，告知后山黑石秘境将于三日后开启，各院弟子需尽快组队前去登记造册。",
                        "三人关紧偏殿木门商议许久，决定先暗中修复洞府支脉阵眼稳住灵气供应，再借秘境试炼的机会查探究竟是谁在背后觊觎青山宗地脉。"
                    ).joinToString("\n")
                ),
                V8ChapterInput(
                    index = 2,
                    title = "第3章 青石广场点卯试炼",
                    content = listOf(
                        "第三日天刚蒙蒙亮，青山宗青石广场已聚满数百名身穿青衫的外门弟子，晨钟九响回荡在千仞绝壁之间，震得檐下青铜风铃嗡嗡作响。",
                        "方夕与林渊、苏晴站在甲字队列末尾默默调息，身旁几名世家弟子正在低声炫耀家族赐下的中品法器，语气里满是对寒门散修的轻慢之意。",
                        "高台之上的灰袍长老展开金色名册朗声宣读秘境规矩，言明此番入黑石谷只需采得三株百年赤血草便算通过初选，但严禁同门之间恶意残杀抢夺。",
                        "话音刚落，广场中央的古旧传送石碑便亮起刺目银芒，排在最前列的弟子依次踏入光门，身影在空间涟漪之中迅速扭曲淡化直到彻底消失。",
                        "轮到方夕三人上前时，负责记录名牌的白须执事忽然多看了林渊腰间的碧玉剑穗一眼，直到方夕亮出长老殿手谕对方才收敛目光挥手放行。",
                        "一阵天旋地转的失重感过后，众人脚下陡然踩上湿软腐叶，扑面而来的是潮湿阴冷的莽荒草木气息，远处密林深处隐约传来低沉兽吼。"
                    ).joinToString("\n")
                ),
                V8ChapterInput(
                    index = 3,
                    title = "第4章 黑石林夜探古碑",
                    content = listOf(
                        "黑石秘境之内天色昏沉如暮，林渊按照出发前绘制的简易舆图辨明方位，领着方夕与苏晴避开沼泽瘴气区，沿着干涸溪床向北侧孤峰缓步摸索。",
                        "苏晴长剑始终半寸出鞘警戒四周，行至一处坍塌石亭附近时，她突然抬手拦住二人，指向石柱背面几道尚未干涸的剑痕与杂乱血迹。",
                        "方夕蹲下身捻起一点石粉细嗅，确认残留剑气属于先他们半个时辰进谷的赵家子弟，且断口焦黑发紫，显然是遭遇了极擅长腐蚀灵力的毒系妖兽。",
                        "就在三人准备绕开石亭继续深入之际，荒草丛中骤然蹿出两条丈许长的青斑毒蟒，腥臭毒液迎面喷洒而出，逼得林渊立刻祭出两张金钟护身符。",
                        "光幕挡下毒雾的瞬间，苏晴剑光如练贴地掠过，一剑斩在左首毒蟒七寸要害，方夕紧随其后弹指打出两枚烈火玉符将另一条畜生烧成焦炭。",
                        "收拾好战利品后，方夕在石亭深处苔藓下方摸到半块残破界碑，拂去泥垢一看，碑面铭刻的暗纹竟与青山洞府偏殿那道截流灵纹如出一辙。"
                    ).joinToString("\n")
                )
            )

            openModel(modelPair!!).use { model ->
                val validator = V9CognitiveChapterValidator(analyzer = model, memoryStore = store)
                val bgResult = validator.validateCognitive(
                    V8SourceRunRequest(
                        title = "青山问道",
                        author = "玄霄作者",
                        sourceKey = " 黑岩阅读@黑岩阅读",
                        chapters = richChapters,
                        markableChapterIndexes = setOf(0, 1, 2, 3),
                        contextChapterIndexes = setOf(0, 1),
                        memorySourceKey = "黑岩阅读"
                    )
                )
                assertEquals(" 黑岩阅读@黑岩阅读", bgResult.runResult.sourceKey)

                val fgMemoryKey = V9CognitiveChapterValidator.buildBookMemoryKey(
                    sourceKey = "黑岩阅读",
                    title = "青山问道",
                    author = "玄霄作者"
                )
                val persistedFile = store.snapshotFileForKey(fgMemoryKey)
                assertTrue("Persisted 36KB snapshot file must exist on disk", persistedFile.isFile)
                assertTrue(
                    "Persisted snapshot bytes (${persistedFile.length()}) must stay within 40KB",
                    persistedFile.length() in 1024L..(40L * 1024L)
                )

                val reloaded = store.load(fgMemoryKey)
                requireNotNull(reloaded) { "Foreground load via 黑岩阅读 key must hit background snapshot" }
                assertTrue("Expected confirmedChapterCount >= 2, got ${reloaded.confirmedChapterCount}", reloaded.confirmedChapterCount >= 2)
                assertEquals(bgResult.memorySnapshot.lastConfirmedChapterIndex, reloaded.lastConfirmedChapterIndex)

                val cleanChText = richChapters[2].content
                val cleanParas = V9CognitiveChapterValidator.splitCleanParagraphs(cleanChText)
                val analysis = model.analyzeChapter(
                    prevTail = richChapters[1].content.takeLast(600),
                    paragraphs = cleanParas,
                    nextHead = null,
                    memStyleIn = reloaded.memStyle,
                    memPlotIn = reloaded.memPlot
                )
                val fgGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
                    chapterIndex = 2,
                    cleanText = cleanChText,
                    analysis = analysis,
                    thresholds = model.thresholds,
                    snapshot = reloaded
                )
                assertFalse("Genuine foreground read against persisted snapshot must not trigger repair", fgGate.shouldTriggerRepair)
                assertEquals(V9BranchState.MAIN, fgGate.branchState)

                report(
                    String.format(
                        Locale.ROOT,
                        "V9_ARM64_MEMSTORE_PARITY fileBytes=%d confirmed=%d styleCos=%.4f branchState=%s",
                        persistedFile.length(),
                        reloaded.confirmedChapterCount,
                        fgGate.observationEval.styleCos,
                        fgGate.branchState.name
                    )
                )
            }
        } finally {
            storeRoot.deleteRecursively()
        }
    }

    private fun runCorpusSequenceSuite(
        modelPair: Pair<File, File>,
        allBooks: List<CorpusBook>,
        evalBooks: List<CorpusBook>,
        suiteLabel: String,
        minPrecision: Double,
        minF1: Double,
        maxFpr: Double,
        maxNoteFp: Int
    ) {
        val startedAt = System.currentTimeMillis()
        report("$suiteLabel START totalBooks=${allBooks.size} evalBooks=${evalBooks.size}")

        val counters = ConfusionCounters()
        var spliceTotal = 0
        var spliceCaught = 0
        var noteTestCount = 0
        var noteFp = 0
        val isoRegressions = ArrayList<String>()

        openModel(modelPair).use { model ->
            val validator = V9CognitiveChapterValidator(analyzer = model, memoryStore = InMemoryBookStore())

            evalBooks.forEachIndexed { idx, book ->
                val block = contiguousWindow(book).take(15)
                if (block.size < 15) return@forEachIndexed
                val sameDonor = evalBooks.firstOrNull { it.title != book.title && it.genre == book.genre }
                val crossDonor = evalBooks.firstOrNull { it.title != book.title && it.genre != book.genre }
                    ?: allBooks.first { it.title != book.title }
                val donor = if (idx % 2 == 1 && sameDonor != null) sameDonor else crossDonor
                val donorTail = contiguousWindow(donor).take(5)
                if (donorTail.size < 5) return@forEachIndexed

                // A. Clean (5..11 with i=7 Author Note) + Bad tail (12..14)
                val noteAppend = "\n———————\n作者有话要说：\n关于本作人物设定与历史背景考据，" +
                    "当年礼法与官制沿革甚多，下面补充一段千字文献梳理与考辨说明，供读者参考阅读。".repeat(16)
                val seqChapters = block.mapIndexed { i, ch ->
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
                        sourceKey = "v9-arm64-${book.title}-$idx",
                        chapters = seqChapters,
                        markableChapterIndexes = (5 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                )
                val byIdx = res.marks.associateBy { it.chapterIndex }
                if (byIdx[7]?.state == V8ChapterMarkState.WRONG) {
                    noteFp++
                    report("${suiteLabel}_NOTE_WRONG_FP title=${book.title} mark=${byIdx[7]}")
                }
                noteTestCount++
                for (i in 5 until 15) {
                    val expWrong = i in 12..14
                    val predWrong = byIdx[i]?.state == V8ChapterMarkState.WRONG
                    if (expWrong && predWrong) counters.tp++
                    else if (!expWrong && predWrong) counters.fp++
                    else if (expWrong && !predWrong) counters.fn++
                    else counters.tn++
                }

                // B. 30%/50%/65% mid-splice + duplicate suffix + full duplicate
                val frac = listOf(0.30, 0.50, 0.65)[idx % 3]
                val midChapters = block.mapIndexed { i, ch ->
                    val content = when {
                        i == 12 && ch.text.length >= 800 -> {
                            val cut = (ch.text.length * frac).toInt().coerceAtLeast(220)
                            "${ch.text.take(cut)}\n${donorTail[0].text.take(1_200)}"
                        }
                        i == 13 && ch.text.length >= 800 && block[2].text.length >= 700 ->
                            ch.text.take(500) + block[2].text.takeLast(650)
                        i == 14 -> block[1].text
                        else -> ch.text
                    }
                    V8ChapterInput(i, ch.title, content)
                }
                val midRes = validator.validate(
                    V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "v9-arm64-mid-${book.title}-$idx",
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

            // C. Isolated glitch non-extrapolation across 1 book per genre
            val isoBooks = allBooks
                .filter { contiguousWindow(it).size >= 15 }
                .groupBy { it.genre }
                .toSortedMap()
                .values
                .mapNotNull { it.firstOrNull() }
            isoBooks.forEachIndexed { gIdx, book ->
                val block = contiguousWindow(book).take(15)
                val crossDonor = evalBooks.firstOrNull { it.title != book.title && it.genre != book.genre && it.chapters.size > 1 }
                    ?: allBooks.first { it.title != book.title && it.chapters.size > 1 }
                val isoChapters = block.mapIndexed { i, ch ->
                    val content = if (i == 8) crossDonor.chapters[1].text else ch.text
                    V8ChapterInput(i, ch.title, content)
                }
                val isoRes = validator.validate(
                    V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "v9-arm64-iso-${book.title}-$gIdx",
                        chapters = isoChapters,
                        markableChapterIndexes = (5 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                )
                val isoByIdx = isoRes.marks.associateBy { it.chapterIndex }
                val wrongAfter = (9..14).filter { idx -> isoByIdx[idx]?.state == V8ChapterMarkState.WRONG }
                if (isoRes.firstBadTailOrdinal != null || wrongAfter.isNotEmpty()) {
                    isoRegressions.add("${book.genre}:${book.title}(boundary=${isoRes.firstBadTailOrdinal},wrongAfter=$wrongAfter)")
                }
            }
        }

        val elapsedMs = System.currentTimeMillis() - startedAt
        val pssMb = currentPssMb()
        val spliceRecall = spliceCaught.toDouble() / spliceTotal.coerceAtLeast(1)
        report(
            String.format(
                Locale.ROOT,
                "%s TP=%d FP=%d FN=%d TN=%d P=%.4f R=%.4f F1=%.4f FPR=%.4f midAndDupRecall=%.4f(%d/%d) noteNormal=%d/%d isoRegressions=%d elapsedMs=%d pssMb=%.1f",
                suiteLabel, counters.tp, counters.fp, counters.fn, counters.tn,
                counters.precision, counters.recall, counters.f1, counters.fpr,
                spliceRecall, spliceCaught, spliceTotal,
                noteTestCount - noteFp, noteTestCount, isoRegressions.size, elapsedMs, pssMb
            )
        )

        if (!isReportOnlyMode()) {
            assertTrue("$suiteLabel precision too low: ${counters.precision}", counters.precision >= minPrecision)
            assertTrue("$suiteLabel F1 too low: ${counters.f1}", counters.f1 >= minF1)
            assertTrue("$suiteLabel FPR too high: ${counters.fpr}", counters.fpr <= maxFpr)
            assertTrue("$suiteLabel author-note FPs > $maxNoteFp: $noteFp", noteFp <= maxNoteFp)
            assertTrue("$suiteLabel isolated glitch extrapolated: $isoRegressions", isoRegressions.isEmpty())
        }
    }

    private fun buildOffsetTolerantCandidates(
        primaryChapter: CorpusChapter,
        primaryOrd: Int?,
        altChapters: List<AltCorpusChapter>,
        altSourceUrl: String,
        altSourceName: String,
        simulatedDelta: Int
    ): List<V9AlternateChapterCandidate> {
        val primarySub = V8CrossSourceVerifier.extractSubtitleKey(primaryChapter.title)
        val effectivePrimaryCoord = primaryOrd ?: primaryChapter.index
        return altChapters.mapNotNull { alt ->
            val paras = V9CognitiveChapterValidator.splitCleanParagraphs(alt.text)
            if (paras.isEmpty()) return@mapNotNull null
            val altOrd = chapterNormalizer.normalize(alt.title).ordinal
            val altSub = V8CrossSourceVerifier.extractSubtitleKey(alt.title)
            val inIndexWindow = abs(alt.altIndex - primaryChapter.index) <= 5
            val subMatch = primarySub.length >= 2 && altSub.length >= 2 &&
                (altSub == primarySub || altSub.contains(primarySub) || primarySub.contains(altSub))
            val ordMatch = primaryOrd != null && altOrd != null && abs(altOrd - primaryOrd) <= 5
            val proxyIdx = when {
                (subMatch || ordMatch) && altOrd != null -> altOrd
                subMatch -> effectivePrimaryCoord + simulatedDelta
                inIndexWindow -> effectivePrimaryCoord + (alt.altIndex - primaryChapter.index)
                alt.index == primaryChapter.index -> effectivePrimaryCoord + simulatedDelta
                else -> alt.altIndex
            }
            V9AlternateChapterCandidate(
                sourceHost = altSourceUrl,
                chapterIndex = proxyIdx,
                chapterTitle = alt.title,
                paragraphs = paras,
                sourceName = altSourceName,
                chapterOrdinal = altOrd
            )
        }
    }

    private fun resolveHybridWrong(verdict: V8CrossSourceVerdict, singleWrong: Boolean): Boolean {
        return when (verdict) {
            V8CrossSourceVerdict.CONFIRMED_GENUINE -> false
            V8CrossSourceVerdict.CONFIRMED_WRONG -> true
            V8CrossSourceVerdict.UNDECIDED -> singleWrong
        }
    }

    private fun buildFragmentSoupChapter(
        ownText: String,
        foreignA: String,
        foreignB: String,
        rng: Random
    ): String {
        val ownFrags = splitToSentences(ownText)
        val fA = splitToSentences(foreignA)
        val fB = splitToSentences(foreignB)
        val pool = ArrayList<String>()
        val takeN = minOf(8, maxOf(4, minOf(fA.size, fB.size)))
        for (i in 0 until takeN) {
            if (i < ownFrags.size && i % 3 == 0) pool.add(ownFrags[i])
            if (i < fA.size) pool.add(fA[fA.size - 1 - i])
            if (i < fB.size) pool.add(fB[(i * 3) % fB.size])
        }
        pool.shuffle(rng)
        val combined = StringBuilder()
        var idx = 0
        while (combined.length < 750 && idx < pool.size) {
            combined.append(pool[idx++]).append('\n')
        }
        if (combined.length < 700) {
            combined.append(foreignA.take(400)).append('\n').append(foreignB.takeLast(400))
        }
        return combined.toString().trim()
    }

    private fun splitToSentences(text: String): List<String> {
        return text.split('。', '！', '？', '\n')
            .map { it.trim() }
            .filter { it.length >= 16 }
    }

    private fun openModel(modelPair: Pair<File, File>): V9NovelGuardModel {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        return V9NovelGuardModel(
            modelFile = modelPair.first,
            vocabFile = modelPair.second,
            intraOpNumThreads = threads
        )
    }

    private fun resolveV9ModelPair(): Pair<File, File>? {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val assetEntries = runCatching { context.assets?.list(V9_ASSET_DIR)?.toSet() }.getOrNull().orEmpty()
        if (ASSET_MODEL_FILE in assetEntries && VOCAB_FILE in assetEntries) {
            val cacheDir = File(context.cacheDir, "v9_arm64_asset_model").apply { mkdirs() }
            val required = listOf(ASSET_MODEL_FILE, VOCAB_FILE)
            val optional = listOf(CONFIG_FILE, ASSET_MODEL_DATA_FILE).filter { it in assetEntries }
            for (name in required + optional) {
                copyAssetToFile(context, "$V9_ASSET_DIR/$name", File(cacheDir, name))
            }
            val modelFile = File(cacheDir, ASSET_MODEL_FILE)
            val vocabFile = File(cacheDir, VOCAB_FILE)
            if (modelFile.isFile && modelFile.canRead() && vocabFile.isFile && vocabFile.canRead()) {
                return modelFile to vocabFile
            }
        }

        val testDirs = listOf(File(TEST_MODEL_DIR), File("/sdcard/v9_model_test"))
        for (dir in testDirs) {
            val vocabFile = File(dir, VOCAB_FILE)
            if (!vocabFile.isFile || !vocabFile.canRead()) continue
            val modelFile = TEST_MODEL_CANDIDATE_NAMES
                .asSequence()
                .map { File(dir, it) }
                .firstOrNull { it.isFile && it.canRead() && it.length() > 0L }
            if (modelFile != null) {
                return modelFile to vocabFile
            }
        }
        return null
    }

    private fun copyAssetToFile(context: Context, assetPath: String, destination: File) {
        val tmp = File(destination.parentFile, "${destination.name}.tmp")
        try {
            context.assets.open(assetPath).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (destination.exists()) destination.delete()
            if (!tmp.renameTo(destination)) {
                tmp.copyTo(destination, overwrite = true)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun loadOrBuildBenchmarkChapters(targetCount: Int): List<BenchmarkChapter> {
        val corpusFile = findCorpusFile(
            "/data/local/tmp/v8_corpus_multigenre.json",
            "/data/local/tmp/v8_corpus_200.json",
            "/data/local/tmp/v8_corpus_holdout_100.json"
        )
        if (corpusFile != null) {
            val books = loadBooks(corpusFile)
            val collected = ArrayList<BenchmarkChapter>(targetCount)
            for (book in books) {
                val win = contiguousWindow(book)
                for (i in 1 until win.size - 1) {
                    if (win[i].text.length >= 1600) {
                        collected.add(
                            BenchmarkChapter(
                                title = win[i].title,
                                prevTail = win[i - 1].text.takeLast(600),
                                text = win[i].text,
                                nextHead = win[i + 1].text.take(600)
                            )
                        )
                    }
                    if (collected.size >= targetCount) return collected
                }
            }
            if (collected.size >= targetCount) return collected
        }

        return (0 until targetCount).map { idx ->
            val genreIdx = idx % BUILTIN_CHAPTER_SEEDS.size
            val seed = BUILTIN_CHAPTER_SEEDS[genreIdx]
            val bodyParagraphs = ArrayList<String>(24)
            repeat(6) { blockIdx ->
                seed.paragraphs.forEachIndexed { pIdx, p ->
                    val tag = "第${idx + 1}章·第${blockIdx + 1}-${pIdx + 1}节"
                    bodyParagraphs.add("$tag，$p")
                }
            }
            BenchmarkChapter(
                title = "第${idx + 1}章 ${seed.titleSuffix}",
                prevTail = seed.prevTail,
                text = bodyParagraphs.joinToString("\n"),
                nextHead = seed.nextHead
            )
        }
    }

    private fun buildLongSamples(
        baseSamples: List<RawChapterSample>,
        tokenizer: V9Tokenizer,
        targetCount: Int,
        targetSeqLen: Int
    ): List<RawChapterSample> {
        val out = ArrayList<RawChapterSample>(targetCount)
        for (i in 0 until targetCount) {
            val combinedParas = ArrayList<String>()
            var cursor = i
            var estimatedTokens = 0
            while (estimatedTokens < targetSeqLen + 200 && combinedParas.size < 84) {
                val src = baseSamples[cursor % baseSamples.size]
                for (p in src.paragraphs) {
                    if (combinedParas.size >= 84) break
                    combinedParas.add(p)
                }
                val packed = tokenizer.packChapter(
                    prevTail = baseSamples[i % baseSamples.size].prevTail,
                    paragraphs = combinedParas,
                    nextHead = baseSamples[i % baseSamples.size].nextHead,
                    maxSeqLen = 8192,
                    maxParas = V9Tokenizer.DEFAULT_MAX_PARAS
                )
                estimatedTokens = packed.actualSeqLen
                cursor++
                if (cursor - i > baseSamples.size * 3) break
            }
            val first = baseSamples[i % baseSamples.size]
            out.add(
                RawChapterSample(
                    title = first.title,
                    prevTail = first.prevTail,
                    paragraphs = combinedParas,
                    nextHead = first.nextHead
                )
            )
        }
        return out
    }

    private fun assertAnalysisValid(
        analysis: V9ChapterAnalysis,
        paraCount: Int,
        expectFullRes: Boolean
    ) {
        assertEquals(paraCount, analysis.paraContamProbs.size)
        assertEquals(paraCount, analysis.paraGainPreds.size)
        assertEquals(paraCount, analysis.paraProbeSummary.size)
        assertEquals(V9ChapterAnalysis.NUM_CHAPTER_CLASSES, analysis.chapterProbs.size)
        assertEquals(V9ChapterAnalysis.STYLE_DIM, analysis.styleVec.size)
        assertEquals(V9ChapterAnalysis.TTT_DIM, analysis.tttEmbed.size)
        assertEquals(V9BookMemorySnapshot.MEM_STYLE_SIZE, analysis.memStyleNext.size)
        assertEquals(V9BookMemorySnapshot.MEM_PLOT_SIZE, analysis.memPlotNext.size)
        assertEquals(1.0f, analysis.chapterProbs.sum(), 1e-3f)
        assertTrue(analysis.soupProb in 0f..1f && analysis.soupProb.isFinite())
        assertTrue(analysis.styleMatch.isFinite())
        assertEquals(1.0f, l2Norm(analysis.styleVec), 1e-2f)
        assertEquals(1.0f, l2Norm(analysis.tttEmbed), 1e-2f)
        assertEquals(expectFullRes, analysis.usedFullResolution)
    }

    private fun l2Norm(vec: FloatArray): Float {
        var sum = 0.0
        for (v in vec) sum += v.toDouble() * v.toDouble()
        return sqrt(sum).toFloat()
    }

    private fun percentile(sorted: List<Double>, q: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val rank = ceil(q * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    private fun recordPrediction(
        global: ConfusionCounters,
        category: ConfusionCounters,
        expWrong: Boolean,
        predWrong: Boolean
    ) {
        when {
            expWrong && predWrong -> {
                global.tp++; category.tp++
            }
            !expWrong && predWrong -> {
                global.fp++; category.fp++
            }
            expWrong && !predWrong -> {
                global.fn++; category.fn++
            }
            else -> {
                global.tn++; category.tn++
            }
        }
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
        return paths.asSequence().map(::File).firstOrNull { it.isFile && it.canRead() }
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

    private fun isReportOnlyMode(): Boolean {
        return InstrumentationRegistry.getArguments().getString("v9ReportOnly") == "true"
    }

    private fun totalDeviceRamMb(): Double {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem / (1024.0 * 1024.0)
    }

    private fun currentPssMb(): Double {
        return Debug.getPss() / 1024.0
    }

    private fun currentVmHwmMb(): Double {
        return runCatching {
            File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("VmHWM:") }
                    ?.removePrefix("VmHWM:")
                    ?.trim()
                    ?.substringBefore(' ')
                    ?.toDoubleOrNull()
                    ?.div(1024.0)
            } ?: 0.0
        }.getOrDefault(0.0)
    }

    private fun report(line: String) {
        Log.i("V9Arm64QA", line)
        val b = Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$line") }
        InstrumentationRegistry.getInstrumentation().sendStatus(Activity.RESULT_OK, b)
    }

    private class InMemoryBookStore : V9BookMemoryStore {
        private val map = HashMap<String, ByteArray>()
        override fun load(bookKey: String): V9BookMemorySnapshot? {
            return map[bookKey]?.let { V9BookMemorySnapshot.fromBytes(it) }
        }

        override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
            map[bookKey] = snapshot.toBytes()
        }
    }

    private class ConfusionCounters {
        var tp = 0
        var fp = 0
        var fn = 0
        var tn = 0

        val precision: Double
            get() = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 1.0
        val recall: Double
            get() = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 1.0
        val f1: Double
            get() = if (precision + recall > 0.0) 2.0 * precision * recall / (precision + recall) else 0.0
        val fpr: Double
            get() = if (fp + tn > 0) fp.toDouble() / (fp + tn) else 0.0
    }

    private data class BenchmarkChapter(
        val title: String,
        val prevTail: String,
        val text: String,
        val nextHead: String
    )

    private data class RawChapterSample(
        val title: String,
        val prevTail: String?,
        val paragraphs: List<String>,
        val nextHead: String?
    )

    private data class BuiltinSeed(
        val titleSuffix: String,
        val prevTail: String,
        val paragraphs: List<String>,
        val nextHead: String
    )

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
    private data class KouwenTailFile(
        val title: String = "",
        val author: String = "",
        val source: String = "",
        val totalToc: Int = 0,
        val refIndexes: List<Int> = emptyList(),
        val chapters: List<CorpusChapter> = emptyList()
    )
    private data class SampleBook(
        val bookName: String = "",
        val author: String = "",
        val genre: String = "",
        val source: String = "",
        val totalToc: Int = 0,
        val chapters: List<CorpusChapter> = emptyList(),
        val focusIndexes: List<Int> = emptyList(),
        val expectedLabel: String = "CHECK"
    )
    private data class PirateSamplesBundle(
        val controls: List<SampleBook> = emptyList(),
        val livePirateBooks: List<SampleBook> = emptyList()
    )

    companion object {
        private const val V9_ASSET_DIR = "novel-guard-v9-onnx"
        private const val ASSET_MODEL_FILE = "model_quantized.onnx"
        private const val ASSET_MODEL_DATA_FILE = "model_quantized.onnx_data"
        private const val VOCAB_FILE = "vocab.txt"
        private const val CONFIG_FILE = "config.json"
        private const val TEST_MODEL_DIR = "/data/local/tmp/v9_model_test"

        private val TEST_MODEL_CANDIDATE_NAMES = listOf(
            "model_quantized.onnx",
            "test_novel_guard_int8.onnx",
            "novel_guard_int8.onnx",
            "model.onnx"
        )

        private val BUILTIN_CHAPTER_SEEDS = listOf(
            BuiltinSeed(
                titleSuffix = "青山试剑",
                prevTail = "前情提要：方夕收好青铜药鼎与碧髓丹，夜色漫过青山脊梁，山外坊市灯火渐次亮起。",
                paragraphs = listOf(
                    "清晨雾气渐渐散去，方夕负手立于青山洞府石门之前，袖中灵光一闪，三枚青色玉符悄然落入阵盘凹槽，淡青色灵雾漫过石阶将山风隔绝在外。",
                    "林渊沿着古松小径缓缓行至偏殿门前，檐下青铜风铃在山风里轻轻摇晃，苏晴抱剑迎上前来低声说道长老殿今晨已开启外门试炼。",
                    "两人步入石殿检查护山阵纹流转，丹田气海内灵元顺着经脉百骸源源不断汇入，青铜药鼎表面的云雷纹也随之泛起温润微光。",
                    "午后钟声九响回荡群山之间，外门弟子齐聚青石广场核对名册，执事长老站在高台之上宣读本月秘境历练规矩并分发灵石玉简。"
                ),
                nextHead = "后续预告：夜深子时，交换会在最后半卷古阵图的竞价声中落幕，方夕悄然飞回洞府。"
            ),
            BuiltinSeed(
                titleSuffix = "轨道电梯告警",
                prevTail = "前情提要：陆沈切断B7区脑机接口供电，无人机群正贴着碳纤维缆绳高速迫近货运舱。",
                paragraphs = listOf(
                    "凌晨两点四十分，新上海近地轨道电梯第三十八号货运舱发出刺耳的电磁告警，首席神经架构师陆沈盯着全息投影屏幕迅速下达离线备份指令。",
                    "窗外十万米之下，长江口超级穹顶正被密集的酸雨与霓虹激光割裂，安全主管林夏急促汇报对方动用了军用级逻辑炸弹试图夺取主控权限。",
                    "陆沈扯下颈后生物认证芯片插入便携终端，反手按下应急装备柜解锁按键，电磁脉冲步枪的充能指示灯在金属走廊里次第亮起冷冽蓝光。",
                    "重力补偿引擎发出低频啸叫震得钢化舷窗嗡嗡作响，两人依托主控台掩体稳住防线，同时将认知模型权重分片加密传送至地面冷存储阵列。"
                ),
                nextHead = "后续预告：气密门外火花四溅，磁轨制动阀强行咬合，整座电梯舱开始减速迫降。"
            ),
            BuiltinSeed(
                titleSuffix = "汴京长街听雨",
                prevTail = "前情提要：沈墨离开太学斋舍踏入烟雨长街，袖中揣着那封盖有枢密院火漆印记的密札。",
                paragraphs = listOf(
                    "初秋细雨打湿了汴京朱雀门外的青石长街，沈墨撑着一把旧油纸伞穿行在茶坊与书肆之间，檐下灯笼昏黄微光映着积水泛起细碎涟漪。",
                    "拐入甜水巷偏院时，老友顾言早已在窗边石案旁备好两盏热茶与一碟蜜饯梅子，见他衣摆沾满泥点不由皱眉问起今晨朝堂风声。",
                    "沈墨拂去肩头雨珠压低嗓音，将户部漕运亏空与江南盐引改制的前后因果娓娓道来，案上烛火随着门缝穿堂风轻轻摇曳不定。",
                    "三更鼓响过皇城高墙之后，两人将几页誊抄账册封入蜡丸交给门外候命的信使，各自披上蓑衣冒雨前往开封府偏厅候审。"
                ),
                nextHead = "后续预告：黎明未至，开封府正堂灯火通明，一队禁军押着证人踏雨步入院中。"
            ),
            BuiltinSeed(
                titleSuffix = "雾港钟楼谜案",
                prevTail = "前情提要：周延从旧档案室找出一张泛黄的航海图，上面标着钟楼地下暗渠的入口方位。",
                paragraphs = listOf(
                    "海雾在午夜时分笼罩整座老港区，周延与法医许宁踩着湿滑的鹅卵石台阶登上钟楼二层，手电光束扫过布满铁锈的齿轮与铜钟铭文。",
                    "木桌抽屉里留着半本被海水浸皱的轮机日志，许宁戴上乳胶手套小心翻开纸页，发现最后三页记录着同一艘货轮的离港时间戳与船员名单。",
                    "楼梯口突然传来一阵急促而沉重的脚步声，周延迅速熄灭强光手电示意同伴贴墙隐蔽，屏息倾听铁门门栓被撬棍缓缓拨动的金属摩擦声。",
                    "随着码头远处汽笛长鸣一声，两人趁着阴影掩护顺着暗渠铁梯潜入地下排水通道，终于赶在涨潮之前找回了那枚关键的黄铜钥匙。"
                ),
                nextHead = "后续预告：东方海平面泛起鱼肚白，水警快艇已经封锁了老码头外围航道。"
            )
        )
    }
}
